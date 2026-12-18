package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.ClaimNotFoundException;
import cn.edu.campus.reservation.g4.application.DuplicateResourceCodeException;
import cn.edu.campus.reservation.g4.application.IdempotencyConflictException;
import cn.edu.campus.reservation.g4.application.PreviewNotFoundException;
import cn.edu.campus.reservation.g4.application.RestrictionNotReleasableException;
import cn.edu.campus.reservation.g4.application.RoomNotFoundException;
import cn.edu.campus.reservation.g4.application.SeatNotFoundException;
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

    @ExceptionHandler(cn.edu.campus.reservation.g4.application.DepartmentFactException.class)
    public ResponseEntity<HttpViews.ApiError> departmentFact(
            cn.edu.campus.reservation.g4.application.DepartmentFactException failure, HttpServletRequest request) {
        return error(HttpStatus.valueOf(failure.status()), failure.status()==400 ? "VALIDATION_ERROR" : "DEPENDENCY_UNAVAILABLE",
                failure.getMessage(), request);
    }

    @ExceptionHandler(cn.edu.campus.reservation.g1.api.ReservationException.class)
    public ResponseEntity<HttpViews.ApiError> reservation(cn.edu.campus.reservation.g1.api.ReservationException failure,
                                                          HttpServletRequest request) {
        var details=details();
        details.put("fields",failure.fields());details.put("conflicts",failure.conflicts());
        details.put("currentVersion",failure.currentVersion());details.put("retryAfterSeconds",failure.retryAfterSeconds());
        return ResponseEntity.status(failure.status()).body(new HttpViews.ApiError(failure.code(),failure.getMessage(),TraceIds.of(request),details));
    }

    @ExceptionHandler({org.springframework.dao.DataAccessResourceFailureException.class, org.springframework.dao.TransientDataAccessException.class})
    public ResponseEntity<HttpViews.ApiError> unavailable(HttpServletRequest request) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "资源数据暂不可用", request);
    }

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

    /**
     * 座位不存在或不在可管理范围内。
     *
     * <p>越权也走 404 而不是 403：403 与 404 的差别足以被用来枚举座位 ID。
     */
    @ExceptionHandler(SeatNotFoundException.class)
    public ResponseEntity<HttpViews.ApiError> seatNotFound(SeatNotFoundException failure,
                                                           HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "座位不存在", request);
    }

    /**
     * 预览不存在、已过期或不属于当前操作者。
     *
     * <p>三种情况统一 404，理由同 {@link #seatNotFound}：令牌是凭证，
     * 不该通过状态码泄露"它曾经存在过"。
     */
    @ExceptionHandler(PreviewNotFoundException.class)
    public ResponseEntity<HttpViews.ApiError> previewNotFound(PreviewNotFoundException failure,
                                                              HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "影响预览不可用或已过期", request);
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

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<HttpViews.ApiError> idempotencyConflict(IdempotencyConflictException failure,
                                                                  HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", failure.getMessage(), request);
    }

    /**
     * 台账条目不存在，或其房间不在可管理范围。
     *
     * <p>与座位/预览同一口径：越权不单独返回 403，避免用状态码枚举台账 ID。
     */
    @ExceptionHandler(ClaimNotFoundException.class)
    public ResponseEntity<HttpViews.ApiError> claimNotFound(ClaimNotFoundException failure,
                                                            HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "台账条目不存在", request);
    }

    /**
     * 试图解除非 ADMIN 来源的限制（G4-P13）。
     *
     * <p>这里用 403 而不是 404：条目对操作者可见（追溯页看得到），
     * 假装不存在会让人以为数据丢了。差别是"你看到了但不能动"。
     */
    @ExceptionHandler(RestrictionNotReleasableException.class)
    public ResponseEntity<HttpViews.ApiError> notReleasable(RestrictionNotReleasableException failure,
                                                             HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, "SOURCE_NOT_RELEASABLE",
                "只能解除管理员停用建立的限制", request);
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

    private static java.util.Map<String,Object> details(){
        var details=new java.util.LinkedHashMap<String,Object>();
        details.put("fields",java.util.List.of());details.put("conflicts",java.util.List.of());
        details.put("currentVersion",null);details.put("operationId",null);details.put("retryAfterSeconds",null);
        return details;
    }

    private ResponseEntity<HttpViews.ApiError> error(HttpStatus status, String code, String message,
                                                      HttpServletRequest request) {
        HttpViews.ApiError body = new HttpViews.ApiError(code, message, TraceIds.of(request), details());
        return ResponseEntity.status(status).body(body);
    }
}
