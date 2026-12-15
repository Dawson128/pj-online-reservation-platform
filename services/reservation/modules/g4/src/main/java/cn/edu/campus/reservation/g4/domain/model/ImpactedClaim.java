package cn.edu.campus.reservation.g4.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 一条受变更影响的台账记录。
 *
 * <p><b>不含他人身份、用途或姓名</b>（需求 §6.3、契约 {@code Impact} 的说明）：
 * 管理员需要知道"会被取消多少条、哪些时段"，但不需要知道"是谁约的"。
 * 需要追到具体预约时必须另行具备该业务的查看权限，走 {@code sourceId} 进业务详情。
 *
 * @param sourceType   来源类型
 * @param sourceId     来源单据 ID
 * @param claimId      台账主键
 * @param seatId       作用座位；{@code null} 表示整间
 * @param effect       实际效果
 * @param reason       面向管理员的说明
 * @param effectiveAt  影响生效时刻
 * @param sourceVersion 来源版本，提交时摘要要绑定它
 */
public record ImpactedClaim(
        SourceType sourceType,
        UUID sourceId,
        UUID claimId,
        UUID seatId,
        ImpactEffect effect,
        String reason,
        Instant effectiveAt,
        long sourceVersion) {

    public ImpactedClaim {
        Objects.requireNonNull(sourceType, "sourceType 不能为空");
        Objects.requireNonNull(sourceId, "sourceId 不能为空");
        Objects.requireNonNull(claimId, "claimId 不能为空");
        Objects.requireNonNull(effect, "effect 不能为空");
        Objects.requireNonNull(reason, "reason 不能为空");
        Objects.requireNonNull(effectiveAt, "effectiveAt 不能为空");
        if (sourceVersion <= 0) {
            throw new IllegalArgumentException("sourceVersion 必须大于 0");
        }
    }
}
