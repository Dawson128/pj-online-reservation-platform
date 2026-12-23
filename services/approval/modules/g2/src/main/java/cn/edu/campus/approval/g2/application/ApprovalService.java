package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.domain.*;
import cn.edu.campus.approval.g2.persistence.*;
import cn.edu.campus.approval.g5.api.*;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import static cn.edu.campus.approval.g2.api.ApprovalWire.*;

@Service @G2Enabled
public class ApprovalService {
    private final ApprovalStore store; private final ApprovalWork work; private final G2Codecs json;
    private final ApprovalAccess access; private final ApprovalResources resources; private final ConfigurationPort config;
    public ApprovalService(ApprovalStore store,ApprovalWork work,G2Codecs json,ApprovalAccess access,ApprovalResources resources,ConfigurationPort config){
        this.store=store;this.work=work;this.json=json;this.access=access;this.resources=resources;this.config=config;
    }
    public record Response(int status,Object body,boolean replayed) {}
    public Map<String,Object> rules(){
        var snapshot=currentConfiguration(); Integer days=snapshot.values().get("applicationAdvanceDays");
        if(days==null||days<1||days>14)throw new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","当前申请配置不可用");
        return map("configVersion",snapshot.version(),"effectiveAt",time(ApprovalResources.parse(snapshot.effectiveAt())),"asOf",time(store.now()),"rules",map("advanceDays",days,
            "minHours",1,"maxHours",8,"minAdvanceMinutes",60,"approvalHours",24,"approvalLevels",2));
    }
    @SuppressWarnings("unchecked")
    public Response create(ApprovalAccess.Context actor,UUID key,Map<String,Object> raw){
        fields(raw,"roomId","start","end","purpose","attendeeCount","contact");
        UUID room=uuid(raw.get("roomId"),"roomId"); Instant start=instant(raw.get("start"),"start"),end=instant(raw.get("end"),"end");
        String purpose=text(raw,"purpose",500); int count=integer(raw.get("attendeeCount"),"attendeeCount",1,10000);
        if(!(raw.get("contact") instanceof Map<?,?>))throw ApprovalFailure.invalid("contact","须提供联系人对象");
        Map<String,Object> contactBody=(Map<String,Object>)raw.get("contact"); fields(contactBody,"name","value");
        var contact=new ApprovalApplication.Contact(text(contactBody,"name",100),text(contactBody,"value",254));
        var normalized=map("roomId",room.toString(),"start",time(start),"end",time(end),"purpose",purpose,"attendeeCount",count,"contact",map("name",contact.name(),"value",contact.value()));
        String digest=json.digest(normalized),path="/api/m2/applications";
        ApprovalAccess.requireAction(actor.principal(),"room:apply");
        var prepared=access.prepare(actor,List.of(room),List.of("room:apply")); access.require(prepared,room,"room:apply");
        // The permanent intent is checked before asking for new configuration or room metadata.
        Response replay=store.atomic(()->{store.serializeRequest(actor.principal().userId(),"POST",path,key);prepared.fresh(store.now());return replay(actor,key,path,digest);});
        if(replay!=null)return replay;
        var settings=currentConfiguration();
        Integer days=settings.values().get("applicationAdvanceDays");
        if(days==null||days<1||days>14)throw new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","当前申请配置不可用");
        ApprovalApplication.validateWindow(start,end,days,store.now());
        var metadata=resources.metadata(actor,room,start,end);
        // Metadata and L06 facts must both remain fresh at the actual acceptance point.
        var fresh=access.prepare(actor,List.of(room),List.of("room:apply")); access.require(fresh,room,"room:apply");
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            fresh.fresh(store.now());Response concurrent=replay(actor,key,path,digest);if(concurrent!=null)return concurrent;
            Instant now=store.now();fresh.fresh(now);
            if(!now.isBefore(metadata.validUntil()))throw ApprovalResources.unavailable();
            var app=ApprovalApplication.create(UUID.randomUUID(),actor.principal().userId(),room,metadata.code(),metadata.name(),start,end,purpose,count,contact,settings.version(),days,metadata.capacity(),now);
            store.insert(app); changed(null,app,actor.principal().userId(),actor.trace(),"G2-P01");
            var response=ok(201,application(app,app.claim(),actions(actor,app,fresh,now)),actor.trace());
            remember(actor,key,path,digest,app,null,response,now);return response;
        });
    }
    public Response mutate(ApprovalAccess.Context actor,UUID id,UUID key,String action,Map<String,Object> body){
        boolean deciding=action.equals("decisions");
        if(deciding)fields(body,"expectedVersion","level","decision","reason");else fields(body,"expectedVersion","reason");
        long expected=version(body.get("expectedVersion")); String reason=text(body,"reason",deciding?500:1000);
        int level=deciding?integer(body.get("level"),"level",1,2):0;
        String decision=deciding?text(body,"decision",7):null;
        if(deciding&&!Set.of("APPROVE","REJECT").contains(decision))throw ApprovalFailure.invalid("decision","决定须为APPROVE或REJECT");
        var normalized=map("expectedVersion",Long.toString(expected),"reason",reason);
        if(deciding){normalized.put("level",level);normalized.put("decision",decision);}
        String path="/api/m2/applications/"+id+"/"+action,digest=json.digest(normalized);
        var before=existing(id); String required=deciding?"approval:level"+level:action.equals("withdraw")?"application:withdraw":"application:terminate";
        ApprovalAccess.requireAction(actor.principal(),required);
        var prepared=access.prepare(actor,List.of(before.roomId()),List.of(required));
        if(action.equals("withdraw")) {
            if(!before.applicantId().equals(actor.principal().userId()))throw new ApprovalFailure(404,"NOT_FOUND","申请不存在或不可见");
        } else access.require(prepared,before.roomId(),required);
        return store.atomic(()->{
            store.serializeRequest(actor.principal().userId(),"POST",path,key);
            var locked=store.lock(id);
            prepared.fresh(store.now());
            Response replay=replay(actor,key,path,digest);if(replay!=null)return replay;
            if(locked.version()!=expected)throw new ApprovalFailure(409,"VERSION_CONFLICT","申请版本已变化，请刷新后操作","expectedVersion").withState(locked.version(),locked.currentOperationId());
            Instant now=store.now();prepared.fresh(now);
            UUID operation=UUID.randomUUID();
            ApprovalApplication after;
            try{after=switch(action){
                case "decisions"->locked.decide(actor.principal().userId(),level,decision,reason,operation,now);
                case "withdraw"->locked.withdraw(actor.principal().userId(),reason,operation,now);
                case "terminate"->locked.terminate(reason,operation,now);
                default->throw new IllegalArgumentException("Unknown action");
            };}catch(ApprovalFailure failure){throw failure.withState(locked.version(),failure.code().equals("OPERATION_IN_PROGRESS")?locked.currentOperationId():null);}
            if(after.currentOperationId()!=null) {
                String kind=after.processingPhase()==ApprovalApplication.Phase.ACQUIRING?"ACQUIRE":"RELEASE";
                ApprovalApplication.Status terminal=kind.equals("ACQUIRE")?null:action.equals("withdraw")?ApprovalApplication.Status.WITHDRAWN:
                    action.equals("terminate")?ApprovalApplication.Status.TERMINATED:ApprovalApplication.Status.REJECTED;
                work.accept(after,actor.principal().userId(),actor.trace(),kind,terminal);
            }
            store.save(locked,after);changed(locked,after,actor.principal().userId(),actor.trace(),deciding?"G2-P05":action.equals("withdraw")?"G2-P06":"G2-P07");
            var value=application(after,after.claim(),actions(actor,after,prepared,now));
            var response=ok(after.currentOperationId()==null?200:202,after.currentOperationId()==null?value:
                map("record",value,"operation",ApprovalOperations.resource(work.find(after.currentOperationId()).orElseThrow(),json,List.of())),actor.trace());
            remember(actor,key,path,digest,after,after.currentOperationId(),response,now);return response;
        });
    }
    public Map<String,Object> detail(ApprovalAccess.Context actor,UUID id){
        var app=existing(id);var prepared=readAccess(actor,app);access.requireRead(actor,app,prepared);
        var facts=resources.claims(List.of(app));
        // Re-read after remote verification; a concurrent transition cannot make an old ACTIVE response authoritative.
        var latest=existing(id);if(latest.version()!=app.version())return application(latest,unverified(latest),actions(actor,latest,prepared,store.now()));
        return application(app,facts.get(id),actions(actor,app,prepared,store.now()));
    }
    public Map<String,Object> history(ApprovalAccess.Context actor,UUID id,int page,int pageSize){
        var app=existing(id);var prepared=readAccess(actor,app);access.requireRead(actor,app,prepared);
        return store.snapshot(()->{var now=store.now();if(prepared!=null)prepared.fresh(now);return page(store.history(id),page,pageSize,now);});
    }
    public Map<String,Object> list(ApprovalAccess.Context actor,Map<String,String> query,int page,int pageSize){
        String view=query.getOrDefault("view","OWN"); if(!Set.of("OWN","TASKS","MANAGED").contains(view))throw ApprovalFailure.invalid("view","未知列表视图");
        if(query.containsKey("level")&&!view.equals("TASKS"))throw ApprovalFailure.invalid("level","仅待办视图接受级次");
        int level=query.containsKey("level")?queryInteger(query.get("level"),"level",1,2):0;
        UUID room=query.containsKey("roomId")?uuid(query.get("roomId"),"roomId"):null;
        ApprovalApplication.Status status=null;LocalDate date=null;
        try{if(query.containsKey("status"))status=ApprovalApplication.Status.valueOf(query.get("status"));if(query.containsKey("date"))date=LocalDate.parse(query.get("date"));}
        catch(RuntimeException bad){throw ApprovalFailure.invalid("query","状态或日期格式错误");}
        if(view.equals("OWN"))ApprovalAccess.requireAction(actor.principal(),"application:read-own");
        if(view.equals("MANAGED"))ApprovalAccess.requireAction(actor.principal(),"application:read");
        if(view.equals("TASKS")&&!ApprovalAccess.has(actor.principal(),"approval:level1")&&!ApprovalAccess.has(actor.principal(),"approval:level2"))throw new ApprovalFailure(403,"FORBIDDEN","没有审批待办权限");
        var rooms=new LinkedHashSet<UUID>();if(!view.equals("OWN"))rooms.addAll(store.roomIds());if(room!=null)rooms.add(room);
        var prepared=access.prepare(actor,rooms,view.equals("OWN")?List.of():view.equals("TASKS")?List.of("approval:level1","approval:level2"):List.of("application:read","application:terminate"));
        if(room!=null&&!view.equals("OWN")){
            boolean allowed=view.equals("MANAGED")?prepared.allows(room,"application:read"):
                (level!=2&&prepared.allows(room,"approval:level1"))||(level!=1&&prepared.allows(room,"approval:level2"));
            if(!allowed)throw new ApprovalFailure(403,"FORBIDDEN","没有所选房间的列表权限");
        }
        var managed=new HashSet<UUID>();var first=new HashSet<UUID>();var second=new HashSet<UUID>();
        for(UUID candidate:rooms){if(prepared.allows(candidate,"application:read"))managed.add(candidate);if(prepared.allows(candidate,"approval:level1"))first.add(candidate);if(prepared.allows(candidate,"approval:level2"))second.add(candidate);}
        var filter=new ApprovalStore.Listing(view,actor.principal().userId(),room,status==null?null:status.name(),date,level,managed,first,second);
        record ReadPage(ApprovalStore.ApplicationPage data,Instant asOf){}
        var result=store.snapshot(()->{Instant now=store.now();prepared.fresh(now);return new ReadPage(store.applications(filter,page,pageSize,now),now);});
        var slice=result.data().items();var facts=resources.claims(slice);
        return map("items",slice.stream().map(a->application(a,facts.get(a.id()),actions(actor,a,prepared,result.asOf()))).toList(),"page",page,"pageSize",pageSize,"total",result.data().total(),"asOf",time(result.asOf()));
    }
    public void changed(ApprovalApplication before,ApprovalApplication after,UUID actor,UUID trace,String action){
        UUID audit=work.event(before,after,actor,trace,action,"AuditRecorded",Map.of());store.history(before,after,actor,action,trace,audit,ApprovalWork.effect(after));
        var notice=map("applicationId",after.id(),"applicantId",after.applicantId(),"start",time(after.start()),"end",time(after.end()),"status",after.status().name(),"reason",after.reason());
        if(after.processingPhase()==ApprovalApplication.Phase.NONE&&(after.status()==ApprovalApplication.Status.PENDING_L1||after.status()==ApprovalApplication.Status.PENDING_L2)) {
            notice.put("level",after.status()==ApprovalApplication.Status.PENDING_L1?1:2);notice.put("deadline",time(after.deadline()));
            var excluded=new ArrayList<UUID>();excluded.add(after.applicantId());after.decisions().forEach(d->excluded.add(d.actorId()));notice.put("excludedActorIds",excluded);
            work.event(before,after,actor,trace,action,"ApprovalTaskOpened",notice);
        } else if(after.status().terminal()||after.status()==ApprovalApplication.Status.APPROVED)work.event(before,after,actor,trace,action,"ApprovalStatusChanged",notice);
    }
    private Response replay(ApprovalAccess.Context actor,UUID key,String path,String digest){
        var cached=store.cached(actor.principal().userId(),"POST",path,key,store.now());
        if(cached.isPresent()){var c=cached.get();same(c.digest(),digest);return new Response(c.status(),json.read(c.response(),Object.class),true);}
        var intent=store.intent(actor.principal().userId(),"POST",path,key);if(intent.isEmpty())return null;
        var old=intent.get();same(old.digest(),digest);var a=store.find(old.applicationId()).orElseThrow(()->new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","已受理申请事实暂不可用"));
        Object current=application(a,unverified(a),List.of());
        if(old.operationId()!=null)current=map("record",current,"operation",ApprovalOperations.resource(work.find(old.operationId()).orElseThrow(),json,List.of()));
        return new Response(old.operationId()==null?200:202,new AuthResponses.Ok<>(current,actor.trace()),true);
    }
    private void remember(ApprovalAccess.Context actor,UUID key,String path,String digest,ApprovalApplication a,UUID operation,Response response,Instant now){
        store.accepted(actor.principal().userId(),"POST",path,key,digest,a.id(),operation,now);store.cache(actor.principal().userId(),"POST",path,key,digest,response.status(),response.body(),now);
    }
    private void same(String original,String digest){if(!json.sameDigest(original,digest))throw new ApprovalFailure(409,"IDEMPOTENCY_CONFLICT","同一幂等键的请求正文不同");}
    private static Response ok(int status,Object data,UUID trace){return new Response(status,new AuthResponses.Ok<>(data,trace),false);}
    private BusinessConfiguration currentConfiguration(){
        try{return config.current();}catch(IdentityException unavailable){
            if(unavailable.status()>=500)throw new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","当前申请配置不可用");throw unavailable;
        }
    }
    public ApprovalApplication existing(UUID id){return store.find(id).orElseThrow(()->new ApprovalFailure(404,"NOT_FOUND","申请不存在或不可见"));}
    private ApprovalAccess.Prepared readAccess(ApprovalAccess.Context actor,ApprovalApplication a){
        if(access.ownsRead(actor,a)){
            if(!ApprovalAccess.has(actor.principal(),"application:terminate"))return null;
            try{return access.prepare(actor,List.of(a.roomId()),List.of("application:terminate"));}
            catch(ApprovalFailure failure){if(failure.status()==503)return null;throw failure;}
            catch(IdentityException failure){if(failure.status()==503)return null;throw failure;}
        }
        return access.prepare(actor,List.of(a.roomId()),List.of("application:read","approval:level1","approval:level2","application:terminate"));
    }
    private static ApprovalApplication.ClaimCheck unverified(ApprovalApplication a){var c=a.claim();return new ApprovalApplication.ClaimCheck(c.state(),c.claimId(),c.effectiveApprovedAt(),c.effectiveAt(),c.checkedAt(),false,"请重新查询当前资源事实",c.sourceVersion());}
    private static List<String> actions(ApprovalAccess.Context actor,ApprovalApplication a,ApprovalAccess.Prepared prepared,Instant now){
        var actions=new ArrayList<String>();boolean owner=a.applicantId().equals(actor.principal().userId());boolean idle=a.processingPhase()==ApprovalApplication.Phase.NONE;
        if(owner&&ApprovalAccess.has(actor.principal(),"application:withdraw")&&now.isBefore(a.start())&&(idle||a.status()==ApprovalApplication.Status.ACQUIRING)
            &&Set.of(ApprovalApplication.Status.PENDING_L1,ApprovalApplication.Status.PENDING_L2,ApprovalApplication.Status.ACQUIRING,ApprovalApplication.Status.APPROVED).contains(a.status()))actions.add("application:withdraw");
        if(prepared!=null&&idle&&now.isBefore(prepared.validUntil())){
            if(a.status()==ApprovalApplication.Status.APPROVED&&now.isBefore(a.end())&&prepared.allows(a.roomId(),"application:terminate"))actions.add("application:terminate");
            int level=a.status()==ApprovalApplication.Status.PENDING_L1?1:a.status()==ApprovalApplication.Status.PENDING_L2?2:0;
            if(level>0&&!owner&&now.isBefore(a.deadline())&&a.decisions().stream().noneMatch(d->d.actorId().equals(actor.principal().userId()))&&prepared.allows(a.roomId(),"approval:level"+level))actions.add("approval:level"+level);
        }
        return actions;
    }
    public static Map<String,Object> page(List<?> items,int page,int size,Instant now){int from=(int)Math.min(items.size(),(long)(page-1)*size);return map("items",items.subList(from,Math.min(items.size(),from+size)),"page",page,"pageSize",size,"total",items.size(),"asOf",time(now));}
    public static int queryInteger(String value,String field,int min,int max){try{if(!value.matches("[1-9][0-9]{0,8}"))throw new IllegalArgumentException();int n=Integer.parseInt(value);if(n<min||n>max)throw new IllegalArgumentException();return n;}catch(RuntimeException bad){throw ApprovalFailure.invalid(field,"分页或筛选参数超出范围");}}
}
