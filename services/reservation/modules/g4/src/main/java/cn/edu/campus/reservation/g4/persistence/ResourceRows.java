package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.domain.model.ClaimSnapshot;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.Interval;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 数据库行到领域对象的中间表示。
 *
 * <p>为什么单独一层：仓储只负责"把列读出来"，<b>不做业务判断</b>；领域层只接受
 * 已校验的快照。中间表示把"数据库列名"与"领域语义"解耦，转换规则集中在一处，
 * 测试可以直接构造行对象，不必连库。
 */
public final class ResourceRows {

    private ResourceRows() {
    }

    /** {@code room} 行。字段与建表脚本一一对应，不增不减。 */
    public record RoomRow(
            UUID id,
            long version,
            String code,
            String name,
            String location,
            String area,
            String roomType,
            int capacity,
            boolean schoolWide,
            UUID departmentId,
            boolean enabled,
            Instant createdAt,
            Instant updatedAt) {
    }

    /**
     * {@code seat} 行。
     *
     * @param roomName 仅座位跨房间搜索时由 JOIN 填充；按房间加载时为 {@code null}，
     *                 调用方应使用 {@link RoomRow#name()}，不要依赖此字段
     */
    public record SeatRow(
            UUID id,
            UUID roomId,
            String code,
            SocketType socketType,
            boolean enabled,
            String roomName) {
    }

    /**
     * {@code resource_claim} 行。
     *
     * @param endAt 未释放的维护限制（REPAIR）在库中为 {@code null}，表示"持续封锁、无预计结束时间"。
     *              领域层的区间必须有界，转换时用<b>本次判定窗口的上界</b>收口——
     *              见 {@link #toSnapshot(Instant)} 的说明。
     */
    public record ClaimRow(
            SourceType sourceType,
            UUID seatId,
            Instant startAt,
            Instant endAt,
            ClaimState state) {

        /**
         * 转成判定用的快照。
         *
         * <p><b>未释放的 REPAIR 的 {@code end_at} 为 NULL</b>。这里用判定窗口的上界作为区间终点，
         * 而不是某个"很远的未来"常量：本次判定只关心窗口内是否被封锁，用窗口上界既正确，
         * 也避免在别处误用这个快照时把"永久封锁"表达成一个具体日期。
         *
         * <p>反过来说，<b>任何跨窗口复用快照的代码都是错的</b>——快照与窗口绑定。
         */
        public ClaimSnapshot toSnapshot(Instant windowEnd) {
            Objects.requireNonNull(windowEnd, "windowEnd 不能为空");
            Instant effectiveEnd = endAt != null ? endAt : windowEnd;
            if (!startAt.isBefore(effectiveEnd)) {
                // 查询已按 start_at < windowEnd 过滤；走到这里说明台账有脏数据（如 end <= start）
                throw new IllegalStateException(
                        "占用区间非法：start=" + startAt + " end=" + effectiveEnd + " sourceType=" + sourceType);
            }
            return new ClaimSnapshot(sourceType, seatId, new Interval(startAt, effectiveEnd), state);
        }
    }

    /** {@code opening_rule} 行，只需要 ID，用于取下面的周规则与例外。 */
    public record OpeningRuleRow(UUID ruleId, long version) {
    }

    /** {@code opening_weekly} 行。{@code seq} 只用于排序，不进入领域模型。 */
    public record WeeklyRow(int weekday, int seq, int startMinute, int endMinute) {
    }

    /**
     * {@code opening_exception} 行。
     *
     * @param closed 为 true 表示该日<b>整日关闭</b>，此时 {@code startMinute/endMinute} 无意义；
     *               数据库约束保证关闭日的区间列为 NULL
     */
    public record ExceptionRow(LocalDate businessDate, int seq, boolean closed, int startMinute, int endMinute) {
    }

    /**
     * 一个房间的完整开放规则。
     *
     * @param weekly     周规则
     * @param exceptions 指定日期例外；键存在但值为空列表表示"该日整日关闭"
     */
    public record OpeningData(
            long version,
            List<OpeningCalendar.WeeklyRule> weekly,
            Map<LocalDate, List<OpeningCalendar.MinuteRange>> exceptions) {

        public OpeningData {
            Objects.requireNonNull(weekly, "weekly 不能为空");
            Objects.requireNonNull(exceptions, "exceptions 不能为空");
            if (version <= 0) {
                throw new IllegalArgumentException("version 必须大于 0");
            }
        }

        public OpeningCalendar toCalendar() {
            return new OpeningCalendar(weekly, exceptions);
        }
    }

