package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.G2Enabled;
import cn.edu.campus.approval.g2.domain.ApprovalApplication;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import cn.edu.campus.approval.g2.persistence.ApprovalStore;
import cn.edu.campus.approval.g5.api.AuthorizationPort;
import cn.edu.campus.approval.g5.api.Principal;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/** Uses G5-L06 for room/SYSTEM decisions, never interprets role names or reads G5 tables. */
@Component
@G2Enabled
public class ApprovalAccess {
    private final AuthorizationPort authorization;
    private final ApprovalStore store;
    public ApprovalAccess(AuthorizationPort authorization,ApprovalStore store) { this.authorization=authorization; this.store=store; }
    public record Context(Principal principal,String session,UUID trace) {
        @Override public String toString(){return "ApprovalContext[actor="+principal.userId()+",trace="+trace+"]";}
    }
    public record Target(UUID roomId,String action) { }
    public record Prepared(Map<Target,Boolean> decisions,Instant validUntil) {
        public Prepared { decisions=Map.copyOf(decisions); }
        public boolean allows(UUID room,String action) { return decisions.getOrDefault(new Target(room,action),false); }
        public void fresh(Instant lockedNow) {
            if(!lockedNow.isBefore(validUntil)) throw new ApprovalFailure(503,"AUTH_UNAVAILABLE","当前授权事实已过期，请重新核验");
        }
    }
    public Prepared prepare(Context actor,Collection<UUID> rooms,Collection<String> actions) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("G5 authorization may call G4 and must precede a G2 transaction");
        var targets=new ArrayList<Target>();
        for(UUID room:new LinkedHashSet<>(rooms)) for(String action:new LinkedHashSet<>(actions)) targets.add(new Target(room,action));
        var answer=new HashMap<Target,Boolean>();
        Instant until=Instant.MAX;
        for(int offset=0;offset<targets.size();offset+=100) {
            var batchTargets=targets.subList(offset,Math.min(offset+100,targets.size()));
            var requests=new ArrayList<Map<String,Object>>();
            var expected=new LinkedHashMap<UUID,Target>();
            for(var target:batchTargets) {
                UUID id=UUID.randomUUID(); expected.put(id,target);
                Map<String,Object> scope=target.roomId()==null?Map.of("kind","SYSTEM"):Map.of("kind","ROOM","roomId",target.roomId().toString());
                requests.add(Map.of("checkId",id.toString(),"action",target.action(),"target",scope));
            }
            var principal=actor.principal();
            var result=authorization.check(actor.session(),Map.of("actorUserId",principal.userId().toString(),
                    "accountVersion",principal.accountVersion(),"permissionVersion",principal.permissionVersion(),"checks",requests),actor.trace());
            if(!principal.userId().equals(result.actorId())||!principal.accountVersion().equals(result.accountVersion())
                    ||!principal.permissionVersion().equals(result.permissionVersion())||result.items().size()!=expected.size()) unavailable();
            Instant checked=parse(result.checkedAt()),valid=parse(result.validUntil());
            if(!checked.isBefore(valid)||valid.isAfter(checked.plusSeconds(5))||checked.isAfter(Instant.now().plusSeconds(1))) unavailable();
            if(valid.isBefore(until)) until=valid;
            var seen=new HashSet<UUID>();
            for(var decision:result.items()) {
                Target target=expected.get(decision.checkId());
                if(target==null||!seen.add(decision.checkId())||!target.action().equals(decision.action())) unavailable();
                var actual=decision.target();
                if(target.roomId()==null) {
                    if(!Map.of("kind","SYSTEM").equals(actual)) unavailable();
                } else if(!"ROOM".equals(actual.get("kind"))||!target.roomId().toString().equals(Objects.toString(actual.get("roomId"),""))) unavailable();
                answer.put(target,decision.allowed());
            }
        }
        if(targets.isEmpty()) until=store.now().plusSeconds(5);
        var result=new Prepared(answer,until); result.fresh(store.now()); return result;
    }
    public void require(Prepared access,UUID room,String action) {
        if(!access.allows(room,action)) throw new ApprovalFailure(403,"FORBIDDEN","没有该对象范围的操作权限");
    }
    public boolean ownsRead(Context context,ApprovalApplication application) {
        return application.applicantId().equals(context.principal().userId())&&has(context.principal(),"application:read-own");
    }
    public static boolean has(Principal principal,String action) {
        return principal.grants().stream().anyMatch(grant->grant.action().equals(action));
    }
    public static void requireAction(Principal principal,String action) {
        if(!has(principal,action)) throw new ApprovalFailure(403,"FORBIDDEN","没有所需业务动作权限");
    }
    public void requireRead(Context actor,ApprovalApplication application,Prepared prepared) {
        if(ownsRead(actor,application)) return;
        if(prepared!=null&&(prepared.allows(application.roomId(),"application:read")
                ||prepared.allows(application.roomId(),"approval:level1")||prepared.allows(application.roomId(),"approval:level2"))) return;
        throw new ApprovalFailure(404,"NOT_FOUND","申请不存在或不可见");
    }
    private static Instant parse(String value) {
        try { return OffsetDateTime.parse(value).toInstant(); }
        catch(RuntimeException bad) { throw new ApprovalFailure(503,"AUTH_UNAVAILABLE","授权时间事实无效"); }
    }
    private static void unavailable() { throw new ApprovalFailure(503,"AUTH_UNAVAILABLE","授权事实响应不完整或不匹配"); }
}
