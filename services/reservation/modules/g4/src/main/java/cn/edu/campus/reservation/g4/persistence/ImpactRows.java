package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.domain.model.ImpactEffect;
import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code resource_impact_preview} / {@code resource_impact_item} 的行表示。
 *
 * <p>预览表是<b>一次性凭证</b>而不是业务数据：过期即作废，不参与任何业务判定，
 * 因此没有版本、没有历史。写成普通行对象即可，不需要领域模型。
 */
public final class ImpactRows {

    private ImpactRows() {
    }

    /**
     * 预览头。
     *
     * @param changeBody 变更正文的 JSON 文本；用于事后回答"当时按什么算的摘要"
     * @param digest     正文摘要，提交时锁内重算并比对
     */
    public record PreviewRow(
            UUID id,
            UUID roomId,
            long roomVersion,
            UUID actorId,
            String changeKind,
            String changeBody,
            String digest,
            int affectedCount,
            Instant expiresAt,
            Instant createdAt) {

        public PreviewRow {
            Objects.requireNonNull(id, "id 不能为空");
            Objects.requireNonNull(roomId, "roomId 不能为空");
            Objects.requireNonNull(actorId, "actorId 不能为空");
            Objects.requireNonNull(changeKind, "changeKind 不能为空");
            Objects.requireNonNull(digest, "digest 不能为空");
            Objects.requireNonNull(expiresAt, "expiresAt 不能为空");
            if (roomVersion <= 0) {
                throw new IllegalArgumentException("roomVersion 必须大于 0");
            }
            if (digest.length() != 64) {
                throw new IllegalArgumentException("digest 必须是 64 位十六进制");
            }
            if (affectedCount < 0) {
                throw new IllegalArgumentException("affectedCount 不能为负");
            }
        }

        public boolean expiredAt(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    /**
     * 预览明细。
     *
     * @param seq       写入时的稳定序号，分页按它排序；顺序由领域层的判定顺序决定
     * @param seatId    整间记录为 {@code null}
     * @param effectiveAt 可为 {@code null}（契约 {@code Impact.effectiveAt} 允许 null）
     */
    public record ItemRow(
            int seq,
            SourceType sourceType,
            UUID sourceId,
            UUID seatId,
            ImpactEffect effect,
            String reason,
            Instant effectiveAt,
            Long sourceVersion) {

        public ItemRow {
            if (seq < 1) {
                throw new IllegalArgumentException("seq 从 1 开始");
            }
            Objects.requireNonNull(sourceType, "sourceType 不能为空");
            Objects.requireNonNull(sourceId, "sourceId 不能为空");
            Objects.requireNonNull(effect, "effect 不能为空");
            Objects.requireNonNull(reason, "reason 不能为空");
        }
    }
}
