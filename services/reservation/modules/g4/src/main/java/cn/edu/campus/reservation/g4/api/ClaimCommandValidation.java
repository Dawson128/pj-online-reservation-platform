package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 来源占用命令的公共校验。
 *
 * <p>放在独立类而不是在每个 record 里重复，是因为两条命令的公共字段校验必须完全一致——
 * 一旦两处写得不完全相同，就会出现"创建能过、释放不能过"这种只有线上才发现的偏差。
 *
 * <p>只做<b>形状校验</b>，不做业务判断（冲突、版本、终态都在协调器里判断）。
 */
final class ClaimCommandValidation {

    private ClaimCommandValidation() {
    }

    static void validateCommon(
            SourceType sourceType,
            UUID sourceId,
            UUID roomId,
            UUID operationId,
            String requestDigest,
            long sourceVersion,
            Instant now,
            String reason) {

        Objects.requireNonNull(sourceType, "sourceType 不能为空");
        Objects.requireNonNull(sourceId, "sourceId 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(operationId, "operationId 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        if (requestDigest == null || !requestDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("requestDigest 必须是 64 位小写十六进制");
        }
        if (sourceVersion <= 0) {
            throw new IllegalArgumentException("sourceVersion 必须大于 0，实际 " + sourceVersion);
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
        if (reason.codePointCount(0,reason.length()) > 1000) {
            throw new IllegalArgumentException("reason 长度不得超过 1000");
        }
    }
}
