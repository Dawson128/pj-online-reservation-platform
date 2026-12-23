package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.domain.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Component @G2Enabled
public class ApprovalResources {
    private final G2Codecs json; private final URI base; private final String token;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    public ApprovalResources(G2Codecs json,Environment env) {
        this.json=json; base=URI.create(env.getRequiredProperty("G2_G4_BASE_URL")); token=env.getRequiredProperty("G4_SERVICE_G2_TOKEN");
        if(base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||base.getHost()==null
            ||!(base.getPath().isEmpty()||base.getPath().equals("/"))||token.length()<32||token.length()>256
            ||!(base.getScheme().equals("https")||(base.getScheme().equals("http")&&env.getProperty("G2_ALLOW_INTERNAL_HTTP",Boolean.class,false))))
            throw new IllegalStateException("G2 resource connection configuration invalid");
    }
    public record Reply(int status,JsonNode body) { public JsonNode data(){return body.path("data");} }
    public Reply call(String method,String path,Object body,String session) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("G2 network call inside a database transaction");
        try {
            var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(8)).header("Authorization","Bearer "+token).header("Accept","application/json");
            if(session!=null) request.header("X-Actor-Session",session);
            request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.json(body))).header("Content-Type","application/json");
            var response=client.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                byte[] bytes=stream.readNBytes(2_000_001); if(bytes.length>2_000_000) throw new IllegalArgumentException();
                JsonNode tree=json.read(new String(bytes,StandardCharsets.UTF_8),JsonNode.class);
                return new Reply(response.statusCode(),tree);
            }
        } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch(java.io.IOException|RuntimeException failure) { throw unavailable(); }
    }
    public record Metadata(UUID id,String code,String name,int capacity,Instant checkedAt,Instant validUntil) {}
    public Metadata metadata(ApprovalAccess.Context actor,UUID room,Instant start,Instant end) {
        String query="?actorUserId="+actor.principal().userId()+"&purpose=APPLICATION&start="+encode(ApprovalWire.time(start))+"&end="+encode(ApprovalWire.time(end));
        var response=call("GET","/internal/rooms/"+room+query,null,actor.session());
        if(response.status()!=200) {
            if(Set.of(403,404,409,422).contains(response.status()))throw new ApprovalFailure(response.status(),switch(response.status()){case 403->"FORBIDDEN";case 404->"NOT_FOUND";case 409->"STATE_CONFLICT";default->"TIME_RULE_VIOLATION";},"房间资格或开放条件不满足");
            throw unavailable();
        }
        var data=response.data(); var facts=data.path("room");
        if(!room.toString().equals(facts.path("id").asString(""))||!facts.path("enabled").asBoolean(false)||!data.path("intervalOpen").asBoolean(false))
            throw new ApprovalFailure(422,"TIME_RULE_VIOLATION","房间未启用或开放时间未覆盖申请时段");
        Instant checked=parse(data.path("checkedAt").asString(""));
        if(checked.isAfter(Instant.now().plusSeconds(1))||!Instant.now().isBefore(checked.plusSeconds(5)))throw unavailable();
        return new Metadata(room,facts.path("code").asString(""),facts.path("name").asString(""),facts.path("capacity").asInt(0),checked,checked.plusSeconds(5));
    }
    public Map<UUID,ApprovalApplication.ClaimCheck> claims(List<ApprovalApplication> applications) {
        var result=new HashMap<UUID,ApprovalApplication.ClaimCheck>();
        for(int offset=0;offset<applications.size();offset+=100) {
            var batch=applications.subList(offset,Math.min(offset+100,applications.size()));
            try {
                var response=call("POST","/internal/claims/query",Map.of("sourceType","M2","sourceIds",batch.stream().map(ApprovalApplication::id).toList()),null);
                if(response.status()!=200||!response.data().path("items").isArray()||response.data().path("items").size()!=batch.size()) throw unavailable();
                Instant checked=parse(response.data().path("asOf").asString(""));
                if(checked.isAfter(Instant.now().plusSeconds(1))||!Instant.now().isBefore(checked.plusSeconds(5)))throw unavailable();
                var temporary=new HashMap<UUID,ApprovalApplication.ClaimCheck>();
                for(int i=0;i<batch.size();i++) {
                    var a=batch.get(i); var item=response.data().path("items").get(i);
                    if(!a.id().toString().equals(item.path("sourceId").asString(""))) throw unavailable();
                    var fact=item.path("result");
                    temporary.put(a.id(),fact.isNull()?new ApprovalApplication.ClaimCheck(ApprovalApplication.ClaimState.ABSENT,null,null,null,checked,true,null,null):check(a.id(),fact,checked));
                }
                result.putAll(temporary);
            } catch(RuntimeException unavailable) {
                for(var app:batch) { var old=app.claim(); result.put(app.id(),new ApprovalApplication.ClaimCheck(old.state(),old.claimId(),old.effectiveApprovedAt(),old.effectiveAt(),old.checkedAt(),false,"资源事实暂不可核验",old.sourceVersion())); }
            }
        }
        return result;
    }
    public static ApprovalApplication.ClaimCheck check(UUID source,JsonNode fact,Instant checked) {
        try {
            if(!"WHOLE".equals(fact.path("source").path("type").asString(""))||!source.toString().equals(fact.path("source").path("id").asString(""))) throw new IllegalArgumentException();
            var state=ApprovalApplication.ClaimState.valueOf(fact.path("state").asString(""));
            String version=fact.path("resultVersion").asString(""); ApprovalWire.version(version);
            UUID claim=fact.path("claimId").isNull()?null:UUID.fromString(fact.path("claimId").asString(""));
            Instant approved=nullableTime(fact.path("effectiveApprovedAt")),effective=nullableTime(fact.path("effectiveAt"));
            if(state!=ApprovalApplication.ClaimState.ABSENT&&(claim==null||effective==null)) throw new IllegalArgumentException();
            if(state==ApprovalApplication.ClaimState.ACTIVE&&approved==null) throw new IllegalArgumentException();
            return new ApprovalApplication.ClaimCheck(state,claim,approved,effective,checked,true,fact.path("reason").isNull()?null:fact.path("reason").asString(""),version);
        } catch(RuntimeException bad) { throw unavailable(); }
    }
    public static Map<String,Object> snapshot(ApprovalApplication a) {
        return ApprovalWire.map("applicantId",a.applicantId(),"start",snapshotTime(a.start()),"end",snapshotTime(a.end()),"deadline",snapshotTime(a.deadline()),
            "attendeeCount",a.attendeeCount(),"purpose",a.purpose(),"configVersion",a.configVersion());
    }
    private static String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    private static Instant nullableTime(JsonNode value){return value.isNull()?null:parse(value.asString(""));}
    public static Instant parse(String value){try{return OffsetDateTime.parse(value).toInstant();}catch(RuntimeException bad){throw unavailable();}}
    // Preserve exact already accepted snapshots during retries/upgrades; public views still normalize to milliseconds.
    private static String snapshotTime(Instant time){return java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atOffset(ZoneOffset.ofHours(8)));}
    public static ApprovalFailure unavailable(){return new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","无法核实资源事实，请查询原操作后重试");}
}
