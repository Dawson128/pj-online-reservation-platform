package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import cn.edu.campus.maintenance.g6.ScopeChecks.Actor;
import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static cn.edu.campus.maintenance.g6.G6Error.*;

@Configuration(proxyBeanMethods=false) @Profile("!shell")
class NotificationRules {
    @Bean ApiAccessRule ownNotifications(){return ApiAccessRule.sessionOnly("G6","GET","/api/m3/notifications");}
    @Bean ApiAccessRule notifications(){return new ApiAccessRule("G6","GET","/api/m3/admin/notifications","notification:read");}
    @Bean ApiAccessRule notificationAttempts(){return new ApiAccessRule("G6","GET","/api/m3/admin/notifications/{id}/attempts","notification:read");}
    @Bean ApiAccessRule notificationRetry(){return new ApiAccessRule("G6","POST","/api/m3/admin/notifications/{id}/retry","notification:retry");}
    @Bean ApiAccessRule audits(){return new ApiAccessRule("G6","GET","/api/m3/audit-events","audit:read");}
    @Bean ApiAccessRule auditDetail(){return new ApiAccessRule("G6","GET","/api/m3/audit-events/{id}","audit:read");}
}

@RestController @Profile("!shell") @RequestMapping("/api/m3")
class NotificationController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ServiceCalls calls;
    private static final String NOTIFY="notification:read",RETRY="notification:retry",READ="operation:read",RECOVER="operation:recover";
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneId.of("Asia/Shanghai"));
    private static final String MAIL="select n.*,o.room_id,i.envelope from g6_notification n join g6_operation o using(event_id) join g6_inbox i using(event_id)";
    private static final String ROUTE="select n.*,i.envelope from g6_operation n join g6_inbox i using(event_id)";
    private static final String AUDIT="select n.*,n.processed_at as created_at from g6_audit_event n";

    NotificationController(JdbcTemplate db,TransactionTemplate tx,ServiceCalls calls){this.db=db;this.tx=tx;this.calls=calls;}

    private static UUID id(String text){
        try {UUID id=UUID.fromString(text);check(id.toString().equals(text));return id;}
        catch(Exception ex){throw invalid();}
    }

    private static String time(Object value){return value==null?null:TIME.format(((Timestamp)value).toInstant());}
    private Instant now(){return db.queryForObject("select clock_timestamp()",Timestamp.class).toInstant();}
    private static CampusPrincipal principal(HttpServletRequest r){return (CampusPrincipal)r.getAttribute("campus.principal");}
    private static Object ok(HttpServletRequest r,Object data){return Map.of("data",data,"traceId",AuthErrors.trace(r));}

    private Map<UUID,Instant> allowed(Actor r,String action,Set<UUID> rooms){
        return ScopeChecks.allowed(calls,this::now,r,action,rooms);
    }

    private record Access(boolean visible,String action,Instant expiry){}
    private Map<UUID,Access> scopes(HttpServletRequest r,String query,Set<UUID> rooms){
        return scopes(ScopeChecks.actor(r),query,rooms);
    }
    private Map<UUID,Access> scopes(Actor r,String query,Set<UUID> rooms){
        if(query.equals(ROUTE) && r.request().getAttribute("g6.preparedRoutes") instanceof PreparedRoutes prepared)
            return prepared.select(rooms,now());
        boolean route=query.equals(ROUTE),audit=query.equals(AUDIT);
        var visible=allowed(r,audit?"audit:read":NOTIFY,rooms);
        Map<UUID,Instant> retry=audit?new HashMap<>():allowed(r,RETRY,rooms);
        var result=new HashMap<UUID,Access>();
        for(UUID room:rooms){
            Instant until=visible.get(room),write=retry.get(room);
            result.put(room,new Access(until!=null,until!=null&&write!=null?RETRY:null,
                    until!=null&&write!=null&&write.isBefore(until)?write:until));
        }
        if(route){
            var read=allowed(r,READ,rooms);var recover=allowed(r,RECOVER,rooms);
            read.forEach((room,until)->{
                var write=recover.get(room);
                if(write!=null||!result.get(room).visible())result.put(room,new Access(true,write==null?null:RECOVER,
                        write!=null&&write.isBefore(until)?write:until));
            });
        }
        return result;
    }

    static final class PreparedRoutes {
        private final Map<UUID,Access> grants;
        PreparedRoutes(Map<UUID,Access> grants) { this.grants=Collections.unmodifiableMap(new HashMap<>(grants)); }
        Map<UUID,Access> select(Set<UUID> rooms,Instant at) {
            var result=new HashMap<UUID,Access>();
            for(UUID room:rooms) {
                var access=grants.get(room);
                if(access==null || access.visible() && (access.expiry()==null || !at.isBefore(access.expiry()))) throw unavailable();
                result.put(room,access);
            }
            return result;
        }
    }
    PreparedRoutes prepareRoutes(HttpServletRequest request) {
        return ScopeChecks.scan(calls,ScopeChecks.actor(request),actor->{
            if(!actor.has(READ) && !actor.has(NOTIFY)) throw forbidden();
            var targets=new LinkedHashSet<UUID>(db.queryForList("select distinct room_id from g6_operation",UUID.class));
            if(request.getParameter("roomId")!=null) targets.add(id(request.getParameter("roomId")));
            var grants=new HashMap<UUID,Access>();
            var batch=new LinkedHashSet<UUID>();
            for(UUID target:targets) {
                batch.add(target);
                if(batch.size()==25) { grants.putAll(preparedScopes(actor,batch));batch.clear(); }
            }
            if(!batch.isEmpty()) grants.putAll(preparedScopes(actor,batch));
            return new PreparedRoutes(grants);
        });
    }
    private Map<UUID,Access> preparedScopes(Actor actor,Set<UUID> rooms) {
        var decisions=ScopeChecks.allowedMany(calls,this::now,actor,List.of(NOTIFY,RETRY,READ,RECOVER),rooms);
        var result=new HashMap<UUID,Access>();
        for(UUID room:rooms) {
            Instant visible=decisions.get(new ScopeChecks.Target(room,NOTIFY)),retry=decisions.get(new ScopeChecks.Target(room,RETRY));
            Instant read=decisions.get(new ScopeChecks.Target(room,READ)),recover=decisions.get(new ScopeChecks.Target(room,RECOVER));
            if(read!=null && (recover!=null || visible==null)) result.put(room,new Access(true,recover==null?null:RECOVER,
                    recover!=null&&recover.isBefore(read)?recover:read));
            else result.put(room,new Access(visible!=null,visible!=null&&retry!=null?RETRY:null,
                    visible!=null&&retry!=null&&retry.isBefore(visible)?retry:visible));
        }
        return result;
    }
    private static Map<String,String> params(HttpServletRequest r,String fields){
        var allowed=Arrays.asList(fields.split(" "));
        var query=new HashMap<String,String>();
        r.getParameterMap().forEach((key,values)->{
            check(allowed.contains(key)&&values.length==1&&!values[0].isBlank());
            query.put(key,values[0]);
        });
        return query;
    }
    private static int number(String value,int max){
        check(value.matches("[1-9][0-9]{0,6}"));
        int number=Integer.parseInt(value);
        check(number<=max);
        return number;
    }
    private static void one(String value,String options){
        if(value!=null)check(Arrays.asList(options.split(" ")).contains(value));
    }
    private static Instant instant(String value){
        try{return Instant.parse(value);}catch(Exception ex){throw invalid();}
    }
    private static Object page(List<?> items,int page,int size,int total,Instant asOf){
        return Map.of("items",items,"page",page,"pageSize",size,"total",total,"asOf",TIME.format(asOf));
    }

    @GetMapping("/notifications")
    Object mine(HttpServletRequest r){return list(r,MAIL,true);}
    @GetMapping("/admin/notifications")
    Object notifications(HttpServletRequest r){return list(r,MAIL,false);}
    Object routes(HttpServletRequest r){return list(r,ROUTE,false);}
    @GetMapping("/audit-events")
    Object audits(HttpServletRequest r){return list(r,AUDIT,false);}

    private Object list(HttpServletRequest r,String query,boolean own){
        boolean route=query.equals(ROUTE),audit=query.equals(AUDIT);
        var q=params(r,"page pageSize "+(own?"status":"sourceType sourceId roomId "+(audit?"traceId action from to result":
                "status createdFrom createdTo "+(route?"ownerGroup category needsAttention":"lastDeliveryOutcome"))));
        int page=number(q.getOrDefault("page","1"),1000000),size=number(q.getOrDefault("pageSize","20"),100);
        one(q.get("status"),route?"PENDING RUNNING SUCCEEDED RETRY_WAIT BLOCKED":"QUEUED SENDING SENT FAILED UNKNOWN SKIPPED_SCOPE");
        one(q.get("sourceType"),"PERSONAL WHOLE REPAIR ADMIN ACCOUNT CONFIG SYSTEM");
        one(q.get("result"),"SUCCESS FAILURE");one(q.get("lastDeliveryOutcome"),"ACCEPTED FAILED UNKNOWN");
        one(q.get("ownerGroup"),"G6");one(q.get("category"),"RESOURCE NOTIFICATION_ROUTE OTHER");
        one(q.get("needsAttention"),"true false");
        check(q.getOrDefault("action","").length()<=80);
        UUID room=q.containsKey("roomId")?id(q.get("roomId")):null;
        var where=new StringBuilder(" where true");
        var args=new ArrayList<Object>();
        String created=audit?"n.processed_at":"n.created_at";
        if(own){where.append(" and n.recipient_id=?");args.add(principal(r).userId());}
        else {
            String start=q.get(audit?"from":"createdFrom"),end=q.get(audit?"to":"createdTo");
            check((start==null)==(end==null)&&(!audit||start!=null));
            if(start==null)where.append(" and "+created+">=now()-interval '7 days' and "+created+"<now()");
            else {
                Instant from=instant(start),to=instant(end);
                check(from.isBefore(to)&&!from.plus(Duration.ofDays(31)).isBefore(to));
                where.append(" and "+created+">=? and "+created+"<?");
                args.add(Timestamp.from(from));args.add(Timestamp.from(to));
            }
            if(room!=null){
                where.append(query.equals(MAIL)?" and o.room_id=?":" and n.room_id=?");args.add(room);
            }
            if(route&&!"NOTIFICATION_ROUTE".equals(q.getOrDefault("category","NOTIFICATION_ROUTE")))where.append(" and false");
            if(q.containsKey("needsAttention")){
                where.append(" and (n.status='BLOCKED' or coalesce(n.failed_since<=now()-interval '5 minutes',false))=?");
                args.add(Boolean.valueOf(q.get("needsAttention")));
            }
        }
        String ref=audit?"n.audit->'source'":"i.envelope->'aggregate'";
        Map.of("sourceType",ref+"->>'type'","sourceId",ref+"->>'id'","status","n.status","lastDeliveryOutcome","n.last_delivery_outcome",
                "traceId","n.audit->>'traceId'","action","n.audit->>'action'","result","n.audit->>'result'").forEach((key,column)->{
            if(q.containsKey(key)){
                if(key.endsWith("Id"))id(q.get(key));
                where.append(" and "+column+"=?");args.add(q.get(key));
            }
        });
        return ScopeChecks.scan(calls,ScopeChecks.actor(r),actor->{
            if(!own&&!actor.has(audit?"audit:read":NOTIFY)&&!(route&&actor.has(READ)))throw forbidden();
            return ScopedScan.<Access,Object>read(db,query+where,args," order by "+created+" desc,n.id",room,own?null:rooms->{
                var grants=scopes(actor,query,rooms);
                if(room!=null&&!grants.get(room).visible())throw forbidden();
                return grants;
            },(at,rows)->{
                int total=0;
                var items=new ArrayList<Object>();
                for(var it=rows.iterator();it.hasNext();){
                    var row=it.next();
                    if(!own&&!row.access().visible())continue;
                    if(total++>=(page-1)*size&&items.size()<size)
                        items.add(view(query,row.data(),own?null:row.access().action(),at));
                }
                return ok(r,page(items,page,size,total,at));
            });
        });
    }
    private Object error(Map<String,Object> row,UUID trace){
        return row.get("error")==null?null:G6Error.body("DEPENDENCY_UNAVAILABLE",(String)row.get("error"),trace,null);
    }
    private Object view(String query,Map<String,Object> row,String action){
        return view(query,row,action,Instant.now());
    }
    private Object view(String query,Map<String,Object> row,String action,Instant at){
        if(query.equals(AUDIT))return calls.json.readTree(row.get("audit").toString());
        boolean route=query.equals(ROUTE);
        var event=calls.json.readTree(row.get("envelope").toString());
        var result=new LinkedHashMap<String,Object>();
        result.put("id",row.get("id"));result.put("version",row.get("version").toString());
        result.put("createdAt",time(row.get("created_at")));result.put("updatedAt",time(row.get("updated_at")));
        result.put("eventId",row.get("event_id"));result.put("roomId",row.get("room_id"));result.put("source",event.get("aggregate"));
        String status=(String)row.get("status");
        int count=(int)row.get("attempt_count");
        result.put("status",status);result.put("nextRetryAt",time(row.get("next_retry_at")));
        result.put("error",error(row,id(event.get("traceId").asString())));
        boolean retryable=route?Set.of("BLOCKED","RETRY_WAIT").contains(status):"FAILED".equals(status);
        result.put("allowedActions",action!=null&&retryable?List.of(action):List.of());
        if(route){
            result.put("ownerGroup","G6");result.put("scopeKind",row.get("room_id")==null?"SYSTEM":"ROOM");
            result.put("category","NOTIFICATION_ROUTE");result.put("actorId",event.get("actorId"));
            result.put("operationId",row.get("id"));result.put("phase","NONE");result.put("attemptCount",count);
            result.put("acceptedAt",result.get("createdAt"));
            result.put("statusUrl","/api/m3/operations/"+row.get("id"));
            result.put("result","SUCCEEDED".equals(status)?Map.of("outcome","APPLIED","record",event.get("aggregate"),
                    "resultVersion",event.get("aggregateVersion"),"effectiveAt",result.get("updatedAt")):null);
            result.put("needsAttention","BLOCKED".equals(status)||row.get("failed_since") instanceof Timestamp since&&
                    !since.toInstant().plusSeconds(300).isAfter(at));
        }else{
            String type=event.get("eventType").asString();
            result.put("recipientId",row.get("recipient_id"));result.put("eventType",type);
            result.put("maskedEmail",row.get("masked_email"));result.put("subject",MailDelivery.subject(type));
            result.put("retryCount",Math.max(0,(int)row.get("batch_count")-1));
            result.put("lastDeliveryOutcome",row.get("last_delivery_outcome"));
            result.put("needsAttention",retryable||"UNKNOWN".equals(status));
        }
        return result;
    }

    private Map<String,Object> find(String query,UUID target){
        var rows=db.queryForList(query+" where n.id=?",target);
        if(rows.isEmpty())throw missing();
        return rows.getFirst();
    }
    private static void requestRoom(HttpServletRequest request,UUID room){
        if(room!=null)request.setAttribute("g6.auditRoom",room);
    }

    private Access require(HttpServletRequest r,String query,Map<String,Object> row){
        UUID room=(UUID)row.get("room_id");
        requestRoom(r,room);
        var access=scopes(r,query,Collections.singleton(room)).get(room);
        if(!access.visible())throw missing();
        return access;
    }

    @GetMapping("/audit-events/{id}")
    Object audit(HttpServletRequest r,@PathVariable String id){
        params(r,"");
        var row=find(AUDIT,id(id));
        require(r,AUDIT,row);
        return ok(r,view(AUDIT,row,null));
    }

    Object operation(HttpServletRequest r,String id){
        params(r,"");
        var row=find(ROUTE,id(id));
        return ok(r,view(ROUTE,row,require(r,ROUTE,row).action()));
    }

    @GetMapping("/admin/notifications/{id}/attempts")
    Object attempts(HttpServletRequest r,@PathVariable String id){
        var q=params(r,"page pageSize");
        int page=number(q.getOrDefault("page","1"),1000000),size=number(q.getOrDefault("pageSize","20"),100);
        UUID target=id(id);
        var row=find(MAIL,target);
        var notification=view(MAIL,row,require(r,MAIL,row).action());
        var items=new ArrayList<Map<String,Object>>();
        for(var result:db.queryForList("""
                select * from g6_delivery_attempt where notification_id=? and sequence<=?
                order by sequence desc limit ? offset ?
                """,target,row.get("attempt_count"),size,(page-1)*size)){
            var item=new LinkedHashMap<String,Object>();
            item.put("id",result.get("id"));item.put("attemptedAt",time(result.get("attempted_at")));
            item.put("finishedAt",time(result.get("finished_at")));item.put("sequence",result.get("sequence"));
            item.put("outcome",result.get("outcome"));item.put("possibleDuplicate",result.get("possible_duplicate"));
            item.put("error",error(result,AuthErrors.trace(r)));items.add(item);
        }
        return ok(r,Map.of("notification",notification,"attempts",page(items,page,size,(int)row.get("attempt_count"),now())));
    }

    @PostMapping("/admin/notifications/{id}/retry")
    Object retryMail(HttpServletRequest r,@PathVariable String id,@RequestBody JsonNode body){
        return retry(r,MAIL,id(id),body);
    }
    Object retryRoute(HttpServletRequest r,String id,JsonNode body){
        return retry(r,ROUTE,id(id),body);
    }

    @FunctionalInterface
    private interface RetryWrite {
        Object apply(Map<String,Object> current,Access access);
    }

    private Object retryWithAuthorization(HttpServletRequest r,String query,UUID target,RetryWrite write){
        for(int attempt=0;attempt<2;attempt++){
            var snapshot=find(query,target);
            var access=require(r,query,snapshot);
            if(access.action()==null)throw forbidden();
            var response=tx.execute(t->{
                var event=snapshot.get("event_id");
                db.queryForObject("select id from g6_operation where event_id=? for update",UUID.class,event);
                var current=find(query,target);
                if(!Objects.equals(event,current.get("event_id"))||!Objects.equals(snapshot.get("room_id"),current.get("room_id"))
                        ||!now().isBefore(access.expiry())){
                    // Release the operation lock before asking G5 for a fresh decision.
                    t.setRollbackOnly();
                    return null;
                }
                return write.apply(current,access);
            });
            if(response!=null)return response;
        }
        throw unavailable();
    }

    private Object retry(HttpServletRequest r,String query,UUID target,JsonNode body){
        params(r,"");
        var keys=Collections.list(r.getHeaders("Idempotency-Key"));check(keys.size()==1);
        UUID key=id(keys.getFirst());
        check(body.propertyNames().equals(Set.of("expectedVersion","reason"))&&body.path("expectedVersion").isString()
                &&body.path("reason").isString());
        String reason=body.get("reason").asString().strip(),version=body.get("expectedVersion").asString();
        check(!reason.isEmpty()&&reason.codePointCount(0,reason.length())<=1000&&reason.codePoints().noneMatch(Character::isISOControl)
                &&version.matches("[1-9][0-9]{0,18}")&&new java.math.BigInteger(version).bitLength()<64);
        byte[] digest;
        try{digest=MessageDigest.getInstance("SHA-256").digest((version+"\n"+reason).getBytes(StandardCharsets.UTF_8));}
        catch(NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}
        boolean route=query.equals(ROUTE);
        String action=route?"G3-P14c":"G6-P04";
        return retryWithAuthorization(r,query,target,(current,access)->{
            UUID actor=principal(r).userId();
            var event=current.get("event_id");
            db.update("delete from g6_idempotency where actor_id=? and target=? and retry_type=? and idem_key=? and created_at<=now()-interval '24 hours'",
                    actor,target,action,key);
            var cached=db.queryForList("select response,digest from g6_idempotency where actor_id=? and target=? and retry_type=? and idem_key=?",
                    actor,target,action,key);
            if(!cached.isEmpty()){
                if(!MessageDigest.isEqual(digest,(byte[])cached.getFirst().get("digest")))
                    throw new G6Error(409,"IDEMPOTENCY_CONFLICT","同一幂等键的重试内容不一致");
                return calls.json.readTree(cached.getFirst().get("response").toString());
            }
            if(!version.equals(current.get("version").toString())){
                var ex=new G6Error(409,"VERSION_CONFLICT","记录已更新");ex.version=current.get("version").toString();throw ex;
            }
            String status=(String)current.get("status");
            if(!(route?Set.of("BLOCKED","RETRY_WAIT").contains(status):"FAILED".equals(status)))
                throw new G6Error(409,"STATE_CONFLICT","当前状态不允许重试");
            if(!route)db.update("""
                    update g6_notification set status='QUEUED',batch_count=0,next_retry_at=now(),
                        updated_at=now(),version=version+1 where id=?
                    """,target);
            db.update("""
                    update g6_operation set status='PENDING',version=version+1,next_retry_at=now(),error=null,
                        failed_since=null,updated_at=now() where event_id=? and status<>'RUNNING'
                    """,event);
            Object result=ok(r,view(query,find(query,target),access.action()));
            db.update("insert into g6_idempotency(actor_id,target,retry_type,idem_key,digest,response) values (?,?,?,?,?,?::jsonb)",
                    actor,target,action,key,digest,calls.json.writeValueAsString(result));
            var audit=new LinkedHashMap<String,Object>();
            var envelope=calls.json.readTree(current.get("envelope").toString());
            UUID auditId=UUID.randomUUID();
            String time=TIME.format(now());
            audit.put("id",auditId);audit.put("producer","G6");audit.put("source",envelope.get("aggregate"));
            audit.put("roomId",current.get("room_id"));audit.put("scopeKind",current.get("room_id")==null?"SYSTEM":"ROOM");
            audit.put("actorId",actor);audit.put("actorKind","USER");audit.put("action",action);
            audit.put("before",List.of(Map.of("name","status","value",status)));
            audit.put("after",List.of(Map.of("name","status","value",route?"PENDING":"QUEUED")));
            audit.put("reason",reason);audit.put("result","SUCCESS");audit.put("errorCode",null);
            audit.put("effectiveAt",time);audit.put("processedAt",time);audit.put("traceId",AuthErrors.trace(r));
            audit.put("operationId",db.queryForObject("select id from g6_operation where event_id=?",UUID.class,event));
            db.update("insert into g6_audit_event values (?,?,now(),?::jsonb)",auditId,current.get("room_id"),calls.json.writeValueAsString(audit));
            return result;
        });
    }
}
