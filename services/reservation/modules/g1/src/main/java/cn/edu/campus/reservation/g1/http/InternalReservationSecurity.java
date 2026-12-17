package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.security.AuthErrors;
import cn.edu.campus.security.AuthFailure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

@Configuration(proxyBeanMethods=false) @Profile("!shell")
class InternalReservationSecurity {
    @Bean @Order(1)
    SecurityFilterChain reservationInternal(HttpSecurity http,Environment env)throws Exception{
        var one=PathPatternRequestMatcher.pathPattern(HttpMethod.GET,"/internal/rooms/{id}/scope-facts");
        var many=PathPatternRequestMatcher.pathPattern(HttpMethod.POST,"/internal/rooms/scope-facts/query");
        var eligibility=PathPatternRequestMatcher.pathPattern(HttpMethod.GET,"/internal/reservations/{id}/notification-eligibility");
        var reference=PathPatternRequestMatcher.pathPattern(HttpMethod.GET,"/internal/outbox-references/{id}");
        var denied=new AuthFailure(403,"FORBIDDEN","服务身份不匹配");
        return http.securityMatcher(new org.springframework.security.web.util.matcher.OrRequestMatcher(one,many,eligibility,reference))
            .csrf(c->c.disable()).requestCache(c->c.disable())
            .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a->a.anyRequest().access((auth,context)->{
                var r=context.getRequest();
                String expected=env.getProperty(one.matches(r)||many.matches(r)?"G4_SERVICE_G5_TOKEN":"G1_SERVICE_G6_TOKEN","");
                var authz=Collections.list(r.getHeaders("Authorization"));
                return new AuthorizationDecision(!expected.isBlank()&&expected.length()>=32&&expected.length()<=256&&authz.size()==1&&
                    MessageDigest.isEqual(("Bearer "+expected).getBytes(StandardCharsets.UTF_8),authz.getFirst().getBytes(StandardCharsets.UTF_8)));
            })).exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->AuthErrors.write(r,s,denied))
                .accessDeniedHandler((r,s,x)->AuthErrors.write(r,s,denied))).build();
    }
}
