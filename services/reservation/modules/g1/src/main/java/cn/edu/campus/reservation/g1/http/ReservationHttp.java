package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.application.ReservationWrites.Response;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.security.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;

final class ReservationHttp {
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    // Assigned only from a server-side record. Never infer the scope from a request field.
    private static final String AUDIT_ROOM=ReservationHttp.class.getName()+".auditRoom";
    static void auditRoom(HttpServletRequest request,UUID room){request.setAttribute(AUDIT_ROOM,room);}
    static UUID auditRoom(HttpServletRequest request){return (UUID)request.getAttribute(AUDIT_ROOM);}
    static ReservationException invalid(){return new ReservationException(400,"VALIDATION_ERROR");}
    static ReservationException missing(){return new ReservationException(404,"NOT_FOUND");}
    static ReservationException denied(){return new ReservationException(403,"FORBIDDEN");}
    static ReservationException unavailable(){return new ReservationException(503,"DEPENDENCY_UNAVAILABLE");}
    static boolean has(CampusPrincipal p,String action){
        return p.grants().stream().anyMatch(g->g.action().equals(action));
    }
    static String text(String value,int max){
        if(value==null || value.isBlank() || value.codePoints().anyMatch(Character::isISOControl))throw invalid();
        var s=value.strip();
        if(s.codePointCount(0,s.length())>max)throw invalid();
        return s;
    }
    static String field(JsonNode node,String name,int max){
        if(!node.path(name).isString())throw new ReservationException(400,"VALIDATION_ERROR","请提供文本字段").field(name);
        try{return text(node.get(name).asString(),max);}
        catch(ReservationException ex){throw new ReservationException(400,"VALIDATION_ERROR","请输入 1 至 "+max+" 个字符，不含控制字符").field(name);}
    }
    static void fields(JsonNode body,String... names){
        if(!body.isObject()||!body.propertyNames().equals(Set.of(names)))throw invalid();
    }
    static String one(String s,String... values){
        if(!List.of(values).contains(s))throw invalid();
        return s;
    }
    static UUID id(String s){
        if(s==null || !s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw invalid();
        return UUID.fromString(s);
    }
    static UUID key(HttpServletRequest r){
        var keys=Collections.list(r.getHeaders("Idempotency-Key"));
        if(keys.size()!=1)throw invalid();
        return id(keys.getFirst());
    }
    static long version(JsonNode body){
        String s=field(body,"expectedVersion",19);
        if(!s.matches("[1-9][0-9]{0,18}"))throw invalid();
        return Long.parseLong(s);
    }
    static Instant time(String s){return OffsetDateTime.parse(text(s,48)).toInstant();}
    static Map<String,String> query(HttpServletRequest r,String... names){
        var values=new HashMap<String,String>();
        var allowed=Set.of(names);
        r.getParameterMap().forEach((n,v)->{
            if(!allowed.contains(n)||v.length!=1)throw invalid();
            values.put(n,text(v[0],256));
        });
        return values;
    }
    static UUID room(Map<String,String> q){return q.containsKey("roomId")?id(q.get("roomId")):null;}
    static PageRequest page(Map<String,String> q){
        return new PageRequest(Integer.parseInt(q.getOrDefault("page","1")),Integer.parseInt(q.getOrDefault("pageSize","20")));
    }
    static Object paged(PageResult<?> p,Instant at){
        return Map.of("items",p.items(),"page",p.page(),"pageSize",p.pageSize(),"total",p.total(),"asOf",at);
    }
    static UUID trace(HttpServletRequest r){return AuthErrors.trace(r);}
    static Object ok(HttpServletRequest r,Object data){return Map.of("data",data,"traceId",trace(r));}
    static ResponseEntity<?> result(Response res){
        var builder=ResponseEntity.status(res.status()).header("X-Trace-Id",res.traceId().toString());
        builder.header("Idempotency-Replayed",Boolean.toString(res.replayed()));
        return builder.body(Map.of("data",res.data(),"traceId",res.traceId()));
    }
}

@RestControllerAdvice(basePackages="cn.edu.campus.reservation.g1")
@org.springframework.context.annotation.Profile("!shell")
class ReservationErrors implements CampusHttpSecurity.DenialAudit {
    private final cn.edu.campus.reservation.g1.application.ReservationEvents events;
    ReservationErrors(cn.edu.campus.reservation.g1.application.ReservationEvents events){this.events=events;}
    @Override public void denied(String module,HttpServletRequest request,CampusPrincipal p){
        if("G1".equals(module))denial(request,p,"FORBIDDEN");
    }
    private void denial(HttpServletRequest request,CampusPrincipal p,String code){
        var trace=AuthErrors.trace(request);
        var path=request.getRequestURI().split("/");
        var target=new cn.edu.campus.reservation.g1.api.ReservationTypes.Ref("SYSTEM",trace);
        for(int i=3;i+1<path.length;i++){
            if(!Set.of("reservations","violations","appeals","rooms","operations").contains(path[i]))continue;
            try{
                var id=ReservationHttp.id(path[i+1]);
                target=new cn.edu.campus.reservation.g1.api.ReservationTypes.Ref(
                    "reservations".equals(path[i])?"PERSONAL":"SYSTEM",id);
                break;
            }catch(ReservationException malformed){ /* Never record raw request text. */ }
        }
        events.accessDenied(p.userId(),trace,code,target,operation(request),ReservationHttp.auditRoom(request));
    }

