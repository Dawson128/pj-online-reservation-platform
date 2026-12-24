package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.api.WorkWire;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import cn.edu.campus.maintenance.g3.persistence.WorkStore;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import static cn.edu.campus.maintenance.g3.api.WorkWire.*;

@Service
@G3Enabled
public class WorkService {
    private final WorkStore store;
    private final G3Codecs json;
    private final WorkAccess access;
    private final WorkResources resources;
    public WorkService(WorkStore store, G3Codecs json, WorkAccess access, WorkResources resources) {
        this.store=store; this.json=json; this.access=access; this.resources=resources;
    }
    public record Response(int status, Object body, boolean replayed) {}

    public Response create(WorkAccess.Context requestActor, UUID key, Map<String,Object> raw) {
        fields(raw, Set.of("roomId","category","description","contact"), Set.of("seatId"));
        UUID room=uuid(raw.get("roomId"),"roomId");
        UUID seat=raw.containsKey("seatId")&&raw.get("seatId")!=null?uuid(raw.get("seatId"),"seatId"):null;
        String category=text(raw,"category",20);
        String description=text(raw,"description",1000);
        if(!(raw.get("contact") instanceof Map<?,?>)) throw WorkFailure.invalid("contact","须提供联系人对象");
        @SuppressWarnings("unchecked") Map<String,Object> contactBody=(Map<String,Object>) raw.get("contact");
        fields(contactBody,"name","value");
        var contact=new WorkOrder.Contact(text(contactBody,"name",100), text(contactBody,"value",254));
        var normalized=map("roomId",room.toString(),"category",category,"description",description,
                "contact",map("name",contact.name(),"value",contact.value()));
        if(seat!=null) normalized.put("seatId", seat.toString());
        String digest=json.digest(normalized), path="/api/m3/work-orders";
        var actor=projection(requestActor,List.of(room));
        WorkAccess.requireAction(actor.principal(), "workorder:report");
        Response replay=store.atomic(()->{ store.serializeRequest(actor.principal().userId(),"POST",path,key); return replay(actor,key,path,digest); });
        if(replay!=null) return replay;
        var metadata=resources.room(actor, room);
        String seatCode=null;
        if(seat!=null) seatCode=resources.seat(actor, seat, room).code();
        if(seat!=null && (seatCode==null || seatCode.isBlank())) throw WorkFailure.unavailable();
        String resolvedSeat=seatCode;
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            Response concurrent=replay(actor,key,path,digest); if(concurrent!=null) return concurrent;
            InstantNow now=now();
            if(!now.value.isBefore(metadata.validUntil())) throw WorkFailure.unavailable();
            var order=WorkOrder.create(UUID.randomUUID(), actor.principal().userId(), room, metadata.code(), metadata.name(),
                    seat, resolvedSeat, category, description, contact, now.value);
            store.insert(order);
            changed(null, order, actor.principal().userId(), actor.trace(), "G3-P01", description, null);
            var response=ok(201, view(actor, order, order.claim(), now.value), actor.trace());
            remember(actor, key, path, digest, order, null, response, now.value);
            return response;
        });
    }

    public Map<String,Object> list(WorkAccess.Context requestActor, Map<String,String> query, int page, int size) {
        var actor=projection(requestActor,store.roomIds());
        String view=query.getOrDefault("view","OWN");
        if(!Set.of("OWN","ASSIGNED","MANAGED").contains(view)) throw WorkFailure.invalid("view","列表视图无效");
        String required=switch(view){ case "ASSIGNED"->"workorder:read-assigned"; case "MANAGED"->"workorder:read"; default->"workorder:read-own"; };
        WorkAccess.requireAction(actor.principal(), required);
        UUID room=query.containsKey("roomId")?uuid(query.get("roomId"),"roomId"):null;
        String status=query.get("status");
        if(status!=null) try { WorkOrder.Status.valueOf(status); } catch(RuntimeException bad) { throw WorkFailure.invalid("status","工单状态无效"); }
        String escalation=query.get("escalationType");
        if(escalation!=null && !Set.of("UNASSIGNED","REPAIR_OVERDUE").contains(escalation)) throw WorkFailure.invalid("escalationType","升级类型无效");
        LocalDate date=null;
        if(query.containsKey("date")) try { date=LocalDate.parse(query.get("date")); } catch(RuntimeException bad) { throw WorkFailure.invalid("date","日期须为YYYY-MM-DD"); }
        Set<UUID> managed=Set.of();
        if("MANAGED".equals(view) || room!=null) {
            var rooms=room==null?new LinkedHashSet<>(store.roomIds()):Set.of(room);
            var prepared=actor.projection();
            if(room!=null && "MANAGED".equals(view) && !prepared.allows(room,"workorder:read")) throw WorkFailure.forbidden();
            if("MANAGED".equals(view)) {
                var allowed=new LinkedHashSet<UUID>();
                for(UUID id:rooms) if(prepared.allows(id,"workorder:read")) allowed.add(id);
                managed=allowed;
            }
        }
        Set<UUID> scope=managed;
        LocalDate day=date;
        return store.snapshot(()->{
            actor.projection().fresh(store.now());
            var pageData=store.orders(new WorkStore.Listing(view, actor.principal().userId(), room, status, escalation, day, scope), page, size);
            InstantNow now=now();
            var items=pageData.items().stream().map(order->view(actor, order, order.claim(), now.value)).toList();
            return map("items", items, "page", page, "pageSize", size, "total", (int)Math.min(pageData.total(), Integer.MAX_VALUE), "asOf", time(now.value));
        });
    }

    public Map<String,Object> detail(WorkAccess.Context actor, UUID id) {
        var order=visible(actor, id);
        var fact=claimOf(order);
        return view(projection(actor,List.of(order.roomId())), order, fact, store.now());
    }

    public Map<String,Object> history(WorkAccess.Context actor, UUID id, int page, int size) {
        visible(actor, id);
        return store.snapshot(()->{
            var all=store.history(id);
            int from=(int)Math.min(all.size(), (long)(page-1)*size);
            return map("items", all.subList(from, Math.min(all.size(), from+size)), "page", page, "pageSize", size,
                    "total", all.size(), "asOf", time(store.now()));
        });
    }

    public Map<String,Object> candidates(WorkAccess.Context actor, UUID id, Map<String,String> query, int page, int size) {
        var order=store.find(id).orElseThrow(WorkFailure::missing);
        WorkAccess.requireAction(actor.principal(), "workorder:assign");
        var prepared=access.prepare(actor, List.of(order.roomId()), List.of("workorder:assign"));
        access.require(prepared, order.roomId(), "workorder:assign");
        if(order.status()!=WorkOrder.Status.SUBMITTED && order.status()!=WorkOrder.Status.ASSIGNED)
            throw WorkFailure.conflict("当前状态不能查询派单候选");
        String keyword=query.get("keyword");
        if(keyword!=null) keyword=WorkOrder.text(keyword,"keyword",100);
        return resources.candidates(actor, order.roomId(), page, size, keyword);
    }

    public Response mutate(WorkAccess.Context requestActor, UUID id, UUID key, String action, Map<String,Object> body) {
        var actor=projection(requestActor,List.of(existing(id).roomId()));
        return switch(action) {
            case "cancel","close" -> reasonAction(actor, id, key, action, body);
            case "assign" -> assign(actor, id, key, body);
            case "start" -> start(actor, id, key, body);
            case "progress" -> progress(actor, id, key, body);
            case "complete" -> complete(actor, id, key, body);
            case "acceptance" -> acceptance(actor, id, key, body);
            case "evaluation" -> evaluation(actor, id, key, body);
            default -> throw WorkFailure.invalid("action","未知操作");
        };
    }

    private Response reasonAction(WorkAccess.Context actor, UUID id, UUID key, String action, Map<String,Object> body) {
        fields(body,"expectedVersion","reason");
        long expected=version(body.get("expectedVersion")); String reason=text(body,"reason",1000);
        var normalized=map("expectedVersion", Long.toString(expected), "reason", reason);
        String path="/api/m3/work-orders/"+id+"/"+action, digest=json.digest(normalized);
        var before=existing(id);
        if("cancel".equals(action)) {
            WorkAccess.requireAction(actor.principal(), "workorder:cancel");
            if(!before.reporterId().equals(actor.principal().userId())) throw WorkFailure.missing();
        } else {
            WorkAccess.requireAction(actor.principal(), "workorder:assign");
            var prepared=actor.projection();
            access.require(prepared, before.roomId(), "workorder:assign");
        }
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            actor.projection().fresh(store.now());
            Response replay=replay(actor,key,path,digest); if(replay!=null) return replay;
            requireVersion(locked, expected);
            InstantNow now=now();
            var after="cancel".equals(action)?locked.cancel(actor.principal().userId(), now.value):locked.close(now.value);
            store.save(locked, after);
            changed(locked, after, actor.principal().userId(), actor.trace(), "cancel".equals(action)?"G3-P05":"G3-P06", reason, null);
            event(after, "WorkOrderClosed", actor, null, map("workOrderId", after.id().toString(), "reporterId", after.reporterId().toString(),
                    "assigneeId", after.assigneeId(), "status", after.status().name(), "reason", reason), now.value,
                    "cancel".equals(action)?"G3-P05":"G3-P06");
            var response=ok(200, view(actor, after, after.claim(), now.value), actor.trace());
            remember(actor, key, path, digest, after, null, response, now.value);
            return response;
        });
    }

    private Response assign(WorkAccess.Context actor, UUID id, UUID key, Map<String,Object> body) {
        fields(body,"expectedVersion","reason","assigneeId");
        long expected=version(body.get("expectedVersion")); String reason=text(body,"reason",1000);
        UUID assignee=uuid(body.get("assigneeId"),"assigneeId");
        var normalized=map("expectedVersion", Long.toString(expected), "reason", reason, "assigneeId", assignee.toString());
        String path="/api/m3/work-orders/"+id+"/assign", digest=json.digest(normalized);
        var before=existing(id);
        WorkAccess.requireAction(actor.principal(), "workorder:assign");
        var prepared=actor.projection();
        access.require(prepared, before.roomId(), "workorder:assign");
        Response replay=store.atomic(()->{ store.serializeRequest(actor.principal().userId(),"POST",path,key); return replay(actor,key,path,digest); });
        if(replay!=null) return replay;
        var eligibility=resources.assigneeEligible(actor,assignee,before.roomId());
        if(!eligibility.eligible())
            throw new WorkFailure(400,"ASSIGNEE_INELIGIBLE","候选人不具备该房间当前维修资格");
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            prepared.fresh(store.now());
            eligibility.fresh(store.now());
            Response concurrent=replay(actor,key,path,digest); if(concurrent!=null) return concurrent;
            requireVersion(locked, expected);
            InstantNow now=now();
            UUID previous=locked.assigneeId();
            var after=locked.assign(assignee, now.value);
            store.save(locked, after);
            changed(locked, after, actor.principal().userId(), actor.trace(), "G3-P08", reason, null);
            event(after, "WorkOrderAssigned", actor, null, map("workOrderId", after.id().toString(), "reporterId", after.reporterId().toString(),
                    "newAssigneeId", assignee.toString(), "oldAssigneeId", previous, "reason", reason), now.value, "G3-P08");
            var response=ok(200, view(actor, after, after.claim(), now.value), actor.trace());
            remember(actor, key, path, digest, after, null, response, now.value);
            return response;
        });
    }

    private Response start(WorkAccess.Context actor, UUID id, UUID key, Map<String,Object> body) {
        fields(body,"expectedVersion");
        long expected=version(body.get("expectedVersion"));
        var normalized=map("expectedVersion", Long.toString(expected));
        String path="/api/m3/work-orders/"+id+"/start", digest=json.digest(normalized);
        var before=existing(id);
        WorkAccess.requireAction(actor.principal(), "workorder:repair");
        if(!actor.principal().userId().equals(before.assigneeId())) throw WorkFailure.missing();
        Response replay=store.atomic(()->{ store.serializeRequest(actor.principal().userId(),"POST",path,key); return replay(actor,key,path,digest); });
        if(replay!=null) return replay;
        UUID operation=UUID.randomUUID();
        var eligibility=resources.repairStartEligible(actor.principal().userId(),before.roomId(),before.id(),operation);
        if(!eligibility.eligible())
            throw new WorkFailure(422,"QUALIFICATION_REVOKED","当前维修资格已失效");
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            eligibility.fresh(store.now());
            Response concurrent=replay(actor,key,path,digest); if(concurrent!=null) return concurrent;
            requireVersion(locked, expected);
            InstantNow now=now();
            var after=locked.start(actor.principal().userId(), operation, now.value);
            store.save(locked, after);
            store.insertOperation(new WorkStore.Operation(operation,1,after.id(),after.roomId(),after.sourceVersion(),
                    actor.principal().userId(), actor.trace(), "START","ACTIVE","STARTING","PENDING", now.value, now.value,
                    0, now.value, digest, json.json(normalized), null, null, false));
            changed(locked, after, actor.principal().userId(), actor.trace(), "G3-P09", "开始维修", operation);
            var pending=map("record", view(actor, after, after.claim(), now.value), "operation", operationView(operation, after, actor, now.value));
            var response=ok(202, pending, actor.trace());
            remember(actor, key, path, digest, after, operation, response, now.value);
            return response;
        });
    }

    private Response progress(WorkAccess.Context actor, UUID id, UUID key, Map<String,Object> body) {
        fields(body,"expectedVersion","note");
        long expected=version(body.get("expectedVersion")); String note=text(body,"note",1000);
        return localWrite(actor, id, key, "progress", map("expectedVersion", Long.toString(expected), "note", note), expected,
                "workorder:repair", (locked, now)->locked.progress(actor.principal().userId(), now), "G3-P10", note, null);
    }

    private Response complete(WorkAccess.Context actor, UUID id, UUID key, Map<String,Object> body) {
        fields(body,"expectedVersion","completionNote");
        long expected=version(body.get("expectedVersion")); String note=text(body,"completionNote",1000);
        return localWrite(actor, id, key, "complete", map("expectedVersion", Long.toString(expected), "completionNote", note), expected,
                "workorder:repair", (locked, now)->locked.complete(actor.principal().userId(), now), "G3-P11", note, after->
                    event(after, "WorkOrderCompletionSubmitted", actor, null, map("workOrderId", after.id().toString(),
                            "reporterId", after.reporterId().toString(), "assigneeId", after.assigneeId().toString(),
                            "submittedAt", time(after.updatedAt()), "actualRepairerIds", after.actualRepairerIds().stream().map(UUID::toString).toList()),
                            after.updatedAt(), "G3-P11"));
    }

    private Response acceptance(WorkAccess.Context actor, UUID id, UUID key, Map<String,Object> body) {
        fields(body,"expectedVersion","passed","reason");
        long expected=version(body.get("expectedVersion")); boolean passed=bool(body.get("passed"),"passed");
        String reason=text(body,"reason",1000);
        var normalized=map("expectedVersion", Long.toString(expected), "passed", passed, "reason", reason);
        String path="/api/m3/work-orders/"+id+"/acceptance", digest=json.digest(normalized);
        var before=existing(id);
        WorkAccess.requireAction(actor.principal(), "workorder:accept");
        var prepared=actor.projection();
        access.require(prepared, before.roomId(), "workorder:accept");
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            prepared.fresh(store.now());
            Response replay=replay(actor,key,path,digest); if(replay!=null) return replay;
            requireVersion(locked, expected);
            InstantNow now=now();
            if(!passed) {
                var after=locked.rejectAcceptance(actor.principal().userId(), reason, now.value);
                store.save(locked, after);
                changed(locked, after, actor.principal().userId(), actor.trace(), "G3-P12", reason, null);
                event(after, "WorkOrderReturned", actor, null, map("workOrderId", after.id().toString(), "reporterId", after.reporterId().toString(),
                        "assigneeId", after.assigneeId().toString(), "reason", reason), now.value, "G3-P12");
                var response=ok(200, view(actor, after, after.claim(), now.value), actor.trace());
                remember(actor, key, path, digest, after, null, response, now.value);
                return response;
            }
            UUID operation=UUID.randomUUID();
            var after=locked.accept(actor.principal().userId(), reason, operation, now.value);
            store.save(locked, after);
            store.insertOperation(new WorkStore.Operation(operation,1,after.id(),after.roomId(),after.sourceVersion(),
                    actor.principal().userId(), actor.trace(), "ACCEPT","RELEASED","ACCEPTING","PENDING", now.value, now.value,
                    0, now.value, digest, json.json(normalized), null, null, false));
            changed(locked, after, actor.principal().userId(), actor.trace(), "G3-P12", reason, operation);
            var pending=map("record", view(actor, after, after.claim(), now.value), "operation", operationView(operation, after, actor, now.value));
            var response=ok(202, pending, actor.trace());
            remember(actor, key, path, digest, after, operation, response, now.value);
            return response;
        });
    }

    private Response evaluation(WorkAccess.Context actor, UUID id, UUID key, Map<String,Object> body) {
        fields(body, Set.of("score"), Set.of("comment"));
        int score=integer(body.get("score"),"score",1,5);
        String comment=evaluationComment(body);
        var normalized=map("score", score, "comment", comment);
        String path="/api/m3/work-orders/"+id+"/evaluation", digest=json.digest(normalized);
        var before=existing(id);
        WorkAccess.requireAction(actor.principal(), "workorder:evaluate");
        if(!before.reporterId().equals(actor.principal().userId())) throw WorkFailure.missing();
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            actor.projection().fresh(store.now());
            Response replay=replay(actor,key,path,digest); if(replay!=null) return replay;
            InstantNow now=now();
            var after=locked.evaluate(actor.principal().userId(), score, comment, now.value);
            store.save(locked, after);
            changed(locked, after, actor.principal().userId(), actor.trace(), "G3-P13", comment, null);
            var response=ok(200, view(actor, after, after.claim(), now.value), actor.trace());
            remember(actor, key, path, digest, after, null, response, now.value);
            return response;
        });
    }

    private Response localWrite(WorkAccess.Context actor, UUID id, UUID key, String action, Map<String,Object> normalized,
                                long expected, String permission, Transition transition, String contract, String reason,
                                java.util.function.Consumer<WorkOrder> extra) {
        String path="/api/m3/work-orders/"+id+"/"+action, digest=json.digest(normalized);
        var before=existing(id);
        WorkAccess.requireAction(actor.principal(), permission);
        if(!actor.principal().userId().equals(before.assigneeId())) throw WorkFailure.missing();
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            actor.projection().fresh(store.now());
            Response replay=replay(actor,key,path,digest); if(replay!=null) return replay;
            requireVersion(locked, expected);
            InstantNow now=now();
            var after=transition.apply(locked, now.value);
            store.save(locked, after);
            changed(locked, after, actor.principal().userId(), actor.trace(), contract, reason, null);
            if(extra!=null) extra.accept(after);
            var response=ok(200, view(actor, after, after.claim(), now.value), actor.trace());
            remember(actor, key, path, digest, after, null, response, now.value);
            return response;
        });
    }

    public void confirm(WorkStore.Operation operation, UUID token, WorkOrder.ClaimCheck fact) {
        store.atomic(()->{
            var locked=store.lock(operation.workOrderId());
            var current=store.lockOperation(operation.id());
            if(!store.ownsOperation(operation.id(), token)) return null;
            InstantNow now=now();
            if(fact.checkedAt()==null || fact.checkedAt().isAfter(now.value.plusSeconds(1))
                    || !now.value.isBefore(fact.checkedAt().plusSeconds(5))) throw WorkFailure.unavailable();
            WorkOrder after;
            if("START".equals(operation.kind())) after=locked.confirmStart(operation.id(), operation.sourceVersion(), fact, now.value);
            else after=locked.confirmAccept(operation.id(), operation.sourceVersion(), fact, now.value);
            if(after!=locked) {
                store.save(locked, after);
                changed(locked, after, operation.actorId(), operation.traceId(), "START".equals(operation.kind())?"G3-P09":"G3-P12",
                        "START".equals(operation.kind())?"维修限制已确认":"验收释放已确认", operation.id());
                if("START".equals(operation.kind()))
                    event(after, "WorkOrderRepairStarted", null, operation, map("workOrderId", after.id().toString(),
                            "reporterId", after.reporterId().toString(), "assigneeId", after.assigneeId().toString(),
                            "startedAt", time(after.firstRepairStartedAt())), now.value, "G3-P09");
                else
                    event(after, "WorkOrderAccepted", null, operation, map("workOrderId", after.id().toString(),
                            "reporterId", after.reporterId().toString(), "acceptedAt", time(after.acceptedAt())), now.value, "G3-P12");
            }
            store.updateOperation(current.id(), current.version()+1, "SUCCEEDED", current.attemptCount()+1, null, null, null,
                    null, json.json(Map.of("outcome","APPLIED","record", Map.of("type","REPAIR","id", after.id().toString()),
                            "resultVersion", Long.toString(after.version()), "effectiveAt", time(fact.effectiveAt()))),
                    false, now.value);
            return null;
        });
    }

    public void retryLater(WorkStore.Operation operation, UUID token, String code, String message, boolean blocked) {
        store.atomic(()->{
            var current=store.lockOperation(operation.id());
            if(!store.ownsOperation(operation.id(), token)) return null;
            InstantNow now=now();
            int attempts=current.attemptCount()+1;
            int delay=attempts==1?5:attempts==2?15:attempts==3?30:60;
            boolean attention=blocked || current.acceptedAt().plusSeconds(300).isBefore(now.value);
            store.updateOperation(current.id(), current.version()+1, blocked?"BLOCKED":"RETRY_WAIT", attempts,
                    blocked?null:now.value.plusSeconds(delay), null, null,
                    json.json(map("code",code,"message",message,"traceId",operation.traceId(),
                        "details",map("fields",List.of(),"conflicts",List.of(),"currentVersion",null,"operationId",operation.id(),
                            "retryAfterSeconds",blocked?null:delay))), null, attention, now.value);
            return null;
        });
    }

    public boolean markRunning(WorkStore.Operation operation, UUID token) {
        return store.atomic(()->{
            var current=store.lockOperation(operation.id());
            if(!store.operationRunnable(operation.id())) return false;
            InstantNow now=now();
            store.updateOperation(current.id(), current.version()+1, "RUNNING", current.attemptCount(), null, token,
                    now.value.plusSeconds(30), current.error(), current.result(), current.needsAttention(), now.value);
            return true;
        });
    }

    public void escalateDue() {
        InstantNow now=now();
        for(var candidate: store.dueEscalations(now.value, 20)) {
            store.atomic(()->{
                var locked=store.lock(candidate.id());
                Instant clock=store.now();
                WorkOrder after=locked;
                if(locked.status()==WorkOrder.Status.SUBMITTED && locked.assigneeId()==null)
                    after=locked.escalate("UNASSIGNED", locked.createdAt().plusSeconds(4*3600), UUID.randomUUID(), clock);
                if(after.firstRepairStartedAt()!=null && after.status()!=WorkOrder.Status.ACCEPTED)
                    after=after.escalate("REPAIR_OVERDUE", after.firstRepairStartedAt().plusSeconds(24*3600), UUID.randomUUID(), clock);
                if(after!=locked && after.version()!=locked.version()) {
                    // escalate may add two records; persist stepwise if both fire
                }
                if(after.escalations().size()>locked.escalations().size()) {
                    if(after.version()!=locked.version()+1) {
                        var first=locked.escalate(after.escalations().get(locked.escalations().size()).type(),
                                after.escalations().get(locked.escalations().size()).dueAt(),
                                after.escalations().get(locked.escalations().size()).eventId(), clock);
                        store.save(locked, first);
                        emitEscalation(first, first.escalations().getLast(), clock);
                        locked=first;
                    }
                    var next=locked.escalate(after.escalations().getLast().type(), after.escalations().getLast().dueAt(),
                            after.escalations().getLast().eventId(), clock);
                    if(next!=locked) {
                        store.save(locked, next);
                        emitEscalation(next, next.escalations().getLast(), clock);
                    }
                }
                return null;
            });
        }
    }

    private void emitEscalation(WorkOrder order, WorkOrder.Escalation escalation, java.time.Instant now) {
        changed(null, order, null, UUID.randomUUID(), "WORK_ESCALATION", escalation.type(), null);
        event(order, "WorkOrderEscalated", null, null, map("workOrderId", order.id().toString(), "reporterId", order.reporterId().toString(),
                "type", escalation.type(), "dueAt", time(escalation.dueAt()), "assigneeId", order.assigneeId()), now, "WORK_ESCALATION");
    }

    private WorkOrder visible(WorkAccess.Context actor, UUID id) {
        var order=store.find(id).orElseThrow(WorkFailure::missing);
        boolean own=order.reporterId().equals(actor.principal().userId()) && WorkAccess.has(actor.principal(),"workorder:read-own");
        boolean assigned=(order.assigneeId()!=null && order.assigneeId().equals(actor.principal().userId())
                || order.actualRepairerIds().contains(actor.principal().userId()))
                && WorkAccess.has(actor.principal(),"workorder:read-assigned");
        boolean managed=false;
        if(WorkAccess.has(actor.principal(),"workorder:read")) {
            var prepared=access.prepare(actor, List.of(order.roomId()), List.of("workorder:read"));
            managed=prepared.allows(order.roomId(),"workorder:read");
        }
        if(!own && !assigned && !managed) throw WorkFailure.missing();
        return order;
    }

    private WorkOrder existing(UUID id) { return store.find(id).orElseThrow(WorkFailure::missing); }
    private WorkOrder.ClaimCheck claimOf(WorkOrder order) {
        if(order.status()==WorkOrder.Status.SUBMITTED || order.status()==WorkOrder.Status.ASSIGNED
                || order.status()==WorkOrder.Status.CANCELLED || order.status()==WorkOrder.Status.CLOSED)
            return order.claim();
        try { return resources.currentClaim(order.id()); }
        catch(RuntimeException failure) {
            return new WorkOrder.ClaimCheck(order.claim().state(), order.claim().claimId(), order.claim().effectiveApprovedAt(),
                    order.claim().effectiveAt(), store.now(), false, "资源核验失败", order.claim().sourceVersion());
        }
    }
    private Map<String,Object> view(WorkAccess.Context actor, WorkOrder order, WorkOrder.ClaimCheck fact, java.time.Instant now) {
        // A persisted ACTIVE snapshot is not a current provider check. Detail performs I07 outside SQL.
        if(fact==order.claim() && Set.of(WorkOrder.Status.STARTING,WorkOrder.Status.REPAIRING,
                WorkOrder.Status.PENDING_ACCEPTANCE,WorkOrder.Status.ACCEPTING).contains(order.status()))
            fact=new WorkOrder.ClaimCheck(fact.state(),fact.claimId(),fact.effectiveApprovedAt(),fact.effectiveAt(),
                    fact.checkedAt(),false,"请刷新详情核验当前资源状态",fact.sourceVersion());
        return workOrder(order, fact, actions(actor, order, now));
    }
    private List<String> actions(WorkAccess.Context actor, WorkOrder order, java.time.Instant now) {
        if(order.frozen()) return List.of();
        var allowed=new ArrayList<String>();
        UUID user=actor.principal().userId();
        boolean historical=order.actualRepairerIds().contains(user) && !user.equals(order.assigneeId()) && !user.equals(order.reporterId());
        if(historical) return List.of();
        if(user.equals(order.reporterId()) && order.status()==WorkOrder.Status.SUBMITTED && WorkAccess.has(actor.principal(),"workorder:cancel"))
            allowed.add("workorder:cancel");
        if(user.equals(order.reporterId()) && order.status()==WorkOrder.Status.ACCEPTED && order.evaluation()==null
                && order.acceptedAt()!=null && now.isBefore(order.acceptedAt().plusSeconds(7*86400))
                && WorkAccess.has(actor.principal(),"workorder:evaluate"))
            allowed.add("workorder:evaluate");
        if(user.equals(order.assigneeId()) && WorkAccess.has(actor.principal(),"workorder:repair")) {
            if(order.status()==WorkOrder.Status.ASSIGNED) allowed.add("workorder:repair");
            if(order.status()==WorkOrder.Status.REPAIRING) { allowed.add("workorder:repair"); }
        }
        var prepared=actor.projection();
        prepared.fresh(now);
        if(WorkAccess.has(actor.principal(),"workorder:assign") && prepared.allows(order.roomId(),"workorder:assign")
                && (order.status()==WorkOrder.Status.SUBMITTED || order.status()==WorkOrder.Status.ASSIGNED))
            allowed.add("workorder:assign");
        if(WorkAccess.has(actor.principal(),"workorder:accept") && prepared.allows(order.roomId(),"workorder:accept")
                && order.status()==WorkOrder.Status.PENDING_ACCEPTANCE && !order.actualRepairerIds().contains(user))
            allowed.add("workorder:accept");
        return allowed;
    }
    private Map<String,Object> operationView(UUID id, WorkOrder order, WorkAccess.Context actor, java.time.Instant now) {
        return WorkOperations.project(store.operation(id).orElseThrow(WorkFailure::missing),json,List.of());
    }
    private WorkAccess.Context projection(WorkAccess.Context actor, Collection<UUID> rooms) {
        var actions=List.of("workorder:assign","workorder:accept","workorder:read").stream()
                .filter(action->WorkAccess.has(actor.principal(),action)).toList();
        return actions.isEmpty()?actor:actor.withProjection(access.prepare(actor,rooms,actions));
    }
    private void requireVersion(WorkOrder order, long expected) {
        if(order.version()!=expected) throw new WorkFailure(409,"VERSION_CONFLICT","工单版本已变化").withState(order.version(), order.currentOperationId());
    }
    private Response replay(WorkAccess.Context actor, UUID key, String path, String digest) {
        var cached=store.cached(actor.principal().userId(),"POST",path,key, store.now());
        if(cached.isPresent()) {
            if(!json.sameDigest(cached.get().digest(), digest)) throw new WorkFailure(409,"IDEMPOTENCY_CONFLICT","同一幂等键不能提交不同正文");
            return new Response(cached.get().status(), json.read(cached.get().response(), Object.class), true);
        }
        var intent=store.intent(actor.principal().userId(),"POST",path,key);
        if(intent.isPresent()) {
            if(!json.sameDigest(intent.get().digest(), digest)) throw new WorkFailure(409,"IDEMPOTENCY_CONFLICT","同一幂等键不能提交不同正文");
            var order=store.find(intent.get().workOrderId()).orElseThrow(WorkFailure::missing);
            Object body=intent.get().operationId()==null?view(actor, order, order.claim(), store.now())
                    : map("record", view(actor, order, order.claim(), store.now()), "operation", operationView(intent.get().operationId(), order, actor, store.now()));
            return new Response(200, okBody(body, actor.trace()), true);
        }
        return null;
    }
    private void remember(WorkAccess.Context actor, UUID key, String path, String digest, WorkOrder order, UUID operation, Response response, java.time.Instant now) {
        store.accepted(actor.principal().userId(),"POST",path,key,digest, order.id(), operation, now);
        store.cache(actor.principal().userId(),"POST",path,key,digest, response.status(), response.body(), now);
    }
    private void changed(WorkOrder before, WorkOrder after, UUID actor, UUID trace, String action, String reason, UUID operation) {
        UUID event=UUID.randomUUID();
        var envelope=envelope(event,"AuditRecorded",after,actor,trace,operation,action,reason,Map.of(),after.updatedAt());
        @SuppressWarnings("unchecked") var audit=(Map<String,Object>)envelope.get("audit");
        audit.put("before",before==null?List.of():auditState(before));
        audit.put("after",auditState(after));
        store.insertEvent(event,"AuditRecorded",after.id(),after.version(),after.roomId(),after.updatedAt(),json.json(envelope));
        store.history(before, after, actor, action, reason, trace, event);
    }
    private static List<Map<String,Object>> auditState(WorkOrder order) {
        return List.of(Map.of("name","status","value",order.status().name()),
                Map.of("name","processingPhase","value",order.processingPhase().name()),
                Map.of("name","version","value",Long.toString(order.version())));
    }
    private void event(WorkOrder order, String type, WorkAccess.Context actor, WorkStore.Operation operation,
                       Map<String,Object> payload, java.time.Instant now, String action) {
        UUID event=UUID.randomUUID();
        UUID actorId=actor==null?(operation==null?null:operation.actorId()):actor.principal().userId();
        UUID trace=actor==null?(operation==null?UUID.randomUUID():operation.traceId()):actor.trace();
        UUID op=operation==null?order.currentOperationId():operation.id();
        store.insertEvent(event, type, order.id(), order.version(), order.roomId(), now,
                json.json(envelope(event, type, order, actorId, trace, op, action, null, payload, now)));
    }
    private Map<String,Object> envelope(UUID event, String type, WorkOrder order, UUID actor, UUID trace, UUID operation,
                                        String action, String reason, Map<String,Object> payload, java.time.Instant now) {
        var audit=map("id", event, "producer", "G3", "source", Map.of("type","REPAIR","id", order.id()),
                "roomId", order.roomId(), "scopeKind", "ROOM", "actorId", actor, "actorKind", actor==null?"SYSTEM":"USER",
                "action", action, "before", List.of(), "after", List.of(), "reason", reason, "result", "SUCCESS",
                "errorCode", null, "effectiveAt", time(now), "processedAt", time(now), "traceId", trace, "operationId", operation);
        return map("eventId", event, "eventType", type, "schemaVersion", 1, "producer", "G3",
                "aggregate", Map.of("type","REPAIR","id", order.id()), "aggregateVersion", Long.toString(order.version()),
                "roomId", order.roomId(), "occurredAt", time(now), "actorId", actor, "actorKind", actor==null?"SYSTEM":"USER",
                "traceId", trace, "operationId", operation, "audit", audit, "payload", payload);
    }
    private Response ok(int status, Object data, UUID trace) { return new Response(status, okBody(data, trace), false); }
    private Map<String,Object> okBody(Object data, UUID trace) { return map("data", data, "traceId", trace); }
    private InstantNow now() { return new InstantNow(store.now()); }
    private record InstantNow(java.time.Instant value) {}
    @FunctionalInterface private interface Transition { WorkOrder apply(WorkOrder order, java.time.Instant now); }
    private static String evaluationComment(Map<String,Object> body) {
        if(!body.containsKey("comment")) return "";
        if(!(body.get("comment") instanceof String value)) throw WorkFailure.invalid("comment","评价文字须为文本");
        return value;
    }
    public static int queryInteger(String value, String field, int min, int max) {
        try {
            if(value==null||!value.matches("[1-9][0-9]{0,8}")) throw new IllegalArgumentException();
            int number=Integer.parseInt(value); if(number<min||number>max) throw new IllegalArgumentException();
            return number;
        } catch(RuntimeException bad) { throw WorkFailure.invalid(field,"分页参数无效"); }
    }
}
