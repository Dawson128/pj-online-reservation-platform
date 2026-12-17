package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

class ReservationBasisIT extends ReservationFinalScenario {
    @Test @DisplayName("TC-F-H01-integration historical opening version")
    void H01_historicalOpening(){
        hours(540,600);at(START.plusSeconds(86400));
        // Preserve the actual API weekly shape; edit interval values only.
        var oldOpening=get(manager,roomPath()).path("opening");
        var oldVersion=oldOpening.path("version").asString();
        assertEquals("1",oldVersion);
        var newWeekly=json.readTree(oldOpening.path("weekly").toString().replace("10:00","11:00"));
        commit(Map.of("kind","OPENING_REPLACE","opening",Map.of("weekly",newWeekly,"exceptions",List.of())),0);
        var newVersion=get(manager,roomPath()).path("opening").path("version").asString();
        assertNotEquals(oldVersion,newVersion);
        at(START.plusSeconds(2*86400));
        var past=basis();measured(past,0,60);assertEquals(1,past.path("openingIntervals").size());
        assertEquals(END,Instant.parse(past.path("openingIntervals").get(0).path("to").asString()));
        var current=basis("2026-10-25");measured(current,0,120);
        var pastVersions=new HashSet<String>();var currentVersions=new HashSet<String>();
        for(var slice:past.path("slices").path("items"))
            if(slice.path("sourceType").isNull()&&slice.path("open").asBoolean())pastVersions.add(slice.path("version").asString());
        for(var slice:current.path("slices").path("items"))
            if(slice.path("sourceType").isNull()&&slice.path("open").asBoolean())currentVersions.add(slice.path("version").asString());
        assertEquals(Set.of(oldVersion),pastVersions,"yesterday must retain the historical opening version");
        assertEquals(Set.of(newVersion),currentVersions,"today must use the replacement opening version");
        assertNotEquals(pastVersions,currentVersions);
    }
    @Test @DisplayName("TC-F-H02-integration split opening intervals")
    void H02_splitOpening(){
        hours(540,600);
        db.update("insert into opening_weekly select gen_random_uuid(),id,day,2,840,960 from opening_rule cross join generate_series(1,7) day");
        at(START.plusSeconds(86400));var b=basis();measured(b,0,180);assertEquals(2,b.path("openingIntervals").size());
    }
    @Test @DisplayName("TC-F-H03-integration closed day retained")
    void H03_closedDay(){
        db.update("delete from opening_weekly");at(END);var b=basis();measured(b,0,0);
        assertEquals(0,b.path("openingIntervals").size());assertEquals(room.toString(),b.path("summary").path("roomId").asString());
    }
    @Test @DisplayName("TC-F-H04-integration real repair half-day")
    void H04_repair(){
        hours(540,660);at(END);var repair=claim(SourceType.REPAIR,END,null);
        at(END.plusSeconds(3600));release(repair);measured(basis(),0,60);source(basis(),"REPAIR",repair.sourceId());trace(repair.sourceId(),"REPAIR",2);
    }
    @Test @DisplayName("TC-F-H05-integration whole-room claim affects both seats")
    void H05_whole(){
        hours(540,660);seat(room);var whole=claim(SourceType.WHOLE,END,END.plusSeconds(3600));
        at(END.plusSeconds(3600));measured(basis(),0,120);source(basis(),"WHOLE",whole.sourceId());
        var seats=new HashSet<String>();for(var s:basis().path("slices").path("items"))if("WHOLE".equals(s.path("sourceType").asString()))seats.add(s.path("seatId").asString());
        assertEquals(2,seats.size());
    }
    @Test @DisplayName("TC-F-H06-integration overlapping restrictions subtract union")
    void H06_overlap(){
        hours(540,720);at(END);var repair=claim(SourceType.REPAIR,END,null);
        var admin=commit(Map.of("kind","RESTRICT","start",END.plusSeconds(1800).toString(),"end",END.plusSeconds(5400).toString(),"reason","重叠限制"),0);
        at(END.plusSeconds(3600));release(repair);at(END.plusSeconds(7200));
        var b=basis();measured(b,0,90);source(b,"REPAIR",repair.sourceId());
        assertTrue(b.path("slices").path("items").toString().contains("ADMIN"));
        assertEquals(1,count("resource_claim where source_type='ADMIN'"));
    }
    @Test @DisplayName("TC-F-H07-integration released personal and repair remain traceable")
    void H07_releasedHistory(){
        hours(540,660);var id=book();at(START);signed(id);at(END);due(id);
        var repair=claim(SourceType.REPAIR,END,null);at(END.plusSeconds(3600));release(repair);
        var b=basis();measured(b,60,60);source(b,"PERSONAL",id);source(b,"REPAIR",repair.sourceId());
        trace(id,"PERSONAL",3);trace(repair.sourceId(),"REPAIR",2);
    }
    @Test @DisplayName("TC-F-H08-integration midnight splits actual occupancy")
    void H08_midnight(){
        hours(1380,1440);
        db.update("delete from opening_weekly where weekday<>6");
        db.update("insert into opening_weekly select gen_random_uuid(),id,7,1,0,60 from opening_rule");
        var start=START.plusSeconds(14*3600);var end=start.plusSeconds(7200);
        var id=UUID.fromString(create(u,seat,start,end,randomUUID()).expect(201).data().path("id").asString());
        at(start);signed(id);at(end);due(id);
        // Saturday 23:00–24:00 and Sunday 00:00–01:00 partition at local midnight.
        measured(basis(),60,60);measured(basis("2026-10-25"),60,60);
        assertEquals("COMPLETED",detail(id).path("status").asString());
    }
    @Override Object authorization(CampusPrincipal p,JsonNode req){
        var answers=new ArrayList<Object>();
        for(var c:req.path("checks"))answers.add(Map.of("action",c.path("action"),"checkId",c.path("checkId"),"target",c.path("target"),"allowed",
            p.grants().stream().anyMatch(g->g.action().equals(c.path("action").asString())&&("SCHOOL".equals(g.scope().get("kind"))||c.path("target").path("roomId").asString().equals(g.scope().get("roomId"))))));
        var now=Instant.now();return Map.of("actorId",p.userId(),"accountVersion",p.accountVersion(),"permissionVersion",p.permissionVersion(),"items",answers,"checkedAt",now.toString(),"validUntil",now.plusSeconds(5).toString());
    }
    @Test @DisplayName("TC-F-H09-api TC-F-H09-integration room isolation and trace permission")
    void H09_scope(){
        var otherRoom=room();var other=book(v,seat(otherRoom),START);
        var scoped=new CampusPrincipal(reader.userId(),reader.displayName(),reader.deptId(),"1","2",List.of(new CampusPrincipal.Grant("statistics:read",Map.of("kind","ROOM","roomId",room.toString()))),false,reader.expiresAt());
        sessions.put(scoped.userId().toString(),scoped);reader=scoped;at(END);basis();
        request(reader,"GET","/api/m1/statistics/basis?roomId="+otherRoom+"&date="+DATE,null,null).error(403,"FORBIDDEN");
        request(reader,"GET","/api/m1/statistics?roomId="+otherRoom+"&startDate="+DATE+"&endDate="+DATE,null,null).error(403,"FORBIDDEN");
        request(reader,"GET",PATH+"/"+other,null,null).expect(404);
        request(u,"GET","/api/m1/statistics/basis?roomId="+room+"&date="+DATE,null,null).expect(403);
        request(reader,"GET",roomPath()+"/claims?start="+START+"&end="+END,null,null).expect(403);
        var uri=java.net.URI.create("http://127.0.0.1:"+app.getEnvironment().getRequiredProperty("local.server.port")+"/api/m1/statistics/basis?roomId="+room+"&date="+DATE);
        var anonymous=assertDoesNotThrow(()->client.send(java.net.http.HttpRequest.newBuilder(uri).GET().build(),java.net.http.HttpResponse.BodyHandlers.ofString()));
        assertEquals(401,anonymous.statusCode());
    }
    @Test @DisplayName("TC-F-H10-integration independent detail recomputation")
    void H10_recompute(){
        hours(540,600);seat(room);var id=book();at(START);signed(id);at(END);due(id);
        var b=basis();measured(b,60,120);
        long opened=0,occupied=0;for(var s:b.path("slices").path("items")){
            long minutes=Duration.between(Instant.parse(s.path("measuredFrom").asString()),Instant.parse(s.path("measuredTo").asString())).toMinutes();
            if(s.path("sourceType").isNull()&&s.path("open").asBoolean())opened+=minutes;
            if("PERSONAL".equals(s.path("sourceType").asString())&&s.path("active").asBoolean())occupied+=minutes;
        }
        assertEquals(120,opened);assertEquals(60,occupied);
    }
    @Test @DisplayName("TC-F-H11-integration cancellation preserves past usage")
    void H11_cancelledHistory(){
        hours(540,600);var id=book();at(START);signed(id);at(START.plusSeconds(1800));var repair=repair();
        at(END);release(repair);var b=basis();measured(b,30,30);source(b,"PERSONAL",id);cancelled(id,"CANCELLED_SYSTEM");
    }
    @Test @DisplayName("TC-F-H12-integration query snapshot and future count")
    void H12_snapshot(){
        hours(540,720);var id=UUID.fromString(create(u,seat,START,END.plusSeconds(3600),randomUUID()).expect(201).data().path("id").asString());
        book(v,seat(room),END);at(START);signed(id);at(START.plusSeconds(1800));
        var b=basis();measured(b,30,60);assertEquals(clock,Instant.parse(b.path("measuredUntil").asString()));
        assertEquals(clock,Instant.parse(b.path("asOf").asString()));assertEquals(1,b.path("summary").path("futureReservationCount").asInt());
        assertEquals(2,b.path("summary").path("reservationCount").asInt());
        for(var s:b.path("slices").path("items"))assertFalse(Instant.parse(s.path("measuredTo").asString()).isAfter(clock));
    }

