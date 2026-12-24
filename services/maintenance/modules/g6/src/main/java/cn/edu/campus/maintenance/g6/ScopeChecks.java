package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;
import java.util.function.*;

import static cn.edu.campus.maintenance.g6.G6Error.*;

/** G5-I10, without caching a decision or retaining the session outside the current call. */
final class ScopeChecks {
    private ScopeChecks(){}
    private static final String CHECKED_AT="g6.scopeCheckedAt";
    record CheckedAt(Instant first,Instant last){}
    record Actor(CampusPrincipal principal,String session,HttpServletRequest request){
        void checked(Instant at){
            var range=(CheckedAt)request.getAttribute(CHECKED_AT);
            request.setAttribute(CHECKED_AT,new CheckedAt(
                    range==null||at.isBefore(range.first)?at:range.first,
                    range==null||at.isAfter(range.last)?at:range.last));
        }
        boolean has(String action){return principal.grants().stream().anyMatch(g->action.equals(g.action()));}
    }
    static Actor actor(HttpServletRequest r){
        var p=(CampusPrincipal)r.getAttribute("campus.principal");
        if(p==null||r.getCookies()==null)throw forbidden();
        String session=Arrays.stream(r.getCookies()).filter(c->"PJ_SESSION".equals(c.getName()))
                .findFirst().orElseThrow(G6Error::forbidden).getValue();
        return new Actor(p,session,r);
    }
    static final class VersionChanged extends G6Error {
        VersionChanged(){super(503,"AUTH_UNAVAILABLE","授权版本已变化，请稍后重试");}
    }
    static <T> T scan(ServiceCalls calls,Actor original,Function<Actor,T> read){
        try{return read.apply(original);}
        catch(VersionChanged changed){
            original.request.removeAttribute(CHECKED_AT);
            var fresh=calls.refresh(original.session);
            if(!fresh.userId().equals(original.principal.userId())||fresh.mustChangePassword())throw forbidden();
            // A second version change propagates as 503, with no partial result.
            return read.apply(new Actor(fresh,original.session,original.request));
        }
    }
    static Map<UUID,Instant> allowed(ServiceCalls calls,Supplier<Instant> clock,HttpServletRequest r,String action,Set<UUID> rooms){
        return allowed(calls,clock,actor(r),action,rooms);
    }
    record Target(UUID room,String action) {}
    static Map<Target,Instant> allowedMany(ServiceCalls calls,Supplier<Instant> clock,Actor actor,List<String> actions,Set<UUID> rooms) {
        var expected=new HashMap<String,Target>();
        var checks=new ArrayList<Map<String,Object>>();
        for(UUID room:rooms) for(String action:actions) if(actor.has(action)) {
            String key=UUID.randomUUID().toString();expected.put(key,new Target(room,action));
            checks.add(Map.of("checkId",key,"action",action,"target",room==null?Map.of("kind","SYSTEM"):Map.of("kind","ROOM","roomId",room)));
        }
        if(checks.isEmpty()) return Map.of();
        if(checks.size()>100) throw invalid();
        var p=actor.principal;
        var data=calls.fetch("/internal/authorization/check",Map.of("actorUserId",p.userId(),"accountVersion",p.accountVersion(),
                "permissionVersion",p.permissionVersion(),"checks",checks),actor.session);
        try {
            if(!p.userId().toString().equals(data.path("actorId").asString())) throw unavailable();
            if(!p.accountVersion().equals(data.path("accountVersion").asString()) || !p.permissionVersion().equals(data.path("permissionVersion").asString())) throw new VersionChanged();
            Instant checked=Instant.parse(data.path("checkedAt").asString()),until=Instant.parse(data.path("validUntil").asString());
            if(checked.isAfter(clock.get().plusSeconds(1)) || !until.isAfter(checked) || !until.isAfter(clock.get()) || until.isAfter(checked.plusSeconds(5))) throw unavailable();
            var result=new HashMap<Target,Instant>();
            for(var item:data.path("items")) {
                var target=expected.remove(item.path("checkId").asString());
                if(target==null || !target.action.equals(item.path("action").asString()) || !item.path("allowed").isBoolean()) throw unavailable();
                var actual=item.path("target");
                if(target.room==null?!"SYSTEM".equals(actual.path("kind").asString()):
                        !"ROOM".equals(actual.path("kind").asString()) || !target.room.toString().equals(actual.path("roomId").asString())) throw unavailable();
                if(item.path("allowed").asBoolean()) result.put(target,until);
            }
            if(!expected.isEmpty()) throw unavailable();
            actor.checked(checked);
            return result;
        } catch(VersionChanged changed) { throw changed; }
        catch(RuntimeException failure) { throw unavailable(); }
    }
    static Map<UUID,Instant> allowed(ServiceCalls calls,Supplier<Instant> clock,Actor actor,String action,Set<UUID> rooms){
        var grants=new HashMap<UUID,Instant>();
        var p=actor.principal;
        if(rooms.size()>100)throw invalid();
        if(rooms.isEmpty()||!actor.has(action))return grants;
        var checks=new ArrayList<Map<String,Object>>();
        var targets=new HashMap<String,UUID>();
        for(UUID room:rooms){
            String key=UUID.randomUUID().toString();
            targets.put(key,room);
            checks.add(Map.of("checkId",key,"action",action,"target",room==null?Map.of("kind","SYSTEM"):Map.of("kind","ROOM","roomId",room)));
        }
        var data=calls.fetch("/internal/authorization/check",Map.of("actorUserId",p.userId(),"accountVersion",p.accountVersion(),
                "permissionVersion",p.permissionVersion(),"checks",checks),actor.session);
        try {
            if(!data.get("actorId").asString().equals(p.userId().toString()))throw unavailable();
            if(!data.get("accountVersion").asString().equals(p.accountVersion())
                    ||!data.get("permissionVersion").asString().equals(p.permissionVersion()))throw new VersionChanged();
            Instant expires=Instant.parse(data.get("validUntil").asString());
            Instant checked=Instant.parse(data.get("checkedAt").asString());
            if(!expires.isAfter(clock.get())||expires.isAfter(checked.plusSeconds(5)))throw unavailable();
            for(var item:data.get("items")){
                var key=item.get("checkId").asString();
                if(!targets.containsKey(key)||!item.get("action").asString().equals(action)||!item.get("allowed").isBoolean())throw unavailable();
                var room=targets.remove(key);
                var target=item.get("target");
                if(room==null?!"SYSTEM".equals(target.get("kind").asString()):
                        (!"ROOM".equals(target.get("kind").asString())||!room.toString().equals(target.get("roomId").asString())))throw unavailable();
                if(item.get("allowed").asBoolean())grants.put(room,expires);
            }
            if(!targets.isEmpty())throw unavailable();
            actor.checked(checked);
            return grants;
        }catch(VersionChanged changed){throw changed;}
        catch(RuntimeException ex){throw unavailable();}
    }
}
