package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.api.ReservationTypes.ReservationLocation;
import cn.edu.campus.reservation.g1.application.RoomCodes;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.sql.Timestamp.from;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationDeadlineIT extends ReservationScenario {
    private static final Instant MIDNIGHT=START.minusSeconds(9*3600);

    private void checked(CampusPrincipal actor,UUID id,String code) {
        var data=check(actor,id,"1",code).expect(200).data();
        assertEquals("CHECKED_IN",data.path("status").asString());
        assertEquals(clock,Instant.parse(data.path("checkedInAt").asString()));
        assertEquals(1,count("reservation where id=? and checked_in_at=? and status='CHECKED_IN'",id,from(clock)));
        assertEquals(0,count("violation"));
        active(id);
    }

    private void noShow(UUID id,Instant processed) {
        assertEquals(1,count("reservation where id=? and status='CANCELLED_NO_SHOW' and cancelled_at=?",id,from(DEADLINE)));
        assertEquals(1,count("violation"));
        assertEquals(1,count("violation where reservation_id=? and occurred_at=? and processed_at=?",id,from(DEADLINE),from(processed)));
        assertEquals(1,count("g1_outbox where event_type='ReservationCancelled' and aggregate_id=?",id));
        released(id,DEADLINE);
    }

    @Test void l02_01_waitForRoomThenRefreshTime() throws Exception {
        var id=book();
        var code=display(manager,room);
        at(DEADLINE.minusSeconds(1));
        try(var pool=Executors.newSingleThreadExecutor()) {
            var waiter=tx.execute(t->{
                db.queryForObject("select id from room where id=? for update",UUID.class,room);
                var f=pool.submit(()->check(u,id,"1",code));
                blocked(f);
                at(DEADLINE);
                return f;
            });
            waiter.get(10,SECONDS).error(422,"CHECKIN_WINDOW_CLOSED");
        }
        assertEquals(2,locates.get());
        noShow(id,DEADLINE);
    }

    @Test void l02_02_retryAfterEndCompletesAtOriginalEnd() {
        var id=book();
        var code=display(manager,room);
        at(START);
        checked(u,id,code);
        at(END.plusSeconds(60));
        var data=check(u,id,"2",code).expect(200).data();
        assertEquals("COMPLETED",data.path("status").asString());
        assertEquals(START,Instant.parse(data.path("checkedInAt").asString()));
        released(id,END);
    }

    @Test void l02_03_dueUsesLatestAfterConcurrentCheckIn() throws Exception {
        var id=book();
        var code=display(manager,room);
        at(START);
        var captured=new CompletableFuture<ReservationLocation>();
        var proceed=new CompletableFuture<Void>();
        afterLocate=location->{
            if(captured.complete(location)) proceed.orTimeout(10,SECONDS).join();
            return location;
        };
        try(var pool=Executors.newSingleThreadExecutor()) {
            var scan=pool.submit(()->due(id));
            assertEquals(1,captured.get(5,SECONDS).version());
            try {
                checked(u,id,code);
                at(DEADLINE);
            } finally {proceed.complete(null);}
            var result=scan.get(10,SECONDS);
            assertEquals("CHECKED_IN",result.status());
            assertEquals(2,result.version());
            assertEquals(0,count("violation"));
            active(id);
        }
    }

    private void tamper(int index) {
        var id=book();
        at(START);
        var code=display(manager,room);
        // A different *existing* room also reaches G1's post-lock consistency check.
        var other=room();
        afterLocate=location->{
            UUID[] fields={location.reservationId(),location.roomId(),location.seatId(),location.ownerId()};
            fields[index]=index==1?other:UUID.randomUUID();
            return new ReservationLocation(fields[0],fields[1],fields[2],fields[3],location.version());
        };
        check(u,id,"1",code).error(409,"SNAPSHOT_MISMATCH");
        active(id);
        assertEquals(1,count("reservation where id=? and status='RESERVED' and version=1",id));
        for(var table:List.of("reservation_history","g1_idempotency","claim_history")) assertEquals(1,count(table));
        assertEquals(0,count("g1_code_failure"));
        assertEquals(0,count("g1_outbox where payload->'audit'->>'action'='G1-P07' and payload->'audit'->>'result'='SUCCESS'"));
    }

    @Test void l02_04_badReservation() {tamper(0);}
    @Test void l02_05_badRoom() {tamper(1);}
    @Test void l02_06_badSeat() {tamper(2);}
    @Test void l02_07_badOwner() {tamper(3);}

    @Test void p06_01_lastMillisecondCancellation() {
        var id=book();
        var other=book(v,seat(room),START);
        at(START.minusMillis(1));
        assertEquals("CANCELLED_USER",cancel(id,"1").expect(200).data().path("status").asString());
        assertEquals(1,count("reservation where id=? and cancel_reason='课程调整' and cancelled_at=?",id,from(clock)));
        released(id,clock);
        active(other);
        assertEquals(0,count("violation"));
    }

    private void edge(Instant time) {
        var id=book();
        at(time);
        checked(u,id,display(manager,room));
    }

    @Test void p07_01_firstInstant() {edge(START.minusSeconds(900));}
    @Test void p07_02_finalMillisecond() {edge(DEADLINE.minusMillis(1));}

    @Test void p07_03_exactDeadlineRechecksIndependently() {
        var id=book();
        var code=display(manager,room);
        at(DEADLINE);
        check(u,id,"1",code).error(422,"CHECKIN_WINDOW_CLOSED");
        assertEquals(2,locates.get());
        noShow(id,DEADLINE);
    }

    private UUID midnightBooking() {
        at(MIDNIGHT.minusSeconds(3600));
        var id=book(u,seat,MIDNIGHT);
        at(MIDNIGHT.minusSeconds(900));
        return id;
    }

    @Test void p07_05_yesterdayStillValidBeforeMidnight() {
        var id=midnightBooking();
        checked(u,id,display(manager,room));
    }

    @Test void p07_06_yesterdayRejectedAtMidnight() {
        var id=midnightBooking();
        var previous=display(manager,room);
        at(MIDNIGHT);
        assertFalse(previous.equals(display(manager,room)));
        check(u,id,"1",previous).error(422,"CODE_INVALID");
        assertEquals(1,count("reservation where status='RESERVED'"));
        active(id);
    }

    @Test void p07_07_todayAcceptedAtMidnight() {
        var id=midnightBooking();
        var previous=display(manager,room);
        at(MIDNIGHT);
        var current=display(manager,room);
        assertFalse(previous.equals(current));
        checked(u,id,current);
    }

    private void cooldown(UUID id,String code) {
        at(START.minusSeconds(900));
        for(int i=0;i<5;i++) check(u,id,"1","00000000").error(422,"CODE_INVALID");
        at(START.minusSeconds(840));
        limited(id,code);
    }

    private void limited(UUID id,String code) {
        var response=check(u,id,"1",code);
        response.error(429,"RATE_LIMITED");
        assertEquals(240,response.body().path("details").path("retryAfterSeconds").asInt());
        assertEquals(5,count("g1_code_failure where owner_id=? and room_id=?",u.userId(),room));
    }

    @Test void p07_08_fiveWrongThenThrottled() {
        var id=book();
        cooldown(id,display(manager,room));
    }

    @Test void p07_28_otherUserDoesNotClearCooldown() {
        var id=book();
        var other=book(v,seat(room),START);
        var code=display(manager,room);
        cooldown(id,code);
        checked(v,other,code);
        limited(id,code);
    }

    @Test void p07_29_otherRoomDoesNotClearCooldown() {
        book();
        var room2=room();
        var id=book(u,seat(room2),END);
        var since=END.minusSeconds(960);
        db.update("""
                insert into g1_code_failure(id,room_id,owner_id,failed_at)
                select gen_random_uuid(),?,?,? from generate_series(1,5)
                """,room,u.userId(),from(since));
        at(END.minusSeconds(900));
        checked(u,id,display(manager,room2));
        assertEquals(5,count("g1_code_failure where owner_id=? and room_id=? and failed_at=?",u.userId(),room,from(since)));
        assertTrue(clock.isBefore(since.plusSeconds(300)));
    }

    @Test void p08_03_concurrentManagersShareEncryptedCode() throws Exception {
        var id=midnightBooking();
        at(MIDNIGHT);
        var actors=new ConcurrentLinkedQueue<>(List.of(manager,manager()));
        var reads=race(()->display(actors.remove(),room));
        assertTrue(reads.getFirst().equals(reads.getLast()));
        assertEquals(1,count("room_code"));
        assertEquals(1,count("""
                room_code where room_id=? and local_date='2026-10-24' and octet_length(encrypted_code)>8
                and encrypted_code<>convert_to(?,'UTF8') and length(code_hash)=64
                """,room,reads.getFirst()));
        checked(u,id,reads.getFirst());
    }

    @Test void p08_04_randomCollisionGeneratesAnotherCandidate() {
        var codes=app.getBean(RoomCodes.class);
        var original=ReflectionTestUtils.getField(codes,"random");
        var samples=new AtomicInteger();
        var random=new SecureRandom(){
            @Override public int nextInt(int bound){return samples.getAndIncrement()<16?0:1;}
        };
        try {
            ReflectionTestUtils.setField(codes,"random",random);
            var first=display(manager,room);
            var second=display(manager,room());
            assertFalse(first.equals(second));
            assertEquals(24,samples.get());
            assertEquals(2,db.queryForObject("select count(distinct code_hash) from room_code",Integer.class));
        } finally {ReflectionTestUtils.setField(codes,"random",original);}
    }

    @Test void due_01_atDeadline() {
        var id=book();
        at(DEADLINE);
        due(id);
        noShow(id,DEADLINE);
    }

    @Test void due_02_lateScanDoesNotInflateUsage() {
        var id=book();
        at(END.plusSeconds(600));
        due(id);
        noShow(id,clock);
        var row=get(account("statistics:read"),"/api/m1/statistics?startDate=2026-10-24&endDate=2026-10-24&roomId="+room)
                .path("rows").path("items").get(0);
        assertEquals(1,row.path("activeViolationCount").asInt());
        assertEquals(15.0,row.path("numeratorSeatMinutes").asDouble());
    }

    @Test void due_03_checkedInCompletesAtEnd() {
        var id=book();
        at(START);
        checked(u,id,display(manager,room));
        at(END);
        assertEquals("COMPLETED",due(id).status());
        released(id,END);
        assertEquals(0,count("violation"));
    }

    @Test void due_04_twoScannersOnlyOneTransition() throws Exception {
        var id=book();
        at(DEADLINE);
        var gate=new CyclicBarrier(2);
        afterLocate=location->{
            assertEquals(1,location.version());
            assertDoesNotThrow(()->gate.await(5,SECONDS));
            return location;
        };
        var both=race(()->due(id));
        both.forEach(r->assertEquals("CANCELLED_NO_SHOW",r.status()));
        noShow(id,DEADLINE);
    }
}
