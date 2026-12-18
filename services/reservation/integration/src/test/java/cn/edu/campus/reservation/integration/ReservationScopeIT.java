package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.StreamSupport;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationScopeIT extends ReservationScenario {
    private static final String STATS="/api/m1/statistics";
    private static final String DAY="?startDate=2026-10-24&endDate=2026-10-24";
    private static final String MANAGED=PATH+"?view=MANAGED&page=2&pageSize=1";
    private static final String RULES="/api/m1/reservation-rules";
    private final List<Integer> batches=new CopyOnWriteArrayList<>();
    private final List<String> versions=new CopyOnWriteArrayList<>();
    private final List<Integer> factsStatus=new CopyOnWriteArrayList<>();
    private final List<Instant> expirations=new CopyOnWriteArrayList<>();
    private volatile int rotations;
    private volatile List<CampusPrincipal.Grant> replacement;
    private volatile Runnable beforeAuthorization;
    private CampusPrincipal reader;

    @BeforeEach void scopeSetup(){
        batches.clear();
        versions.clear();
        factsStatus.clear();
        expirations.clear();
        rotations=0;
        beforeAuthorization=()->{};
        reader=account("statistics:read");
    }

    private CampusPrincipal.Grant roomGrant(UUID id){
        return new CampusPrincipal.Grant("statistics:read",Map.of("kind","ROOM","roomId",id.toString()));
    }

    private CampusPrincipal update(CampusPrincipal old,String version,List<CampusPrincipal.Grant> grants) {
        var actor=new CampusPrincipal(old.userId(),old.displayName(),old.deptId(),old.accountVersion(),version,
                grants,false,old.expiresAt());
        sessions.put(actor.userId().toString(),actor);
        return actor;
    }

    // G5 boundary fixture: reject stale versions and evaluate test grants against live G4-I08.
    @Override Object authorization(CampusPrincipal p,JsonNode req) {
        beforeAuthorization.run();
        var checks=req.path("checks");
        var version=req.path("permissionVersion").asString();
        batches.add(checks.size());
        versions.add(version);
        if(!p.userId().toString().equals(req.path("actorUserId").asString())||
                !p.accountVersion().equals(req.path("accountVersion").asString())||
                !p.permissionVersion().equals(version)||checks.size()>100) return 403;
        if(rotations>0 && batches.size()%2==0){
            rotations--;
            update(p,Integer.toString(Integer.parseInt(version)+1),replacement);
            return null;
        }
        var rooms=StreamSupport.stream(checks.spliterator(),false)
                .map(c->c.path("target").path("roomId").asString()).distinct().toList();
        var response=scopeFacts(rooms);
        factsStatus.add(response.status());
        if(response.status()!=200) return 503;
        var facts=new HashMap<String,JsonNode>();
        for(var item:response.data().path("items"))facts.put(item.path("roomId").asString(),item.path("facts"));
        var answers=new ArrayList<Object>();
        for(var check:checks){
            String roomId=check.path("target").path("roomId").asString();
            var fact=facts.get(roomId);
            var granted=p.grants().stream().anyMatch(g->g.action().equals(check.path("action").asString()) &&
                    switch(g.scope().get("kind").toString()){
                        case "SCHOOL"->true;
                        case "ROOM"->roomId.equals(g.scope().get("roomId"));
                        case "DEPARTMENT"->!fact.path("schoolWide").asBoolean()
                                && g.scope().get("departmentId").equals(fact.path("deptId").asString(""));
                        default->false;
                    });
            answers.add(Map.of("checkId",check.path("checkId"),"action",check.path("action"),
                    "target",check.path("target"),"allowed",granted,"roomVersion",fact.path("roomVersion"),
                    "reason",granted?"ALLOWED":"SCOPE_MISMATCH"));
        }
        var checked=Instant.now();
        expirations.add(checked.plusSeconds(5));
        return Map.of("actorId",p.userId(),"accountVersion",p.accountVersion(),"permissionVersion",p.permissionVersion(),
                "checkedAt",checked.toString(),"validUntil",checked.plusSeconds(5).toString(),"items",answers);
    }

    private List<String> rooms(JsonNode page){
        return StreamSupport.stream(page.path("items").spliterator(),false).map(n->n.path("roomId").asString()).toList();
    }

    private void candidates(int changes) {
        var ids=new ArrayList<UUID>();
        ids.add(room);
        for(int i=0;i<100;i++)ids.add(room());
        for(var id:ids){
            var result=bookings.create(student(),new CreateInput(id.equals(room)?seat:seat(id),START,END),
                    new ReservationRules(4,7,15,15),7L,randomUUID(),DIGEST,randomUUID());
            assertEquals("CREATED",result.disposition());
        }
        ids.sort(Comparator.comparing(UUID::toString));
        replacement=List.of(roomGrant(ids.getFirst()),roomGrant(ids.getLast()));
        rotations=changes;
    }

    private void verifyRestart(){
        assertEquals(List.of(100,1,100,1),batches);
        assertEquals(List.of("1","1","2","2"),versions);
        assertEquals(0,rotations);
    }

    @Test void auth_05_restartCandidateScan() {
        candidates(1);
        var page=get(reader,MANAGED);
        verifyRestart();
        assertEquals(List.of(200,200,200),factsStatus);
        assertEquals(2,page.path("total").asInt());
        assertEquals(2,page.path("page").asInt());
        assertEquals(1,page.path("pageSize").asInt());
        var expected=db.queryForObject("select room_id::text from reservation where room_id in (?,?) order by created_at desc,id offset 1",
                String.class,UUID.fromString(replacement.getFirst().scope().get("roomId").toString()),
                UUID.fromString(replacement.getLast().scope().get("roomId").toString()));
        assertEquals(List.of(expected),rooms(page));
    }

    @Test void auth_06_secondVersionChangeFailsClosed() {
        candidates(2);
        var result=request(reader,"GET",MANAGED,null,null);
        verifyRestart();
        assertEquals(List.of(200,200),factsStatus);
        result.error(503,"DEPENDENCY_UNAVAILABLE");
        assertFalse(result.body().has("data"));
        assertFalse(result.body().has("total"));
    }

    @Test void auth_07_expiredAfterWaitingReauthorizesOutsideLock() throws Exception {
        var id=book();
        at(DEADLINE);
        var violation=due(id).violationId();
        var reviewer=account("violation:correct");
        at(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        var observed=new CompletableFuture<Boolean>();
        beforeAuthorization=()->{
            if(batches.size()==1){
                observed.complete(tx.execute(t->{
                    var status=db.queryForObject("select status from violation where id=? for update nowait",String.class,violation);
                    return "ACTIVE".equals(status)&&count("violation_correction")==0;
                }));
            }
        };
        try(var pool=Executors.newSingleThreadExecutor()) {
            var pending=tx.execute(t->{
                db.queryForObject("select id from violation where id=? for update",UUID.class,violation);
                var f=pool.submit(()->request(reviewer,"POST","/api/m1/admin/violations/"+violation+"/correct",randomUUID(),
                        Map.of("expectedVersion","1","reason","历史误记","evidence",List.of(Map.of("kind","RESERVATION","id",id)))));
                blocked(f);
                assertEquals(1,expirations.size());
                assertDoesNotThrow(()->Thread.sleep(Duration.ofMillis(5100)));
                assertTrue(Instant.now().isAfter(expirations.getFirst()));
                at(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
                return f;
            });
            pending.get(10,SECONDS).expect(200);
            assertTrue(observed.get(2,SECONDS));
        }
        assertEquals(List.of(1,1),batches);
        assertEquals(List.of(200,200),factsStatus);
        assertEquals(1,count("violation where id=? and status='CORRECTED' and version=2",violation));
        assertEquals(1,count("violation_correction"));
    }

    @Test void auth_08_managementDetailFailsWhenG4FactsUnavailable() {
        var id=book();
        var path=PATH+"/"+id;
        assertEquals(id.toString(),get(reader,path).path("id").asString());
        db.execute("alter table room rename to offline_room");
        try {
            var unavailable=request(reader,"GET",path,null,null);
            unavailable.error(503,"DEPENDENCY_UNAVAILABLE");
            assertFalse(unavailable.body().has("data"));
            assertEquals(List.of(200,503),factsStatus);
        } finally {db.execute("alter table offline_room rename to room");}
    }

    @Test void p16_02_newLimitsKeepExistingSnapshot() {
        var before=get(u,RULES);
        assertEquals(4,before.path("rules").path("maxHours").asInt());
        var id=create(u,seat,START,START.plusSeconds(4*3600),randomUUID()).expect(201).data().path("id").asString();
        var original=get(u,PATH+"/"+id);
        assertEquals("7",original.path("configVersion").asString());
        maxHours=3;
        var after=get(u,RULES);
        assertEquals("8",after.path("configVersion").asString());
        assertEquals(3,after.path("rules").path("maxHours").asInt());
        assertEquals(original,get(u,PATH+"/"+id));
        assertEquals("RESERVED",original.path("status").asString());
        active(UUID.fromString(id));
    }

    @Test void p16_03_noFallbackWhenConfigurationOffline() {
        get(u,RULES);
        configOffline=true;
        var reply=request(u,"GET",RULES,null,null);
        reply.error(503,"DEPENDENCY_UNAVAILABLE");
        assertFalse(reply.body().has("data"));
        assertFalse(reply.body().toString().contains("maxHours"));
        assertEquals(2,configs.get());
    }

    @Test void p17_01_sortedDirectoryContainsHistoricalRoomsOnly() {
        var empty=room();
        var disabled=room();
        seat(disabled);
        db.update("update room set enabled=false where id=?",disabled);
        book();
        var page=get(reader,STATS+"/rooms"+DAY);
        assertEquals(3,page.path("total").asInt());
        assertEquals(List.of(room,empty,disabled).stream().map(UUID::toString).sorted().toList(),rooms(page));
        for(var item:page.path("items")){
            assertEquals(Set.of("roomId","name","code","registeredAt","enabled"),item.propertyNames());
            assertEquals(!disabled.toString().equals(item.path("roomId").asString()),item.path("enabled").asBoolean());
        }
    }

    @Test void p17_02_registrationAtNextMidnightExcluded() {
        db.update("update room set created_at=? where id=?",from(START.plusSeconds(15*3600)),room);
        var page=get(reader,STATS+"/rooms"+DAY+"&roomId="+room);
        assertEquals(0,page.path("total").asInt(-1));
        assertTrue(page.path("items").isEmpty());
    }

    @Test void p17_03_departmentTransferRevokesHistoricalVisibility() {
        var dept=u.deptId();
        db.update("update room set school_wide=false,dept_id=? where id=?",dept,room);
        var actor=update(reader,"2",List.of(new CampusPrincipal.Grant("statistics:read",
                Map.of("kind","DEPARTMENT","departmentId",dept.toString()))));
        var path=STATS+"/rooms"+DAY;
        assertEquals(List.of(room.toString()),rooms(get(actor,path)));
        at(ZERO.plusSeconds(86400));
        commit(Map.of("kind","ROOM_UPDATE","values",Map.of("schoolWide",false,"deptId",v.deptId().toString())),0);
        assertEquals(0,get(actor,path).path("total").asInt(-1));
        request(actor,"GET",path+"&roomId="+room,null,null).error(403,"FORBIDDEN");
    }

    @Test void p15_23_singleGrantMatchesDirectoryAndRecords() {
        book();
        book(v,seat(room()),START);
        var actor=update(reader,"2",List.of(roomGrant(room)));
        var expected=List.of(room.toString());
        assertEquals(expected,rooms(get(actor,STATS+DAY).path("rows")));
        assertEquals(expected,rooms(get(actor,STATS+"/rooms"+DAY)));
        assertEquals(expected,rooms(get(actor,PATH+"?date=2026-10-24&view=MANAGED")));
        assertEquals(List.of(200),factsStatus);
    }

    @Test void p15_24_registrationAndClosureDates() {
        var noon=START.plusSeconds(3*3600);
        db.update("update room set created_at=?",from(noon));
        db.update("update seat set created_at=?",from(noon));
        db.update("update opening_rule set created_at=?",from(noon));
        db.update("update opening_weekly set start_minute=720,end_minute=780");
        at(START.plusSeconds(15*3600));
        commit(Map.of("kind","ROOM_UPDATE","values",Map.of("enabled",false)),0);
        at(ZERO.plusSeconds(2*86400));
        var rows=get(reader,STATS+"?roomId="+room+"&startDate=2026-10-23&endDate=2026-10-25").path("rows");
        assertEquals(2,rows.path("total").asInt());
        var items=rows.path("items");
        assertEquals("2026-10-24",items.get(0).path("date").asString());
        assertEquals("2026-10-25",items.get(1).path("date").asString());
        for(var item:items) assertEquals(0,item.path("numeratorSeatMinutes").asDouble(-1));
        assertEquals(60,items.get(0).path("denominatorSeatMinutes").asDouble(-1));
        assertEquals(0,items.get(0).path("occupancyRate").asDouble(-1));
        assertEquals(0,items.get(1).path("denominatorSeatMinutes").asDouble(-1));
        assertTrue(items.get(1).path("occupancyRate").isNull());
    }

    @Test void p15_25_lateNoShowQuarterOfOpenHour() {
        db.update("update opening_weekly set start_minute=540,end_minute=600");
        var id=book();
        at(END.plusSeconds(600));
        due(id);
        var row=get(reader,STATS+DAY+"&roomId="+room).path("rows").path("items").get(0);
        assertEquals(15,row.path("numeratorSeatMinutes").asDouble());
        assertEquals(60,row.path("denominatorSeatMinutes").asDouble());
        assertEquals(0.25,row.path("occupancyRate").asDouble());
        assertEquals(1,row.path("activeViolationCount").asInt());
    }

    @Test void p15_10_repeatableDirectoryAndSlicesWhenRulesChange() throws Exception {
        for(int i=0;i<100;i++)seat(room());
        var ids=db.queryForList("select id::text from room order by id",String.class);
        assertEquals(101,ids.size());
        db.update("update opening_weekly set start_minute=540,end_minute=600");
        at(ZERO.plusSeconds(2*86400));
        String path=STATS+"?startDate=2026-10-24&endDate=2026-10-25&pageSize=100&page=";
        var enumerated=new CompletableFuture<Void>();
        var proceed=new CompletableFuture<Void>();
        afterEnumeration=()->{
            assertEquals("repeatable read",db.queryForObject("show transaction_isolation",String.class));
            assertEquals("on",db.queryForObject("show transaction_read_only",String.class));
            enumerated.complete(null);
            proceed.orTimeout(8,SECONDS).join();
        };
        var expected=new ArrayList<String>();
        for(var date:List.of("2026-10-24","2026-10-25"))for(var id:ids)expected.add(date+"/"+id);
        var found=new ArrayList<String>();
        try(var pool=Executors.newSingleThreadExecutor()) {
            var pending=pool.submit(()->get(reader,path+1));
            enumerated.get(10,SECONDS);
            try {
                assertEquals(707,db.update("update opening_weekly set end_minute=660"));
            } finally {proceed.complete(null);}
            for(int page=1;page<=3;page++){
                var result=page==1?pending.get(15,SECONDS):get(reader,path+page);
                var rows=result.path("rows");
                assertEquals(clock,Instant.parse(result.path("asOf").asString()));
                assertEquals(result.path("asOf"),rows.path("asOf"));
                assertEquals(202,rows.path("total").asInt());
                assertEquals(page==3?2:100,rows.path("items").size());
                for(var item:rows.path("items")){
                    assertEquals(page==1?60:120,item.path("denominatorSeatMinutes").asInt());
                    found.add(item.path("date").asString()+"/"+item.path("roomId").asString());
                }
            }
        }
        assertEquals(expected,found);
    }
}
