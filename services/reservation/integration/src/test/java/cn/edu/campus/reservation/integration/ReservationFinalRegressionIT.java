package cn.edu.campus.reservation.integration;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

class ReservationFinalRegressionIT extends ReservationFinalScenario {
    @Test @DisplayName("TC-F-C01-api TC-F-C01-integration user cancellation")
    void C01_userCancellation(){
        var id=book();cancel(id,version(id)).expect(200);cancelled(id,"CANCELLED_USER");
        assertEquals(0,count("violation"));released(id,clock);trace(id,"PERSONAL",2);
    }
    @Test @DisplayName("TC-F-C02-api TC-F-C02-integration no-show cancellation")
    void C02_noShow(){
        hours(540,600);var id=book();at(DEADLINE);due(id);due(id);at(END);
        cancelled(id,"CANCELLED_NO_SHOW");measured(basis(),15,60);
        assertEquals(1,stats().path("activeViolationCount").asInt());assertEquals(1,count("violation"));
        released(id,DEADLINE);trace(id,"PERSONAL",2);
    }
    @Test @DisplayName("TC-F-C03-api TC-F-C03-integration system cancellation")
    void C03_systemCancellation(){
        hours(540,600);var id=book();at(START);signed(id);at(START.plusSeconds(1800));repair();at(END);
        cancelled(id,"CANCELLED_SYSTEM");measured(basis(),30,30);assertEquals(1,stats().path("systemCancelledCount").asInt());
        assertEquals(0,count("violation"));source(basis(),"PERSONAL",id);
    }
    @Test @DisplayName("TC-F-C04-api TC-F-C04-integration six mixed states")
    void C04_mixed(){
        var done=book();var checkedOwner=student();var checked=book(checkedOwner,seat(room),START.plusSeconds(3600));
        var reserved=book(student(),seat(room),START.plusSeconds(7200));
        var user=book(u,seat(room),START.plusSeconds(7200));cancel(user,version(user)).expect(200);
        var noShow=book(student(),seat(room),START);
        var system=book(student(),seat(room),START.plusSeconds(7200));
        at(START);signed(done);at(DEADLINE);due(noShow);at(END);due(done);
        check(checkedOwner,checked,"1",display(manager,room)).expect(200);
        var systemSeat=UUID.fromString(get(reader,PATH+"/"+system).path("seatId").asString());
        commit(Map.of("kind","RESTRICT","seatId",systemSeat,"start",clock.toString(),"end",clock.plusSeconds(10800).toString(),"reason","座位维护"),1);
        var row=stats();assertEquals(3,row.path("reservationCount").asInt());assertEquals(2,row.path("checkedInCount").asInt());
        assertEquals(1,row.path("activeViolationCount").asInt());assertEquals(1,row.path("systemCancelledCount").asInt());
        var expected=Map.of(done,"COMPLETED",checked,"CHECKED_IN",reserved,"RESERVED",user,"CANCELLED_USER",noShow,"CANCELLED_NO_SHOW",system,"CANCELLED_SYSTEM");
        for(var e:expected.entrySet())assertEquals(e.getValue(),get(reader,PATH+"/"+e.getKey()).path("status").asString());
        assertEquals(6,count("reservation"));
    }
    @Test @DisplayName("TC-F-C05-api TC-F-C05-integration completed remains counted")
    void C05_completed(){
        hours(540,600);var id=book();at(START);signed(id);var first=detail(id).path("checkedInAt");at(END);due(id);
        assertEquals("COMPLETED",detail(id).path("status").asString());assertEquals(first,detail(id).path("checkedInAt"));
        assertEquals(1,stats().path("reservationCount").asInt());assertEquals(1,stats().path("checkedInCount").asInt());
        measured(basis(),60,60);released(id,END);trace(id,"PERSONAL",3);
    }
    @Test @DisplayName("TC-F-C06-api TC-F-C06-integration corrected violation preserves cancellation")
    void C06_corrected(){
        var id=book();at(DEADLINE);var violation=due(id).violationId();assertNotNull(violation);
        var reviewer=account("violation:correct");
        request(reviewer,"POST","/api/m1/admin/violations/"+violation+"/correct",randomUUID(),Map.of("expectedVersion","1","reason","历史误记","evidence",List.of(Map.of("kind","RESERVATION","id",id)))).expect(200);
        cancelled(id,"CANCELLED_NO_SHOW");assertEquals(0,stats().path("activeViolationCount").asInt());assertEquals(1,stats().path("correctedViolationCount").asInt());
        assertEquals(1,count("violation where id=? and status='CORRECTED'",violation));assertEquals(1,count("violation_correction"));
        due(id);assertEquals(1,count("violation_correction"));assertEquals(1,count("violation"));
    }
    @Test @DisplayName("TC-F-C07-api TC-F-C07-integration checked-in cancellation paths")
    void C07_checkedCancellation(){
        hours(540,600);var id=book();at(START);signed(id);var first=detail(id).path("checkedInAt");
        var before=effects(id);var row=stats();cancel(id,version(id)).expect(409);assertEquals(before,effects(id));assertEquals(row,stats());
        at(START.plusSeconds(1800));repair();at(END);cancelled(id,"CANCELLED_SYSTEM");
        assertEquals(first,detail(id).path("checkedInAt"));assertEquals(1,stats().path("checkedInCount").asInt());measured(basis(),30,30);
    }
    @Test @DisplayName("TC-F-C08-api TC-F-C08-integration future reservations")
    void C08_future(){
        hours(540,660);var future=book(); // Move both bookings to 10:00 without modifying persisted records.
        cancel(future,version(future)).expect(200);
        var valid=book(u,seat,END);var cancelled=book(v,seat(room),END);
        request(v,"POST",PATH+"/"+cancelled+"/cancel",randomUUID(),Map.of("expectedVersion","1","reason","课程调整")).expect(200);
        at(START.plusSeconds(1800));assertEquals(1,stats().path("reservationCount").asInt());assertEquals(1,stats().path("futureReservationCount").asInt());
        measured(basis(),0,60);assertEquals("RESERVED",detail(valid).path("status").asString());
        assertEquals(3,get(reader,PATH+"?view=MANAGED&date="+DATE+"&roomId="+room).path("total").asInt());
    }
    @Test @DisplayName("TC-F-C09-api TC-F-C09-integration all managed pages retain cancelled history")
    void C09_pages(){
        var a=book();cancel(a,version(a)).expect(200);var b=book();at(DEADLINE);due(b);book(v,seat(room),END);
        int active=0,noShow=0,user=0;var ids=new HashSet<String>();
        for(int page=1;page<=3;page++){
            var list=get(reader,PATH+"?view=MANAGED&date="+DATE+"&roomId="+room+"&pageSize=1&page="+page);
            assertEquals(3,list.path("total").asInt());assertEquals(1,list.path("items").size());var item=list.path("items").get(0);assertTrue(ids.add(item.path("id").asString()));
            switch(item.path("status").asString()){case "RESERVED"->active++;case "CANCELLED_USER"->user++;case "CANCELLED_NO_SHOW"->noShow++;default->fail("unexpected state");}
        }
        assertEquals(1,user);assertEquals(1,noShow);assertEquals(active,stats().path("reservationCount").asInt());assertEquals(noShow,stats().path("activeViolationCount").asInt());
    }
    @Test @DisplayName("TC-F-R01-api TC-F-R01-integration completed re-check-in is idempotent")
    void R01_completedRepeat(){
        var id=book();at(START);signed(id);var first=detail(id).path("checkedInAt");at(END);due(id);
        var code=display(manager,room);var old=detail(id);var effects=effects(id);int events=count("g1_outbox");
        check(u,id,version(id),code).expect(200);assertEquals(events,count("g1_outbox"));
        assertEquals(old,detail(id));assertEquals(first,detail(id).path("checkedInAt"));assertEquals("COMPLETED",detail(id).path("status").asString());assertEquals(effects,effects(id));
    }
    @ParameterizedTest(name="TC-F-R02-api TC-F-R02-integration {0}") @ValueSource(strings={"USER","NO_SHOW","SYSTEM"})
    void R02_cancelledRepeat(String kind){
        var id=book();switch(kind){case "USER"->cancel(id,version(id)).expect(200);case "NO_SHOW"->{at(DEADLINE);due(id);}case "SYSTEM"->repair();default->throw new AssertionError();}
        var code=display(manager,room);var old=detail(id);var effects=effects(id);int events=count("g1_outbox");
        check(u,id,version(id),code).error(409,"STATE_CONFLICT");assertEquals(events,count("g1_outbox"));
        assertEquals(old,detail(id));assertEquals(effects,effects(id));assertEquals("CANCELLED_"+kind,old.path("status").asString());
    }
    @Test @DisplayName("TC-F-R03-api TC-F-R03-integration completed cancel rejected")
    void R03_completedCancel(){
        var id=book();at(START);signed(id);at(END);due(id);var old=detail(id);var effects=effects(id);
        cancel(id,version(id)).expect(409);assertEquals(old,detail(id));assertEquals(effects,effects(id));
    }
    @Test @DisplayName("TC-F-R04-api TC-F-R04-integration other user cannot repeat check-in")
    void R04_otherUser(){
        var id=book();at(START);signed(id);
        for(boolean completed:List.of(false,true)){
            if(completed){at(END);due(id);}var code=display(manager,room);var old=detail(id);var effects=effects(id);
            int events=count("g1_outbox");
            int failures=count("g1_outbox where payload->'audit'->>'result'='FAILURE'");
            var response=check(v,id,version(id),code);response.error(404,"NOT_FOUND");assertFalse(response.body().has("data"));
            assertEquals(events+1,count("g1_outbox"));
            assertEquals(failures+1,count("g1_outbox where payload->'audit'->>'result'='FAILURE'"));
            assertEquals(1,count("""
                g1_outbox where aggregate_id=? and event_type='AuditRecorded'
                and payload->'audit'->>'result'='FAILURE'
                and payload->'audit'->>'action'='G1-P07'
                and payload->'audit'->>'errorCode'='NOT_FOUND'
                and payload->'audit'->>'actorId'=? and payload->'audit'->>'traceId'=?
                and payload->'audit'->'before'='[]'::jsonb and payload->'audit'->'after'='[]'::jsonb
                """,id,v.userId().toString(),response.body().path("traceId").asString()));
            assertEquals(old,detail(id));assertEquals(effects,effects(id));
        }
    }
}
