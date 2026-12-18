package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.application.ResourceMasterCoordinator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationChangesIT extends ReservationScenario {
    private Map<String,Object> disableRoom() {return Map.of("kind","ROOM_UPDATE","values",Map.of("enabled",false));}
    private Map<String,Object> disableSeat() {return Map.of("kind","SEAT_UPDATE","seatId",seat,"values",Map.of("enabled",false));}
    private Map<String,Object> shorten(String start,String end) {
        return Map.of("kind","OPENING_REPLACE","opening",opening(start,end));
    }

    private void confirmOne(String kind) {
        var a=book();
        var r2=kind.equals("room")?room():room;
        var b=seat(r2);
        var other=book(v,b,kind.equals("opening")?END:START);
        var before=get(u,PATH+"/"+a);
        var untouched=get(v,PATH+"/"+other);
        var rv=get(manager,roomPath()).path("version").asString();
        var sv=get(manager,seatPath()).path("version").asString();
        assertEquals("1",sv);
        var change=switch(kind) {
            case "room"->disableRoom();
            case "seat"->disableSeat();
            default->shorten("09:30","22:00");
        };
        var preview=preview(change,1);
        assertEquals(rv,preview.path("roomVersion").asString());
        var entries=preview.path("impacts").path("items");
        assertEquals(1,entries.size());
        var entry=entries.get(0);
        assertEquals("CANCEL_SYSTEM",entry.path("effect").asString());
        assertEquals("PERSONAL",entry.path("source").path("type").asString());
        assertEquals(a.toString(),entry.path("source").path("id").asString());
        assertFalse(entry.path("reason").asString("").isBlank());
        assertEquals("RESERVED",get(u,PATH+"/"+a).path("status").asString());
        active(a);
        at(ZERO.plusSeconds(60));
        var result=confirm(change,preview).expect(200).data();
        switch(kind) {
            case "room" -> {
                assertFalse(result.path("room").path("enabled").asBoolean(true));
                assertEquals(1,result.path("affectedCount").asInt());
                assertTrue(get(manager,"/api/m1/admin/rooms/"+r2).path("enabled").asBoolean());
            }
            case "seat" -> {
                assertFalse(get(manager,seatPath()).path("enabled").asBoolean(true));
                assertTrue(get(manager,"/api/m1/admin/seats/"+b).path("enabled").asBoolean());
                assertTrue(get(manager,roomPath()).path("enabled").asBoolean());
            }
            default -> {
                var rules=app.getBean(ResourceFactsPort.class).get(room,seat).room().opening().exceptions();
                assertEquals(1,rules.size());
                assertEquals("2026-10-24",rules.getFirst().date().toString());
                assertEquals(1,rules.getFirst().intervals().size());
                assertEquals("09:30",rules.getFirst().intervals().getFirst().start());
                assertEquals("22:00",rules.getFirst().intervals().getFirst().end());
            }
        }
        var after=get(u,PATH+"/"+a);
        assertEquals("CANCELLED_SYSTEM",after.path("status").asString());
        for(var field:List.of("id","roomId","roomCode","roomName","seatCode","seatId","start","end")){
            assertTrue(before.hasNonNull(field),field);
            assertEquals(before.path(field),after.path(field),field);
        }
        assertEquals(START,Instant.parse(after.path("start").asString()));
        assertEquals(END,Instant.parse(after.path("end").asString()));
        assertEquals(untouched,get(v,PATH+"/"+other));
        active(other);
        released(a,clock);
        assertEquals(0,count("violation"));
        assertEquals(1,count("g1_outbox where event_type='ReservationCancelled'"));
        assertEquals(1,count("""
                reservation_history h join reservation r on r.id=h.reservation_id and r.version=h.version
                join g1_outbox e on e.aggregate_id=r.id and e.event_type='ReservationCancelled'
                where r.id=? and r.source_type='ADMIN' and h.source_id=r.source_id and h.source_type=r.source_type
                and h.from_status='RESERVED' and h.to_status='CANCELLED_SYSTEM'
                and h.reason=r.cancel_reason and length(h.reason)>0 and r.cancelled_at=? and h.effective_at=r.cancelled_at
                and e.payload->'payload'->>'ownerId'=? and e.payload->'payload'->'maintenanceSource'->>'id'=h.source_id::text
                and e.payload->'payload'->'maintenanceSource'->>'type'=h.source_type
                """,a,from(clock),u.userId().toString()));
        var auditor=account("resource:trace");
        var claims=get(auditor,roomPath()+"/claims?start="+START+"&end="+END+"&seatId="+seat+"&sourceType=PERSONAL");
        assertEquals(1,claims.path("total").asInt());
        var claim=claims.path("items").get(0);
        assertEquals(a.toString(),claim.path("source").path("id").asString());
        assertEquals("RELEASED",claim.path("state").asString());
        var history=get(auditor,"/api/m1/admin/claims/"+claim.path("id").asString()+"/history");
        assertEquals(2,history.path("total").asInt());
    }

    @Test void l03_16_confirmRoomClosure() {confirmOne("room");}
    @Test void l03_17_confirmSeatClosure() {confirmOne("seat");}
    @Test void l03_18_confirmPartialOpening() {confirmOne("opening");}

    @Test void l06_06_changedTargetInvalidatesPreview() {
        var id=book();
        at(START.minusSeconds(600));
        var change=restriction(seat,START);
        var original=preview(change,1);
        check(u,id,"1",display(manager,room)).expect(200);
        confirm(change,original).error(409,"IMPACT_CHANGED");
        assertEquals(0,count("resource_claim where source_type='ADMIN'"));
        assertEquals(1,count("reservation where status='CHECKED_IN' and version=2"));
        active(id);
    }

    @Test void replayDepartmentPatchUsesAcceptedResponseAfterRoomBecomesSchoolWide() {
        commit(ownership(),0);
        var values=Map.of("deptId",v.deptId().toString());
        var preview=preview(Map.of("kind","ROOM_UPDATE","values",values),0);
        var body=Map.of("values",values,"expectedVersion",preview.path("roomVersion").asString(),
                "impactToken",preview.path("token").asString());
        var key=randomUUID();
        var first=request(manager,"PATCH",roomPath(),key,body).expect(200);
        var school=new HashMap<String,Object>();
        school.put("schoolWide",true);
        school.put("deptId",null);
        commit(Map.of("kind","ROOM_UPDATE","values",school),0);
        var current=get(manager,roomPath());
        assertTrue(current.path("schoolWide").asBoolean());
        var replay=request(manager,"PATCH",roomPath(),key,body).expect(200);
        assertEquals("true",replay.replay());
        assertEquals(first.data(),replay.data());
        var changed=new HashMap<String,Object>(body);
        changed.put("values",Map.of("deptId",u.deptId().toString()));
        request(manager,"PATCH",roomPath(),key,changed).error(409,"IDEMPOTENCY_CONFLICT");
        assertEquals(current,get(manager,roomPath()));
    }

    private Map<String,Object> ownership() {
        return Map.of("kind","ROOM_UPDATE","values",Map.of("schoolWide",false,"deptId",u.deptId().toString()));
    }

    @Test void l06_07_expiredFactsAfterLockRequireFreshAttempt() throws Exception {
        var id=book(v,seat,START);
        var change=ownership();
        var original=preview(change,1);
        assertEquals(1,qualifications.get());
        try(var pool=Executors.newSingleThreadExecutor()) {
            var pending=tx.execute(t->{
                db.queryForObject("select id from room where id=? for update",UUID.class,room);
                var f=pool.submit(()->confirm(change,original));
                blocked(f);
                assertEquals(2,qualifications.get());
                at(ZERO.plusSeconds(6));
                return f;
            });
            pending.get(10,SECONDS).error(409,"IMPACT_CHANGED");
        }
        assertEquals(1,count("room where school_wide and dept_id is null"));
        assertEquals(1,count("reservation where status='RESERVED' and version=1"));
        assertEquals(0,count("g4_outbox"));
        active(id);
        // A client retry re-enters prepare before acquiring the room lock.
        confirm(change,original).expect(200);
        assertEquals(3,qualifications.get());
        released(id,clock);
    }

    @Test void l06_08_currentDepartmentsOverrideOriginalSnapshots() {
        var a=book();
        var other=book(v,seat(room),START);
        departments.put(u.userId(),v.deptId());
        departments.put(v.userId(),u.deptId());
        var result=commit(ownership(),1);
        assertEquals(1,result.path("affectedCount").asInt());
        assertEquals(1,count("room where not school_wide and dept_id=?",u.deptId()));
        assertEquals(1,count("reservation where id=? and department_snapshot=? and status='CANCELLED_SYSTEM'",a,u.deptId()));
        assertEquals(1,count("reservation where id=? and department_snapshot=? and status='RESERVED'",other,v.deptId()));
        released(a,clock);
        active(other);
    }

    @Test void l06_09_unrelatedOpeningChange() {
        var id=book();
        var before=get(u,PATH+"/"+id);
        commit(shorten("08:00","22:00"),0);
        assertEquals(before,get(u,PATH+"/"+id));
        active(id);
    }

    private String window() {return "?roomId="+room+"&start="+START+"&end="+END;}
    private JsonNode seats() {return get(u,"/api/m1/seats"+window());}
    private JsonNode roomStatus() {
        var data=get(u,"/api/m1/rooms"+window());
        assertEquals(1,data.path("total").asInt());
        return data.path("items").get(0);
    }

    @Test void p01_02_disabledSeatNotCounted() {
        seat(room);
        commit(disableSeat(),0);
        assertEquals(1,roomStatus().path("availableSeatCount").asInt(-1));
        assertEquals(0,count("resource_claim"));
    }

    @Test void p01_03_repairReasonAndNoSeats() {
        repair();
        var data=roomStatus();
        assertEquals(0,data.path("availableSeatCount").asInt(-1));
        assertTrue(data.path("reasons").toString().contains("REPAIR_RESTRICTION"));
    }

    @Test void p02_06_availabilityBeforePagination() {
        for(int i=0;i<20;i++)seat(room);
        var ordered=db.queryForList("select id from seat order by code",UUID.class);
        assertEquals(21,ordered.size());
        ordered.subList(0,20).forEach(id->book(student(),id,START));
        var one=get(u,"/api/m1/seats"+window()+"&pageSize=1");
        assertEquals(1,one.path("total").asInt());
        assertEquals(1,one.path("items").size());
        assertEquals(ordered.getLast().toString(),one.path("items").get(0).path("seat").path("id").asString());
    }

    @Test void p02_07_independentRestrictions() {
        var admin=commit(restriction(null,START),0);
        var one=repair();
        var two=repair();
        assertEquals(0,seats().path("total").asInt(-1));
        release(one);
        assertEquals(0,seats().path("total").asInt(-1));
        release(two);
        assertEquals(0,seats().path("total").asInt(-1));
        request(manager,"POST","/api/m1/admin/restrictions/"+admin.path("id").asString()+"/release",randomUUID(),
                Map.of("expectedVersion",admin.path("version").asString(),"reason","可恢复")).expect(200);
        var data=seats();
        assertEquals(1,data.path("total").asInt());
        assertEquals(seat.toString(),data.path("items").get(0).path("seat").path("id").asString());
    }

    private SourceClaimCommand.Create whole() {
        return new SourceClaimCommand.Create(SourceType.WHOLE,randomUUID(),room,randomUUID(),DIGEST,1,randomUUID(),
                clock,START,END,"整室批准");
    }

    private void conflict(UUID candidate) {
        create(u,candidate,START,END,randomUUID()).error(409,"RESOURCE_CONFLICT");
        noReservation();
    }

    @Test void p03_04_personalBlocksWhole() {
        var id=book();
        var failure=assertInstanceOf(ClaimOutcome.Declined.class,sources.execute(whole()));
        assertEquals(ClaimRejectionCode.RESOURCE_CONFLICT,failure.code());
        active(id);
        assertEquals(1,count("reservation where status='RESERVED'"));
    }

    @Test void p03_05_wholeBlocksPersonal() {
        assertInstanceOf(ClaimOutcome.Applied.class,sources.execute(whole()));
        conflict(seat);
    }

    @Test void p03_07_configUnavailable() {
        configOffline=true;
        create(u,seat,START,END,randomUUID()).error(503,"DEPENDENCY_UNAVAILABLE");
        assertEquals(1,configs.get());
        noReservation();
    }

    @Test void p03_09_midnightPartiallyClosed() {
        db.update("update opening_weekly set start_minute=60 where weekday=7");
        var from=START.plusSeconds(14*3600);
        create(u,seat,from,from.plusSeconds(7200),randomUUID()).error(409,"RESOURCE_CONFLICT");
        noReservation();
    }

    private void staleSearch(Runnable change) {
        var available=seats();
        assertEquals(1,available.path("total").asInt());
        assertEquals(seat.toString(),available.path("items").get(0).path("seat").path("id").asString());
        change.run();
        conflict(seat);
    }

    @Test void p03_19_roomDisabledAfterSearch() {staleSearch(()->commit(disableRoom(),0));}
    @Test void p03_20_seatDisabledAfterSearch() {staleSearch(()->commit(disableSeat(),0));}
    @Test void p03_21_repairAfterSearch() {staleSearch(this::repair);}
    @Test void p03_22_openingReducedAfterSearch() {staleSearch(()->commit(shorten("08:00","09:30"),0));}

    @Test void p03_34_exactAdvanceLimit() {
        var start=ZERO.plusSeconds(7*86400);
        var id=book(u,seat,start);
        var read=get(u,PATH+"/"+id);
        assertEquals(start,Instant.parse(read.path("start").asString()));
        assertEquals(start.plusSeconds(3600),Instant.parse(read.path("end").asString()));
        active(id);
    }

    @Test void p03_35_oneMillisecondBeyondAdvanceLimit() {
        at(ZERO.minusMillis(1));
        var start=ZERO.plusSeconds(7*86400);
        create(u,seat,start,start.plusSeconds(3600),randomUUID()).error(422,"TIME_RULE_VIOLATION");
        noReservation();
    }

    private void addedSeat(SourceClaimCommand.Create command) {
        var version=get(manager,roomPath()).path("version").asString();
        var c=app.getBean(ResourceMasterCoordinator.class).createSeat(room,
                new CreateSeatRequest("C",SocketType.FIXED,Long.parseLong(version)),manager.userId(),clock);
        assertEquals(1,count("seat where id=? and enabled",c));
        assertEquals(0,seats().path("items").size());
        conflict(c);
        assertEquals(1,count("resource_claim where source_type=? and source_id=? and state='ACTIVE'",
                command.sourceType().name(),command.sourceId()));
    }

    @Test void p03_40_wholeCoversNewSeat() {
        var command=whole();
        assertInstanceOf(ClaimOutcome.Applied.class,sources.execute(command));
        addedSeat(command);
    }

    @Test void p03_41_repairCoversNewSeat() {addedSeat(repair());}
}
