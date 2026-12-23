package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.domain.*;
import cn.edu.campus.approval.g2.persistence.*;
import cn.edu.campus.approval.g5.api.*;
import cn.edu.campus.approval.g5.api.OperationFacts.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.edu.campus.approval.g2.api.ApprovalWire.*;

/** Same-service aggregation consumes G5 public ports only. Scope precedes every count and page. */
@Service @G2Enabled
public class ApprovalOperations {
    private final ApprovalStore store;private final ApprovalWork work;private final ApprovalAccess access;private final JdbcTemplate db;private final G2Codecs json;
    private final OperationReadPort g5;private final OperationRecoveryPort recoverG5;private final cn.edu.campus.approval.g5.api.OutboxReadPort g5Outbox;
    private final cn.edu.campus.approval.g2.api.OutboxReadPort ownOutbox;
    public ApprovalOperations(ApprovalStore store,ApprovalWork work,ApprovalAccess access,JdbcTemplate db,G2Codecs json,OperationReadPort g5,OperationRecoveryPort recoverG5,cn.edu.campus.approval.g5.api.OutboxReadPort g5Outbox,cn.edu.campus.approval.g2.api.OutboxReadPort ownOutbox){this.store=store;this.work=work;this.access=access;this.db=db;this.json=json;this.g5=g5;this.recoverG5=recoverG5;this.g5Outbox=g5Outbox;this.ownOutbox=ownOutbox;}
    public record Delivery(UUID id,long version,UUID application,String sourceType,long aggregateVersion,UUID room,UUID actor,UUID event,String status,Instant occurred,Instant updated,Instant accepted,int attempts,Instant next,String error,boolean attention){}
    public record Incoming(UUID id,long version,UUID application,UUID room,UUID actor,String status,Instant accepted,Instant updated,int attempts,Instant next,String error,boolean attention,String result){}
    private List<Delivery> deliveries(){return db.query("select o.*,e.source_id,e.source_version,e.room_id,e.occurred_at,e.envelope->>'actorId' as event_actor,e.envelope->'aggregate'->>'type' as source_type from m2.g2_outbox o join m2.g2_event e using(event_id) order by e.occurred_at desc,o.id",(r,i)->new Delivery(r.getObject("id",UUID.class),r.getLong("version"),r.getObject("source_id",UUID.class),r.getString("source_type"),r.getLong("source_version"),r.getObject("room_id",UUID.class),r.getString("event_actor")==null?null:UUID.fromString(r.getString("event_actor")),r.getObject("event_id",UUID.class),r.getString("status"),r.getTimestamp("occurred_at").toInstant(),r.getTimestamp("updated_at").toInstant(),r.getTimestamp("accepted_at")==null?null:r.getTimestamp("accepted_at").toInstant(),r.getInt("attempt_count"),r.getTimestamp("next_retry_at")==null?null:r.getTimestamp("next_retry_at").toInstant(),r.getString("error"),r.getBoolean("needs_attention")));}
    private List<Incoming> incoming(){return db.query("select event_id,version,application_id,room_id,envelope->>'actorId' as actor_id,status,accepted_at,updated_at,attempt_count,next_retry_at,error::text,needs_attention,result::text from m2.g2_inbox order by accepted_at desc,event_id",(r,i)->new Incoming(r.getObject("event_id",UUID.class),r.getLong("version"),r.getObject("application_id",UUID.class),r.getObject("room_id",UUID.class),r.getString("actor_id")==null?null:UUID.fromString(r.getString("actor_id")),r.getString("status"),r.getTimestamp("accepted_at").toInstant(),r.getTimestamp("updated_at").toInstant(),r.getInt("attempt_count"),r.getTimestamp("next_retry_at")==null?null:r.getTimestamp("next_retry_at").toInstant(),r.getString("error"),r.getBoolean("needs_attention"),r.getString("result")));}
    private ApprovalAccess.Prepared prepare(ApprovalAccess.Context actor,UUID extra){var rooms=new ArrayList<>(store.operationRoomIds());if(extra!=null&&!rooms.contains(extra))rooms.add(extra);rooms.add(null);return access.prepare(actor,rooms,List.of("operation:read","operation:recover"));}
    private Operation dto(ApprovalWork.Operation row,ApprovalAccess.Prepared p){
        return resource(row,json,recoverable(p,row.roomId(),row.status()));
    }
    public static Operation resource(ApprovalWork.Operation row,G2Codecs json,List<String> allowed){
        var result=row.result()==null?null:json.read(row.result(),Result.class);var error=row.error()==null?null:json.read(row.error(),AuthResponses.Error.class);
        return new Operation(row.id(),Long.toString(row.version()),time(row.acceptedAt()),time(row.updatedAt()),"G2",new Ref("WHOLE",row.applicationId()),row.roomId(),"ROOM","RESOURCE",null,row.actorId(),row.id(),row.status(),row.status().equals("SUCCEEDED")?"NONE":row.phase(),time(row.acceptedAt()),row.attempts(),time(row.retryAt()),error,row.attention(),result,"/api/m2/operations/"+row.id(),allowed);
    }
    private Operation dto(Delivery row,ApprovalAccess.Prepared p){
        String status=row.status().equals("DELIVERED")?"SUCCEEDED":row.status();var source=new Ref(row.sourceType(),row.application());
        return new Operation(row.id(),Long.toString(row.version()),time(row.occurred()),time(row.updated()),"G2",source,row.room(),row.room()==null?"SYSTEM":"ROOM","OTHER",null,row.actor(),row.id(),status,"NONE",time(row.occurred()),row.attempts(),time(row.next()),row.error()==null?null:json.read(row.error(),AuthResponses.Error.class),row.attention(),row.accepted()==null?null:new Result("APPLIED",source,Long.toString(row.aggregateVersion()),time(row.accepted())),"/api/m2/operations/"+row.id(),recoverable(p,row.room(),status));
    }
    private Operation dto(Incoming row,ApprovalAccess.Prepared p){return new Operation(row.id(),Long.toString(row.version()),time(row.accepted()),time(row.updated()),"G2",new Ref("WHOLE",row.application()),row.room(),"ROOM","OTHER",null,row.actor(),row.id(),row.status(),row.status().equals("SUCCEEDED")?"NONE":"VERIFYING",time(row.accepted()),row.attempts(),time(row.next()),row.error()==null?null:json.read(row.error(),AuthResponses.Error.class),row.attention(),row.result()==null?null:json.read(row.result(),Result.class),"/api/m2/operations/"+row.id(),recoverable(p,row.room(),row.status()));}
    private static List<String> recoverable(ApprovalAccess.Prepared p,UUID room,String status){return p!=null&&p.allows(room,"operation:read")&&p.allows(room,"operation:recover")&&Set.of("BLOCKED","RETRY_WAIT").contains(status)?List.of("operation:recover"):List.of();}
    public Operation get(ApprovalAccess.Context actor,UUID id){
        var resource=work.find(id);var delivery=deliveries().stream().filter(d->d.id().equals(id)).findFirst();var received=incoming().stream().filter(d->d.id().equals(id)).findFirst();if(resource.isEmpty()&&delivery.isEmpty()&&received.isEmpty())return g5.get(actor.principal(),id);
        UUID room=resource.map(ApprovalWork.Operation::roomId).orElseGet(()->delivery.isPresent()?delivery.get().room():received.orElseThrow().room());UUID owner=resource.map(ApprovalWork.Operation::actorId).orElse(null);
        var p=access.prepare(actor,Arrays.asList(room),List.of("operation:read","operation:recover"));
        // Delivery acknowledgements are operator-only. The applicant may read the accepted business operation.
        if(!p.allows(room,"operation:read")&&!(resource.isPresent()&&actor.principal().userId().equals(owner)))throw missing();
        return store.snapshot(()->{p.fresh(store.now());return current(id,p);});
    }
    public Map<String,Object> list(ApprovalAccess.Context actor,Map<String,String> q,int page,int size){
        ApprovalAccess.requireAction(actor.principal(),"operation:read");UUID room=q.containsKey("roomId")?uuid(q.get("roomId"),"roomId"):null;
        if(q.containsKey("ownerGroup")&&!Set.of("G2","G5").contains(q.get("ownerGroup")))throw ApprovalFailure.invalid("ownerGroup","本服务只有G2和G5操作");
        String status=option(q,"status",Set.of("PENDING","RUNNING","RETRY_WAIT","SUCCEEDED","BLOCKED")),category=option(q,"category",Set.of("RESOURCE","NOTIFICATION_ROUTE","OTHER")),sourceType=option(q,"sourceType",Set.of("PERSONAL","WHOLE","REPAIR","ADMIN","ACCOUNT","CONFIG","SYSTEM"));
        UUID source=q.containsKey("sourceId")?uuid(q.get("sourceId"),"sourceId"):null;Boolean attention=null;
        if(q.containsKey("needsAttention")){if(!Set.of("true","false").contains(q.get("needsAttention")))throw ApprovalFailure.invalid("needsAttention","须为true或false");attention=Boolean.valueOf(q.get("needsAttention"));}
        Instant clock=store.now(),from=clock.minusSeconds(7*86400),to=clock;
        if(q.containsKey("createdFrom")||q.containsKey("createdTo")){from=instant(q.get("createdFrom"),"createdFrom");to=instant(q.get("createdTo"),"createdTo");if(!from.isBefore(to)||Duration.between(from,to).compareTo(Duration.ofDays(31))>0)throw ApprovalFailure.invalid("createdFrom","时间范围须为1—31天内半开区间");}
        var p=prepare(actor,room);if(room!=null)access.require(p,room,"operation:read");
        Instant begin=from,end=to;Boolean att=attention;
        return store.snapshot(()->{
            Instant now=store.now();p.fresh(now);var all=new ArrayList<Operation>();
            if(!"G5".equals(q.get("ownerGroup"))){for(var row:work.scan())if(p.allows(row.roomId(),"operation:read"))all.add(dto(row,p));for(var row:deliveries())if(p.allows(row.room(),"operation:read"))all.add(dto(row,p));for(var row:incoming())if(p.allows(row.room(),"operation:read"))all.add(dto(row,p));}
            if(room==null&&!"G2".equals(q.get("ownerGroup"))&&p.allows(null,"operation:read")){
                var query=new HashMap<String,Object>();query.put("pageSize",100);query.put("createdFrom",time(begin));query.put("createdTo",time(end));query.put("ownerGroup","G5");
                for(int n=1;;n++){query.put("page",n);var part=g5.list(actor.principal(),query);all.addAll(part.items());if((long)n*100>=part.total())break;}
            }
            all.removeIf(o->room!=null&&!room.equals(o.roomId())||status!=null&&!status.equals(o.status())||category!=null&&!category.equals(o.category())||sourceType!=null&&!sourceType.equals(o.source().type())||source!=null&&!source.equals(o.source().id())||att!=null&&att!=o.needsAttention()||at(o.createdAt()).isBefore(begin)||!at(o.createdAt()).isBefore(end));
            all.sort(Comparator.comparing((Operation o)->at(o.createdAt())).reversed().thenComparing(o->o.id().toString()));return ApprovalService.page(all,page,size,now);
        });
    }
    public Metrics metrics(ApprovalAccess.Context actor,UUID room){
        ApprovalAccess.requireAction(actor.principal(),"operation:read");var p=prepare(actor,room);if(room!=null)access.require(p,room,"operation:read");
        return store.snapshot(()->{
            Instant now=store.now();p.fresh(now);var operations=new ArrayList<Operation>();var outboxes=new ArrayList<Delivery>();
            for(var row:work.scan())if(!row.status().equals("SUCCEEDED")&&p.allows(row.roomId(),"operation:read")&&(room==null||room.equals(row.roomId())))operations.add(dto(row,p));
            for(var row:deliveries())if(!row.status().equals("DELIVERED")&&p.allows(row.room(),"operation:read")&&(room==null||room.equals(row.room()))){outboxes.add(row);operations.add(dto(row,p));}
            for(var row:incoming())if(!row.status().equals("SUCCEEDED")&&p.allows(row.room(),"operation:read")&&(room==null||room.equals(row.room())))operations.add(dto(row,p));
            var refs=new ArrayList<PendingRef>();for(var op:operations)refs.add(new PendingRef("OPERATION",op.id(),op.acceptedAt(),op.statusUrl()));
            for(var row:outboxes)refs.add(new PendingRef("OUTBOX",row.id(),time(row.occurred()),"/api/m3/admin/outbox-references/"+row.id()+"?module=m2&ownerGroup=G2"));
            int pending=operations.size(),attention=(int)operations.stream().filter(Operation::needsAttention).count(),outbox=outboxes.size();Integer oldestOutbox=outboxes.stream().map(r->age(r.occurred(),now)).max(Integer::compare).orElse(null);
            if(room==null&&p.allows(null,"operation:read")){
                var counters=g5.metrics(actor.principal(),null).operations();pending+=counters.pendingCount();attention+=counters.attentionCount();outbox+=counters.outboxCount();
                if(counters.oldestOutboxAgeSeconds()!=null)oldestOutbox=oldestOutbox==null?counters.oldestOutboxAgeSeconds():Math.max(oldestOutbox,counters.oldestOutboxAgeSeconds());
                if(counters.oldestPendingRef()!=null)refs.add(counters.oldestPendingRef());
            }
            var first=refs.stream().min(Comparator.comparing((PendingRef r)->at(r.since())).thenComparing(PendingRef::kind).thenComparing(r->r.id().toString())).orElse(null);
            return new Metrics(time(now),new Counters(pending,attention,outbox,oldestOutbox,first==null?null:age(at(first.since()),now),first),null);
        });
    }
    public ApprovalService.Response retry(ApprovalAccess.Context actor,UUID id,UUID key,Map<String,Object> body){
        fields(body,"expectedVersion","reason");long expected=version(body.get("expectedVersion"));String reason=text(body,"reason",1000);
        var resource=work.find(id);var delivery=deliveries().stream().filter(d->d.id().equals(id)).findFirst();var received=incoming().stream().filter(d->d.id().equals(id)).findFirst();
        if(resource.isEmpty()&&delivery.isEmpty()&&received.isEmpty())return new ApprovalService.Response(200,new AuthResponses.Ok<>(recoverG5.retry(actor.principal(),id,body,key),actor.trace()),false);
        UUID application=resource.map(ApprovalWork.Operation::applicationId).orElseGet(()->delivery.isPresent()?delivery.get().application():received.orElseThrow().application());UUID room=resource.map(ApprovalWork.Operation::roomId).orElseGet(()->delivery.isPresent()?delivery.get().room():received.orElseThrow().room());
        var p=access.prepare(actor,Arrays.asList(room),List.of("operation:read","operation:recover"));access.require(p,room,"operation:read");access.require(p,room,"operation:recover");
        String path="/api/m2/admin/operations/"+id+"/retry",digest=json.digest(map("expectedVersion",Long.toString(expected),"reason",reason));
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);var app=store.find(application).isPresent()?store.lock(application):null;
            Instant now=store.now();p.fresh(now);
            var cached=store.cached(actor.principal().userId(),"POST",path,key,now);if(cached.isPresent()){if(!json.sameDigest(cached.get().digest(),digest))throw new ApprovalFailure(409,"IDEMPOTENCY_CONFLICT","同一幂等键的恢复正文不同");return new ApprovalService.Response(200,json.read(cached.get().response(),Object.class),true);}
            var old=db.queryForList("select request_digest from m2.g2_recovery_request where actor_id=? and request_key=? and operation_id=?",String.class,actor.principal().userId(),key,id);
            if(!old.isEmpty()){if(!json.sameDigest(old.getFirst(),digest))throw new ApprovalFailure(409,"IDEMPOTENCY_CONFLICT","同一幂等键的恢复正文不同");return new ApprovalService.Response(200,new AuthResponses.Ok<>(current(id,p),actor.trace()),true);}
            String beforeStatus;
            if(resource.isPresent()){
                var locked=work.lock(id);now=store.now();p.fresh(now);if(locked.version()!=expected)throw new ApprovalFailure(409,"VERSION_CONFLICT","操作版本已变化").withState(locked.version(),id);work.retry(locked,now);
                beforeStatus=locked.status();
            }else if(delivery.isPresent()){
                var locked=db.queryForList("select version,status from m2.g2_outbox where id=? for update",id).getFirst();
                now=store.now();p.fresh(now);
                if(((Number)locked.get("version")).longValue()!=expected)throw new ApprovalFailure(409,"VERSION_CONFLICT","操作版本已变化").withState(((Number)locked.get("version")).longValue(),id);
                if(!Set.of("BLOCKED","RETRY_WAIT").contains(locked.get("status")))throw ApprovalFailure.conflict("仅可恢复阻塞或等待重试的事件");
                beforeStatus=(String)locked.get("status");
                db.update("update m2.g2_outbox set status='PENDING',version=version+1,updated_at=?,next_retry_at=null,error=null,needs_attention=false where id=?",ApprovalStore.time(now),id);
            }else{
                var locked=db.queryForList("select version,status from m2.g2_inbox where event_id=? for update",id).getFirst();
                now=store.now();p.fresh(now);
                if(((Number)locked.get("version")).longValue()!=expected)throw new ApprovalFailure(409,"VERSION_CONFLICT","收件恢复版本已变化").withState(((Number)locked.get("version")).longValue(),id);
                if(!Set.of("BLOCKED","RETRY_WAIT").contains(locked.get("status")))throw ApprovalFailure.conflict("仅可恢复阻塞或等待重试的原收件");
                beforeStatus=(String)locked.get("status");db.update("update m2.g2_inbox set status='PENDING',version=version+1,updated_at=?,next_retry_at=null,error=null,needs_attention=false where event_id=?",ApprovalStore.time(now),id);
            }
            db.update("insert into m2.g2_recovery_request(actor_id,request_key,operation_id,request_digest,expected_version,reason,accepted_at) values(?,?,?,?,?,?,?)",actor.principal().userId(),key,id,digest,expected,reason,ApprovalStore.time(now));
            work.operationalAudit(delivery.map(Delivery::sourceType).orElse("WHOLE"),application,app==null?delivery.map(Delivery::aggregateVersion).orElse(1L):app.version(),room,actor.principal().userId(),actor.trace(),id,"G2-P08c","SUCCESS",null,beforeStatus,"PENDING",now);
            var result=new AuthResponses.Ok<>(current(id,p),actor.trace());store.cache(actor.principal().userId(),"POST",path,key,digest,200,result,now);return new ApprovalService.Response(200,result,false);
        });
    }
    private Operation current(UUID id,ApprovalAccess.Prepared p){var resource=work.find(id);if(resource.isPresent())return dto(resource.get(),p);var delivery=deliveries().stream().filter(o->o.id().equals(id)).findFirst();return delivery.isPresent()?dto(delivery.get(),p):dto(incoming().stream().filter(o->o.id().equals(id)).findFirst().orElseThrow(ApprovalOperations::missing),p);}
    public OutboxReference outbox(ApprovalAccess.Context actor,String owner,UUID id){
        if(owner.equals("G5"))return g5Outbox.get(actor.principal(),id);if(!owner.equals("G2"))throw ApprovalFailure.invalid("ownerGroup","本服务只提供G2或G5引用");
        var row=deliveries().stream().filter(o->o.id().equals(id)).findFirst().orElseThrow(ApprovalOperations::missing);
        var p=access.prepare(actor,Arrays.asList(row.room()),List.of("operation:read"));if(!p.allows(row.room(),"operation:read"))throw missing();p.fresh(store.now());
        return ownOutbox.get(actor.principal(),id);
    }
    private static String option(Map<String,String> q,String name,Set<String> values){if(!q.containsKey(name))return null;String value=q.get(name);if(!values.contains(value))throw ApprovalFailure.invalid(name,"筛选枚举无效");return value;}
    private static Instant at(String value){return OffsetDateTime.parse(value).toInstant();}
    private static int age(Instant since,Instant now){return (int)Math.min(Integer.MAX_VALUE,Math.max(0,Duration.between(since,now).getSeconds()));}
    private static ApprovalFailure missing(){return new ApprovalFailure(404,"NOT_FOUND","操作或引用不存在或不可见");}
}
