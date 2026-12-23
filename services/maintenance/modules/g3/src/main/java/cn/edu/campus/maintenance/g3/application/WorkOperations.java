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
        var operation=store.operation(id).orElseThrow(WorkFailure::missing);
        boolean owner=principal.userId().equals(operation.actorId());
        if(!owner) {
            WorkAccess.requireAction(principal, "operation:read");
            var prepared=access.prepare(context(principal), List.of(operation.roomId()), List.of("operation:read"));
            if(!prepared.allows(operation.roomId(),"operation:read")) throw WorkFailure.missing();
        }
        return view(operation, principal);
    }
    @Override public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
        WorkAccess.requireAction(principal, "operation:read");
        int page=query.containsKey("page")?WorkService.queryInteger(query.get("page"),"page",1,1_000_000):1;
        int size=query.containsKey("pageSize")?WorkService.queryInteger(query.get("pageSize"),"pageSize",1,100):20;
        UUID room=query.containsKey("roomId")?uuid(query.get("roomId"),"roomId"):null;
        var rooms=new LinkedHashSet<>(store.operations(null,null,null,null,null,null,null,null).stream().map(WorkStore.Operation::roomId).toList());
        if(room!=null) rooms=new LinkedHashSet<>(Set.of(room));
        var prepared=access.prepare(context(principal), rooms, List.of("operation:read"));
        var allowed=new LinkedHashSet<UUID>();
        for(UUID id:rooms) if(prepared.allows(id,"operation:read")) allowed.add(id);
        if(room!=null && allowed.isEmpty()) throw WorkFailure.forbidden();
        String owner=query.get("ownerGroup");
        if(owner!=null && !Set.of("G3","G6").contains(owner)) throw WorkFailure.invalid("ownerGroup","ownerGroup不在本服务内");
        if("G6".equals(owner)) return map("items", List.of(), "page", page, "pageSize", size, "total", 0, "asOf", time(store.now()));
        Boolean attention=query.containsKey("needsAttention")?Boolean.valueOf(query.get("needsAttention")):null;
        var all=store.operations(allowed, query.get("status"), attention, null, null, query.get("sourceType"),
                query.containsKey("sourceId")?uuid(query.get("sourceId"),"sourceId"):null, room);
        int from=(int)Math.min(all.size(), (long)(page-1)*size);
        var items=all.subList(from, Math.min(all.size(), from+size)).stream().map(item->view(item, principal)).toList();
        return map("items", items, "page", page, "pageSize", size, "total", all.size(), "asOf", time(store.now()));
    }
    @Override public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) {
        Instant now=store.now();
        if(!WorkAccess.has(principal, "operation:read"))
            return map("asOf", time(now), "operations", null, "notifications", null);
        var listed=list(principal, roomId==null?Map.of("page","1","pageSize","100"):Map.of("page","1","pageSize","100","roomId", roomId.toString()));
        @SuppressWarnings("unchecked") var items=(List<Map<String,Object>>) listed.get("items");
        int pending=0, attention=0;
        for(var item:items) {
            String status=String.valueOf(item.get("status"));
            if(Set.of("PENDING","RUNNING","RETRY_WAIT","BLOCKED").contains(status)) pending++;
            if(Boolean.TRUE.equals(item.get("needsAttention"))) attention++;
        }
        var rooms=roomId==null?null:Set.of(roomId);
        var outbox=store.pendingOutbox(rooms);
        return map("asOf", time(now), "operations", map("pendingCount", pending, "attentionCount", attention,
                "outboxCount", outbox.size(), "oldestOutboxAgeSeconds", outbox.isEmpty()?null:Math.max(0, now.getEpochSecond()-outbox.getFirst().occurredAt().getEpochSecond()),
                "oldestPendingAgeSeconds", null, "oldestPendingRef", null), "notifications", null);
    }
    @Override public Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key) {
        fields(body,"expectedVersion","reason");
        version(body.get("expectedVersion"));
        text(body,"reason",1000);
        var operation=store.operation(id).orElseThrow(WorkFailure::missing);
        WorkAccess.requireAction(principal, "operation:read");
        WorkAccess.requireAction(principal, "operation:recover");
        var prepared=access.prepare(context(principal), List.of(operation.roomId()), List.of("operation:read","operation:recover"));
        if(!prepared.allows(operation.roomId(),"operation:recover")) throw WorkFailure.forbidden();
        long expected=version(body.get("expectedVersion"));
        return store.atomic(()->{
            var current=store.lockOperation(id);
            prepared.fresh(store.now());
            if(current.version()!=expected) throw new WorkFailure(409,"VERSION_CONFLICT","操作版本已变化");
            requireRecoverable(current.status());
            Instant now=store.now();
            store.updateOperation(current.id(), current.version()+1, "PENDING", current.attemptCount(), now, null, null,
                    current.error(), current.result(), current.needsAttention(), now);
            return view(store.operation(id).orElseThrow(), principal);
        });
    }
    private Map<String,Object> view(WorkStore.Operation operation, CampusPrincipal principal) {
        var actions=new ArrayList<String>();
        if(WorkAccess.has(principal,"operation:recover") && Set.of("BLOCKED","RETRY_WAIT").contains(operation.status()))
            actions.add("operation:recover");
        return map("id", operation.id(), "version", Long.toString(operation.version()), "createdAt", time(operation.acceptedAt()),
                "updatedAt", time(operation.updatedAt()), "ownerGroup", "G3",
                "source", Map.of("type","REPAIR","id", operation.workOrderId()), "roomId", operation.roomId(),
                "scopeKind", "ROOM", "category", "RESOURCE", "eventId", null, "actorId", operation.actorId(),
                "operationId", operation.id(), "status", operation.status(), "phase", operation.phase(),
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