    @Test @DisplayName("TC-F-H13-api TC-F-H13-integration input and pagination boundaries")
    void H13_inputBoundaries(){
        // Two real seats each contribute one 09:00–10:00 opening slice.
        hours(540,600);seat(room);at(END);
        String endpoint="/api/m1/statistics/basis";
        String query="roomId="+room+"&date="+DATE;
        var invalid=new LinkedHashMap<String,String>();
        invalid.put("A1 missing roomId","date="+DATE);
        invalid.put("A2 missing date","roomId="+room);
        invalid.put("A3 invalid UUID","roomId=not-a-uuid&date="+DATE);
        invalid.put("A4 invalid date format","roomId="+room+"&date=2026/10/24");
        invalid.put("A5 impossible calendar date","roomId="+room+"&date=2026-02-30");
        invalid.put("A6 page below minimum",query+"&page=0");
        invalid.put("A7 pageSize below minimum",query+"&pageSize=0");
        invalid.put("A8 pageSize above maximum",query+"&pageSize=101");
        invalid.put("A9 duplicate roomId",query+"&roomId="+room);
        invalid.put("A9 duplicate date",query+"&date="+DATE);
        invalid.put("A9 duplicate page",query+"&page=1&page=1");
        invalid.put("A9 duplicate pageSize",query+"&pageSize=1&pageSize=1");
        invalid.put("A10 unknown field",query+"&unexpected=1");
        invalid.put("A14 page above maximum",query+"&page=1000001");
        for(var entry:invalid.entrySet()){
            var reply=request(reader,"GET",endpoint+"?"+entry.getValue(),null,null);
            assertEquals(400,reply.status(),entry.getKey());
            reply.error(400,"VALIDATION_ERROR");
            assertFalse(reply.body().has("data"),entry.getKey());
        }
        var complete=get(reader,endpoint+"?"+query);
        var all=complete.path("slices").path("items");
        assertEquals(2,all.size());assertEquals(2,complete.path("slices").path("total").asInt());
        assertEquals(20,complete.path("slices").path("pageSize").asInt());
        measured(complete,0,120);
        var seenSeats=new HashSet<String>();
        // A11/A12: both page sizes at their legal boundaries; A13/A17: empty pages stay 200.
        for(var paging:List.of(new int[]{1,1},new int[]{2,1},new int[]{3,1},
                new int[]{1,100},new int[]{2,100},new int[]{1000000,100})){
            int page=paging[0],size=paging[1];
            var result=get(reader,endpoint+"?"+query+"&page="+page+"&pageSize="+size);
            var slices=result.path("slices");var items=slices.path("items");
            assertEquals(page,slices.path("page").asInt());assertEquals(size,slices.path("pageSize").asInt());
            assertEquals(2,slices.path("total").asInt());
            assertEquals(complete.path("summary"),result.path("summary"));
            assertEquals(complete.path("openingIntervals"),result.path("openingIntervals"));
            assertEquals(complete.path("asOf"),result.path("asOf"));
            assertEquals(result.path("asOf"),slices.path("asOf"));
            assertTrue(items.size()<=size);
            if(size==1&&page<=2){
                assertEquals(1,items.size());assertEquals(all.get(page-1),items.get(0));
                assertTrue(seenSeats.add(items.get(0).path("seatId").asString()),"A11 pages cannot repeat a slice");
            }else if(page==1){assertEquals(all,items);}
            else assertTrue(items.isEmpty(),"A13/A17 page beyond total must be empty");
        }
        assertEquals(2,seenSeats.size());
        String beforeRegistration=ZERO.minusSeconds(2*86400).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString();
        for(var missing:List.of("roomId="+randomUUID()+"&date="+DATE,
                "roomId="+room+"&date="+beforeRegistration)){
            var reply=request(reader,"GET",endpoint+"?"+missing,null,null);
            reply.error(404,"NOT_FOUND");assertFalse(reply.body().has("data")); // A15/A16
            assertEquals(1,count("""
                g1_outbox where event_type='AuditRecorded'
                and payload->'audit'->>'action'='G1-P18'
                and payload->'audit'->>'result'='FAILURE'
                and payload->'audit'->>'errorCode'='NOT_FOUND'
                and payload->'audit'->>'traceId'=?
                """,reply.body().path("traceId").asString()));
        }
        assertEquals(2,count("seat"));assertEquals(1,count("opening_rule"));
        assertEquals(0,count("reservation"));assertEquals(0,count("resource_claim"));
    }
}
