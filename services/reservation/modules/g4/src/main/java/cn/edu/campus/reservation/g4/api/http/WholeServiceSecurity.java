package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.security.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods=false) @Profile("!shell")
class WholeServiceSecurity {
    @Bean @Order(3) SecurityFilterChain g4WholeChain(HttpSecurity http,Environment env)throws Exception{
        return http.securityMatcher(r->{String p=r.getServletPath(),m=r.getMethod();return m.equals("GET")&&p.matches("/internal/rooms/[^/]+")
            ||m.equals("GET")&&p.matches("/internal/seats/[^/]+/reporting-metadata")
            ||m.equals("PUT")&&p.matches("/internal/claims/M2/[^/]+")||m.equals("POST")&&p.matches("/internal/claims/M2/[^/]+/expire-if-not-approved")
            ||m.equals("GET")&&p.matches("/internal/operations/[^/]+")||m.equals("POST")&&p.equals("/internal/claims/query");})
            .csrf(c->c.disable()).requestCache(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a->a.anyRequest().access((auth,context)->{
                var request=context.getRequest();var headers=Collections.list(request.getHeaders("Authorization"));String identity=null;
                for(String group:List.of("G2","G3")){String token=env.getProperty("G4_SERVICE_"+group+"_TOKEN","");
                    if(token.length()>=32&&token.length()<=256&&headers.size()==1&&MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),headers.getFirst().getBytes(StandardCharsets.UTF_8))){if(identity!=null)return new AuthorizationDecision(false);identity=group;}}
                if(identity==null||request.getServletPath().startsWith("/internal/claims/M2/")&&!identity.equals("G2")
                    ||request.getServletPath().contains("/reporting-metadata")&&!identity.equals("G3"))return new AuthorizationDecision(false);
                request.setAttribute("g4.caller",identity);return new AuthorizationDecision(true);
            })).exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->AuthErrors.write(r,s,new AuthFailure(403,"FORBIDDEN","服务身份无效")))
                .accessDeniedHandler((r,s,x)->AuthErrors.write(r,s,new AuthFailure(403,"FORBIDDEN","服务身份无效")))).build();
    }
}
