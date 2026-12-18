package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.application.*;
import java.util.stream.Stream;
import java.util.function.Function;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import static cn.edu.campus.reservation.g1.http.ReservationHttp.*;

import cn.edu.campus.security.G5IntrospectionClient;
import cn.edu.campus.security.AuthFailure;
import org.springframework.core.env.Environment;
import java.net.URI;
import tools.jackson.databind.ObjectMapper;

@RestController @Profile("!shell")
class OperationController {
    private final ReservationOperations operations;
    private final ResourceOperations resources;
    private final ReservationWrites writes;
    private final IdentityGateway identity;
    private final ObjectMapper json;
    private final G5IntrospectionClient client;
    private final TransactionTemplate snapshot;
    private static final String READ="operation:read";
    private static final String RECOVER="operation:recover";
    OperationController(ReservationOperations operations,ResourceOperations resources,ReservationWrites writes,
            IdentityGateway identity,ObjectMapper json,Environment env,org.springframework.transaction.PlatformTransactionManager tx){
        snapshot=new TransactionTemplate(tx);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.operations=operations;this.resources=resources;this.writes=writes;this.identity=identity;this.json=json;
        client=new G5IntrospectionClient(URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082")),
            env.getProperty("G5_AUTH_ALLOW_HTTP",Boolean.class,false),group->env.getProperty("G5_SERVICE_"+group+"_TOKEN"));
    }

    private Map<String,Object> find(UUID id){
        try{return operations.get(id);}
        catch(ReservationException e){
            if(e.status()!=404)throw e;
            return resources.get(id).orElseThrow(ReservationHttp::missing);
        }
    }
    private IdentityGateway.Permit require(CampusPrincipal p,String token,String action,Map<String,Object> row){
        UUID room=(UUID)row.get("roomId");
        var permit=identity.allowed(p,token,action,Collections.singletonList(room)).get(room);
        // Recovery is checked only after READ, so the operation is already visible.
        if(permit==null)throw RECOVER.equals(action)?denied():missing();
        return permit;
    }

    @GetMapping("/api/m1/operations/{id}")
    Object detail(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,HttpServletRequest r){
        query(r);
        var record=find(id(id));
        auditRoom(r,(UUID)record.get("roomId"));
        if(!p.userId().equals(record.get("actorId")))require(p,identity.session(r),READ,record);
        if(has(p,READ)&&has(p,RECOVER)&&recoverable(record)){
            var room=(UUID)record.get("roomId");
            var targets=Collections.singletonList(room);
            if(identity.allowed(p,identity.session(r),READ,targets).containsKey(room)&&
               identity.allowed(p,identity.session(r),RECOVER,targets).containsKey(room))record.put("allowedActions",List.of(RECOVER));
        }
        return ok(r,record);
    }

    @GetMapping("/internal/outbox-references/{id}")
    Object reference(@PathVariable String id,HttpServletRequest r){
        var q=query(r,"ownerGroup","actorUserId");
        var sessions=Collections.list(r.getHeaders("X-Actor-Session"));
        if(sessions.size()!=1)throw denied();
        CampusPrincipal p;
        try{p=client.authenticate("G1",sessions.getFirst(),"GET",null);}
        catch(AuthFailure e){throw new ReservationException(e.status(),e.code());}
        if(!id(q.get("actorUserId")).equals(p.userId())||p.mustChangePassword())throw denied();
        String group=one(text(q.get("ownerGroup"),2),"G1","G4");
        var row="G1".equals(group)?operations.outbox(id(id)):resources.outbox(id(id)).stream().findFirst().orElseThrow(ReservationHttp::missing);
        require(p,sessions.getFirst(),READ,row);
        return ok(r,row);
    }

    @PostMapping("/api/m1/admin/operations/{id}/retry")
    Object retry(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r){
        query(r);fields(body,"expectedVersion","reason");
        String reason=field(body,"reason",1000);
        var target=id(id);
        var row=find(target);
        auditRoom(r,(UUID)row.get("roomId"));
        long version=version(body);
        var token=identity.session(r);
        var requestKey=key(r);
        var traceId=trace(r);
        for(int attempt=0;attempt<2;attempt++){
            var read=require(p,token,READ,row);
            var recover=require(p,token,RECOVER,row);
            if(!"G1".equals(row.get("ownerGroup")))throw new ReservationException(409,"STATE_CONFLICT");
            try{
                return result(writes.local(p.userId(),"/api/m1/admin/operations/"+id+"/retry",requestKey,
                    writes.digest(List.of(version,reason)),traceId,200,()->{
                        var updated=operations.retry(target,version,reason,p.userId(),traceId);
                        var room=(UUID)updated.get("roomId");
                        var now=Instant.now();
                        read.verify(room,now);
                        recover.verify(room,now);
                        return updated;
                    },null));
            }catch(IdentityGateway.Expired expired){
                if(attempt==1)throw unavailable();
            }
        }
        throw unavailable();
    }

