package cn.edu.campus.reservation.integration;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static java.sql.Timestamp.from;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

/** Each scheduler gets an independent service and schema. PostgreSQL advances at wall-clock speed. */
class ReservationScanIT {
    private static class ScheduledScenario extends ReservationScenario {
        @Override boolean backgroundJobs(){return true;}

        private record Sample(Instant at,String status,Instant processed) {}

        void observe(boolean checkedIn) throws Exception {
            var id=book();
            if (checkedIn) {
                at(START);
                check(u,id,"1",display(manager,room)).expect(200);
            }
            var deadline=checkedIn?END:DEADLINE;
            var before=checkedIn?"CHECKED_IN":"RESERVED";
            var expected=checkedIn?"COMPLETED":"CANCELLED_NO_SHOW";
            var read=new TransactionTemplate(Objects.requireNonNull(tx.getTransactionManager()));
            read.setReadOnly(true);
            at(deadline.minusSeconds(1));
            var samples=new ArrayList<Sample>();
            long origin=System.nanoTime();
            db.update("update fixture_time set running_from=pg_catalog.clock_timestamp()");
            for(int i=0;i<=61;i++){
                NANOSECONDS.sleep(Math.max(0,origin+SECONDS.toNanos(i)-System.nanoTime()));
                var sample=read.execute(t->db.queryForObject("""
                        select clock_timestamp(),r.status,h.processed_at
                        from reservation r left join reservation_history h on h.reservation_id=r.id and h.action='RESERVATION_DUE'
                        where r.id=?
                        """,(rs,n)->new Sample(rs.getTimestamp(1).toInstant(),rs.getString(2),
                            Optional.ofNullable(rs.getTimestamp(3)).map(Timestamp::toInstant).orElse(null)),id));
                samples.add(sample);
                if (sample.at().isBefore(deadline)) assertEquals(before,sample.status());
                if (sample.processed()!=null) {
                    assertEquals(expected,sample.status());
                    assertFalse(sample.processed().isBefore(deadline));
                    assertFalse(sample.processed().isAfter(deadline.plusSeconds(60)));
                } else assertEquals(before,sample.status());
            }
            var first=samples.stream().filter(s->expected.equals(s.status())).findFirst().orElseThrow();
            assertTrue(samples.getFirst().at().isBefore(deadline));
            assertFalse(first.at().isAfter(deadline.plusSeconds(60)));
            assertEquals(expected,samples.getLast().status());
            assertEquals(1,count("reservation_history where reservation_id=? and action='RESERVATION_DUE' and effective_at=?",id,from(deadline)));
            assertEquals(checkedIn?0:1,count("violation"));
            if (!checkedIn) assertEquals(1,count("violation where reservation_id=? and occurred_at=? and processed_at=?",
                    id,from(deadline),from(first.processed())));
            released(id,deadline);
            System.out.printf("DUE-%s PostgreSQL samples=%d start=%s end=%s due=%s processed=%s visible=%s%n",
                    checkedIn?"9":"8",samples.size(),samples.getFirst().at(),samples.getLast().at(),deadline,first.processed(),first.at());
        }
    }

    private void observe(boolean checkedIn) throws Exception {
        var fixture=new ScheduledScenario();
        try {
            fixture.startService();
            fixture.reset();
            fixture.observe(checkedIn);
        } finally {fixture.stopService();}
    }

    @Test void due_8_backgroundNoShow() throws Exception {observe(false);}
    @Test void due_9_backgroundCompletion() throws Exception {observe(true);}
}
