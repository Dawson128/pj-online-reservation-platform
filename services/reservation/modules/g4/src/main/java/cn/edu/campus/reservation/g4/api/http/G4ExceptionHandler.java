package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.DuplicateResourceCodeException;
import cn.edu.campus.reservation.g4.application.RoomNotFoundException;
import cn.edu.campus.reservation.g4.application.StaleResourceVersionException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;
import java.util.UUID;

/**
 * G4 的 HTTP 错误映射。
 *
 * <p>三条原则：
 * <ol>
 *   <li><b>不泄露内部细节</b>：500 只返回通用文案，堆栈只进日志；</li>
 *   <li><b>业务拒绝与输入错误分开</b>：400 是请求不合法，409 是业务冲突；</li>
 *   <li><b>每个响应都带 traceId</b>，便于把用户报障与日志对上。</li>
 * </ol>
 *
 * <p>刻意不处理 {@code AuthFailure}：认证失败由 security 过滤器在进入控制器前写出，
 * 这里再拦一次会出现两套错误格式。
 */
@RestControllerAdvice(basePackages = "cn.edu.campus.reservation.g4")
@Order(20)
public class G4ExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<HttpViews.ApiError> validation(IllegalArgumentException failure, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", failure.getMessage(), request);
    }

    /**
     * 请求体无法反序列化（含 record 构造器抛出的校验异常）。
     *
     * <p>Jackson 会把构造器里的 {@link IllegalArgumentException} 包成这个异常，
     * 不单独处理就会被兜底成 500——把"用户传错参数"误报成"服务故障"。
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<HttpViews.ApiError> unreadable(
            org.springframework.http.converter.HttpMessageNotReadableException failure,
            HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "请求体不合法", request);
    }

    @ExceptionHandler(RoomNotFoundException.class)
    public ResponseEntity<HttpViews.ApiError> notFound(RoomNotFoundException failure, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "房间不存在", request);
    }

    @ExceptionHandler(DuplicateResourceCodeException.class)
    public ResponseEntity<HttpViews.ApiError> duplicate(DuplicateResourceCodeException failure,
                                                        HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "DUPLICATE_CODE", "编号已存在", request);
    }

    @ExceptionHandler(StaleResourceVersionException.class)
    public ResponseEntity<HttpViews.ApiError> stale(StaleResourceVersionException failure,
                                                    HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "CONFLICT_WITH_VERSION", "数据已被其他请求修改，请刷新后重试", request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<HttpViews.ApiError> denied(AccessDeniedException failure, HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "没有执行该操作的权限", request);
    }

    /** 兜底：不返回异常类型与堆栈，避免把内部实现暴露给调用方。 */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<HttpViews.ApiError> unexpected(RuntimeException failure, HttpServletRequest request) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务内部错误", request);
    }

    private ResponseEntity<HttpViews.ApiError> error(HttpStatus status, String code, String message,
                                                      HttpServletRequest request) {
        HttpViews.ApiError body = new HttpViews.ApiError(code, message, TraceIds.of(request), Map.of());
        return ResponseEntity.status(status).body(body);
    }
}
