package cn.edu.campus.reservation.g4.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 影响判定用的台账条目。
 *
 * <p>为什么不直接用持久层的 {@code ClaimRecord}：领域层不应认识数据库列。
 * 这个类型只保留"判断某条记录是否受影响"所需的字段，转换由 application 层完成。
 *
 * <p><b>{@code endAt} 在候选集合里必然非空</b>：候选只包含 {@code PERSONAL} 与
 * {@code WHOLE}，数据库 CHECK 已强制这两类必须有结束时刻；未释放的 {@code REPAIR}
 * 才允许 {@code end_at IS NULL}，而维修是限制本身，不会成为"被取消的对象"。
 * 因此 {@link #interval()} 对空结束时刻直接抛异常，而不是悄悄用一个很远的未来收口——
 * 悄悄收口会把"永久封锁"变成"某天自动放行"，是这类系统最难查的 bug。
 *
 * @param claimId    台账主键，用于生成追溯链接
 * @param version    台账版本，预览摘要要绑定它
 * @param sourceType 来源类型
 * @param sourceId   来源单据 ID；对 G2 是申请 ID，对 G1 是预约 ID
 * @param seatId     作用座位；{@code null} 表示整间
 * @param effectiveAt 台账记录的生效时刻（用于判定是否已过签到截止）
 */
public record LedgerEntry(
        UUID claimId,
        long version,
        SourceType sourceType,
        UUID sourceId,
        UUID seatId,
        Instant startAt,
        Instant endAt,
        Instant effectiveAt,
        String reason) {

    public LedgerEntry {
        Objects.requireNonNull(claimId, "claimId 不能为空");
        Objects.requireNonNull(sourceType, "sourceType 不能为空");
        Objects.requireNonNull(sourceId, "sourceId 不能为空");
        Objects.requireNonNull(startAt, "startAt 不能为空");
        Objects.requireNonNull(effectiveAt, "effectiveAt 不能为空");
        if (version <= 0) {
            throw new IllegalArgumentException("version 必须大于 0");
        }
    }

    /** 台账区间。未释放的维修不会进入候选集合，因此这里必须有结束时刻。 */
    public Interval interval() {
        if (endAt == null) {
            throw new IllegalStateException(
                    "候选台账条目缺少结束时刻：" + sourceType + "/" + sourceId
                            + "；未释放的维修不应成为被取消的对象");
        }
        return Interval.of(startAt, endAt);
    }

    /** 是否属于会被"系统取消"的来源类型：只有个人预约与整室批准。 */
    public boolean cancellable() {
        return sourceType == SourceType.PERSONAL || sourceType == SourceType.WHOLE;
    }
}
