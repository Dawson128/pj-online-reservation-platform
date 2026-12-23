package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g5.api.IdentityException;
import cn.edu.campus.approval.g5.api.ModuleHttpPolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Set;

@Component
@G2Enabled
public class ApprovalHttpPolicy implements ModuleHttpPolicy {
    private final Environment environment;
    public ApprovalHttpPolicy(Environment environment) { this.environment=environment; }
    @Override public boolean supports(String method,String path) {
        return switch(method) {
            case "GET" -> path.equals("/api/m2/application-rules")||path.equals("/api/m2/applications")
                    ||path.matches("/api/m2/applications/[^/]+(?:/history)?")
                    ||path.matches("/api/m2/operations/[^/]+")||path.equals("/api/m2/admin/operations")
                    ||path.equals("/api/m2/admin/metrics")||path.matches("/internal/outbox-references/[^/]+");
            case "POST" -> path.equals("/api/m2/applications")
                    ||path.matches("/api/m2/applications/[^/]+/(?:decisions|withdraw|terminate)")
                    ||path.matches("/api/m2/admin/operations/[^/]+/retry")
                    ||path.equals("/internal/integration-events");
            default -> false;
        };
    }
    @Override public Set<String> queryParameters(String method,String path) {
        if(!method.equals("GET")) return Set.of();
        if(path.equals("/api/m2/applications")) return Set.of("page","pageSize","view","status","roomId","date","level");
        if(path.matches("/api/m2/applications/[^/]+/history")) return Set.of("page","pageSize");
        if(path.equals("/api/m2/admin/operations")) return Set.of("page","pageSize","status","needsAttention","createdFrom",
                "createdTo","sourceType","sourceId","roomId","ownerGroup","category");
        if(path.equals("/api/m2/admin/metrics")) return Set.of("roomId");
        if(path.matches("/internal/outbox-references/[^/]+")) return Set.of("ownerGroup","actorUserId");
        return Set.of();
    }
    @Override public String authenticateService(HttpServletRequest request) {
        String identity=request.getServletPath().equals("/internal/integration-events")?"G4":"G6";
        String property=identity.equals("G4")?"G2_SERVICE_G4_TOKEN":"G5_SERVICE_G6_TOKEN";
        String configured=environment.getProperty(property);
        var headers=Collections.list(request.getHeaders("Authorization"));
        if(configured==null||configured.length()<32||configured.length()>256||headers.size()!=1
                ||!MessageDigest.isEqual(("Bearer "+configured).getBytes(StandardCharsets.UTF_8),headers.getFirst().getBytes(StandardCharsets.UTF_8)))
            throw new IdentityException(403,"FORBIDDEN","服务身份无效或不允许调用此接口");
        return identity;
    }
}