    private static boolean recoverable(Map<String,Object> row){
        return "G1".equals(row.get("ownerGroup"))&&Set.of("BLOCKED","RETRY_WAIT").contains(row.get("status"));
    }
    @GetMapping({"/api/m1/admin/operations","/api/m1/admin/metrics"})
    Object list(@AuthenticationPrincipal CampusPrincipal p,HttpServletRequest r){
        return identity.scan(p,r,actor -> scan(actor,r));
    }
    private Object scan(CampusPrincipal p,HttpServletRequest r){
        if(!has(p,READ))throw denied();
        boolean metrics=r.getRequestURI().endsWith("/metrics");
        var q=metrics?query(r,"roomId"):query(r,"page","pageSize","status","needsAttention","createdFrom","createdTo",
            "sourceType","sourceId","roomId","ownerGroup","category");
        UUID room=room(q);
        if(room!=null)identity.require(p,r,READ,room,false);
        String token=identity.session(r);
        // Close the discovery cursors and transaction before calling G5. Keep room IDs, never history rows.
        // Only the second snapshot supplies page data, totals, metrics and asOf.
        for(int attempt=0;attempt<2;attempt++){
            Set<UUID> candidates=new LinkedHashSet<>();
            evaluate(metrics,q,room,ids->{candidates.addAll(ids);return Collections.emptySet();},new ArrayList<>());
            Set<UUID> readable=new HashSet<>();
            var ids=new ArrayList<>(candidates);
            for(int i=0;i<ids.size();i+=100)
                readable.addAll(identity.allowed(p,token,READ,ids.subList(i,Math.min(i+100,ids.size()))).keySet());
            var items=new ArrayList<Map<String,Object>>();
            try{
                Object data=evaluate(metrics,q,room,targets->{
                    if(!candidates.containsAll(targets))throw new NewTarget();
                    return readable;
                },items);
                if(!metrics&&has(p,RECOVER)){
                    var targets=items.stream().filter(OperationController::recoverable).map(row->(UUID)row.get("roomId")).toList();
                    var recover=identity.allowed(p,token,RECOVER,targets);
                    for(var item:items)if(recoverable(item)&&recover.containsKey(item.get("roomId")))item.put("allowedActions",List.of(RECOVER));
                }
                return ok(r,data);
            }catch(NewTarget changed){if(attempt==1)throw unavailable();}
        }
        throw unavailable();
    }

    private static class NewTarget extends RuntimeException {}

    private Object evaluate(boolean metrics,Map<String,String> q,UUID room,
            Function<Set<UUID>,Set<UUID>> allowed,List<Map<String,Object>> items){
        return snapshot.execute(tx->{
            Instant at=operations.asOf();
            if(metrics)return metrics(room,allowed,at);
            return operationsPage(q,room,allowed,at,items);
        });
    }

    private Object operationsPage(Map<String,String> q,UUID room,
            Function<Set<UUID>,Set<UUID>> allowed,Instant at,List<Map<String,Object>> items){
        Instant from=q.containsKey("createdFrom")?time(q.get("createdFrom")):at.minus(Duration.ofDays(7));
        Instant to=q.containsKey("createdTo")?time(q.get("createdTo")):at;
        if(q.containsKey("createdFrom")!=q.containsKey("createdTo")||!from.isBefore(to)||to.isAfter(from.plus(Duration.ofDays(31))))throw invalid();
        if(q.containsKey("status"))one(q.get("status"),"PENDING","RUNNING","RETRY_WAIT","SUCCEEDED","BLOCKED");
        if(q.containsKey("category"))one(q.get("category"),"RESOURCE","NOTIFICATION_ROUTE","OTHER");
        if(q.containsKey("needsAttention"))one(q.get("needsAttention"),"true","false");
        if(q.containsKey("ownerGroup"))one(q.get("ownerGroup"),"G1","G4");
        if(q.containsKey("sourceType"))one(q.get("sourceType"),"PERSONAL","WHOLE","REPAIR","ADMIN","ACCOUNT","CONFIG","SYSTEM");
        if(q.containsKey("sourceId"))id(q.get("sourceId"));
        var pg=page(q);
        long total=0;
        String owner=q.get("ownerGroup");
        try(var left="G4".equals(owner)?Stream.<Map<String,Object>>empty():operations.scan(from,to,room);
            var right="G1".equals(owner)?Stream.<Map<String,Object>>empty():resources.scan(from,to,room)){
            var g1=new Cursor(left.filter(row->matches(row,q)).iterator(),room,allowed);
            var g4=new Cursor(right.filter(row->matches(row,q)).iterator(),room,allowed);
            var a=g1.next();
            var b=g4.next();
            while(a!=null||b!=null){
                boolean first=b==null||a!=null&&ORDER.compare(a,b)<=0;
                if(total++>=pg.offset()&&items.size()<pg.pageSize())items.add(first?a:b);
                if(first)a=g1.next();else b=g4.next();
            }
        }
        return paged(PageResult.of(items,pg,total),at);
    }

