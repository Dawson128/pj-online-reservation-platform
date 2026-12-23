package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g2.application.*;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import cn.edu.campus.approval.g5.api.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController @G2Enabled
public class ApprovalOperationController {
    private final ApprovalOperations operations;private final G2Codecs json;private final IdentityPort identities;
    public ApprovalOperationController(ApprovalOperations operations,G2Codecs json,IdentityPort identities){this.operations=operations;this.json=json;this.identities=identities;}
    private Object ok(HttpServletRequest r,Object data){return new AuthResponses.Ok<>(data,AuthFilter.trace(r));}
    @GetMapping("/api/m2/operations/{id}") public Object get(@PathVariable String id,HttpServletRequest request){return ok(request,operations.get(ApprovalController.actor(request),ApprovalWire.uuid(id,"id")));}
    @GetMapping("/api/m2/admin/operations") public Object list(@RequestParam Map<String,String> query,HttpServletRequest request){return ok(request,operations.list(ApprovalController.actor(request),query,ApprovalController.parameter(query,"page",1,1_000_000),ApprovalController.parameter(query,"pageSize",20,100)));}
    @GetMapping("/api/m2/admin/metrics") public Object metrics(@RequestParam Map<String,String> query,HttpServletRequest request){return ok(request,operations.metrics(ApprovalController.actor(request),query.containsKey("roomId")?ApprovalWire.uuid(query.get("roomId"),"roomId"):null));}
    @PostMapping("/api/m2/admin/operations/{id}/retry") public Object retry(@PathVariable String id,HttpServletRequest request){return ApprovalController.response(operations.retry(ApprovalController.actor(request),ApprovalWire.uuid(id,"id"),ApprovalController.key(request),json.body(ApprovalBody.read(request))));}
    @GetMapping("/internal/outbox-references/{id}") public Object outbox(@PathVariable String id,@RequestParam Map<String,String> query,HttpServletRequest request){
        if(!query.keySet().equals(Set.of("ownerGroup","actorUserId")))throw ApprovalFailure.invalid("query","须提供ownerGroup与actorUserId");
        var sessions=Collections.list(request.getHeaders("X-Actor-Session"));if(sessions.size()!=1)throw new IdentityException(401,"UNAUTHENTICATED","须提供当前用户会话");
        var actor=identities.introspect(sessions.getFirst());request.setAttribute(AuthFilter.PRINCIPAL,actor);if(!actor.userId().equals(ApprovalWire.uuid(query.get("actorUserId"),"actorUserId")))throw new ApprovalFailure(403,"FORBIDDEN","用户与会话不匹配");
        return ok(request,operations.outbox(new ApprovalAccess.Context(actor,sessions.getFirst(),AuthFilter.trace(request)),query.get("ownerGroup"),ApprovalWire.uuid(id,"id")));
    }
}
