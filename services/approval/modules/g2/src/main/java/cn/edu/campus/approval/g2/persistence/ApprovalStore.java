package cn.edu.campus.approval.g2.persistence;

import cn.edu.campus.approval.g2.api.G2Enabled;
import cn.edu.campus.approval.g2.application.G2Codecs;
import cn.edu.campus.approval.g2.domain.ApprovalApplication;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** G2-only SQL. Network adapters are forbidden inside these transactions. */
@Repository
@G2Enabled
public class ApprovalStore {
    private final JdbcTemplate jdbc;
    private final G2Codecs codecs;
    private final TransactionTemplate writes;
    private final TransactionTemplate snapshots;
    public ApprovalStore(JdbcTemplate jdbc,G2Codecs codecs,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.codecs=codecs;
        writes=new TransactionTemplate(manager); writes.setTimeout(15);
        snapshots=new TransactionTemplate(manager); snapshots.setReadOnly(true);
        snapshots.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ); snapshots.setTimeout(15);
    }
    public <T> T atomic(Supplier<T> action) { return writes.execute(ignored->action.get()); }
    public <T> T snapshot(Supplier<T> action) { return snapshots.execute(ignored->action.get()); }
    public Instant now() { return jdbc.query("select clock_timestamp()",(rs,i)->rs.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)).getFirst(); }
    public Optional<ApprovalApplication> find(UUID id) {
        return jdbc.query("select payload::text from m2.g2_application where id=?",(rs,i)->
                codecs.read(rs.getString(1),ApprovalApplication.class),id).stream().findFirst();
    }
    public ApprovalApplication lock(UUID id) {
        requireTransaction();
        return jdbc.query("select payload::text from m2.g2_application where id=? for update",(rs,i)->
                codecs.read(rs.getString(1),ApprovalApplication.class),id).stream().findFirst()
                .orElseThrow(()->new ApprovalFailure(404,"NOT_FOUND","申请不存在或不可见"));
    }
    public void insert(ApprovalApplication app) {
        requireTransaction();
        jdbc.update("""
            insert into m2.g2_application(id,version,applicant_id,room_id,start_at,end_at,deadline,status,phase,
              source_version,current_operation_id,created_at,updated_at,payload)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
            """,app.id(),app.version(),app.applicantId(),app.roomId(),time(app.start()),time(app.end()),time(app.deadline()),
                app.status().name(),app.processingPhase().name(),app.sourceVersion(),app.currentOperationId(),time(app.createdAt()),time(app.updatedAt()),codecs.json(app));
    }
    public void save(ApprovalApplication before,ApprovalApplication after) {
        requireTransaction();
        if(before==after) return;
        if(!before.id().equals(after.id())||after.version()!=Math.addExact(before.version(),1))
            throw new IllegalArgumentException("A locked application transition must advance exactly one version");
        int count=jdbc.update("""
            update m2.g2_application set version=?,status=?,phase=?,source_version=?,current_operation_id=?,updated_at=?,payload=?::jsonb
            where id=? and version=?
            """,after.version(),after.status().name(),after.processingPhase().name(),after.sourceVersion(),after.currentOperationId(),
                time(after.updatedAt()),codecs.json(after),after.id(),before.version());
        if(count!=1) throw new ApprovalFailure(409,"VERSION_CONFLICT","申请版本已变化");
    }
    public void history(ApprovalApplication before,ApprovalApplication after,UUID actor,String action,UUID trace,UUID auditEvent) {
        history(before,after,actor,action,trace,auditEvent,after.updatedAt());
    }
    public void history(ApprovalApplication before,ApprovalApplication after,UUID actor,String action,UUID trace,UUID auditEvent,Instant effective) {
        requireTransaction();
        jdbc.update("""
            insert into m2.g2_application_history(id,application_id,aggregate_version,actor_id,action,
              previous_status,next_status,previous_phase,next_phase,reason,occurred_at,trace_id,operation_id,audit_event_id,effective_at,processed_at)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,UUID.randomUUID(),after.id(),after.version(),actor,action,before==null?null:before.status().name(),after.status().name(),
                before==null?null:before.processingPhase().name(),after.processingPhase().name(),after.reason(),time(after.updatedAt()),trace,
                after.currentOperationId()!=null?after.currentOperationId():before==null?null:before.currentOperationId(),auditEvent,time(effective),time(after.updatedAt()));
        int existing=before==null?0:before.decisions().size();
        for(var decision:after.decisions().subList(existing,after.decisions().size()))
            jdbc.update("insert into m2.g2_approval_decision(application_id,level,decision,actor_id,reason,decided_at) values(?,?,?,?,?,?)",
                    after.id(),decision.level(),decision.decision(),decision.actorId(),decision.reason(),time(decision.decidedAt()));
    }
    public List<UUID> roomIds() {
        return jdbc.query("select distinct room_id from m2.g2_application order by room_id",(rs,i)->rs.getObject(1,UUID.class));
    }
    public List<UUID> operationRoomIds(){return jdbc.query("select room_id from (select room_id from m2.g2_application union select room_id from m2.g2_event union select room_id from m2.g2_inbox) s where room_id is not null order by room_id",(r,i)->r.getObject(1,UUID.class));}
    public record Listing(String view,UUID actor,UUID room,String status,java.time.LocalDate date,int level,
                          Set<UUID> managedRooms,Set<UUID> level1Rooms,Set<UUID> level2Rooms) { }
    public record ApplicationPage(List<ApprovalApplication> items,long total) { }
    /** Caller holds a read snapshot; both count and page use exactly the same authorized predicate. */
    public ApplicationPage applications(Listing filter,int page,int size,Instant asOf) {
        requireTransaction();
        var where=new StringBuilder(" where ");var args=new ArrayList<Object>();
        switch(filter.view()) {
            case "OWN" -> {where.append("a.applicant_id=?");args.add(filter.actor());}
            case "MANAGED" -> rooms(where,args,filter.managedRooms());
            case "TASKS" -> {
                where.append("a.phase='NONE' and a.deadline>? and a.applicant_id<>? and not exists (select 1 from m2.g2_approval_decision d where d.application_id=a.id and d.actor_id=?) and (");
                args.add(time(asOf));args.add(filter.actor());args.add(filter.actor());
                where.append("(a.status='PENDING_L1' and ");rooms(where,args,filter.level()==2?Set.of():filter.level1Rooms());
                where.append(") or (a.status='PENDING_L2' and ");rooms(where,args,filter.level()==1?Set.of():filter.level2Rooms());where.append("))");
            }
            default -> throw new IllegalArgumentException("Unknown application view");
        }
        if(filter.room()!=null){where.append(" and a.room_id=?");args.add(filter.room());}
        if(filter.status()!=null){where.append(" and a.status=?");args.add(filter.status());}
        if(filter.date()!=null){
            where.append(" and a.start_at>=? and a.start_at<?");
            args.add(time(filter.date().atStartOfDay().toInstant(java.time.ZoneOffset.ofHours(8))));
            args.add(time(filter.date().plusDays(1).atStartOfDay().toInstant(java.time.ZoneOffset.ofHours(8))));
        }
        long total=jdbc.queryForObject("select count(*) from m2.g2_application a"+where,Long.class,args.toArray());
        args.add(size);args.add((long)(page-1)*size);
        var items=jdbc.query("select a.payload::text from m2.g2_application a"+where+" order by a.created_at desc,a.id limit ? offset ?",
            (rs,i)->codecs.read(rs.getString(1),ApprovalApplication.class),args.toArray());
        return new ApplicationPage(items,total);
    }
    private static void rooms(StringBuilder sql,List<Object> args,Set<UUID> rooms) {
        if(rooms.isEmpty()){sql.append("false");return;}
        sql.append("a.room_id in (").append(String.join(",",Collections.nCopies(rooms.size(),"?"))).append(")");args.addAll(rooms);
    }
    public List<Map<String,Object>> history(UUID application) {
        return jdbc.query("select *,coalesce(effective_at,occurred_at) as effect_clock,coalesce(processed_at,occurred_at) as process_clock from m2.g2_application_history where application_id=? order by occurred_at,id",(r,i)->
            cn.edu.campus.approval.g2.api.ApprovalWire.map("id",r.getObject("id",UUID.class),"actorId",r.getObject("actor_id",UUID.class),
                "actorKind",r.getObject("actor_id")==null?"SYSTEM":"USER","action",r.getString("action"),"fromStatus",r.getString("previous_status"),
                "toStatus",r.getString("next_status"),"effectiveAt",cn.edu.campus.approval.g2.api.ApprovalWire.time(r.getTimestamp("effect_clock").toInstant()),
                "processedAt",cn.edu.campus.approval.g2.api.ApprovalWire.time(r.getTimestamp("process_clock").toInstant()),"reason",r.getString("reason"),
                "operationId",r.getObject("operation_id",UUID.class),"source",Map.of("type","WHOLE","id",application)),application);
    }
    public void serializeRequest(UUID actor,String method,String path,UUID key) {
        requireTransaction();
        jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))",rs->{},actor+"|"+method+"|"+path+"|"+key);
    }
    public record Intent(String digest,UUID applicationId,UUID operationId) { }
    public Optional<Intent> intent(UUID actor,String method,String path,UUID key) {
        return jdbc.query("select request_digest,application_id,operation_id from m2.g2_request_intent where actor_id=? and method=? and path=? and request_key=?",
                (rs,i)->new Intent(rs.getString(1),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class)),actor,method,path,key).stream().findFirst();
    }
    public void accepted(UUID actor,String method,String path,UUID key,String digest,UUID application,UUID operation,Instant now) {
        requireTransaction();
        jdbc.update("insert into m2.g2_request_intent(actor_id,method,path,request_key,request_digest,application_id,operation_id,created_at) values(?,?,?,?,?,?,?,?)",
                actor,method,path,key,digest,application,operation,time(now));
    }
    public record Cached(String digest,int status,String response) { }
    public Optional<Cached> cached(UUID actor,String method,String path,UUID key,Instant now) {
        return jdbc.query("select request_digest,http_status,response::text from m2.g2_idempotency_response where actor_id=? and method=? and path=? and request_key=? and expires_at>?",
                (rs,i)->new Cached(rs.getString(1),rs.getInt(2),rs.getString(3)),actor,method,path,key,time(now)).stream().findFirst();
    }
    public void cache(UUID actor,String method,String path,UUID key,String digest,int status,Object response,Instant now) {
        requireTransaction();
        jdbc.update("""
            insert into m2.g2_idempotency_response(actor_id,method,path,request_key,request_digest,http_status,response,expires_at)
            values(?,?,?,?,?,?,?::jsonb,?) on conflict(actor_id,method,path,request_key)
            do update set request_digest=excluded.request_digest,http_status=excluded.http_status,response=excluded.response,expires_at=excluded.expires_at
            """,actor,method,path,key,digest,status,codecs.json(response),time(now.plusSeconds(86400)));
    }
    public List<UUID> due(int limit) {
        return jdbc.query("""
            select id from m2.g2_application
            where ((status in ('PENDING_L1','PENDING_L2') and phase='NONE' and deadline<=clock_timestamp())
               or (status='ACQUIRING' and phase='ACQUIRING' and deadline<=clock_timestamp())
               or (status='APPROVED' and phase='NONE' and end_at<=clock_timestamp()))
            order by least(deadline,end_at),id limit ?
            """,(rs,i)->rs.getObject(1,UUID.class),limit);
    }
    public static Timestamp time(Instant time) { return time==null?null:Timestamp.from(time); }
    private static void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("G2 write requires an explicit transaction");
    }
}
