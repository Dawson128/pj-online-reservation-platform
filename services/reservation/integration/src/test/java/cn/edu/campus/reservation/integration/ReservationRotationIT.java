package cn.edu.campus.reservation.integration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationRotationIT extends ReservationScenario {
    @Override boolean backgroundJobs(){return true;}

    @Test void p08_05_midnightFailureRaisesSchedulerErrorThenReadRepairs() throws Exception {
        var midnight=START.plusSeconds(15*3600);
        var id=book(u,seat,midnight);
        var previous=display(manager,room);
        var error=new CountDownLatch(1);
        var logger=(Logger)LoggerFactory.getLogger("org.springframework.scheduling");
        var probe=new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                if(!event.getLevel().isGreaterOrEqual(Level.ERROR)) return;
                for(var cause=event.getThrowableProxy();cause!=null;cause=cause.getCause()) {
                    if(String.valueOf(cause.getMessage()).contains("midnight-fixture")) error.countDown();
                }
            }
        };
        db.execute("""
                create function abort_rotate() returns trigger language plpgsql as $$
                begin
                  if new.local_date=date '2026-10-25' then raise exception 'midnight-fixture'; end if;
                  return new;
                end $$
                """);
        db.execute("create trigger abort_rotate before insert on room_code for each row execute function abort_rotate()");
        var original=logger.isAdditive();
        try {
            probe.start();
            logger.addAppender(probe);
            logger.setAdditive(false);
            at(midnight);
            assertTrue(error.await(30,SECONDS),"Expected scheduled rotation error");
            assertEquals(0,count("room_code where local_date='2026-10-25'"));
        } finally {
            logger.detachAppender(probe);
            logger.setAdditive(original);
            probe.stop();
            db.execute("drop function abort_rotate() cascade");
        }
        var current=display(manager,room);
        assertFalse(current.equals(previous));
        assertTrue(current.equals(display(manager,room)));
        check(u,id,"1",previous).error(422,"CODE_INVALID");
        check(u,id,"1",current).expect(200);
        assertEquals(1,count("room_code where local_date='2026-10-25' and room_id=?",room));
        assertEquals(2,count("room_code"));
    }
}
