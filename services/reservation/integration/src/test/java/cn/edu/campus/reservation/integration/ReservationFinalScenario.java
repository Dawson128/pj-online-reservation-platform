package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

/** Real PostgreSQL and HTTP assertions; only the inherited G5 boundary and clock are fixtures. */
abstract class ReservationFinalScenario extends ReservationScenario {
    static final String DATE="2026-10-24";
    CampusPrincipal reader, auditor;
    @BeforeEach void readers(){reader=account("statistics:read");auditor=account("resource:trace");}
    void hours(int from,int to){db.update("update opening_weekly set start_minute=?,end_minute=?",from,to);}
    JsonNode detail(UUID id){return get(u,PATH+"/"+id);}
    String version(UUID id){return detail(id).path("version").asString();}
    JsonNode basis(String date){return get(reader,"/api/m1/statistics/basis?roomId="+room+"&date="+date+"&pageSize=100");}
    JsonNode basis(){return basis(DATE);}
    JsonNode stats(){return get(reader,"/api/m1/statistics?roomId="+room+"&startDate="+DATE+"&endDate="+DATE).path("rows").path("items").get(0);}
    void measured(JsonNode basis,double used,double available){
        var row=basis.path("summary");
        assertEquals(used,row.path("numeratorSeatMinutes").asDouble(-1),0.000001);
        assertEquals(available,row.path("denominatorSeatMinutes").asDouble(-1),0.000001);
        if(available==0)assertTrue(row.path("occupancyRate").isNull());
        else assertEquals(used/available,row.path("occupancyRate").asDouble(-1),0.000001);
        assertEquals(basis.path("asOf"),basis.path("slices").path("asOf"));
        if(DATE.equals(basis.path("date").asString()))assertEquals(row,stats());
    }
    void source(JsonNode b,String type,UUID id){
        boolean found=false;
        for(var s:b.path("slices").path("items"))if(type.equals(s.path("sourceType").asString())&&id.toString().equals(s.path("sourceId").asString())){
            found=true;assertTrue(s.path("active").asBoolean());assertFalse(s.path("version").asString().isBlank());
        }
        assertTrue(found,"missing actual historical source "+type+"/"+id);
    }
    SourceClaimCommand.Create claim(SourceType type,Instant start,Instant end){
        var c=new SourceClaimCommand.Create(type,randomUUID(),room,randomUUID(),DIGEST,1,manager.userId(),clock,start,end,"测试来源",randomUUID());
        assertInstanceOf(ClaimOutcome.Applied.class,sources.execute(c));return c;
    }
    void trace(UUID id,String type,int histories){
        var claims=get(auditor,roomPath()+"/claims?start="+START.minusSeconds(86400)+"&end="+END.plusSeconds(86400)+"&sourceType="+type);
        JsonNode match=null;
        for(var c:claims.path("items"))if(id.toString().equals(c.path("source").path("id").asString()))match=c;
        assertNotNull(match);assertEquals("RELEASED",match.path("state").asString());
        var stored=db.queryForMap("select effective_at,released_at,release_reason from resource_claim where source_id=?",id);
        assertEquals(((java.sql.Timestamp)stored.get("effective_at")).toInstant(),Instant.parse(match.path("effectiveAt").asString()));
        assertEquals(((java.sql.Timestamp)stored.get("released_at")).toInstant(),Instant.parse(match.path("releasedAt").asString()));
        assertEquals(stored.get("release_reason"),match.path("releaseReason").asString());
        var history=get(auditor,"/api/m1/admin/claims/"+match.path("id").asString()+"/history");
        assertEquals(histories,history.path("total").asInt());
        var versions=new HashSet<String>();
        for(var entry:history.path("items")) {
            var sourceVersion=entry.path("sourceVersion").asString();
            assertTrue(versions.add(sourceVersion),"each state transition has exactly one source history");
            assertEquals(sourceVersion.equals(Integer.toString(histories))?"RELEASED":"ACTIVE",entry.path("state").asString());
            if(histories==3 && "2".equals(sourceVersion)) {
                assertEquals("预约签到",entry.path("reason").asString());
                assertEquals(db.queryForObject("select checked_in_at from reservation where id=?",java.sql.Timestamp.class,id).toInstant(),
                    Instant.parse(entry.path("effectiveAt").asString()));
            }
        }
        assertEquals(histories==3?Set.of("1","2","3"):Set.of("1","2"),versions);
        assertEquals(histories,count("claim_history h join resource_claim c on c.id=h.claim_id where c.source_id=?",id));
        assertEquals(1,count("claim_history h join resource_claim c on c.id=h.claim_id where c.source_id=? and h.state='RELEASED' and length(h.reason)>0",id));
    }
    void signed(UUID id){check(u,id,version(id),display(manager,room)).expect(200);}
    Map<String,Integer> effects(UUID id){
        var result=new TreeMap<String,Integer>();
        for(var table:List.of("reservation_history","violation","claim_history"))result.put(table,count(table));
        // A denied request may append a FAILURE AuditRecorded. Business events and successful
        // audits must remain unchanged; a failure marker cannot hide a business event here.
        result.put("businessEvents",count("g1_outbox where event_type<>'AuditRecorded'"));
        result.put("successEvents",count("g1_outbox where payload->'audit'->>'result'='SUCCESS'"));
        result.put("released",count("resource_claim where source_id=? and state='RELEASED'",id));return result;
    }
    void cancelled(UUID id,String status){
        assertEquals(status,detail(id).path("status").asString());
        assertEquals(1,count("reservation where id=? and status=? and cancelled_at is not null and length(cancel_reason)>0",id,status));
        assertEquals(1,count("reservation_history where reservation_id=? and to_status=?",id,status));
        assertEquals(0,stats().path("reservationCount").asInt(-1));
    }
}
