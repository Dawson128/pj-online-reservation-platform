package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.*;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.persistence.WorkStore;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.Cookie;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.time.Instant;
import java.util.*;
import static cn.edu.campus.maintenance.g3.api.WorkWire.*;

@Service
@G3Enabled
public class WorkOperations implements OperationReadPort, OperationRecoveryPort {
    private final WorkStore store;
    private final WorkAccess access;
    private final G3Codecs json;
    public WorkOperations(WorkStore store, WorkAccess access, G3Codecs json) {
        this.store=store; this.access=access; this.json=json;
    }
    @Override public Map<String,Object> get(CampusPrincipal principal, UUID id) {
        var found=store.operation(id);
        if(found.isEmpty()) {
            var item=store.outbox(id).orElseThrow(WorkFailure::missing);
            WorkAccess.requireAction(principal,"operation:read");
            var prepared=access.prepare(context(principal),List.of(item.roomId()),List.of("operation:read","operation:recover"));
            prepared.fresh(store.now());
            if(!prepared.allows(item.roomId(),"operation:read")) throw WorkFailure.missing();
            return outboxView(item,prepared);
        }
        var operation=found.orElseThrow();
        boolean owner=principal.userId().equals(operation.actorId());
        if(!owner) {
            WorkAccess.requireAction(principal, "operation:read");
            var prepared=access.prepare(context(principal), List.of(operation.roomId()), List.of("operation:read"));
            if(!prepared.allows(operation.roomId(),"operation:read")) throw WorkFailure.missing();
        }
        return view(operation, principal);
    }
    @Override public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
        var prepared=prepareList(principal,query);
        return store.snapshot(()->prepared.apply(query));
    }
    @Override public java.util.function.Function<Map<String,String>,Map<String,Object>> prepareList(CampusPrincipal principal,Map<String,String> query) {
        WorkAccess.requireAction(principal,"operation:read");
        UUID room=query.containsKey("roomId")?uuid(query.get("roomId"),"roomId"):null;
        var targets=room==null?store.roomIds():List.of(room);
        var prepared=access.prepare(context(principal),targets,List.of("operation:read","operation:recover"));
        var allowed=new LinkedHashSet<UUID>();
        for(UUID id:targets) if(prepared.allows(id,"operation:read")) allowed.add(id);
        if(room!=null && allowed.isEmpty()) throw WorkFailure.forbidden();
        return filters->listPrepared(principal,filters,allowed,prepared);
    }
    private Map<String,Object> listPrepared(CampusPrincipal principal,Map<String,String> query,Set<UUID> allowed,WorkAccess.Prepared prepared) {
        prepared.fresh(store.now());
        WorkAccess.requireAction(principal, "operation:read");
        int page=query.containsKey("page")?WorkService.queryInteger(query.get("page"),"page",1,1_000_000):1;
        int size=query.containsKey("pageSize")?WorkService.queryInteger(query.get("pageSize"),"pageSize",1,100):20;
        UUID room=query.containsKey("roomId")?uuid(query.get("roomId"),"roomId"):null;
        String owner=query.get("ownerGroup");
        if(owner!=null && !Set.of("G3","G6").contains(owner)) throw WorkFailure.invalid("ownerGroup","ownerGroup不在本服务内");
        if("G6".equals(owner)) return map("items", List.of(), "page", page, "pageSize", size, "total", 0, "asOf", time(store.now()));
        Boolean attention=query.containsKey("needsAttention")?Boolean.valueOf(query.get("needsAttention")):null;
        var all=new ArrayList<Map<String,Object>>();
        for(var item:store.operations(allowed,query.get("status"),attention,null,null,query.get("sourceType"),
                query.containsKey("sourceId")?uuid(query.get("sourceId"),"sourceId"):null,room))
            all.add(project(item,json,recoveryActions(prepared,item.roomId(),item.status())));
        Instant now=store.now();
        for(var item:store.outboxes(allowed)) all.add(outboxView(item,prepared,now));
        all.removeIf(item->!matches(item,query));
        all.sort(Comparator.comparing((Map<String,Object> item)->String.valueOf(item.get("createdAt"))).reversed().thenComparing(item->String.valueOf(item.get("id"))));
        int from=(int)Math.min(all.size(),(long)(page-1)*size);
        return map("items",all.subList(from,Math.min(all.size(),from+size)),"page",page,"pageSize",size,"total",all.size(),"asOf",time(store.snapshotTime()));
    }
    private boolean matches(Map<String,Object> item,Map<String,String> query) {
        for(String field:List.of("status","category","roomId","needsAttention"))
            if(query.containsKey(field) && !query.get(field).equals(String.valueOf(item.get(field)))) return false;
        var source=(Map<?,?>)item.get("source");
        if(query.containsKey("sourceType") && !query.get("sourceType").equals(String.valueOf(source.get("type")))) return false;
        if(query.containsKey("sourceId") && !query.get("sourceId").equals(String.valueOf(source.get("id")))) return false;
        Instant created=WorkAccess.parse(String.valueOf(item.get("createdAt")));
        if(query.containsKey("createdFrom") && created.isBefore(WorkAccess.parse(query.get("createdFrom")))) return false;
        return !query.containsKey("createdTo") || created.isBefore(WorkAccess.parse(query.get("createdTo")));
    }
    private static List<String> recoveryActions(WorkAccess.Prepared prepared,UUID room,String status) {
        return prepared.allows(room,"operation:read") && prepared.allows(room,"operation:recover") && Set.of("BLOCKED","RETRY_WAIT").contains(status)
                ?List.of("operation:recover"):List.of();
    }
    private Map<String,Object> outboxView(WorkStore.Outbox item,WorkAccess.Prepared prepared) { return outboxView(item,prepared,store.now()); }
    private Map<String,Object> outboxView(WorkStore.Outbox item,WorkAccess.Prepared prepared,Instant now) {
        var envelope=json.tree(json.read(item.envelope(),Object.class));
        String status="DELIVERED".equals(item.status())?"SUCCEEDED":item.status();
        Object source=json.read(json.json(envelope.path("aggregate")),Object.class);
        boolean attention=outboxAttention(item,now);
        return map("id",item.id(),"version",Long.toString(item.version()),"createdAt",time(item.occurredAt()),"updatedAt",time(item.updatedAt()),
                "ownerGroup","G3","source",source,"roomId",item.roomId(),"scopeKind","ROOM","category","OTHER","eventId",null,
                "actorId",envelope.path("actorId").isNull()?null:envelope.path("actorId").asString(),"operationId",item.id(),"status",status,"phase","NONE",
                "acceptedAt",time(item.occurredAt()),"attemptCount",item.attempts(),"nextRetryAt",time(item.nextRetryAt()),
                "error",item.error()==null?null:json.read(item.error(),Object.class),"needsAttention",attention,
                "result",item.acceptedAt()==null?null:map("outcome","APPLIED","record",source,"resultVersion",envelope.path("aggregateVersion").asString(),"effectiveAt",time(item.acceptedAt())),
                "statusUrl","/api/m3/operations/"+item.id(),"allowedActions",recoveryActions(prepared,item.roomId(),status));
    }
    private static boolean outboxAttention(WorkStore.Outbox item,Instant now) {
        return !"DELIVERED".equals(item.status()) && ("BLOCKED".equals(item.status()) || !now.isBefore(item.occurredAt().plusSeconds(300)));
    }
    @Override public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) {
        Instant now=store.now();
        if(!WorkAccess.has(principal, "operation:read"))
            return map("asOf", time(now), "operations", null, "notifications", null);
        var rooms=authorizedRooms(principal,roomId);
        var items=store.operations(rooms,null,null,null,null,null,null,roomId);
        int pending=0, attention=0;
        WorkStore.Operation oldest=null;
        for(var item:items) {
            if(Set.of("PENDING","RUNNING","RETRY_WAIT","BLOCKED").contains(item.status())) {
                pending++;
                if(oldest==null || item.acceptedAt().isBefore(oldest.acceptedAt())) oldest=item;
            }
            if(item.needsAttention()) attention++;
        }
        var outbox=store.pendingOutbox(rooms);
        pending+=outbox.size();
        for(var item:outbox) if(outboxAttention(item,now)) attention++;
        Instant oldestAt=oldest==null?null:oldest.acceptedAt();
        UUID oldestId=oldest==null?null:oldest.id();
        if(!outbox.isEmpty() && (oldestAt==null || outbox.getFirst().occurredAt().isBefore(oldestAt))) {
            oldestAt=outbox.getFirst().occurredAt();oldestId=outbox.getFirst().id();
        }
        return map("asOf",time(now),"operations",map("pendingCount",pending,"attentionCount",attention,
                "outboxCount",outbox.size(),"oldestOutboxAgeSeconds",outbox.isEmpty()?null:Math.max(0,now.getEpochSecond()-outbox.getFirst().occurredAt().getEpochSecond()),
                "oldestPendingAgeSeconds",oldestAt==null?null:Math.max(0,now.getEpochSecond()-oldestAt.getEpochSecond()),
                "oldestPendingRef",oldestId==null?null:map("kind","OPERATION","id",oldestId,"since",time(oldestAt),
                    "detailUrl","/api/m3/operations/"+oldestId)),"notifications",null);
    }
    private Set<UUID> authorizedRooms(CampusPrincipal principal, UUID room) {
        var rooms=new LinkedHashSet<>(store.roomIds());
        if(room!=null) rooms=new LinkedHashSet<>(Set.of(room));
        var prepared=access.prepare(context(principal),rooms,List.of("operation:read"));
        prepared.fresh(store.now());
        var allowed=new LinkedHashSet<UUID>();
        for(UUID id:rooms) if(prepared.allows(id,"operation:read")) allowed.add(id);
        if(room!=null && allowed.isEmpty()) throw WorkFailure.forbidden();
        return allowed;
    }
    @Override public Map<String,Object> retry(CampusPrincipal principal,UUID id,Map<String,Object> body,UUID key) {
        fields(body,"expectedVersion","reason");
        long expected=version(body.get("expectedVersion"));String reason=text(body,"reason",1000);
        var resource=store.operation(id);
        var delivery=resource.isEmpty()?store.outbox(id):Optional.<WorkStore.Outbox>empty();
        if(resource.isEmpty() && delivery.isEmpty()) throw WorkFailure.missing();
        UUID room=resource.isPresent()?resource.get().roomId():delivery.orElseThrow().roomId();
        UUID order=resource.isPresent()?resource.get().workOrderId():UUID.fromString(json.tree(json.read(delivery.orElseThrow().envelope(),Object.class)).path("aggregate").path("id").asString());
        WorkAccess.requireAction(principal,"operation:read");WorkAccess.requireAction(principal,"operation:recover");
        var prepared=access.prepare(context(principal),List.of(room),List.of("operation:read","operation:recover"));
        if(!prepared.allows(room,"operation:read") || !prepared.allows(room,"operation:recover")) throw WorkFailure.forbidden();
        String path="/api/m3/admin/operations/"+id+"/retry",digest=json.digest(map("expectedVersion",Long.toString(expected),"reason",reason));
        return store.atomic(()->{
            store.serializeRequest(principal.userId(),"POST",path,key);
            prepared.fresh(store.now());
            var cached=store.cached(principal.userId(),"POST",path,key,store.now());
            if(cached.isPresent()) {
                sameDigest(cached.get().digest(),digest);
                return json.read(cached.get().response(),Map.class);
            }
            var intent=store.intent(principal.userId(),"POST",path,key);
            if(intent.isPresent()) {
                sameDigest(intent.get().digest(),digest);
                return current(id,prepared);
            }
            String previous;
            if(resource.isPresent()) {
                var locked=store.lockOperation(id);prepared.fresh(store.now());
                if(locked.version()!=expected) throw new WorkFailure(409,"VERSION_CONFLICT","操作版本已变化");
                requireRecoverable(locked.status());previous=locked.status();
                Instant now=store.now();
                store.updateOperation(id,locked.version()+1,"PENDING",locked.attemptCount(),now,null,null,locked.error(),locked.result(),locked.needsAttention(),now);
            } else {
                var locked=store.lockOutbox(id);prepared.fresh(store.now());
                if(locked.version()!=expected) throw new WorkFailure(409,"VERSION_CONFLICT","投递版本已变化");
                requireRecoverable("DELIVERED".equals(locked.status())?"SUCCEEDED":locked.status());
                previous=locked.status();store.retryOutbox(locked);
            }
            Instant now=store.now();var response=current(id,prepared);
            store.accepted(principal.userId(),"POST",path,key,digest,order,id,now);
            store.cache(principal.userId(),"POST",path,key,digest,200,response,now);
            UUID event=UUID.randomUUID(),trace=context(principal).trace();
            var audit=map("id",event,"producer","G3","source",map("type","REPAIR","id",order),"roomId",room,"scopeKind","ROOM",
                    "actorId",principal.userId(),"actorKind","USER","action","G3-P14c",
                    "before",List.of(map("name","status","value",previous)),"after",List.of(map("name","status","value","PENDING")),
                    "reason",reason,"result","SUCCESS","errorCode",null,"effectiveAt",time(now),"processedAt",time(now),"traceId",trace,"operationId",id);
            var workOrder=store.find(order).orElseThrow(WorkFailure::missing);
            store.insertEvent(event,"AuditRecorded",order,workOrder.version(),room,now,json.json(map("eventId",event,"eventType","AuditRecorded","schemaVersion",1,
                    "producer","G3","aggregate",map("type","REPAIR","id",order),"aggregateVersion",Long.toString(workOrder.version()),"roomId",room,
                    "occurredAt",time(now),"actorId",principal.userId(),"actorKind","USER","traceId",trace,"operationId",id,"audit",audit,"payload",Map.of())));
            return response;
        });
    }
    private void sameDigest(String actual,String expected) {
        if(!json.sameDigest(actual,expected)) throw new WorkFailure(409,"IDEMPOTENCY_CONFLICT","同一幂等键不能提交不同正文");
    }
    private Map<String,Object> current(UUID id,WorkAccess.Prepared prepared) {
        var resource=store.operation(id);
        return resource.isPresent()?project(resource.get(),json,recoveryActions(prepared,resource.get().roomId(),resource.get().status()))
                :outboxView(store.outbox(id).orElseThrow(WorkFailure::missing),prepared);
    }
    private Map<String,Object> view(WorkStore.Operation operation, CampusPrincipal principal) {
        var actions=new ArrayList<String>();
        // No network from response projection. The retry endpoint always checks fresh G5 scope.
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && WorkAccess.has(principal,"operation:recover") && Set.of("BLOCKED","RETRY_WAIT").contains(operation.status())) {
            var prepared=access.prepare(context(principal),List.of(operation.roomId()),List.of("operation:read","operation:recover"));
            prepared.fresh(store.now());
            if(prepared.allows(operation.roomId(),"operation:read") && prepared.allows(operation.roomId(),"operation:recover")) actions.add("operation:recover");
        }
        return project(operation,json,actions);
    }
    static Map<String,Object> project(WorkStore.Operation operation, G3Codecs json, List<String> actions) {
        return map("id", operation.id(), "version", Long.toString(operation.version()), "createdAt", time(operation.acceptedAt()),
                "updatedAt", time(operation.updatedAt()), "ownerGroup", "G3",
                "source", Map.of("type","REPAIR","id", operation.workOrderId()), "roomId", operation.roomId(),
                "scopeKind", "ROOM", "category", "RESOURCE", "eventId", null, "actorId", operation.actorId(),
                "operationId", operation.id(), "status", operation.status(), "phase", "SUCCEEDED".equals(operation.status())?"NONE":operation.phase(),
                "acceptedAt", time(operation.acceptedAt()), "attemptCount", operation.attemptCount(),
                "nextRetryAt", time(operation.nextRetryAt()),
                "error", operation.error()==null?null:json.read(operation.error(), Object.class),
                "needsAttention", operation.needsAttention(),
                "result", operation.result()==null?null:json.read(operation.result(), Object.class),
                "statusUrl", "/api/m3/operations/"+operation.id(), "allowedActions", actions);
    }
    static WorkAccess.Context context(CampusPrincipal principal) {
        var attributes=RequestContextHolder.getRequestAttributes();
        if(!(attributes instanceof ServletRequestAttributes servlet)) throw WorkFailure.forbidden();
        var request=servlet.getRequest();
        var headers=Collections.list(request.getHeaders("X-Actor-Session"));
        String session=headers.size()==1?headers.getFirst():null;
        if(session==null && request.getCookies()!=null) {
            session=Arrays.stream(request.getCookies()).filter(cookie->"PJ_SESSION".equals(cookie.getName()))
                    .map(Cookie::getValue).findFirst().orElse(null);
        }
        if(session==null || session.isBlank()) throw WorkFailure.forbidden();
        return new WorkAccess.Context(principal, session, UUID.randomUUID());
    }
    static void requireRecoverable(String status) {
        if(Set.of("SUCCEEDED","RUNNING").contains(status)) throw WorkFailure.conflict("已完成或正在执行的操作不能重排");
        if(!Set.of("BLOCKED","RETRY_WAIT").contains(status)) throw WorkFailure.conflict("当前操作状态不能恢复");
    }
}