    // Filter denials predate MVC dispatch. Use the same method and pattern as the security rules.
    static String operation(HttpServletRequest request){
        for(var entry:OPERATIONS.entrySet())if(entry.getKey().matches(request))return entry.getValue();
        throw new IllegalArgumentException("未登记的审计入口");
    }

    private static final Map<org.springframework.security.web.util.matcher.RequestMatcher,String> OPERATIONS=operations();
    private static Map<org.springframework.security.web.util.matcher.RequestMatcher,String> operations(){
        var access=new ReservationAccess();
        var result=new LinkedHashMap<org.springframework.security.web.util.matcher.RequestMatcher,String>();
        result.put(access.g1P1().matcher(),"G1-P01");
        result.put(access.g1P2().matcher(),"G1-P02");
        result.put(access.g1P3().matcher(),"G1-P03");
        result.put(access.g1P4().matcher(),"G1-P04");
        result.put(access.g1P5().matcher(),"G1-P05");
        result.put(access.g1P6().matcher(),"G1-P06");
        result.put(access.g1P7().matcher(),"G1-P07");
        result.put(access.g1P8().matcher(),"G1-P08");
        result.put(access.g1P9().matcher(),"G1-P09");
        result.put(access.g1P10().matcher(),"G1-P10");
        result.put(access.g1P11().matcher(),"G1-P11");
        result.put(access.g1P12().matcher(),"G1-P12");
        result.put(access.g1P13().matcher(),"G1-P13");
        result.put(access.g1P14().matcher(),"G1-P14");
        result.put(access.g1P15().matcher(),"G1-P15");
        result.put(access.g1P16().matcher(),"G1-P16");
        result.put(access.g1P17().matcher(),"G1-P17");
        result.put(access.g1P18().matcher(),"G1-P18");
        result.put(access.m1Operation().matcher(),"G4-P16a");
        result.put(access.m1Operations().matcher(),"G4-P16b");
        result.put(access.m1Retry().matcher(),"G4-P16c");
        result.put(access.m1Metrics().matcher(),"G4-P16d");
        return result;
    }
    record Details(List<?> fields,List<?> conflicts,String currentVersion,UUID operationId,Integer retryAfterSeconds){}
    @ExceptionHandler(ReservationException.class)
    ResponseEntity<?> business(ReservationException e,HttpServletRequest request){
        if((e.status()==403 || e.status()==404) && request.getAttribute("campus.principal") instanceof CampusPrincipal p){
            try { denial(request,p,e.code()); }
            catch(org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException unavailable){
                return unavailable(request);
            }
        }
        var builder=ResponseEntity.status(e.status());
        if(e.retryAfterSeconds()!=null)builder.header("Retry-After",e.retryAfterSeconds().toString());
        return builder.body(Map.of("code",e.code(),"message",e.getMessage(),"traceId",AuthErrors.trace(request),
            "details",new Details(e.fields(),e.conflicts(),e.currentVersion(),null,e.retryAfterSeconds())));
    }
    @ExceptionHandler({IllegalArgumentException.class,DateTimeException.class,
        org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.bind.ServletRequestBindingException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> bad(HttpServletRequest r){return business(ReservationHttp.invalid(),r);}
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<?> forbidden(HttpServletRequest r){return business(ReservationHttp.denied(),r);}
    @ExceptionHandler({IdentityGateway.Expired.class,org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class})
    ResponseEntity<?> unavailable(HttpServletRequest r){return business(ReservationHttp.unavailable(),r);}
}