    /**
     * 一页原始数据：条目 + 满足条件的总数。
     *
     * <p>仓储不返回 {@code PageResult}，是因为分页参数校验属于 API 层；
     * 仓储只回答"这一页有哪几行、总共有多少行"。
     */
    public record PageSlice<T>(List<T> rows, long total) {
        public PageSlice {
            Objects.requireNonNull(rows, "rows 不能为空");
            if (total < 0) {
                throw new IllegalArgumentException("total 不能为负");
            }
            rows = List.copyOf(rows);
        }
    }

    /**
     * {@code resource_claim} 的完整写入视图。
     *
     * <p>与 {@link ClaimRow} 的区别：{@code ClaimRow} 是"判定用的最小投影"，
     * 本记录是"台账行本身"，写入与重放都需要完整字段。
     *
     * @param endAt          未释放的 REPAIR 为 {@code null}
     * @param releasedAt     仅 RELEASED 必填；其他终态可为空
     * @param releaseReason  释放原因，仅释放时有值
     */
    public record ClaimRecord(
            UUID id,
            long version,
            UUID roomId,
            UUID seatId,
            SourceType sourceType,
            UUID sourceId,
            Instant startAt,
            Instant endAt,
            ClaimState state,
            Instant effectiveAt,
            Instant releasedAt,
            String reason,
            String releaseReason,
            long sourceVersion,
            UUID operationId) {

        public Interval intervalForLedger() {
            // 未释放的 REPAIR 没有结束时间；台账侧不构造区间，判定侧才按窗口收口
            if (endAt == null) {
                throw new IllegalStateException("该记录没有结束时间，不能直接构造区间");
            }
            return new Interval(startAt, endAt);
        }
    }

    /** {@code source_cursor} 行：来源已处理到的最大版本。 */
    public record SourceCursorRow(SourceType sourceType, UUID sourceId, UUID roomId, long maxVersion) {
    }

    /**
     * {@code claim_operation_result} 行：一次命令的持久裁决。
     *
     * @param outcome         APPLIED / DECLINED / EXPIRED
     * @param resultState     APPLIED 时的台账状态
     * @param httpStatus      拒绝时映射的 HTTP 状态
     * @param rejectionCode   拒绝原因码
     * @param rejectionBody   完整错误体（JSON 文本），用于原样重放
     */
    public record OperationResultRow(
            UUID operationId,
            SourceType sourceType,
            UUID sourceId,
            UUID roomId,
            String requestDigest,
            String outcome,
            ClaimState resultState,
            Long resultVersion,
            Instant effectiveAt,
            Integer httpStatus,
            String rejectionCode,
            String rejectionBody) {
    }

    /** 新建房间的写入视图。版本恒为 1，启用状态由调用方决定。 */
    public record RoomWriteRecord(
            UUID id,
            String code,
            String name,
            String location,
            String area,
            String roomType,
            int capacity,
            boolean schoolWide,
            UUID departmentId,
            boolean enabled) {
    }

    /** 新建座位的写入视图。所属房间已由协调器锁定，这里只带最终值。 */
    public record SeatWriteRecord(
            UUID id,
            UUID roomId,
            String code,
            SocketType socketType,
            boolean enabled) {
    }

    /**
     * 管理端座位视图（G4-P04 / P05）。
     *
     * <p>与 {@link SeatRow} 的区别：判定路径只需要"这个座位启不启用"，
     * 管理端要展示版本号与 {@code roomVersion}——管理员改动座位时要拿
     * {@code roomVersion} 去生成影响预览，缺了它前端就没法提交。
     *
     * @param roomVersion 所属房间的当前版本，由 JOIN {@code room} 取得
     */
    public record SeatDetailRow(
            UUID id,
            long version,
            UUID roomId,
            long roomVersion,
            String code,
            SocketType socketType,
            boolean enabled,
            Instant createdAt,
            Instant updatedAt) {
    }

    /**
     * 完整台账行 + 审计时间戳。
     *
     * <p>为什么不直接扩展 {@link ClaimRecord}：那是写入路径的行类型，构造点遍布协调器与
     * 测试，加两个字段会让每次写入都得凭空造时间戳。这里只在<b>读</b>路径用，
     * 时间戳由数据库给。
     *
     * <p>{@code history} 不在这个类型里：它是每行独立的集合，由调用方按需批量加载，
     * 免得在行对象里塞一个"可能为空也可能 100 条"的集合。
     */
    public record ClaimDetail(
            UUID id,
            long version,
            UUID roomId,
            UUID seatId,
            SourceType sourceType,
            UUID sourceId,
            Instant startAt,
            Instant endAt,
            ClaimState state,
            Instant effectiveAt,
            Instant releasedAt,
            String reason,
            String releaseReason,
            long sourceVersion,
            UUID operationId,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** {@code claim_history} 行。只追加，不可修改或删除。 */
    public record HistoryRow(
            UUID eventId,
            ClaimState state,
            Instant effectiveAt,
            Instant processedAt,
            String reason,
            UUID operationId,
            UUID auditEventId,
            long sourceVersion) {
    }
}
