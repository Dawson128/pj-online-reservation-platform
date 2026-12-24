package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import cn.edu.campus.maintenance.g6.ScopeChecks.Actor;
import jakarta.servlet.http.*;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static cn.edu.campus.maintenance.g6.G6Error.*;

@Configuration(proxyBeanMethods=false) @Profile("!shell")
class OverviewRules {
    @Bean ApiAccessRule g6Overview(){return ApiAccessRule.anyOf("G6","GET","/api/m3/admin/overview","operation:read","notification:read");}
    @Bean ApiAccessRule g6Outbox(){return new ApiAccessRule("G6","GET","/api/m3/admin/outbox-references/{id}","operation:read");}
}

@RestController @Profile("!shell") @RequestMapping("/api/m3/admin")
class OverviewController {
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneId.of("Asia/Shanghai"));
    private static final String READ="operation:read", NOTIFY="notification:read";
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ServiceCalls calls;
    private final JdbcTemplate db;
    private final Environment env;
    private final cn.edu.campus.maintenance.g3.api.OutboxReadPort g3Outbox;
    private final cn.edu.campus.maintenance.g3.api.OperationReadPort g3Operations;
    private final cn.edu.campus.maintenance.g6.api.OutboxReadPort g6Outbox;

    OverviewController(JdbcTemplate db,ServiceCalls calls,Environment env){
        this(db,calls,env,null,null,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    OverviewController(JdbcTemplate db,ServiceCalls calls,Environment env,
            org.springframework.beans.factory.ObjectProvider<cn.edu.campus.maintenance.g3.api.OutboxReadPort> g3Outbox,
            org.springframework.beans.factory.ObjectProvider<cn.edu.campus.maintenance.g3.api.OperationReadPort> g3Operations,
            org.springframework.beans.factory.ObjectProvider<cn.edu.campus.maintenance.g6.api.OutboxReadPort> g6Outbox){
        this.db=db;this.calls=calls;this.env=env;
        this.g3Outbox=g3Outbox==null?null:g3Outbox.getIfAvailable();
        this.g3Operations=g3Operations==null?null:g3Operations.getIfAvailable();
        this.g6Outbox=g6Outbox==null?null:g6Outbox.getIfAvailable();
    }

    private static Actor actor(HttpServletRequest r){
        var actor=ScopeChecks.actor(r);
        if(!actor.has(READ)&&!actor.has(NOTIFY))throw forbidden();
        return actor;
    }
    private static UUID id(String s){
        try{UUID value=UUID.fromString(s);check(value.toString().equals(s));return value;}
        catch(RuntimeException ex){throw invalid();}
    }
    private static UUID room(HttpServletRequest r){
        if(r.getParameterMap().isEmpty())return null;
        check(r.getParameterMap().size()==1&&r.getParameterValues("roomId")!=null&&r.getParameterValues("roomId").length==1);
        return id(r.getParameter("roomId"));
    }

    private JsonNode get(boolean m1,String path,Actor actor,boolean internal){
        try{
            String prefix=m1?"G1":"G5_AUTH";
            var base=URI.create(env.getProperty(prefix+"_BASE_URL",m1?"http://127.0.0.1:8081":"http://127.0.0.1:8082"));
            if(base.getHost()==null||base.getUserInfo()!=null||!("https".equals(base.getScheme())||
                    "http".equals(base.getScheme())&&(Set.of("localhost","127.0.0.1").contains(base.getHost())||
                    env.getProperty(prefix+"_ALLOW_HTTP",Boolean.class,false))))throw unavailable();
            var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5)).header("Accept","application/json");
            if(internal){
                String token=env.getProperty(m1?"G1_SERVICE_G6_TOKEN":"G5_SERVICE_G6_TOKEN","");
                if(token.length()<32||token.length()>256||token.isBlank())throw unavailable();
                request.header("Authorization","Bearer "+token).header("X-Actor-Session",actor.session());
            }else request.header("Cookie","PJ_SESSION="+actor.session());
            var response=http.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()==403)throw forbidden();
            if(internal&&response.statusCode()==404)throw missing();
            if(response.statusCode()!=200)throw unavailable();
            var data=calls.json.readTree(response.body()).path("data");
            if(!data.isObject())throw unavailable();
            return data;
        }catch(InterruptedException ex){Thread.currentThread().interrupt();throw unavailable();}
        catch(G6Error ex){throw ex;}
        catch(Exception ex){throw unavailable();}
    }

    @GetMapping("/outbox-references/{id}")
    Object reference(HttpServletRequest r,@PathVariable String id){
        var actor=actor(r);
        if(!actor.has(READ))throw forbidden();
        id(id);
        check(r.getParameterMap().keySet().equals(Set.of("module","ownerGroup"))&&
                r.getParameterMap().values().stream().allMatch(values->values.length==1));
        String module=r.getParameter("module"),owner=r.getParameter("ownerGroup");
        check(switch(module){
            case "m1"->Set.of("G1","G4").contains(owner);
            case "m2"->Set.of("G2","G5").contains(owner);
            case "m3"->Set.of("G3","G6").contains(owner);
            default->false;
        });
        if("m3".equals(module)){
            try{
                Object local="G3".equals(owner)
                        ?(g3Outbox==null?null:g3Outbox.get(actor.principal(),UUID.fromString(id)))
                        :(g6Outbox==null?null:g6Outbox.get(actor.principal(),UUID.fromString(id)));
                if(local==null)throw unavailable();
                return Map.of("traceId",AuthErrors.trace(r),"data",local);
            }catch(RuntimeException failure){
                int status=failure instanceof cn.edu.campus.maintenance.g6.api.PortFailure port?port.status()
                        :failure instanceof cn.edu.campus.maintenance.g3.domain.WorkFailure work?work.status():503;
                if(status==404)throw missing();
                if(status==403)throw forbidden();
                throw unavailable();
            }
        }
        var data=get(module.equals("m1"),"/internal/outbox-references/"+id+"?ownerGroup="+owner+"&actorUserId="+actor.principal().userId(),actor,true);
        if(!data.propertyNames().equals(Set.of("id","eventId","source","roomId","ownerGroup","destination","occurredAt",
                "acceptedAt","attemptCount","nextRetryAt","error"))||!id.equals(data.path("id").asString())||
                !owner.equals(data.path("ownerGroup").asString()))throw unavailable();
        return Map.of("traceId",AuthErrors.trace(r),"data",data);
    }

    record Domain(String module,boolean available,Object metrics,Object error){}
    private Domain domain(String module,UUID trace,Supplier<Object> query){
        try{return new Domain(module,true,query.get(),null);}
        catch(RuntimeException ex){
            var error=ex instanceof G6Error e&&e.status==403?forbidden():unavailable();
            return new Domain(module,false,null,G6Error.body(error.code,error.getMessage(),trace,null));
        }
    }
    private Object remote(String module,Actor actor,UUID room){
        if(!actor.has(READ))throw forbidden();
        var data=get(module.equals("m1"),"/api/"+module+"/admin/metrics"+(room==null?"":"?roomId="+room),actor,false);
        if(!data.propertyNames().equals(Set.of("asOf","operations","notifications"))||
                !data.path("operations").isObject()||!data.path("notifications").isNull())throw unavailable();
        OffsetDateTime.parse(data.path("asOf").asString()).toInstant();
        return data;
    }

    @GetMapping("/overview")
    Object overview(HttpServletRequest r){
        var actor=actor(r);
        UUID room=room(r),trace=AuthErrors.trace(r);
        var domains=List.of(domain("m1",trace,()->remote("m1",actor,room)),
                domain("m2",trace,()->remote("m2",actor,room)),domain("m3",trace,()->local(actor,room)));
        return Map.of("traceId",trace,"data",Map.of("asOf",TIME.format(Instant.now()),"domains",domains));
    }
    Metrics snapshot(HttpServletRequest r){return g6Only(actor(r),room(r));}
    private Metrics g6Only(Actor original,UUID room){
        return ScopeChecks.scan(calls,original,actor->aggregate(actor,room));
    }

    // Only G6 routes and deliveries are present in this service. Never read a G3 table.
    record Item(UUID id,UUID room,boolean route,String status,Instant accepted,Instant occurred,Instant failed){}
    record Pending(String kind,String id,String since,String detailUrl){}
    static class Totals {
        int pending,attention,blocked,failed,unknown;
        private Instant since;
        private Pending ref;
        void add(Item row,boolean operations,Instant now){
            if(operations){
                if(!row.route)return;
                pending++;
                if(row.status.equals("BLOCKED")||row.failed!=null&&!row.failed.plusSeconds(300).isAfter(now))attention++;
            }else switch(row.status){
                case "BLOCKED"->blocked++;
                case "FAILED"->failed++;
                case "UNKNOWN"->unknown++;
            }
            Instant at=operations?row.accepted:row.occurred;
            String kind=operations?"OPERATION":row.route?"NOTIFICATION_ROUTE":"NOTIFICATION";
            String key=row.id.toString();
            if(since==null||at.isBefore(since)||at.equals(since)&&(kind.compareTo(ref.kind)<0||
                    kind.equals(ref.kind)&&key.compareTo(ref.id)<0)){
                since=at;
                ref=new Pending(kind,key,TIME.format(at),row.route?"/api/m3/operations/"+key:"/api/m3/admin/notifications/"+key+"/attempts");
            }
        }
        Map<String,Object> values(boolean operations,Instant now){
            var values=new LinkedHashMap<String,Object>();
            if(operations){
                values.put("pendingCount",pending);values.put("attentionCount",attention);
                values.put("outboxCount",0);values.put("oldestOutboxAgeSeconds",null);
            }else{
                values.put("failedCount",failed);values.put("unknownCount",unknown);values.put("routingBlockedCount",blocked);
            }
            values.put("oldestPendingRef",ref);
            values.put("oldestPendingAgeSeconds",since==null?null:Math.min(Integer.MAX_VALUE,Math.max(0,Duration.between(since,now).getSeconds())));
            return values;
        }
    }
    private record Access(boolean ops,boolean mail){}
    private Map<UUID,Access> scopes(Actor actor,Set<UUID> rooms){
        var ops=ScopeChecks.allowed(calls,this::now,actor,READ,rooms);
        var mail=ScopeChecks.allowed(calls,this::now,actor,NOTIFY,rooms);
        var grants=new HashMap<UUID,Access>();
        for(var room:rooms)grants.put(room,new Access(ops.containsKey(room),mail.containsKey(room)));
        return grants;
    }
    private Instant now(){return db.queryForObject("select clock_timestamp()",Timestamp.class).toInstant();}
    record Metrics(String asOf,Object operations,Object notifications){}
    private Metrics local(Actor original,UUID room){
        return ScopeChecks.scan(calls,original,actor->{
            var metrics=aggregate(actor,room);
            boolean ops=room==null?actor.has(READ):scopes(actor,Set.of(room)).get(room).ops();
            if(!ops||g3Operations==null)return metrics;
            try{return merge(metrics,g3Operations.metrics(actor.principal(),room),Instant.now());}
            catch(RuntimeException failure){throw unavailable();}
        });
    }
    private Metrics aggregate(Actor actor,UUID room){
        var fields=room==null?new Access(actor.has(READ),actor.has(NOTIFY)):scopes(actor,Set.of(room)).get(room);
        if(!fields.ops&&!fields.mail)throw forbidden();
        var sql="""
            select p.*, i.envelope->>'occurredAt' occurred from (
              select id,event_id,room_id,true route,status,created_at,failed_since
              from g6_operation where status<>'SUCCEEDED'
              union all
              select n.id,n.event_id,o.room_id,false,n.status,n.created_at,null
              from g6_notification n join g6_operation o using(event_id)
              where n.status in ('QUEUED','SENDING','FAILED','UNKNOWN')
            ) p join g6_inbox i using(event_id)
            """+(room==null?"":" where p.room_id=?");
        return ScopedScan.<Access,Metrics>read(db,sql,room==null?List.of():List.of(room),"",room,
                rooms->room==null?scopes(actor,rooms):Map.of(room,fields),(at,rows)->{
            var operations=new Totals();
            var notifications=new Totals();
            rows.forEach(candidate->{
                var visible=candidate.access();
                if(!visible.ops&&!visible.mail)return;
                var data=candidate.data();
                var row=new Item((UUID)data.get("id"),(UUID)data.get("room_id"),(boolean)data.get("route"),
                        (String)data.get("status"),((Timestamp)data.get("created_at")).toInstant(),
                        Instant.parse((String)data.get("occurred")),
                        data.get("failed_since") instanceof Timestamp since?since.toInstant():null);
                if(visible.ops)operations.add(row,true,at);
                if(visible.mail)notifications.add(row,false,at);
            });
            return new Metrics(TIME.format(at),fields.ops?operations.values(true,at):null,fields.mail?notifications.values(false,at):null);
        });
    }
    @SuppressWarnings("unchecked")
    private Metrics merge(Metrics g6,Map<String,Object> g3,Instant at){
        if(g3==null||!(g3.get("operations") instanceof Map<?,?> extra))return g6;
        var left=g6.operations() instanceof Map<?,?> current?(Map<String,Object>)current:new LinkedHashMap<String,Object>();
        var right=(Map<String,Object>)extra;
        var operations=new LinkedHashMap<String,Object>();
        operations.put("pendingCount",number(left.get("pendingCount"))+number(right.get("pendingCount")));
        operations.put("attentionCount",number(left.get("attentionCount"))+number(right.get("attentionCount")));
        operations.put("outboxCount",number(left.get("outboxCount"))+number(right.get("outboxCount")));
        operations.put("oldestOutboxAgeSeconds",older(left.get("oldestOutboxAgeSeconds"),right.get("oldestOutboxAgeSeconds")));
        operations.put("oldestPendingAgeSeconds",older(left.get("oldestPendingAgeSeconds"),right.get("oldestPendingAgeSeconds")));
        operations.put("oldestPendingRef",left.get("oldestPendingRef")!=null?left.get("oldestPendingRef"):right.get("oldestPendingRef"));
        return new Metrics(g6.asOf(),operations,g6.notifications());
    }
    private static int number(Object value){return value instanceof Number n?n.intValue():0;}
    private static Object older(Object left,Object right){
        if(left==null)return right;if(right==null)return left;
        return ((Number)left).intValue()>=((Number)right).intValue()?left:right;
    }
}
