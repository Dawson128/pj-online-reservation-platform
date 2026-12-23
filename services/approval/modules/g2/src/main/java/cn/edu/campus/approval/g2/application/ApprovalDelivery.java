package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.persistence.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;

/** Event acceptance is independent of business approval. Stable event ids survive every retry/restart. */
@Component @G2Enabled
public class ApprovalDelivery implements org.springframework.beans.factory.DisposableBean {
    public record Lease(UUID id,UUID eventId,UUID worker,UUID trace,int attempts,Instant occurredAt,String envelope){}
    private final ApprovalStore store;private final JdbcTemplate db;private final G2Codecs json;private final URI endpoint;private final String token;
    private final Map<UUID,Lease> active=new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.Semaphore permits=new java.util.concurrent.Semaphore(1);
    private final java.util.concurrent.ExecutorService workers=java.util.concurrent.Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("g2-outbox-",0).factory());
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ApprovalDelivery.class);
    public ApprovalDelivery(ApprovalStore store,JdbcTemplate db,G2Codecs json,Environment env){
        this.store=store;this.db=db;this.json=json;var base=URI.create(env.getRequiredProperty("G6_BASE_URL"));token=env.getRequiredProperty("G6_SERVICE_G2_TOKEN");
        if(base.getHost()==null||base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||!Set.of("","/").contains(base.getPath())||token.length()<32||token.length()>256
            ||!(base.getScheme().equals("https")||base.getScheme().equals("http")&&env.getProperty("G2_ALLOW_INTERNAL_HTTP",Boolean.class,false)))throw new IllegalStateException("Invalid G2 event delivery configuration");endpoint=base.resolve("/internal/events");
    }
    public Optional<Lease> claim(){return store.atomic(()->{
        var rows=db.query("""
            select o.id,o.event_id,o.attempt_count,e.occurred_at,e.envelope::text from m2.g2_outbox o join m2.g2_event e using(event_id)
            where o.status='PENDING' or (o.status='RETRY_WAIT' and o.next_retry_at<=clock_timestamp())
              or (o.status='RUNNING' and o.lease_until<=clock_timestamp()) order by e.occurred_at,o.id limit 1 for update of o skip locked
            """,(r,i)->new Lease(r.getObject(1,UUID.class),r.getObject(2,UUID.class),UUID.randomUUID(),UUID.fromString(json.read(r.getString(5),JsonNode.class).path("traceId").asString()),r.getInt(3)+1,r.getTimestamp(4).toInstant(),r.getString(5)));
        if(rows.isEmpty())return Optional.empty();var lease=rows.getFirst();db.update("update m2.g2_outbox set status='RUNNING',worker_token=?,lease_until=clock_timestamp()+interval '30 seconds',version=version+1,updated_at=clock_timestamp(),attempt_count=attempt_count+1,next_retry_at=null where id=?",lease.worker(),lease.id());return Optional.of(lease);
    });}
    @Scheduled(fixedDelay=1000) public void tick(){
        long budget=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        try{for(int i=0;i<8&&System.nanoTime()<budget;i++){
            if(!permits.tryAcquire())break;
            Optional<Lease> lease;
            try{lease=claim();}catch(RuntimeException unavailable){permits.release();throw unavailable;}
            if(lease.isEmpty()){permits.release();break;}
            try{workers.execute(()->{try{send(lease.get());}catch(RuntimeException failure){LOG.warn("G2 event result persistence unavailable for {}",lease.get().id());}finally{permits.release();}});}
            catch(java.util.concurrent.RejectedExecutionException closing){permits.release();break;}
        }}catch(RuntimeException failure){LOG.warn("G2 outbox cycle unavailable: {}",failure.getClass().getSimpleName());}
    }
    @Override public void destroy(){workers.shutdownNow();}
    @Scheduled(fixedDelay=5000) public void heartbeat(){for(var lease:active.values())try{db.update("update m2.g2_outbox set lease_until=clock_timestamp()+interval '30 seconds' where id=? and status='RUNNING' and worker_token=?",lease.id(),lease.worker());}catch(RuntimeException failure){LOG.warn("G2 outbox heartbeat unavailable");}}
    public void send(Lease lease){
        active.put(lease.id(),lease);boolean accepted=false,blocked=false;String code="DEPENDENCY_UNAVAILABLE";
        try{
            var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8)).header("Authorization","Bearer "+token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(lease.envelope())).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()){
                byte[] bytes=stream.readNBytes(65537);if(bytes.length>65536)throw new IllegalArgumentException();var body=json.read(new String(bytes,java.nio.charset.StandardCharsets.UTF_8),JsonNode.class).path("data");
                accepted=response.statusCode()==200&&body.path("accepted").isBoolean()&&body.path("accepted").asBoolean()&&body.path("duplicate").isBoolean()&&lease.eventId().toString().equals(body.path("eventId").asString(""));
                blocked=Set.of(400,403).contains(response.statusCode());if(blocked)code=response.statusCode()==400?"VALIDATION_ERROR":"FORBIDDEN";
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}catch(java.io.IOException|RuntimeException failure){/* Unknown acknowledgement remains retryable. */}
        finally{active.remove(lease.id(),lease);}
        boolean ok=accepted,hard=blocked;String errorCode=code;
        store.atomic(()->{Instant now=store.now();int seconds=lease.attempts()==1?5:lease.attempts()==2?15:lease.attempts()==3?30:60;
            db.update("""
                update m2.g2_outbox set status=?,version=version+1,updated_at=?,accepted_at=?,lease_until=null,worker_token=null,
                  error=?::jsonb,next_retry_at=?,needs_attention=? where id=? and status='RUNNING' and worker_token=?
                """,ok?"DELIVERED":hard?"BLOCKED":"RETRY_WAIT",ApprovalStore.time(now),ok?ApprovalStore.time(now):null,
                ok?null:json.json(ApprovalWork.error(errorCode,hard?"事件被拒绝，检查契约或凭据后恢复":"尚未确认事件收件，保留原事件继续重试",lease.trace(),lease.id())),ok||hard?null:ApprovalStore.time(now.plusSeconds(seconds)),!ok&&(hard||now.isAfter(lease.occurredAt().plusSeconds(300))),lease.id(),lease.worker());return null;});
    }
}
