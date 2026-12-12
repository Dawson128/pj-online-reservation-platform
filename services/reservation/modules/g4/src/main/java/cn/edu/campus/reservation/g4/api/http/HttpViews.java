package cn.edu.campus.reservation.g4.api.http;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * HTTP 响应体。
 *
 * <p>与契约保持一致：成功一律 {@code {data, traceId}}，分页在 data 里再带
 * {@code page/pageSize/total/asOf}。这些类型只属于 HTTP 边界，不进入领域层——
 * 领域对象不应该知道"分页"和"traceId"。
 */
public final class HttpViews {

    private HttpViews() {
    }

    /** 成功信封。{@code traceId} 用于把响应与日志对齐。 */
    public record OkResponse<T>(T data, UUID traceId) {
    }

    /** 错误体。字段与契约 Error 一致；details 只放机器可读的补充信息。 */
    public record ApiError(String code, String message, UUID traceId, java.util.Map<String, Object> details) {
    }

    /** 分页信封。 */
    public record PageView<T>(List<T> items, int page, int pageSize, long total, Instant asOf) {
    }

    /** 房间视图，字段顺序与契约 Room 对应。 */
    public record RoomView(
            UUID id,
            String version,
            Instant createdAt,
            Instant updatedAt,
            String code,
            String name,
            String location,
            String area,
            String type,
            int capacity,
            boolean schoolWide,
            UUID deptId,
            boolean enabled,
            OpeningView opening,
            List<String> allowedActions) {
    }

    /**
     * 开放规则视图。
     *
     * <p>房间从未配置规则时返回 {@code version=1} 且 weekly 为空——语义是"从不开放"，
     * 与判定层 {@code OpeningCalendar.neverOpen()} 一致，不是"全天开放"。
     */
    public record OpeningView(long version, List<WeeklyView> weekly, List<ExceptionDayView> exceptions) {
    }

    public record WeeklyView(int weekday, int start, int end) {
    }

    public record SegmentView(int start, int end) {
    }

    public record ExceptionDayView(LocalDate date, List<SegmentView> intervals) {
    }
}
