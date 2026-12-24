package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.application.G3Codecs;
import cn.edu.campus.maintenance.g3.application.WorkAggregation;
import cn.edu.campus.security.AuthErrors;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.UUID;

@RestController
@G3Enabled
public class WorkOperationController {
    private final WorkAggregation operations;
    private final G3Codecs json;
    public WorkOperationController(WorkAggregation operations, G3Codecs json) { this.operations=operations; this.json=json; }
    private Object ok(HttpServletRequest request, Object data) {
        return Map.of("data", data, "traceId", AuthErrors.trace(request));
    }
    @GetMapping("/api/m3/operations/{id}")
    public Object get(HttpServletRequest request, @PathVariable String id) {
        WorkController.rejectUnknown(request, java.util.Set.of());
        return ok(request, operations.get(WorkController.actor(request).principal(), WorkWire.uuid(id,"id")));
    }
    @GetMapping("/api/m3/admin/operations")
    public Object list(HttpServletRequest request, @RequestParam Map<String,String> query) {
        WorkController.rejectUnknown(request, java.util.Set.of("page","pageSize","status","needsAttention","createdFrom","createdTo","sourceType","sourceId","roomId","ownerGroup","category"));
        return ok(request, operations.list(WorkController.actor(request).principal(), query));
    }
    @GetMapping("/api/m3/admin/metrics")
    public Object metrics(HttpServletRequest request, @RequestParam Map<String,String> query) {
        WorkController.rejectUnknown(request, java.util.Set.of("roomId"));
        UUID room=query.containsKey("roomId")?WorkWire.uuid(query.get("roomId"),"roomId"):null;
        return ok(request, operations.metrics(WorkController.actor(request).principal(), room));
    }
    @PostMapping("/api/m3/admin/operations/{id}/retry")
    public Object retry(HttpServletRequest request, @PathVariable String id) {
        WorkController.rejectUnknown(request, java.util.Set.of());
        return ok(request, operations.retry(WorkController.actor(request).principal(), WorkWire.uuid(id,"id"),
                json.body(WorkBody.read(request)), WorkController.key(request)));
    }
}
