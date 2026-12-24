package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.security.AuthErrors;
import cn.edu.campus.security.AuthFailure;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

@Configuration(proxyBeanMethods=false)
@G3Enabled
class WorkInternalSecurity {
    @Bean @Order(2)
    SecurityFilterChain g3InternalChain(HttpSecurity http) throws Exception {
        return http.securityMatcher(PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/internal/g3/outbox-references/{id}"))
                .csrf(c->c.disable()).requestCache(c->c.disable())
                .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a->a.anyRequest().permitAll())
                .exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->AuthErrors.write(r,s,new AuthFailure(403,"FORBIDDEN","服务身份无效")))
                        .accessDeniedHandler((r,s,x)->AuthErrors.write(r,s,new AuthFailure(403,"FORBIDDEN","服务身份无效"))))
                .build();
    }
}
