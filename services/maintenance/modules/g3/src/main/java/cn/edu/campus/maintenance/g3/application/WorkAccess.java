package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/** Uses G5-I10 for room decisions, never interprets role names or reads G5 tables. */
@Component
@G3Enabled
public class WorkAccess {
    private final WorkResources resources;
    public WorkAccess(WorkResources resources) { this.resources=resources; }
    public record Context(CampusPrincipal principal, String session, UUID trace, Prepared projection) {
        public Context(CampusPrincipal principal, String session, UUID trace) {
            this(principal, session, trace, new Prepared(Map.of(), Instant.MAX));
        }
        public Context withProjection(Prepared facts) { return new Context(principal, session, trace, facts); }
        @Override public String toString() { return "WorkContext[actor="+principal.userId()+",trace="+trace+"]"; }
    }
    public record Target(UUID roomId, String action) {}
    public record Prepared(Map<Target,Boolean> decisions, Instant validUntil) {
        public Prepared { decisions=Map.copyOf(decisions); }
        public boolean allows(UUID room, String action) { return decisions.getOrDefault(new Target(room, action), false); }
        public void fresh(Instant lockedNow) {
            if(!lockedNow.isBefore(validUntil)) throw new WorkFailure(503,"AUTH_UNAVAILABLE","当前授权事实已过期，请重新核验");
        }
    }
    public Prepared prepare(Context actor, Collection<UUID> rooms, Collection<String> actions) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("G5 authorization may call G4 and must precede a G3 transaction");
        var targets=new ArrayList<Target>();
        for(UUID room:new LinkedHashSet<>(rooms)) for(String action:new LinkedHashSet<>(actions)) targets.add(new Target(room, action));
        var answer=new HashMap<Target,Boolean>();
        Instant until=Instant.MAX;
        for(int offset=0; offset<targets.size(); offset+=100) {
            var batch=targets.subList(offset, Math.min(offset+100, targets.size()));
            var checks=new ArrayList<Map<String,Object>>();
            var expected=new LinkedHashMap<UUID,Target>();
            for(var target:batch) {
                UUID id=UUID.randomUUID(); expected.put(id, target);
                checks.add(Map.of("checkId",id.toString(),"action",target.action(),
                        "target",Map.of("kind","ROOM","roomId",target.roomId().toString())));
            }
            var principal=actor.principal();
            var result=resources.g5("POST","/internal/authorization/check", Map.of(
                    "actorUserId",principal.userId().toString(),"accountVersion",principal.accountVersion(),
                    "permissionVersion",principal.permissionVersion(),"checks",checks), actor.session());
            if(result.status()!=200) throw WorkFailure.unavailable();
            var data=result.data();
            if(!principal.userId().toString().equals(data.path("actorId").asString(""))
                    ||!principal.accountVersion().equals(data.path("accountVersion").asString(""))
                    ||!principal.permissionVersion().equals(data.path("permissionVersion").asString("")))
                throw new WorkFailure(503,"AUTH_UNAVAILABLE","授权版本已变化，请稍后重试");
            Instant checked=parse(data.path("checkedAt").asString());
            Instant expires=parse(data.path("validUntil").asString());
            if(checked.isAfter(Instant.now().plusSeconds(1)) || !expires.isAfter(checked)
                    || !expires.isAfter(Instant.now())||expires.isAfter(checked.plusSeconds(5))) throw WorkFailure.unavailable();
            until=expires.isBefore(until)?expires:until;
            for(var item:data.path("items")) {
                UUID checkId=UUID.fromString(item.path("checkId").asString());
                var target=expected.remove(checkId);
                if(target==null||!target.action().equals(item.path("action").asString())||!item.path("allowed").isBoolean())
                    throw WorkFailure.unavailable();
                if(!"ROOM".equals(item.path("target").path("kind").asString())
                        || !target.roomId().toString().equals(item.path("target").path("roomId").asString()))
                    throw WorkFailure.unavailable();
                answer.put(target, item.path("allowed").asBoolean());
            }
            if(!expected.isEmpty()) throw WorkFailure.unavailable();
        }
        return new Prepared(answer, until);
    }
    public static void requireAction(CampusPrincipal principal, String action) {
        if(principal.grants().stream().noneMatch(grant->action.equals(grant.action()))) throw WorkFailure.forbidden();
    }
    public static boolean has(CampusPrincipal principal, String action) {
        return principal.grants().stream().anyMatch(grant->action.equals(grant.action()));
    }
    static Instant parse(String value) {
        try { return OffsetDateTime.parse(value).toInstant(); }
        catch(RuntimeException bad) { throw new WorkFailure(503,"AUTH_UNAVAILABLE","授权时间事实无效"); }
    }
    public void require(Prepared prepared, UUID room, String action) {
        if(!prepared.allows(room, action)) throw WorkFailure.forbidden();
    }
}
