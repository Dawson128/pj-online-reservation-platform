package cn.edu.campus.maintenance.g6;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Component @Profile("!shell") @EnableScheduling
class NotificationWorker {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ServiceCalls calls;
    private final MailDelivery mail;
    private long nextScan=System.nanoTime();
    private final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("g6-delivery-lease").daemon().factory());

    @PreDestroy void shutdown(){heartbeat.shutdownNow();}

    NotificationWorker(JdbcTemplate db,TransactionTemplate tx,ServiceCalls calls,MailDelivery mail){
        this.db=db;this.tx=tx;this.calls=calls;this.mail=mail;
    }

    @Scheduled(fixedDelay=1000)
    void scan(){
        // Fresh inbox deliveries are latency sensitive. The configurable interval governs recovery probes.
        if(System.nanoTime()<nextScan){
            if(Boolean.TRUE.equals(db.queryForObject("select exists(select from g6_operation where status='PENDING')",Boolean.class)))process();
            return;
        }
        int seconds=10;
        try {seconds=calls.config().scanSeconds();}catch(G6Error ignored){/* Existing routes retain their own snapshots. */}
        nextScan=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();
        process();
    }

    private static final String ENVELOPE_ERROR="邮件连接或信封验证失败";
    // A 250 RCPT cannot prove DATA recovery. For DATA/UNKNOWN wait for a later
    // acceptance for this user and G5 account version (email edits bump it), or
    // the original deadline. Without a recovery signal the saved retry budget still applies.
    private static final String PROBE_DUE="""
            n.status in ('QUEUED','UNKNOWN') and n.batch_count>0 and n.next_retry_at>now()
            and n.updated_at<=now()-interval '4 minutes'
            and ((n.last_delivery_outcome='FAILED' and n.error='%s') or exists(
                select from g6_delivery_attempt prior
                join g6_delivery_attempt accepted on accepted.account_version=prior.account_version
                join g6_notification sent on sent.id=accepted.notification_id
                where prior.notification_id=n.id and prior.sequence=n.attempt_count
                  and sent.recipient_id=n.recipient_id and sent.status='SENT' and accepted.outcome='ACCEPTED'
                  and prior.account_version>0
                  and accepted.finished_at>prior.finished_at))
            """.formatted(ENVELOPE_ERROR);
    record Route(UUID event,UUID token,JsonNode envelope,int retries,int attempts){}
    record Delivery(UUID id,UUID recipient,int count,boolean probe,Long recoveryVersion){}
    private static final int[] DELAYS={1,5,15,60,60};

    void process(){
        long end=System.nanoTime()+Duration.ofSeconds(10).toNanos();
        while(System.nanoTime()<end&&!Thread.currentThread().isInterrupted()){
            Route route=tx.execute(t->claim());
            if(route==null)return;
            ServiceCalls.Resolution resolution;
            try {resolution=calls.resolve(route.envelope());}
            catch(RuntimeException ex){
                boolean blocked=ex instanceof G6Error e&&e.status<500;
                defer(route,blocked,"无法完整解析收件人");
                continue;
            }
            var deliveries=tx.execute(t->reconcile(route,resolution));
            if(deliveries==null)continue;
            if(resolution.recipients().isEmpty()){
                defer(route,true,"没有合格的收件人，需人工核验");
                continue;
            }
            boolean postponed=false;
            for(var delivery:deliveries){
                if(System.nanoTime()>=end)break;
                ServiceCalls.Check permit;
                try {
                    permit=calls.check(route.envelope(),delivery.recipient());
                    if(delivery.probe()&&permit!=null){
                        if(delivery.recoveryVersion()!=null&&permit.accountVersion()!=delivery.recoveryVersion())continue;
                        if(!renew(route))break;
                        var probePulse=heartbeat.scheduleAtFixedRate(()->renew(route),5,5,TimeUnit.SECONDS);
                        String address=permit.email();
                        try {if(!mail.acceptsEnvelope(address))continue;}
                        finally {probePulse.cancel(false);}
                        permit=calls.check(route.envelope(),delivery.recipient());
                        if(permit!=null&&(!address.equals(permit.email())||
                                delivery.recoveryVersion()!=null&&permit.accountVersion()!=delivery.recoveryVersion()))continue;
                    }
                }catch(RuntimeException ex){
                    defer(route,ex instanceof G6Error e&&e.status<500,"发送前复验失败，需核验资格");
                    postponed=true;
                    break;
                }
                var checked=permit;
                boolean started=Boolean.TRUE.equals(tx.execute(t->start(route,delivery,checked)));
                if(!started)continue;
                var pulse=heartbeat.scheduleAtFixedRate(()->renew(route),5,5,TimeUnit.SECONDS);
                String outcome;
                try {outcome=mail.send(route.envelope(),delivery.id(),permit.email());}
                finally {pulse.cancel(false);}
                tx.executeWithoutResult(t->{
                    if(renew(route))finish(route,delivery,outcome);
                });
            }
            if(!postponed)completeRoute(route);
        }
    }

    // A successful envelope probe says nothing about SMTP DATA. Expose a recoverable
    // route blocker immediately during long, unobservable waits. Never spend another
    // attempt or erase the delivery deadline just to surface the problem.
    private void completeRoute(Route route){
        db.update("""
                update g6_operation o set status=case when d.stalled then 'BLOCKED' else 'SUCCEEDED' end,
                    version=o.version+1,updated_at=now(),lease=null,next_retry_at=d.due,
                    error=case when d.stalled then '无法确认邮件正文投递恢复，需人工核查。保留自动重试，结果未知时可能重复。' end,
                    failed_since=case when d.stalled then coalesce(o.failed_since,d.since) end
                from (select min(next_retry_at) due,min(updated_at) since,
                         bool_or(status in ('QUEUED','UNKNOWN') and batch_count>0
                            and error is distinct from ? and next_retry_at>=updated_at+interval '5 minutes') stalled
                      from g6_notification where event_id=?) d
                where o.event_id=? and o.lease=?
                """,ENVELOPE_ERROR,route.event(),route.event(),route.token());
    }

    private Route claim(){
        var selected=db.query("""
                select o.event_id,i.envelope,o.retry_limit,o.attempt_count from g6_operation o
                join g6_inbox i using(event_id)
                where o.next_retry_at<=now() or (
                    o.status in ('SUCCEEDED','BLOCKED') and o.next_retry_at is not null and o.updated_at<=now()-interval '1 minute'
                    and exists(select from g6_notification n where n.event_id=o.event_id and %s))
                order by o.next_retry_at,o.updated_at,o.id limit 1 for update of o skip locked
                """.formatted(PROBE_DUE),(rs,i)->new Route(rs.getObject(1,UUID.class),UUID.randomUUID(),calls.json.readTree(rs.getString(2)),
                rs.getInt(3),rs.getInt(4)+1));
        if(selected.isEmpty())return null;
        var route=selected.getFirst();
        db.update("""
                update g6_operation set status='RUNNING',attempt_count=attempt_count+1,lease=?,
                    next_retry_at=now()+interval '30 seconds',updated_at=now(),version=version+1 where event_id=?
                """,route.token(),route.event());
        // A process may die after DATA was accepted but before committing the result.
        for(var stale:deliveries(route,"status='SENDING'"))finish(route,stale,"UNKNOWN");
        return route;
    }

    private boolean renew(Route route){
        return db.update("update g6_operation set next_retry_at=now()+interval '30 seconds' where event_id=? and lease=?",
                route.event(),route.token())==1;
    }

    private void defer(Route route,boolean blocked,String error){
        int delay=switch(route.attempts()){case 1->5;case 2->15;case 3->30;default->60;};
        db.update("""
                update g6_operation set status=?,version=version+1,updated_at=now(),lease=null,
                    failed_since=coalesce(failed_since,now()),error=?,
                    next_retry_at=case when ? then null else now()+?*interval '1 second' end
                where event_id=? and lease=?
                """,blocked?"BLOCKED":"RETRY_WAIT",error,blocked,delay,route.event(),route.token());
    }

    private List<Delivery> deliveries(Route route,String filter){
        return db.query("""
                select id,recipient_id,attempt_count,next_retry_at>now(),
                       case when n.next_retry_at>now() and n.error is distinct from ? then
                           (select account_version from g6_delivery_attempt where notification_id=n.id and sequence=n.attempt_count)
                       end
                from g6_notification n where event_id=? and (%s) order by next_retry_at,id
                """.formatted(filter),(rs,i)->new Delivery(rs.getObject(1,UUID.class),
                rs.getObject(2,UUID.class),rs.getInt(3),rs.getBoolean(4),rs.getObject(5,Long.class)),ENVELOPE_ERROR,route.event());
    }

    private List<Delivery> reconcile(Route route,ServiceCalls.Resolution resolution){
        if(!renew(route))return null;
        db.update("update g6_operation set excluded=?::jsonb where event_id=?",resolution.excluded(),route.event());
        for(var item:deliveries(route,"status in ('QUEUED','UNKNOWN')")){
            if(!resolution.recipients().containsKey(item.recipient()))skip(item);
        }
        resolution.recipients().forEach((user,masked)->db.update("""
                insert into g6_notification(id,event_id,recipient_id,masked_email) values (?,?,?,?)
                on conflict(event_id,recipient_id) do update set status='QUEUED',next_retry_at=now(),
                  version=g6_notification.version+1,updated_at=now()
                where g6_notification.status='SKIPPED_SCOPE'
                """,UUID.randomUUID(),route.event(),user,masked));
        return deliveries(route,"(status in ('QUEUED','UNKNOWN') and next_retry_at<=now()) or ("+PROBE_DUE+")");
    }

    private void skip(Delivery item){
        db.update("""
                update g6_notification set status='SKIPPED_SCOPE',updated_at=now(),version=version+1,
                    next_retry_at=null where id=? and status in ('QUEUED','UNKNOWN')
                """,item.id());
    }

    private boolean start(Route route,Delivery item,ServiceCalls.Check permit){
        if(!renew(route))return false;
        if(permit==null){skip(item);return false;}
        if(db.update("""
                update g6_notification set status='SENDING',updated_at=now(),version=version+1,masked_email=?,
                    next_retry_at=null,attempt_count=attempt_count+1,batch_count=batch_count+1
                where id=? and status in ('QUEUED','UNKNOWN') and attempt_count=?
                """,ServiceCalls.mask(permit.email()),item.id(),item.count())!=1)return false;
        db.update("""
                insert into g6_delivery_attempt(id,notification_id,sequence,possible_duplicate,checked_at,
                        reminder_checked_at,account_version,permission_version)
                values (?,?,?,exists(select 1 from g6_delivery_attempt where notification_id=? and outcome='UNKNOWN'),
                        ?::timestamptz,?::timestamptz,?,?)
                """,UUID.randomUUID(),item.id(),item.count()+1,item.id(),permit.checkedAt(),permit.reminderAt(),
                permit.accountVersion(),permit.permissionVersion());
        return true;
    }

    record Result(String state,String error,Integer minutes){}
    static Result outcome(String delivery,int batch,int retries){
        if("ACCEPTED".equals(delivery))return new Result("SENT",null,null);
        boolean unknown="UNKNOWN".equals(delivery);
        String message=unknown?"结果未知，可能重复":"ENVELOPE_FAILED".equals(delivery)?ENVELOPE_ERROR:"邮件投递失败";
        if(batch>retries)return new Result("FAILED",message,null);
        return new Result(unknown?"UNKNOWN":"QUEUED",message,DELAYS[batch-1]);
    }

    private void finish(Route route,Delivery item,String delivery){
        int batch=db.queryForObject("select batch_count from g6_notification where id=?",Integer.class,item.id());
        var result=outcome(delivery,batch,route.retries());
        if("ENVELOPE_FAILED".equals(delivery))delivery="FAILED";
        db.update("""
                update g6_delivery_attempt set finished_at=now(),outcome=?,error=?,possible_duplicate=possible_duplicate or ?
                where notification_id=? and finished_at is null
                """,delivery,result.error(),"UNKNOWN".equals(delivery),item.id());
        db.update("""
                update g6_notification set status=?,updated_at=now(),version=version+1,last_delivery_outcome=?,
                        error=?,next_retry_at=now()+?::integer*interval '1 minute'
                where id=? and status='SENDING'
                """,result.state(),delivery,result.error(),result.minutes(),item.id());
    }
}
