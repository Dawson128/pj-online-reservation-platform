package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Component
@G3Enabled
public class WorkResources {
    private final G3Codecs json;
    private final URI g4;
    private final URI g5;
    private final URI g6;
    private final String g4Token;
    private final String g5Token;
    private final String g6Token;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
    public WorkResources(G3Codecs json, Environment env) {
        this.json=json;
        g4=origin(env.getProperty("G4_BASE_URL","http://127.0.0.1:8081"), env);
        g5=origin(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082"), env);
        g6=origin(env.getProperty("G6_BASE_URL","http://127.0.0.1:8083"), env);
        g4Token=token(env.getProperty("G4_SERVICE_G3_TOKEN",""));
        g5Token=token(env.getProperty("G5_SERVICE_G3_TOKEN",""));
        g6Token=token(env.getProperty("G6_SERVICE_G3_TOKEN",""));
    }
    public record Reply(int status, JsonNode body) { public JsonNode data() { return body.path("data"); } }
    public record RoomMeta(UUID id, String code, String name, boolean enabled, Instant checkedAt, Instant validUntil) {}
    public record SeatMeta(UUID seatId, UUID roomId, String code, boolean enabled, Instant checkedAt, Instant validUntil) {}
    public record ClaimResult(WorkOrder.ClaimCheck fact, String httpHint) {}

    public RoomMeta room(WorkAccess.Context actor, UUID room) {
        String query="?actorUserId="+actor.principal().userId()+"&purpose=REPORT";
        var response=call(g4, g4Token, "GET", "/internal/rooms/"+room+query, null, actor.session());
        if(response.status()==404) throw WorkFailure.missing();
        if(response.status()==403) throw WorkFailure.forbidden();
        if(response.status()!=200) throw WorkFailure.unavailable();
        var data=response.data(); var facts=data.path("room");
        if(!room.toString().equals(facts.path("id").asString(""))) throw WorkFailure.unavailable();
        Instant checked=parse(data.path("checkedAt").asString(""));
        fresh(checked);
        if(!facts.path("enabled").asBoolean(false)) throw WorkFailure.conflict("房间已停用，不能报修");
        return new RoomMeta(room, facts.path("code").asString(""), facts.path("name").asString(""), true, checked, checked.plusSeconds(5));
    }
    public SeatMeta seat(WorkAccess.Context actor, UUID seat, UUID room) {
        String query="?actorUserId="+actor.principal().userId()+"&expectedRoomId="+room+"&purpose=REPORT";
        var response=call(g4, g4Token, "GET", "/internal/seats/"+seat+"/reporting-metadata"+query, null, actor.session());
        if(response.status()==400 && "SEAT_ROOM_MISMATCH".equals(response.body().path("code").asString()))
            throw new WorkFailure(400,"SEAT_ROOM_MISMATCH","座位不属于该房间");
        if(response.status()==404) throw WorkFailure.missing();
        if(response.status()==403) throw WorkFailure.forbidden();
        if(response.status()!=200) throw WorkFailure.unavailable();
        var data=response.data();
        if(!seat.toString().equals(data.path("seatId").asString(""))||!room.toString().equals(data.path("roomId").asString("")))
            throw new WorkFailure(400,"SEAT_ROOM_MISMATCH","座位不属于该房间");
        Instant checked=parse(data.path("checkedAt").asString(""));
        fresh(checked);
        if(!data.path("enabled").asBoolean(false)) throw WorkFailure.conflict("座位已停用，不能报修");
        return new SeatMeta(seat, room, seatCode(actor, room, seat), true, checked, checked.plusSeconds(5));
    }
    private String seatCode(WorkAccess.Context actor, UUID room, UUID seat) {
        for(int page=1; page<=1000; page++) {
            var response=publicGet("/api/m1/rooms/"+room+"/reportable-seats?page="+page+"&pageSize=100", actor.session());
            if(response.status()==403) throw WorkFailure.forbidden();
            if(response.status()==409) throw WorkFailure.conflict("房间已停用，不能报修");
            if(response.status()!=200) throw WorkFailure.unavailable();
            var items=response.data().path("items");
            if(!items.isArray()) throw WorkFailure.unavailable();
            for(var item:items) {
                if(seat.toString().equals(item.path("id").asString()) && !item.path("code").asString("").isBlank())
                    return item.path("code").asString();
            }
            int total=response.data().path("total").asInt(0);
            if((long)page*100>=total) break;
        }
        throw WorkFailure.missing();
    }
    private Reply publicGet(String path, String session) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("G3 network call inside a database transaction");
        if(session==null||session.isBlank()) throw WorkFailure.forbidden();
        try {
            var request=HttpRequest.newBuilder(g4.resolve(path)).timeout(Duration.ofSeconds(5))
                    .header("Accept","application/json").header("Cookie","PJ_SESSION="+session).GET();
            var response=client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                byte[] bytes=stream.readNBytes(2_000_001); if(bytes.length>2_000_000) throw new IllegalArgumentException();
                JsonNode tree=bytes.length==0?json.tree(Map.of()):json.read(new String(bytes, StandardCharsets.UTF_8), JsonNode.class);
                return new Reply(response.statusCode(), tree);
            }
        } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw WorkFailure.unavailable(); }
        catch(java.io.IOException|RuntimeException failure) { throw WorkFailure.unavailable(); }
    }
    public Map<String,Object> candidates(WorkAccess.Context actor, UUID room, int page, int size, String keyword) {
        var body=new LinkedHashMap<String,Object>();
        body.put("page", page); body.put("pageSize", size); body.put("actorUserId", actor.principal().userId().toString());
        body.put("roomId", room.toString());
        if(keyword!=null) body.put("keyword", keyword);
        var response=g5("POST","/internal/maintenance/assignee-candidates", body, actor.session());
        if(response.status()==403) throw WorkFailure.forbidden();
        if(response.status()!=200) throw WorkFailure.unavailable();
        return json.read(json.json(response.data()), Map.class);
    }
    public record Eligibility(boolean eligible, Instant validUntil) {
        public void fresh(Instant lockedNow) { if(!lockedNow.isBefore(validUntil)) throw WorkFailure.unavailable(); }
    }
    private Eligibility eligibility(Reply response, UUID subject) {
        var data=response.data();
        if(!subject.toString().equals(data.path("subjectId").asString()) || !data.path("eligible").isBoolean())
            throw WorkFailure.unavailable();
        Instant checked=parse(data.path("checkedAt").asString()),until=parse(data.path("validUntil").asString());
        fresh(checked);
        if(!until.isAfter(checked) || until.isAfter(checked.plusSeconds(5))) throw WorkFailure.unavailable();
        var result=new Eligibility(data.path("eligible").asBoolean(),until);
        result.fresh(Instant.now());
        return result;
    }
    public Eligibility assigneeEligible(WorkAccess.Context actor, UUID assignee, UUID room) {
        var response=g5("POST","/internal/maintenance/assignee-eligibility", Map.of(
                "actorUserId", actor.principal().userId().toString(), "assigneeId", assignee.toString(), "roomId", room.toString()), actor.session());
        if(response.status()==404) return new Eligibility(false, Instant.now().plusSeconds(5));
        if(response.status()==403) throw WorkFailure.forbidden();
        if(response.status()!=200) throw WorkFailure.unavailable();
        return eligibility(response,assignee);
    }
    public Eligibility repairStartEligible(UUID subject, UUID room, UUID workOrder, UUID operation) {
        var response=call(g5, g5Token, "POST", "/internal/authorization/eligibility", Map.of(
                "subjectId", subject.toString(), "roomId", room.toString(), "action", "workorder:repair",
                "source", Map.of("type","REPAIR","id", workOrder.toString()), "operationId", operation.toString(),
                "purpose", "REPAIR_START"), null);
        if(response.status()==404) return new Eligibility(false, Instant.now().plusSeconds(5));
        if(response.status()!=200) throw WorkFailure.unavailable();
        return eligibility(response,subject);
    }
    public Reply claim(UUID workOrder, long sourceVersion, UUID operation, UUID room, UUID actor, String desired, String reason, UUID trace) {
        var body=new LinkedHashMap<String,Object>();
        body.put("operationId", operation.toString()); body.put("sourceVersion", Long.toString(sourceVersion));
        body.put("action", "SET_STATE"); body.put("desiredState", desired); body.put("roomId", room.toString());
        body.put("actorUserId", actor==null?null:actor.toString()); body.put("reason", reason);
        body.put("traceId", trace.toString()); body.put("application", null);
        return call(g4, g4Token, "PUT", "/internal/claims/M3/"+workOrder, body, null);
    }
    public WorkOrder.ClaimCheck currentClaim(UUID workOrder) {
        return currentClaim(workOrder, null);
    }
    public WorkOrder.ClaimCheck currentClaim(UUID workOrder, Long expectedVersion) {
        var response=call(g4, g4Token, "POST", "/internal/claims/query", Map.of("sourceType","M3","sourceIds", List.of(workOrder.toString())), null);
        if(response.status()!=200) return new WorkOrder.ClaimCheck(WorkOrder.ClaimState.ABSENT,null,null,null,Instant.now(),false,"资源核验失败",null);
        var items=response.data().path("items");
        Instant checked=parse(response.data().path("asOf").asString());
        fresh(checked);
        if(!items.isArray()||items.size()!=1||!workOrder.toString().equals(items.get(0).path("sourceId").asString()))
            throw WorkFailure.unavailable();
        if(items.get(0).path("result").isNull()||items.get(0).path("result").isMissingNode())
            return WorkOrder.ClaimCheck.absent();
        var result=items.get(0).path("result");
        if(!"REPAIR".equals(result.path("source").path("type").asString())
                || !workOrder.toString().equals(result.path("source").path("id").asString())
                || expectedVersion!=null && !Long.toString(expectedVersion).equals(result.path("resultVersion").asString()))
            throw WorkFailure.unavailable();
        var fact=fact(result,true);
        if(fact.claimId()==null || fact.effectiveAt()==null) throw WorkFailure.unavailable();
        return new WorkOrder.ClaimCheck(fact.state(),fact.claimId(),fact.effectiveApprovedAt(),fact.effectiveAt(),
                checked,fact.verified(),fact.reason(),fact.sourceVersion());
    }
    public Reply adjudication(UUID operation) {
        return call(g4, g4Token, "GET", "/internal/operations/"+operation, null, null);
    }
    public WorkOrder.ClaimCheck fact(JsonNode result, boolean verified) {
        String state=result.path("state").asString("ABSENT");
        WorkOrder.ClaimState claim;
        try { claim=WorkOrder.ClaimState.valueOf(state); } catch(RuntimeException bad) { claim=WorkOrder.ClaimState.ABSENT; verified=false; }
        UUID claimId=uuidOrNull(result.path("claimId").asString(null));
        Instant effective=timeOrNull(result.path("effectiveAt").asString(null));
        Instant approved=timeOrNull(result.path("effectiveApprovedAt").asString(null));
        String version=result.path("resultVersion").asString(null);
        return new WorkOrder.ClaimCheck(claim, claimId, approved, effective, Instant.now(), verified,
                result.path("reason").isNull()?null:result.path("reason").asString(null), version);
    }
    public Reply deliver(String envelope) {
        return call(g6, g6Token, "POST", "/internal/events", json.read(envelope, Object.class), null);
    }
    public Reply g5(String method, String path, Object body, String session) {
        return call(g5, g5Token, method, path, body, session);
    }
    public Reply call(URI base, String token, String method, String path, Object body, String session) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("G3 network call inside a database transaction");
        if(token.length()<32) throw WorkFailure.unavailable();
        try {
            var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5))
                    .header("Authorization","Bearer "+token).header("Accept","application/json");
            if(session!=null) request.header("X-Actor-Session", session);
            request.method(method, body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.json(body)))
                    .header("Content-Type","application/json");
            var response=client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                byte[] bytes=stream.readNBytes(2_000_001); if(bytes.length>2_000_000) throw new IllegalArgumentException();
                JsonNode tree=bytes.length==0?json.tree(Map.of()):json.read(new String(bytes, StandardCharsets.UTF_8), JsonNode.class);
                return new Reply(response.statusCode(), tree);
            }
        } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw WorkFailure.unavailable(); }
        catch(java.io.IOException|RuntimeException failure) { throw WorkFailure.unavailable(); }
    }
    private static URI origin(String value, Environment env) {
        URI base=URI.create(value);
        if(base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||base.getHost()==null
                ||!(base.getPath().isEmpty()||base.getPath().equals("/"))
                ||!(base.getScheme().equals("https")||base.getScheme().equals("http")))
            throw new IllegalStateException("G3 dependency connection configuration invalid");
        return base;
    }
    private static String token(String value) { return value==null?"":value; }
    static Instant parse(String value) {
        try { return Instant.parse(value); } catch(RuntimeException bad) {
            try { return java.time.OffsetDateTime.parse(value).toInstant(); } catch(RuntimeException again) { throw WorkFailure.unavailable(); }
        }
    }
    private static void fresh(Instant checked) {
        if(checked.isAfter(Instant.now().plusSeconds(1))||!Instant.now().isBefore(checked.plusSeconds(5))) throw WorkFailure.unavailable();
    }
    private static UUID uuidOrNull(String value) {
        try { return value==null||value.isBlank()||"null".equals(value)?null:UUID.fromString(value); } catch(RuntimeException bad) { return null; }
    }
    private static Instant timeOrNull(String value) {
        try { return value==null||value.isBlank()||"null".equals(value)?null:parse(value); } catch(RuntimeException bad) { return null; }
    }
}
