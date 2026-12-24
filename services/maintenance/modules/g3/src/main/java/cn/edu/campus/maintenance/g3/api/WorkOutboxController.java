package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.application.WorkOutbox;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.security.AuthErrors;
import cn.edu.campus.security.CampusPrincipal;
import cn.edu.campus.security.G5IntrospectionClient;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** G6-I03c adapter for G3 outbox references. Public G6-P11 remains owned by G6. */
@RestController
@G3Enabled
public class WorkOutboxController {
    private final WorkOutbox outbox;
    private final Environment env;
    public WorkOutboxController(WorkOutbox outbox, Environment env) { this.outbox=outbox; this.env=env; }
    @GetMapping("/internal/g3/outbox-references/{id}")
    public Object reference(@PathVariable String id, @RequestParam Map<String,String> query, HttpServletRequest request) {
        if(!query.keySet().equals(Set.of("ownerGroup","actorUserId"))) throw WorkFailure.invalid("query","须提供ownerGroup与actorUserId");
        if(!"G3".equals(query.get("ownerGroup"))) throw WorkFailure.invalid("ownerGroup","本组只接受G3");
        String expected=env.getProperty("G5_SERVICE_G6_TOKEN", env.getProperty("G6_SERVICE_G3_TOKEN",""));
        var headers=Collections.list(request.getHeaders("Authorization"));
        if(expected.length()<32 || headers.size()!=1
                || !MessageDigest.isEqual(("Bearer "+expected).getBytes(StandardCharsets.UTF_8), headers.getFirst().getBytes(StandardCharsets.UTF_8)))
            throw new WorkFailure(403,"FORBIDDEN","服务身份无效或不允许调用此接口");
        var sessions=Collections.list(request.getHeaders("X-Actor-Session"));
        if(sessions.size()!=1) throw new WorkFailure(401,"UNAUTHENTICATED","须提供当前用户会话");
        var client=new G5IntrospectionClient(URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082")),
                env.getProperty("G5_AUTH_ALLOW_HTTP", Boolean.class, false), group->env.getProperty("G5_SERVICE_"+group+"_TOKEN"));
        CampusPrincipal actor=client.authenticate("G3", sessions.getFirst(), "GET", null);
        if(!actor.userId().equals(WorkWire.uuid(query.get("actorUserId"),"actorUserId"))) throw WorkFailure.forbidden();
        return Map.of("data", outbox.get(actor, WorkWire.uuid(id,"id")), "traceId", AuthErrors.trace(request));
    }
}
