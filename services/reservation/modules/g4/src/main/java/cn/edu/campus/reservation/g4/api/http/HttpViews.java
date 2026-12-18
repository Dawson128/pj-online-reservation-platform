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
    public record OpeningView(@com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) long version, List<WeeklyView> weekly, List<ExceptionDayView> exceptions) {
    }

    private static String minute(int minutes) {
        if (minutes < 0 || minutes > 1440) throw new IllegalArgumentException("无效分钟值");
        return String.format(java.util.Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60);
    }

    public record WeeklyView(int weekday, String start, String end) {
        public WeeklyView(int weekday, int start, int end) {
            this(weekday, minute(start), minute(end));
        }
    }

    public record SegmentView(String start, String end) {
        public SegmentView(int start, int end) {
            this(minute(start), minute(end));
        }
    }

    public record ExceptionDayView(LocalDate date, List<SegmentView> intervals) {
    }

    /** 指向来源单据的引用。{@code id} 是来源自身 ID，不是 claimId。 */
    public record RefView(String type, String id) {
    }

    /**
     * 单条受影响记录。
     *
     * <p><b>不含他人姓名、用途</b>：管理员需要知道"会取消哪些时段"，不需要知道"是谁约的"。
     * 要追到具体预约必须另据业务权限走 {@code source.id}，那是另一道门。
     *
     * @param effectiveAt 契约允许为 null
     */
    public record ImpactView(
            RefView source,
            UUID roomId,
            UUID seatId,
            String effect,
            String reason,
            Instant effectiveAt) {
    }

    /**
     * 影响预览响应。
     *
     * @param token       提交时回传的凭证，五分钟有效
     * @param roomVersion 生成预览时的房间版本，提交时比对
     * @param digest      变更正文摘要，提交时比对
     * @param impacts     第一页明细，最多 100 条；其余走 G4-P07 翻页
     */
    public record ImpactPreviewView(
            String token,
            String roomVersion,
            int affectedCount,
            String digest,
            Instant expiresAt,
            PageView<ImpactView> impacts) {
    }

    /**
     * 台账条目视图（G4-P13 / P14）。
     *
     * <p>{@code history} 必填且至少 1 条：台账不是凭空出现的，至少有一条"建立"历史。
     * 只给主体不给历史，前端就得再发一次请求，而两次之间数据可能已经变了。
     *
     * @param version       G4 账本版本（十进制字符串）；与 {@code sourceVersion} 不可混用
     * @param sourceVersion 来源自身已处理到的最大版本
     */
    public record ClaimView(
            UUID id,
            String version,
            Instant createdAt,
            Instant updatedAt,
            RefView source,
            UUID roomId,
            UUID seatId,
            Instant start,
            Instant end,
            String state,
            Instant effectiveAt,
            Instant releasedAt,
            String reason,
            String releaseReason,
            String sourceVersion,
            UUID operationId,
            List<ClaimHistoryView> history) {
    }

    /** 台账追加历史。只追加，不可修改或删除。 */
    public record ClaimHistoryView(
            UUID eventId,
            String state,
            Instant effectiveAt,
            Instant processedAt,
            String reason,
            UUID operationId,
            UUID auditEventId,
            String sourceVersion) {
    }
}
