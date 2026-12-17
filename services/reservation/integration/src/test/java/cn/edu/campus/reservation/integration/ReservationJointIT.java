package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.api.*;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.application.ReservationWrites;
import org.junit.jupiter.api.Test;
import cn.edu.campus.reservation.g4.api.ResourceLedgerPort;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.*;
import java.util.concurrent.*;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationJointIT extends ReservationScenario {
    @Test void l01_01_commitBothSides() {
        var id=book();
        active(id);
        assertEquals(1,count("""
                reservation r join g1_creation_intent i on r.id=i.object_id
                join reservation_history h on h.reservation_id=r.id
                where r.id=? and r.status='RESERVED' and r.owner_id=? and i.actor_id=r.owner_id
                and r.department_snapshot=? and r.room_id=? and r.room_code=? and r.room_name='自习室'
                and r.seat_id=? and r.seat_code=? and r.config_version=7 and r.max_hours=4 and r.advance_days=7
                and h.action='G1-P03' and h.to_status='RESERVED' and h.version=1
                """,id,u.userId(),u.deptId(),room,room.toString(),seat,seat.toString()));
        assertEquals(1,count("g1_creation_intent"));
    }
    @Test void l01_02_wrongDigestCannotCommit() {
        var key=randomUUID();
        var writes=app.getBean(ReservationWrites.class);
        var digest=writes.digest(List.of(seat,START.toString(),END.toString()));
        var actual=app.getBean(ReservationMutationPort.class);
        var proxy=new ProxyFactory(actual);
        // Only replace the creation intent between validation and L01. L08 gets the original HMAC.
        var intercepted=new java.util.concurrent.atomic.AtomicBoolean();
        proxy.addAdvice((MethodInterceptor)call->{
            if(call.getMethod().getName().equals("create")){
                var args=call.getArguments();
                assertEquals(new CreationIntent(key,digest),args[args.length-1]);
                args[args.length-1]=new CreationIntent(key,"b".repeat(64));
                intercepted.set(true);
            }
            return call.proceed();
        });
        var coordinator=new ReservationCoordinator(app.getBean(ReservationCreationIntentPort.class),
                app.getBean(ReservationLocatorPort.class),(ReservationMutationPort)proxy.getProxy(),
                app.getBean(ResourceLedgerPort.class),app.getBean(PlatformTransactionManager.class));
        var failure=assertThrows(ReservationException.class,()->writes.run(u.userId(),PATH,key,digest,randomUUID(),201,
                ()->coordinator.create(u,new CreateInput(seat,START,END),new ReservationRules(4,7,15,15),7L,key,
                        digest,randomUUID())));
        assertTrue(intercepted.get());
        assertEquals(409,failure.status());
        assertEquals("IDEMPOTENCY_CONFLICT",failure.code());
        noReservation();
    }

    @Test void l01_03_abortBeforeClaimInsert() {
        db.execute("""
                create function stop_claim() returns trigger language plpgsql as $$
                begin
                  if exists(select from reservation where id=new.source_id)
                     and exists(select from g1_creation_intent where object_id=new.source_id)
                     and exists(select from reservation_history where reservation_id=new.source_id)
                  then raise exception 'before activation'; end if;
                  return new;
                end $$
                """);
        db.execute("create trigger stop_claim before insert on resource_claim for each row execute function stop_claim()");
        try {
            var failure=assertThrows(org.springframework.dao.DataAccessException.class,()->
                    bookings.create(u,new CreateInput(seat,START,END),new ReservationRules(4,7,15,15),7L,
                            randomUUID(),DIGEST,randomUUID()));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("before activation"));
            noReservation();
            assertEquals(0,count("claim_history"));
        } finally {db.execute("drop function stop_claim() cascade");}
    }

    @Test void l01_04_independentRoomsProgressWhileFirstLocked() throws Exception {
        var other=seat(room());
        db.execute("""
                create function pause_claim() returns trigger language plpgsql as $$
                begin
                  if new.seat_id='%s' then perform pg_advisory_xact_lock(hashtext(current_schema())); end if;
                  return new;
                end $$
                """.formatted(seat));
        db.execute("create trigger pause_claim before insert on resource_claim for each row execute function pause_claim()");
        try(var pool=Executors.newSingleThreadExecutor()) {
            var pending=tx.execute(t->{
                db.query("select pg_advisory_xact_lock(hashtext(current_schema()))",rs->{});
                var future=pool.submit(()->book());
                blocked(future);
                var second=book(v,other,START);
                active(second);
                assertFalse(future.isDone());
                assertEquals(1,count("reservation"));
                assertEquals(0,count("(select id from room where id=? for update skip locked) x",room));
                return future;
            });
            active(pending.get(10,SECONDS));
            assertEquals(2,count("reservation"));
        } finally {db.execute("drop function pause_claim() cascade");}
    }

    @Test void l07_01_locatorNeedsNoLocks() throws Exception {
        var id=book();
        var locator=app.getBean(ReservationLocatorPort.class);
        try(var pool=Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(t->{
                db.queryForObject("select id from reservation where id=? for update",UUID.class,id);
                db.queryForObject("select id from room where id=? for update",UUID.class,room);
                for(var action:List.of("reservation:cancel","reservation:checkin")) {
                    var f=pool.submit(()->locator.locate(id,ResourceCaller.user(u,action,null)));
                    assertEquals(new ReservationLocation(id,room,seat,u.userId(),1),assertDoesNotThrow(()->f.get(5,SECONDS)));
                }
            });
        }
        assertEquals(1,count("reservation where id=? and version=1 and status='RESERVED'",id));
    }

    @Test void l07_02_otherOwnerGetsNoFacts() {
        var id=book();
        var failure=assertThrows(ReservationException.class,()->bookings.apply(v,id,"CANCEL",1L,"课程调整",null,randomUUID(),randomUUID()));
        assertEquals(404,failure.status());
        assertEquals("NOT_FOUND",failure.code());
        assertEquals("NOT_FOUND",failure.getMessage());
        assertTrue(failure.fields().isEmpty() && failure.conflicts().isEmpty());
        active(id);
    }

    @Test void l07_03_missingBeforeAnyRoomLock() {
        tx.executeWithoutResult(t->{
            db.execute("lock table room in access exclusive mode");
            try(var pool=Executors.newSingleThreadExecutor()) {
                var future=pool.submit(()->assertThrows(ReservationException.class,()->bookings.apply(u,randomUUID(),
                        "CANCEL",1L,"课程调整",null,randomUUID(),randomUUID())));
                var failure=assertDoesNotThrow(()->future.get(5,SECONDS));
                assertEquals(404,failure.status());
                assertEquals("NOT_FOUND",failure.code());
            }
        });
        assertEquals(1,locates.get());
    }

    @Test void l07_04_storageFailureAbortsCancel() {
        var id=book();
        beforeLocate=()->db.execute("alter table reservation rename to offline_reservation");
        try {cancel(id,"1").error(503,"DEPENDENCY_UNAVAILABLE");}
        finally {db.execute("alter table offline_reservation rename to reservation");}
        assertEquals(1,locates.get());
        active(id);
        assertEquals(1,count("reservation where id=? and version=1 and status='RESERVED'",id));
        assertEquals(1,count("reservation_history"));
    }

    @Test void l08_01_probeCommitsNoBusinessFactsAndUnlocks() {
        var result=bookings.create(u,new CreateInput(seat,START,END),null,null,randomUUID(),DIGEST,randomUUID());
        assertEquals("NEEDS_CONFIG",result.disposition());
        assertNull(result.reservation());
        assertEquals(u.userId(),db.queryForObject("select user_id from reservation_user_lock where user_id=? for update nowait",
                UUID.class,u.userId()));
        noReservation();
        for(var table:List.of("g1_outbox","g1_operation","g4_operation","g1_idempotency")) assertEquals(0,count(table));
    }

    @Test void l08_02_replayAfter25hSurvivesConfigOutage() {
        var key=randomUUID();
        var begin=START.plusSeconds(172800);
        var end=begin.plusSeconds(3600);
        var first=create(u,seat,begin,end,key).expect(201);
        var id=UUID.fromString(first.data().path("id").asString());
        cancel(id,"1").expect(200);
        at(START.plusSeconds(86400));
        configOffline=true;
        var retry=create(u,seat,begin,end,key).expect(200);
        assertEquals("true",retry.replay());
        assertEquals(id.toString(),retry.data().path("id").asString());
        assertEquals("CANCELLED_USER",retry.data().path("status").asString());
        assertEquals(1,configs.get());
        assertEquals(1,count("resource_claim"));
        released(id,ZERO);
    }

    @Test void l08_03_changedEndAfter25hConflicts() {
        var key=randomUUID();
        var begin=START.plusSeconds(172800);
        create(u,seat,begin,begin.plusSeconds(3600),key).expect(201);
        at(START.plusSeconds(86400));
        create(u,seat,begin,begin.plusSeconds(7200),key).error(409,"IDEMPOTENCY_CONFLICT");
        assertEquals(1,count("g1_creation_intent"));
        assertEquals(1,count("reservation"));
        assertEquals(1,count("resource_claim"));
    }

    @Test void l08_04_probeIsScopedByActor() {
        var key=randomUUID();
        create(u,seat,START,END,key).expect(201);
        var digest=db.queryForObject("select request_digest from g1_creation_intent where idem_key=?",String.class,key);
        var outcome=bookings.create(v,new CreateInput(seat,START,END),null,null,key,digest,randomUUID());
        assertEquals("NEEDS_CONFIG",outcome.disposition());
        assertNull(outcome.reservation());
        assertEquals(1,count("g1_creation_intent"));
    }

    @Test void l08_05_simultaneousRequestsAfterAbsentProbes() throws Exception {
        var key=randomUUID();
        configBarrier=new CyclicBarrier(2);
        var both=race(()->create(u,seat,START,END,key));
        assertEquals(2,configs.get());
        assertEquals(Set.of("201/false","200/true"),Set.of(both.getFirst().status()+"/"+both.getFirst().replay(),
                both.getLast().status()+"/"+both.getLast().replay()));
        var id=UUID.fromString(both.getFirst().data().path("id").asString());
        assertEquals(id.toString(),both.getLast().data().path("id").asString());
        active(id);
        for(var table:List.of("g1_creation_intent","reservation","resource_claim","reservation_history"))
            assertEquals(1,count(table),table);
    }
}
