package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.domain.*;
import cn.edu.campus.approval.g2.persistence.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;

@Configuration(proxyBeanMethods=false) @G2Enabled @EnableScheduling
class ApprovalScheduling {
    @org.springframework.context.annotation.Bean(name="taskScheduler")
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler approvalScheduler(){var scheduler=new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();scheduler.setPoolSize(4);scheduler.setThreadNamePrefix("g2-schedule-");return scheduler;}
}

/** Each lease commits before HTTP; completion locks application, then operation, never the reverse. */
@Component @G2Enabled
public class ApprovalWorker implements org.springframework.beans.factory.DisposableBean {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ApprovalWorker.class);
    private final ApprovalStore store;private final ApprovalWork work;private final ApprovalService service;private final ApprovalResources resources;private final G2Codecs json;
    private final Map<UUID,ApprovalWork.Operation> active=new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<UUID> dispatched=java.util.concurrent.ConcurrentHashMap.newKeySet();
    // The shared G2/G5 deployment deliberately has two DB connections. Reserve capacity for user requests and G5 callbacks.
    private final java.util.concurrent.Semaphore permits=new java.util.concurrent.Semaphore(1);
    private final java.util.concurrent.ExecutorService workers=java.util.concurrent.Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("g2-resource-",0).factory());
    public ApprovalWorker(ApprovalStore store,ApprovalWork work,ApprovalService service,ApprovalResources resources,G2Codecs json){this.store=store;this.work=work;this.service=service;this.resources=resources;this.json=json;}
    @Scheduled(fixedDelay=1000) public void tick(){
        try{for(UUID id:work.ready(8)){
            if(!permits.tryAcquire())break;
            if(!dispatched.add(id)){permits.release();continue;}
            try{workers.execute(()->{try{run(id);}catch(RuntimeException failure){LOG.warn("G2 operation recovery unavailable for {}",id);}finally{dispatched.remove(id);permits.release();}});}
            catch(java.util.concurrent.RejectedExecutionException closing){dispatched.remove(id);permits.release();break;}
        }}catch(RuntimeException unavailable){LOG.warn("G2 recovery cycle unavailable: {}",unavailable.getClass().getSimpleName());}
    }
    @Override public void destroy(){workers.shutdownNow();}
    @Scheduled(fixedDelay=5000) public void heartbeat(){for(var lease:active.values())try{work.heartbeat(lease);}catch(RuntimeException failure){LOG.warn("G2 lease heartbeat unavailable");}}
    @Scheduled(fixedDelay=5000) public void timer(){try{deadlines();}catch(RuntimeException failure){LOG.warn("G2 deadline scan unavailable");}}
    public void deadlines(){
        long budget=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        for(UUID id:store.due(40)){if(System.nanoTime()>=budget)break;store.atomic(()->{
            var before=store.lock(id);Instant now=store.now();ApprovalApplication after;String kind;ApprovalApplication.Status target;
            if(before.status()==ApprovalApplication.Status.APPROVED&&before.processingPhase()==ApprovalApplication.Phase.NONE&&!now.isBefore(before.end())){
                after=before.finish(UUID.randomUUID(),now);kind="RELEASE";target=ApprovalApplication.Status.FINISHED;
            }else if(Set.of(ApprovalApplication.Status.PENDING_L1,ApprovalApplication.Status.PENDING_L2,ApprovalApplication.Status.ACQUIRING).contains(before.status())
                &&Set.of(ApprovalApplication.Phase.NONE,ApprovalApplication.Phase.ACQUIRING).contains(before.processingPhase())&&!now.isBefore(before.deadline())){
                after=before.expire(UUID.randomUUID(),now);kind="EXPIRE";target=ApprovalApplication.Status.EXPIRED;
            }else return null;
            work.accept(after,null,UUID.randomUUID(),kind,target);store.save(before,after);
            var op=work.find(after.currentOperationId()).orElseThrow();service.changed(before,after,null,op.trace(),kind.equals("EXPIRE")?"APPLICATION_DEADLINE":"APPLICATION_END");return null;
        });}
    }
    public void run(UUID id){
        var claimed=store.atomic(()->work.claim(id,store.now()));if(claimed.isEmpty())return;var lease=claimed.get();active.put(id,lease);
        try{
            var prior=resources.call("GET","/internal/operations/"+id,null,null);
            JsonNode fact;String rejection=null;
            if(prior.status()==200){
                String kind=prior.data().path("kind").asString("");
                if(!Set.of("APPLIED","DECLINED").contains(kind))throw ApprovalResources.unavailable();
                fact=prior.data().path("result");
                if(kind.equals("DECLINED"))rejection=prior.data().path("error").path("code").asString("");
            }else if(prior.status()==404){
                String path="/internal/claims/M2/"+lease.applicationId()+(lease.kind().equals("EXPIRE")?"/expire-if-not-approved":"");
                var reply=resources.call(lease.kind().equals("EXPIRE")?"POST":"PUT",path,json.read(lease.command(),Object.class),null);
                if(reply.status()==200){
                    if(lease.kind().equals("EXPIRE")){
                        if(!Set.of("ALREADY_APPROVED","TERMINAL","EXPIRED").contains(reply.data().path("outcome").asString("")))throw ApprovalResources.unavailable();
                        fact=reply.data().path("result");
                    }else fact=reply.data();
                }else if(Set.of(409,422).contains(reply.status())){
                    // Only the durable I06 DECLINED branch can prove that a refusal actually committed.
                    var recorded=resources.call("GET","/internal/operations/"+id,null,null);
                    if(recorded.status()!=200){
                        if(Set.of("SNAPSHOT_MISMATCH","IDEMPOTENCY_CONFLICT").contains(reply.body().path("code").asString(""))){fail(lease,"SNAPSHOT_MISMATCH",true);return;}
                        if("STALE_SOURCE_VERSION".equals(reply.body().path("code").asString(""))&&settleSuperseded(lease))return;
                        throw ApprovalResources.unavailable();
                    }
                    if(!"DECLINED".equals(recorded.data().path("kind").asString("")))throw ApprovalResources.unavailable();
                    fact=recorded.data().path("result");rejection=recorded.data().path("error").path("code").asString("");
                }else{fail(lease,reply.status()==400?"VALIDATION_ERROR":reply.status()==403?"FORBIDDEN":"DEPENDENCY_UNAVAILABLE",Set.of(400,403).contains(reply.status()));return;}
            }else{fail(lease,prior.status()==403?"FORBIDDEN":"DEPENDENCY_UNAVAILABLE",prior.status()==403);return;}
            if(rejection!=null&&!rejection.equals(fact.path("rejection").path("code").asString("")))throw ApprovalResources.unavailable();
            // I06 is an immutable historical decision. A subsequent maintenance action may have invalidated it.
            var currentProof="ACTIVE".equals(fact.path("state").asString(""))
                ?resources.claims(List.of(service.existing(lease.applicationId()))).get(lease.applicationId()):null;
            if(currentProof!=null&&(!currentProof.verified()||currentProof.state()==ApprovalApplication.ClaimState.ABSENT))throw ApprovalResources.unavailable();
            String finalRejection=rejection;JsonNode finalFact=fact;
            store.atomic(()->{
                var application=store.lock(lease.applicationId());var current=work.lock(lease.id());
                if(!"RUNNING".equals(current.status())||!Objects.equals(current.worker(),lease.worker()))return null;
                Instant now=store.now();var original=ApprovalResources.check(application.id(),finalFact,now);
                if(application.status().terminal()||!Objects.equals(application.currentOperationId(),lease.id())||application.sourceVersion()!=lease.sourceVersion()){
                    work.completed(lease,ApprovalWire.map("outcome","TERMINAL","record",Map.of("type","WHOLE","id",application.id()),"resultVersion",Long.toString(application.version()),"effectiveAt",ApprovalWire.time(application.claim().verified()?application.claim().effectiveAt():original.effectiveAt())),now);return null;
                }
                var confirmed=currentProof==null?original:currentProof;
                if(currentProof!=null&&(currentProof.checkedAt()==null||!now.isBefore(currentProof.checkedAt().plusSeconds(5))))throw ApprovalResources.unavailable();
                if(confirmed.state()==ApprovalApplication.ClaimState.ABSENT)throw ApprovalResources.unavailable();
                if(currentProof!=null&&currentProof.state()!=ApprovalApplication.ClaimState.INVALIDATED
                    &&(currentProof.state()!=ApprovalApplication.ClaimState.ACTIVE||!Long.toString(lease.sourceVersion()).equals(currentProof.sourceVersion())))
                    throw new ApprovalFailure(409,"SNAPSHOT_MISMATCH","当前资源事实与原已受理操作不一致，需核验原操作");
                ApprovalApplication.Status target;
                String reason=application.reason();
                if(confirmed.state()==ApprovalApplication.ClaimState.INVALIDATED)target=ApprovalApplication.Status.CANCELLED_SYSTEM;
                else if(finalRejection!=null){
                    target=switch(finalRejection){case "RESOURCE_CONFLICT"->ApprovalApplication.Status.RESOURCE_CONFLICT;case "QUALIFICATION_REVOKED"->ApprovalApplication.Status.REJECTED;case "DEADLINE_PASSED"->ApprovalApplication.Status.EXPIRED;default->throw ApprovalResources.unavailable();};
                    reason=finalRejection+"：资源裁决未批准申请";
                }else if(lease.kind().equals("ACQUIRE")){
                    if(confirmed.state()!=ApprovalApplication.ClaimState.ACTIVE)throw ApprovalResources.unavailable();target=ApprovalApplication.Status.APPROVED;
                }else if(lease.kind().equals("EXPIRE")){
                    if(confirmed.state()==ApprovalApplication.ClaimState.ACTIVE)target=ApprovalApplication.Status.APPROVED;
                    else if(confirmed.state()==ApprovalApplication.ClaimState.REJECTED){
                        String code=finalFact.path("rejection").path("code").asString("");
                        target=code.equals("RESOURCE_CONFLICT")?ApprovalApplication.Status.RESOURCE_CONFLICT:ApprovalApplication.Status.REJECTED;reason=code+"：资源已存在拒绝裁决";
                    }else target=ApprovalApplication.Status.EXPIRED;
                }else{
                    if(confirmed.state()==ApprovalApplication.ClaimState.ACTIVE)throw ApprovalResources.unavailable();target=ApprovalApplication.Status.valueOf(lease.terminal());
                }
                // An invalidation fact wins even if maintenance raced with our own release.
                var after=target==ApprovalApplication.Status.CANCELLED_SYSTEM?application.invalidate(confirmed,"维护使整室批准失效",now):application.confirm(lease.id(),lease.sourceVersion(),confirmed,target,reason,now);
                if(after!=application){store.save(application,after);service.changed(application,after,lease.actorId(),lease.trace(),lease.kind().equals("EXPIRE")?"APPLICATION_DEADLINE":target==ApprovalApplication.Status.FINISHED?"APPLICATION_END":"OPERATION_RECOVERY");}
                String outcome=target==ApprovalApplication.Status.CANCELLED_SYSTEM?"TERMINAL":target==ApprovalApplication.Status.EXPIRED?"EXPIRED":finalRejection==null?"APPLIED":"REJECTED";
                work.completed(lease,ApprovalWire.map("outcome",outcome,"record",Map.of("type","WHOLE","id",application.id()),"resultVersion",Long.toString(after.version()),"effectiveAt",ApprovalWire.time(confirmed.effectiveAt())),now);
                return null;
            });
        }catch(RuntimeException failure){fail(lease,failure instanceof ApprovalFailure f?f.code():"DEPENDENCY_UNAVAILABLE",failure instanceof ApprovalFailure f&&f.code().equals("SNAPSHOT_MISMATCH"));}finally{active.remove(id,lease);}
    }
    private boolean settleSuperseded(ApprovalWork.Operation lease){
        var app=service.existing(lease.applicationId());if(Objects.equals(app.currentOperationId(),lease.id())&&!app.status().terminal())return false;
        var fact=resources.claims(List.of(app)).get(app.id());if(!fact.verified()||fact.state()==ApprovalApplication.ClaimState.ABSENT)return false;
        return store.atomic(()->{var current=store.lock(app.id());work.lock(lease.id());if(!work.owns(lease))return true;
            work.completed(lease,ApprovalWire.map("outcome","TERMINAL","record",Map.of("type","WHOLE","id",current.id()),"resultVersion",Long.toString(current.version()),"effectiveAt",ApprovalWire.time(fact.effectiveAt())),store.now());return true;});
    }
    private void fail(ApprovalWork.Operation lease,String code,boolean blocked){store.atomic(()->{work.failed(lease,code,blocked,store.now());return null;});}
}
