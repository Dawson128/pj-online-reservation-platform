package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.security.AuthErrors;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestControllerAdvice(basePackages="cn.edu.campus.maintenance.g3.api")
@G3Enabled
public class WorkErrors {
    @ExceptionHandler(WorkFailure.class)
    ResponseEntity<?> business(WorkFailure failure, HttpServletRequest request) { return render(failure, request); }
    private ResponseEntity<?> render(WorkFailure failure, HttpServletRequest request) {
        var fields=failure.field()==null?List.of():List.of(Map.of("field", failure.field(), "reason", failure.getMessage()));
        var details=new LinkedHashMap<String,Object>();
        details.put("fields", fields); details.put("conflicts", List.of());
        details.put("currentVersion", failure.currentVersion()); details.put("operationId", failure.operationId());
        details.put("retryAfterSeconds", null);
        return ResponseEntity.status(failure.status()).body(Map.of("code", failure.code(), "message", failure.getMessage(),
                "traceId", AuthErrors.trace(request), "details", details));
    }
    @ExceptionHandler({org.springframework.dao.DataAccessException.class, org.springframework.transaction.TransactionException.class})
    ResponseEntity<?> database(HttpServletRequest request) {
        return render(new WorkFailure(503,"DEPENDENCY_UNAVAILABLE","维修数据暂不可用，请使用原幂等键查询或重试"), request);
    }
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> malformed(HttpServletRequest request) {
        return business(WorkFailure.invalid("body","请求格式无效"), request);
    }
}
