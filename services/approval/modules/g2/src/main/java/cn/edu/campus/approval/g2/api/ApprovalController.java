package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g2.application.*;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import cn.edu.campus.approval.g5.api.*;
import jakarta.servlet.http.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController @G2Enabled
public class ApprovalController {
    private final ApprovalService applications;private final G2Codecs json;
    public ApprovalController(ApprovalService applications,G2Codecs json){this.applications=applications;this.json=json;}
    public static ApprovalAccess.Context actor(HttpServletRequest request){return new ApprovalAccess.Context((Principal)request.getAttribute(AuthFilter.PRINCIPAL),AuthFilter.token(request),AuthFilter.trace(request));}
    public static UUID key(HttpServletRequest request){var values=Collections.list(request.getHeaders("Idempotency-Key"));if(values.size()!=1)throw ApprovalFailure.invalid("Idempotency-Key","须提供唯一幂等键");return ApprovalWire.uuid(values.getFirst(),"Idempotency-Key");}
    public static int parameter(Map<String,String> query,String name,int defaultValue,int max){return query.containsKey(name)?ApprovalService.queryInteger(query.get(name),name,1,max):defaultValue;}
    private Object ok(HttpServletRequest request,Object data){return new AuthResponses.Ok<>(data,AuthFilter.trace(request));}
    @GetMapping("/api/m2/application-rules") public Object rules(HttpServletRequest request){return ok(request,applications.rules());}
    @PostMapping("/api/m2/applications") public ResponseEntity<?> create(HttpServletRequest request){return response(applications.create(actor(request),key(request),json.body(ApprovalBody.read(request))));}
    @GetMapping("/api/m2/applications") public Object list(HttpServletRequest request,@RequestParam Map<String,String> query){return ok(request,applications.list(actor(request),query,parameter(query,"page",1,1_000_000),parameter(query,"pageSize",20,100)));}
    @GetMapping("/api/m2/applications/{id}") public Object detail(HttpServletRequest request,@PathVariable String id){return ok(request,applications.detail(actor(request),ApprovalWire.uuid(id,"id")));}
    @GetMapping("/api/m2/applications/{id}/history") public Object history(HttpServletRequest request,@PathVariable String id,@RequestParam Map<String,String> query){return ok(request,applications.history(actor(request),ApprovalWire.uuid(id,"id"),parameter(query,"page",1,1_000_000),parameter(query,"pageSize",20,100)));}
    @PostMapping("/api/m2/applications/{id}/{action:decisions|withdraw|terminate}") public ResponseEntity<?> mutate(HttpServletRequest request,@PathVariable String id,@PathVariable String action){return response(applications.mutate(actor(request),ApprovalWire.uuid(id,"id"),key(request),action,json.body(ApprovalBody.read(request))));}
    public static ResponseEntity<?> response(ApprovalService.Response response){return ResponseEntity.status(response.status()).header("Idempotency-Replayed",Boolean.toString(response.replayed())).body(response.body());}
}
