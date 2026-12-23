package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import cn.edu.campus.maintenance.g3.persistence.WorkStore;
import cn.edu.campus.maintenance.g6.api.EventIntakePort;
import cn.edu.campus.maintenance.g6.api.PortFailure;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.UUID;

/** Each lease commits before HTTP; completion locks the work order, then the operation. */
@Component
@G3Enabled
public class WorkWorker {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(WorkWorker.class);
    private final WorkStore store;
    private final WorkService service;
    private final WorkResources resources;
    private final EventIntakePort intake;
    public WorkWorker(WorkStore store, WorkService service, WorkResources resources, EventIntakePort intake) {
        this.store=store; this.service=service; this.resources=resources; this.intake=intake;
    }
    @Scheduled(fixedDelay=2000) public void operations() {
        try {
            for(UUID id: store.readyOperations(8)) run(id);
        } catch(RuntimeException failure) { LOG.warn("G3 operation recovery unavailable: {}", failure.getClass().getSimpleName()); }
    }
    @Scheduled(fixedDelay=2000) public void outbox() {
        try {
            for(var item: store.readyOutbox(8)) deliver(item);
        } catch(RuntimeException failure) { LOG.warn("G3 outbox delivery unavailable: {}", failure.getClass().getSimpleName()); }
    }
    @Scheduled(fixedDelay=15000) public void escalations() {
        try { service.escalateDue(); }
        catch(RuntimeException failure) { LOG.warn("G3 escalation scan unavailable: {}", failure.getClass().getSimpleName()); }
    }
    public void run(UUID id) {
        var operation=store.operation(id).orElse(null);
        if(operation==null) return;
        UUID token=UUID.randomUUID();
        try { service.markRunning(operation, token); }
        catch(RuntimeException busy) { return; }
        try {
            var reply=resources.claim(operation.workOrderId(), operation.sourceVersion(), operation.id(), operation.roomId(),
                    operation.actorId(), operation.desiredState(), "START".equals(operation.kind())?"开始维修":"验收通过释放维修限制",
                    operation.traceId());
            if(reply.status()==200) {
                var fact=resources.fact(reply.data(), true);
                if("START".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.ACTIVE && fact.effectiveAt()!=null)
                    service.confirm(operation, fact);
                else if("ACCEPT".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.RELEASED)
                    service.confirm(operation, fact);
                else service.retryLater(operation, "DEPENDENCY_UNAVAILABLE", "资源裁决结果尚未确认", false);
                return;
            }
            if(reply.status()==409 || reply.status()==422) {
                service.retryLater(operation, reply.body().path("code").asString("STATE_CONFLICT"),
                        reply.body().path("message").asString("资源裁决未通过"), true);
                return;
            }
            recover(operation);
        } catch(RuntimeException unknown) { recover(operation); }
    }
    private void recover(WorkStore.Operation operation) {
        try {
            var adjudication=resources.adjudication(operation.id());
            if(adjudication.status()==200) {
                var result=adjudication.data().path("result");
                var fact=resources.fact(result, true);
                if("START".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.ACTIVE && fact.effectiveAt()!=null) {
                    service.confirm(operation, fact); return;
                }
                if("ACCEPT".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.RELEASED) {
                    service.confirm(operation, fact); return;
                }
            }
        } catch(RuntimeException ignored) { }
        try {
            var fact=resources.currentClaim(operation.workOrderId());
            if(fact.verified() && "START".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.ACTIVE && fact.effectiveAt()!=null) {
                service.confirm(operation, fact); return;
            }
            if(fact.verified() && "ACCEPT".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.RELEASED) {
                service.confirm(operation, fact); return;
            }
        } catch(RuntimeException ignored) { }
        service.retryLater(operation, "DEPENDENCY_UNAVAILABLE", "资源结果未知，保持原操作等待核验", false);
    }
    private void deliver(WorkStore.Outbox item) {
        UUID token=UUID.randomUUID();
        store.atomic(()->{ store.updateOutbox(item.id(), "RUNNING", item.attempts(), null, token, Instant.now().plusSeconds(30), item.acceptedAt(), item.error()); return null; });
        try {
            var receipt=intake.accept("G3", item.envelope());
            if(receipt.accepted()) {
                store.atomic(()->{ store.updateOutbox(item.id(), "DELIVERED", item.attempts()+1, null, null, null, Instant.now(), null); return null; });
                return;
            }
            store.atomic(()->{ store.updateOutbox(item.id(), "RETRY_WAIT", item.attempts()+1, Instant.now().plusSeconds(15),
                    null, null, null, "{\"code\":\"DEPENDENCY_UNAVAILABLE\",\"message\":\"事件尚未被G6确认收件\"}"); return null; });
        } catch(PortFailure failure) {
            boolean blocked=failure.status()==400 || failure.status()==403;
            store.atomic(()->{ store.updateOutbox(item.id(), blocked?"BLOCKED":"RETRY_WAIT", item.attempts()+1,
                    blocked?null:Instant.now().plusSeconds(15), null, null, null,
                    "{\"code\":\"DEPENDENCY_UNAVAILABLE\",\"message\":\"事件尚未被G6确认收件\"}"); return null; });
        } catch(RuntimeException failure) {
            store.atomic(()->{ store.updateOutbox(item.id(), "RETRY_WAIT", item.attempts()+1, Instant.now().plusSeconds(15),
                    null, null, null, "{\"code\":\"DEPENDENCY_UNAVAILABLE\",\"message\":\"事件投递结果未知\"}"); return null; });
        }
    }
}