    private boolean matches(Map<String,Object> row,Map<String,String> q){
        for(String key:List.of("category","needsAttention","status"))
            if(q.containsKey(key)&&!q.get(key).equals(row.get(key).toString()))return false;
        if(!q.containsKey("sourceId")&&!q.containsKey("sourceType"))return true;
        var source=json.valueToTree(row.get("source"));
        return (!q.containsKey("sourceId")||q.get("sourceId").equals(source.path("id").asString()))&&
               (!q.containsKey("sourceType")||q.get("sourceType").equals(source.path("type").asString()));
    }

    private static final Comparator<Map<String,Object>> ORDER=Comparator
            .comparing((Map<String,Object> row)->(Instant)row.get("createdAt")).reversed()
            .thenComparing(row->row.get("id").toString());

    private static final class Cursor {
        private final Iterator<Map<String,Object>> source;
        private final UUID room;
        private final Function<Set<UUID>,Set<UUID>> allowed;
        private final Deque<Map<String,Object>> batch=new ArrayDeque<>();

        Cursor(Iterator<Map<String,Object>> source,UUID room,Function<Set<UUID>,Set<UUID>> allowed){
            this.source=source;this.room=room;this.allowed=allowed;
        }

        Map<String,Object> next(){
            while(batch.isEmpty()&&source.hasNext()){
                var targets=new LinkedHashSet<UUID>();
                while(batch.size()<100&&source.hasNext()){
                    var row=source.next();
                    batch.add(row);
                    targets.add((UUID)row.get("roomId"));
                }
                restrictToRoom(targets,room);
                var visible=allowed.apply(targets);
                batch.removeIf(row->!visible.contains(row.get("roomId")));
            }
            return batch.poll();
        }
    }

    // A null target denotes SYSTEM. A room filter must exclude it before G5 authorization.
    static void restrictToRoom(Set<UUID> targets,UUID room){
        if(room!=null)targets.removeIf(id -> !room.equals(id));
    }

    record Pending(String kind,UUID id,Instant since,String detailUrl){}
    record Metrics(Instant asOf,Map<String,Object> operations,Object notifications){}
    static Long age(Instant now,Instant since){return since==null?null:Math.max(0,Duration.between(since,now).getSeconds());}
    private static final Comparator<Pending> OLDEST=Comparator.comparing(Pending::since)
            .thenComparing(Pending::kind).thenComparing(k->k.id().toString());

    private Metrics metrics(UUID room,Function<Set<UUID>,Set<UUID>> allowed,Instant at){
        int pending=0,attention=0,outbox=0;
        Instant earliest=null;
        Pending ref=null;
        try(var g1=operations.scan(null,null,room);var g4=resources.scan(null,null,room);
            var o1=operations.undelivered(room);var o4=resources.undelivered(room)){
            for(var rows:List.of(g1,g4,o1,o4)){
                var cursor=new Cursor(rows.iterator(),room,allowed);
                for(var row=cursor.next();row!=null;row=cursor.next()){
                    UUID id=(UUID)row.get("id");
                    Pending candidate;
                    if(row.containsKey("occurredAt")){
                        outbox++;
                        Instant since=(Instant)row.get("occurredAt");
                        if(earliest==null||since.isBefore(earliest))earliest=since;
                        candidate=new Pending("OUTBOX",id,since,"/api/m3/admin/outbox-references/"+id+"?module=m1&ownerGroup="+row.get("ownerGroup"));
                    }else{
                        pending++;
                        if(Boolean.TRUE.equals(row.get("needsAttention")))attention++;
                        candidate=new Pending("OPERATION",id,(Instant)row.get("acceptedAt"),(String)row.get("statusUrl"));
                    }
                    if(ref==null||OLDEST.compare(candidate,ref)<0)ref=candidate;
                }
            }
        }
        Map<String,Object> counts=new LinkedHashMap<>();
        counts.put("pendingCount",pending);counts.put("attentionCount",attention);counts.put("outboxCount",outbox);
        counts.put("oldestOutboxAgeSeconds",age(at,earliest));
        counts.put("oldestPendingAgeSeconds",ref==null?null:age(at,ref.since()));
        counts.put("oldestPendingRef",ref);
        return new Metrics(at,counts,null);
    }
}
