package cn.edu.campus.approval.g2.persistence;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.application.*;
import cn.edu.campus.approval.g2.domain.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import static cn.edu.campus.approval.g2.persistence.ApprovalStore.time;

/** Durable commands, lease ownership and event facts; only G2 tables are accessed. */
@Repository @G2Enabled
public class ApprovalWork {
    private final JdbcTemplate db; private final G2Codecs json;private final ApprovalEvents events;
    public ApprovalWork(JdbcTemplate db,G2Codecs json,ApprovalEvents events){this.db=db;this.json=json;this.events=events;}
    public record Operation(UUID id,long version,UUID applicationId,UUID roomId,long sourceVersion,UUID actorId,UUID trace,
        String kind,String terminal,String phase,String status,Instant acceptedAt,Instant updatedAt,int attempts,
        Instant retryAt,UUID worker,String digest,String command,String error,String result,boolean attention) {}
    private Operation row(ResultSet r,int ignored)throws SQLException {
        return new Operation(r.getObject("id",UUID.class),r.getLong("version"),r.getObject("application_id",UUID.class),r.getObject("room_id",UUID.class),
            r.getLong("source_version"),r.getObject("actor_id",UUID.class),r.getObject("trace_id",UUID.class),r.getString("command_kind"),r.getString("terminal_status"),
            r.getString("phase"),r.getString("status"),r.getTimestamp("accepted_at").toInstant(),r.getTimestamp("updated_at").toInstant(),r.getInt("attempt_count"),
            instant(r,"next_retry_at"),r.getObject("worker_token",UUID.class),r.getString("request_digest"),r.getString("command"),r.getString("error"),r.getString("result"),r.getBoolean("needs_attention"));
    }
    private static Instant instant(ResultSet r,String name)throws SQLException {var t=r.getTimestamp(name);return t==null?null:t.toInstant();}
    public Optional<Operation> find(UUID id){return db.query("select * from m2.g2_operation where id=?",this::row,id).stream().findFirst();}
    public Operation lock(UUID id){return db.query("select * from m2.g2_operation where id=? for update",this::row,id).stream().findFirst().orElseThrow(()->new ApprovalFailure(404,"NOT_FOUND","操作不存在"));}
    public List<Operation> scan(){return db.query("select * from m2.g2_operation order by accepted_at desc,id",this::row);}
    public void accept(ApprovalApplication a,UUID actor,UUID trace,String kind,ApprovalApplication.Status terminal) {
        UUID id=Objects.requireNonNull(a.currentOperationId());
        var command=ApprovalWire.map("operationId",id,"sourceVersion",Long.toString(a.sourceVersion()),"action",kind.equals("EXPIRE")?"EXPIRE_IF_NOT_APPROVED":"SET_STATE",
            "roomId",a.roomId(),"application",ApprovalResources.snapshot(a),"actorUserId",actor,"reason",a.reason()==null?"整室申请资源处理":a.reason(),"traceId",trace);
        if(!kind.equals("EXPIRE"))command.put("desiredState",kind.equals("ACQUIRE")?"ACTIVE":"RELEASED");
        db.update("""
            insert into m2.g2_operation(id,application_id,room_id,source_version,actor_id,trace_id,command_kind,
              terminal_status,phase,accepted_at,updated_at,request_digest,command)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
            """,id,a.id(),a.roomId(),a.sourceVersion(),actor,trace,kind,terminal==null?null:terminal.name(),a.processingPhase().name(),time(a.updatedAt()),time(a.updatedAt()),json.digest(command),json.json(command));
    }
    public List<UUID> ready(int limit){return db.query("""
        select id from m2.g2_operation where status='PENDING' or (status='RETRY_WAIT' and next_retry_at<=clock_timestamp())
          or (status='RUNNING' and lease_until<=clock_timestamp()) order by accepted_at,id limit ?
        """,(r,i)->r.getObject(1,UUID.class),limit);}
    public Optional<Operation> claim(UUID id,Instant now){
        UUID token=UUID.randomUUID();
        return db.query("""
            update m2.g2_operation set status='RUNNING',worker_token=?,lease_until=?,attempt_count=attempt_count+1,
                version=version+1,updated_at=?,next_retry_at=null
            where id=? and (status='PENDING' or (status='RETRY_WAIT' and next_retry_at<=?) or (status='RUNNING' and lease_until<=?)) returning *
            """,this::row,token,time(now.plusSeconds(30)),time(now),id,time(now),time(now)).stream().findFirst();
    }
    public void heartbeat(Operation lease){db.update("update m2.g2_operation set lease_until=clock_timestamp()+interval '30 seconds' where id=? and status='RUNNING' and worker_token=?",lease.id(),lease.worker());}
    public void completed(Operation lease,Object result,Instant now){
        int changed=db.update("""
            update m2.g2_operation set status='SUCCEEDED',version=version+1,updated_at=?,lease_until=null,worker_token=null,
              result=?::jsonb,error=null,next_retry_at=null,needs_attention=false where id=? and status='RUNNING' and worker_token=?
            """,time(now),json.json(result),lease.id(),lease.worker());
        if(changed!=1)throw new IllegalStateException("G2 operation lease lost");
    }
    public boolean owns(Operation lease){return db.queryForObject("select count(*) from m2.g2_operation where id=? and status='RUNNING' and worker_token=?",Integer.class,lease.id(),lease.worker())==1;}
    public void failed(Operation lease,String code,boolean blocked,Instant now){
        int seconds=lease.attempts()==1?5:lease.attempts()==2?15:lease.attempts()==3?30:60;
        var error=error(code,blocked?"原操作需要管理员检查配置或契约后恢复":"依赖结果尚不能确定，继续核验原操作",lease.trace(),lease.id());
        db.update("""
            update m2.g2_operation set status=?,version=version+1,updated_at=?,lease_until=null,worker_token=null,
              error=?::jsonb,next_retry_at=?,needs_attention=? where id=? and status='RUNNING' and worker_token=?
            """,blocked?"BLOCKED":"RETRY_WAIT",time(now),json.json(error),blocked?null:time(now.plusSeconds(seconds)),blocked||now.isAfter(lease.acceptedAt().plusSeconds(300)),lease.id(),lease.worker());
    }
    public static Map<String,Object> error(String code,String message,UUID trace,UUID operation){return ApprovalWire.map("code",code,"message",message,"traceId",trace,"details",ApprovalWire.map("fields",List.of(),"conflicts",List.of(),"currentVersion",null,"operationId",operation,"retryAfterSeconds",null));}
    public void retry(Operation before,Instant now){
        if(!Set.of("BLOCKED","RETRY_WAIT").contains(before.status()))throw ApprovalFailure.conflict("仅可恢复阻塞或等待重试的原操作");
        db.update("update m2.g2_operation set status='PENDING',version=version+1,updated_at=?,next_retry_at=null,error=null,needs_attention=false where id=?",time(now),before.id());
    }
    public UUID event(ApprovalApplication before,ApprovalApplication after,UUID actor,UUID trace,String action,String type,Map<String,Object> payload){
        return event(before,after,actor,trace,action,type,payload,after.updatedAt());
    }
    public UUID event(ApprovalApplication before,ApprovalApplication after,UUID actor,UUID trace,String action,String type,Map<String,Object> payload,Instant recordedAt){
        UUID id=UUID.randomUUID(); UUID operation=after.currentOperationId()!=null?after.currentOperationId():before==null?null:before.currentOperationId();
        var source=ApprovalWire.map("type","WHOLE","id",after.id());
        var audit=ApprovalWire.map("id",id,"producer","G2","source",source,"roomId",after.roomId(),"scopeKind","ROOM","actorId",actor,"actorKind",actor==null?"SYSTEM":"USER",
            "action",action,"before",before==null?List.of():List.of(ApprovalWire.map("name","status","value",before.status().name()),ApprovalWire.map("name","processingPhase","value",before.processingPhase().name())),
            "after",List.of(ApprovalWire.map("name","status","value",after.status().name()),ApprovalWire.map("name","processingPhase","value",after.processingPhase().name())),
            "reason",null,"result","SUCCESS","errorCode",null,"effectiveAt",ApprovalWire.time(action.equals("operation:recover")?recordedAt:effect(after)),"processedAt",ApprovalWire.time(recordedAt),"traceId",trace,"operationId",operation);
        var envelope=ApprovalWire.map("eventId",id,"eventType",type,"schemaVersion",1,"producer","G2","aggregate",source,"aggregateVersion",Long.toString(after.version()),
            "roomId",after.roomId(),"occurredAt",ApprovalWire.time(recordedAt),"actorId",actor,"actorKind",actor==null?"SYSTEM":"USER","traceId",trace,"operationId",operation,"audit",audit,"payload",payload);
        String serialized=json.json(envelope);events.outgoing(serialized);
        db.update("insert into m2.g2_event(event_id,event_type,source_id,source_version,room_id,occurred_at,envelope) values(?,?,?,?,?,?,?::jsonb)",id,type,after.id(),after.version(),after.roomId(),time(recordedAt),serialized);
        db.update("insert into m2.g2_outbox(id,event_id) values(?,?)",UUID.randomUUID(),id); return id;
    }
    public static Instant effect(ApprovalApplication a){return a.processingPhase()==ApprovalApplication.Phase.NONE&&a.claim().verified()&&a.claim().effectiveAt()!=null?a.claim().effectiveAt():a.updatedAt();}
    public UUID operationalAudit(String sourceType,UUID sourceId,long aggregateVersion,UUID room,UUID actor,UUID trace,UUID operation,
            String action,String result,String errorCode,String before,String after,Instant now){
        if(!Set.of("WHOLE","SYSTEM").contains(sourceType))throw new IllegalArgumentException("G2 audit source is not owned");
        UUID id=UUID.randomUUID();var source=ApprovalWire.map("type",sourceType,"id",sourceId);
        var audit=ApprovalWire.map("id",id,"producer","G2","source",source,"roomId",room,"scopeKind",room==null?"SYSTEM":"ROOM","actorId",actor,"actorKind",actor==null?"SYSTEM":"USER",
            "action",action,"before",before==null?List.of():List.of(ApprovalWire.map("name","operation.status","value",before)),
            "after",after==null?List.of():List.of(ApprovalWire.map("name","operation.status","value",after)),"reason",null,"result",result,"errorCode",errorCode,
            "effectiveAt",ApprovalWire.time(now),"processedAt",ApprovalWire.time(now),"traceId",trace,"operationId",operation);
        var envelope=ApprovalWire.map("eventId",id,"eventType","AuditRecorded","schemaVersion",1,"producer","G2","aggregate",source,"aggregateVersion",Long.toString(aggregateVersion),
            "roomId",room,"occurredAt",ApprovalWire.time(now),"actorId",actor,"actorKind",actor==null?"SYSTEM":"USER","traceId",trace,"operationId",operation,"audit",audit,"payload",Map.of());
        String serialized=json.json(envelope);events.outgoing(serialized);
        db.update("insert into m2.g2_event(event_id,event_type,source_id,source_version,room_id,occurred_at,envelope) values(?,'AuditRecorded',?,?,?,?,?::jsonb)",id,sourceId,aggregateVersion,room,time(now),serialized);
        db.update("insert into m2.g2_outbox(id,event_id) values(?,?)",UUID.randomUUID(),id);return id;
    }
}
