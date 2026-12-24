package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import cn.edu.campus.maintenance.g3.persistence.WorkStore;
import cn.edu.campus.maintenance.g6.api.EventIntakePort;
import cn.edu.campus.maintenance.g6.api.PortFailure;
import jakarta.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded dispatch leaves the shared scheduler free; every callback is fenced by a live lease. */
@Component
@G3Enabled
public class WorkWorker {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(WorkWorker.class);
    private final WorkStore store;
    private final WorkService service;
    private final WorkResources resources;
    private final EventIntakePort intake;
    private final ExecutorService dispatch=Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().name("g3-dispatch-",0).factory());
    private final ScheduledExecutorService heartbeat=Executors.newScheduledThreadPool(2, Thread.ofPlatform().daemon().name("g3-lease-",0).factory());
    private final AtomicBoolean operationBusy=new AtomicBoolean(), outboxBusy=new AtomicBoolean();
    public WorkWorker(WorkStore store, WorkService service, WorkResources resources, EventIntakePort intake) {
        this.store=store; this.service=service; this.resources=resources; this.intake=intake;
    }
    @PreDestroy public void close() { dispatch.shutdownNow(); heartbeat.shutdownNow(); }
    @Scheduled(fixedDelay=2000) public void operations() {
        submit(operationBusy, ()->{ for(UUID id:store.readyOperations(8)) run(id); });
    }
    @Scheduled(fixedDelay=2000) public void outbox() {
        submit(outboxBusy, ()->{ for(var item:store.readyOutbox(8)) deliver(item); });
    }
    private void submit(AtomicBoolean busy, Runnable task) {
        if(!busy.compareAndSet(false,true)) return;
        try { dispatch.submit(()->{
            try { task.run(); }
            catch(RuntimeException failure) { LOG.warn("G3 dispatch unavailable: {}",failure.getClass().getSimpleName()); }
            finally { busy.set(false); }
        }); } catch(RejectedExecutionException stopped) { busy.set(false); }
    }
    @Scheduled(fixedDelay=15000) public void escalations() {
        try { service.escalateDue(); }
        catch(RuntimeException failure) { LOG.warn("G3 escalation scan unavailable: {}",failure.getClass().getSimpleName()); }
    }
    public void run(UUID id) {
        var operation=store.operation(id).orElse(null);
        if(operation==null) return;
        UUID token=UUID.randomUUID();
        if(!service.markRunning(operation,token)) return;
        var renewal=heartbeat.scheduleAtFixedRate(()->{
            try { store.renewOperation(id,token); }
            catch(RuntimeException failure) { LOG.warn("G3 lease renewal unavailable"); }
        },5,5,TimeUnit.SECONDS);
        try {
            var reply=resources.claim(operation.workOrderId(),operation.sourceVersion(),operation.id(),operation.roomId(),
                    operation.actorId(),operation.desiredState(),"START".equals(operation.kind())?"开始维修":"验收通过释放维修限制",operation.traceId());
            if(reply.status()==200) { recover(operation,token); return; }
            if(reply.status()==409 || reply.status()==422) {
                // A previously applied command can outlive its claim. Check the durable original decision first.
                recover(operation,token,reply.body().path("code").asString("STATE_CONFLICT"));
                return;
            }
            recover(operation,token);
        } catch(RuntimeException unknown) { recover(operation,token); }
        finally { renewal.cancel(false); }
    }
    private void recover(WorkStore.Operation operation, UUID token) { recover(operation,token,null); }
    private void recover(WorkStore.Operation operation, UUID token, String rejection) {
        try {
            // I06 is historical evidence, never proof of the CURRENT restriction. I07 is authoritative.
            var fact=resources.currentClaim(operation.workOrderId(),operation.sourceVersion());
            if(fact.verified() && "START".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.ACTIVE && fact.effectiveAt()!=null) {
                service.confirm(operation,token,fact); return;
            }
            if(fact.verified() && "ACCEPT".equals(operation.kind()) && fact.state()==WorkOrder.ClaimState.RELEASED && fact.effectiveAt()!=null) {
                service.confirm(operation,token,fact); return;
            }
            var adjudication=resources.adjudication(operation.id());
            if(adjudication.status()==200 && "DECLINED".equals(adjudication.data().path("kind").asString())) {
                service.retryLater(operation,token,"STATE_CONFLICT","原资源命令未通过裁决",true); return;
            }
        } catch(RuntimeException ignored) { }
        service.retryLater(operation,token,rejection==null?"DEPENDENCY_UNAVAILABLE":rejection,
                rejection==null?"当前资源结果未知，保持原操作等待核验":"资源裁决未通过，保持原命令等待恢复",rejection!=null);
    }
    public void deliver(WorkStore.Outbox item) {
        UUID token=UUID.randomUUID();
        if(!store.claimOutbox(item.id(),token)) return;
        var renewal=heartbeat.scheduleAtFixedRate(()->{
            try { store.renewOutbox(item.id(),token); }
            catch(RuntimeException failure) { LOG.warn("G3 outbox lease renewal unavailable"); }
        },5,5,TimeUnit.SECONDS);
        try {
            var receipt=intake.accept("G3",item.envelope());
            boolean accepted=receipt.accepted() && item.eventId().equals(receipt.eventId());
            store.finishOutbox(item.id(),token,accepted,false,accepted?null:error(item));
        } catch(PortFailure failure) {
            store.finishOutbox(item.id(),token,false,failure.status()==400 || failure.status()==403,error(item));
        } catch(RuntimeException failure) {
            store.finishOutbox(item.id(),token,false,false,error(item));
        } finally { renewal.cancel(false); }
    }
    private static String error(WorkStore.Outbox item) { return "{\"code\":\"DEPENDENCY_UNAVAILABLE\",\"message\":\"事件尚未被G6确认收件\",\"traceId\":\"%s\",\"details\":{\"fields\":[],\"conflicts\":[],\"currentVersion\":null,\"operationId\":\"%s\",\"retryAfterSeconds\":null}}".formatted(UUID.randomUUID(),item.id()); }
}
