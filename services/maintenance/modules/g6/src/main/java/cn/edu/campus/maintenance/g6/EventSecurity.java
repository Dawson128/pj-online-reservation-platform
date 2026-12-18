package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.bind.annotation.*;

@Configuration(proxyBeanMethods=false)
@Profile("!shell")
class EventSecurity {
    @Bean @Order(1)
    SecurityFilterChain eventChain(HttpSecurity http,Environment env) throws Exception {
        var denied=new AuthFailure(403,"FORBIDDEN","服务身份不匹配");
        return http.securityMatcher(PathPatternRequestMatcher.pathPattern(HttpMethod.POST,"/internal/events"))
                .csrf(c->c.disable()).requestCache(c->c.disable())
                .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a->a.anyRequest().access((auth,context)->{
                    var request=context.getRequest();
                    var headers=Collections.list(request.getHeaders("Authorization"));
                    String producer=null;
                    if(headers.size()==1) for(String group:List.of("G1","G2","G4","G5")) {
                        var token=env.getProperty("G6_SERVICE_"+group+"_TOKEN","");
                        if(token.length()>=32&&token.length()<=256&&!token.isBlank()&&
                            MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),
                                    headers.getFirst().getBytes(StandardCharsets.UTF_8))) {
                            if(producer!=null)return new AuthorizationDecision(false);
                            producer=group;
                        }
                    }
                    request.setAttribute("g6.producer",producer);
                    return new AuthorizationDecision(producer!=null);
                })).exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->AuthErrors.write(r,s,denied))
                    .accessDeniedHandler((r,s,x)->AuthErrors.write(r,s,denied))).build();
    }
}

@RestController
@Profile("!shell")
class EventController {
    private final EventIntake intake;
    EventController(EventIntake intake){this.intake=intake;}

    @PostMapping(path="/internal/events",consumes=MediaType.APPLICATION_JSON_VALUE)
    Object receive(HttpServletRequest request,@RequestBody String raw){
        G6Error.check(request.getParameterMap().isEmpty());
        return Map.of("traceId",AuthErrors.trace(request),"data",
                intake.accept((String)request.getAttribute("g6.producer"),raw));
    }
}

@RestControllerAdvice(basePackageClasses=EventController.class)
@Profile("!shell")
class EventErrors {
    private final G6DenialAudit audit;
    EventErrors(G6DenialAudit audit){this.audit=audit;}
    @ExceptionHandler(G6Error.class)
    ResponseEntity<?> handle(G6Error e,HttpServletRequest request) {
        if(e.status<500){
            try{audit.record(request,e.code);}
            catch(RuntimeException unavailable){e=G6Error.unavailable();}
        }
        return ResponseEntity.status(e.status).body(G6Error.body(e.code,e.getMessage(),AuthErrors.trace(request),e.version));
    }
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    ResponseEntity<?> malformed(Exception e,HttpServletRequest request){return handle(G6Error.invalid(),request);}
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<?> database(Exception e,HttpServletRequest request){return handle(G6Error.unavailable(),request);}
}

class G6Error extends RuntimeException {
    final String code;
    final int status;
    String version;
    G6Error(int status,String code,String message){super(message);this.status=status;this.code=code;}
    static void check(boolean valid){if(!valid)throw invalid();}
    static G6Error invalid(){return new G6Error(400,"VALIDATION_ERROR","请求参数或事件不符合约定");}
    static G6Error unavailable(){return new G6Error(503,"DEPENDENCY_UNAVAILABLE","服务暂不可用，请稍后重试");}
    static G6Error missing(){return new G6Error(404,"NOT_FOUND","记录不存在");}
    static G6Error forbidden(){return new G6Error(403,"FORBIDDEN","没有此操作权限");}
    static Map<String,Object> body(String code,String message,UUID trace,String version){
        var details=new LinkedHashMap<String,Object>();
        details.put("fields",List.of());details.put("conflicts",List.of());details.put("currentVersion",version);
        details.put("operationId",null);details.put("retryAfterSeconds",null);
        return Map.of("code",code,"message",message,"traceId",trace,"details",details);
    }
}
