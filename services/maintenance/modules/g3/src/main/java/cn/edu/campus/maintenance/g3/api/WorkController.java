package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.application.*;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.security.AuthErrors;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@G3Enabled
public class WorkController {
    private final WorkService orders;
    private final G3Codecs json;
    public WorkController(WorkService orders, G3Codecs json) { this.orders=orders; this.json=json; }
    public static WorkAccess.Context actor(HttpServletRequest request) {
        var principal=(CampusPrincipal) request.getAttribute("campus.principal");
        if(principal==null || request.getCookies()==null) throw WorkFailure.forbidden();
        String session=Arrays.stream(request.getCookies()).filter(c->"PJ_SESSION".equals(c.getName()))
                .findFirst().orElseThrow(WorkFailure::forbidden).getValue();
        return new WorkAccess.Context(principal, session, AuthErrors.trace(request));
    }
    public static UUID key(HttpServletRequest request) {
        var values=Collections.list(request.getHeaders("Idempotency-Key"));
        if(values.size()!=1) throw WorkFailure.invalid("Idempotency-Key","须提供唯一幂等键");
        return WorkWire.uuid(values.getFirst(), "Idempotency-Key");
    }
    public static int parameter(Map<String,String> query, String name, int defaultValue, int max) {
        return query.containsKey(name)?WorkService.queryInteger(query.get(name), name, 1, max):defaultValue;
    }
    private Object ok(HttpServletRequest request, Object data) {
        return Map.of("data", data, "traceId", AuthErrors.trace(request));
    }
    @PostMapping("/api/m3/work-orders")
    public ResponseEntity<?> create(HttpServletRequest request) {
        return response(orders.create(actor(request), key(request), json.body(WorkBody.read(request))));
    }
    @GetMapping("/api/m3/work-orders")
    public Object list(HttpServletRequest request, @RequestParam Map<String,String> query) {
        rejectUnknown(request, Set.of("page","pageSize","view","status","roomId","escalationType","date"));
        return ok(request, orders.list(actor(request), query, parameter(query,"page",1,1_000_000), parameter(query,"pageSize",20,100)));
    }
    @GetMapping("/api/m3/work-orders/{id}")
    public Object detail(HttpServletRequest request, @PathVariable String id) {
        rejectUnknown(request, Set.of());
        return ok(request, orders.detail(actor(request), WorkWire.uuid(id,"id")));
    }
    @GetMapping("/api/m3/work-orders/{id}/history")
    public Object history(HttpServletRequest request, @PathVariable String id, @RequestParam Map<String,String> query) {
        rejectUnknown(request, Set.of("page","pageSize"));
        return ok(request, orders.history(actor(request), WorkWire.uuid(id,"id"), parameter(query,"page",1,1_000_000), parameter(query,"pageSize",20,100)));
    }
    @GetMapping("/api/m3/work-orders/{id}/assignee-candidates")
    public Object candidates(HttpServletRequest request, @PathVariable String id, @RequestParam Map<String,String> query) {
        rejectUnknown(request, Set.of("page","pageSize","keyword"));
        return ok(request, orders.candidates(actor(request), WorkWire.uuid(id,"id"), query, parameter(query,"page",1,1_000_000), parameter(query,"pageSize",20,100)));
    }
    @PostMapping("/api/m3/work-orders/{id}/{action:cancel|close|assign|start|progress|complete|acceptance|evaluation}")
    public ResponseEntity<?> mutate(HttpServletRequest request, @PathVariable String id, @PathVariable String action) {
        return response(orders.mutate(actor(request), WorkWire.uuid(id,"id"), key(request), action, json.body(WorkBody.read(request))));
    }
    public static ResponseEntity<?> response(WorkService.Response response) {
        return ResponseEntity.status(response.status()).header("Idempotency-Replayed", Boolean.toString(response.replayed())).body(response.body());
    }
    static void rejectUnknown(HttpServletRequest request, Set<String> allowed) {
        if(!allowed.containsAll(request.getParameterMap().keySet())
                || request.getParameterMap().values().stream().anyMatch(values->values.length!=1))
            throw WorkFailure.invalid("query","查询参数不符合约定");
    }
}
