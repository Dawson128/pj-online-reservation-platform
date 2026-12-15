package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.ClaimState;

import java.util.Objects;
import java.util.UUID;

/**
 * 台账命令的裁决结果。
 *
 * <p>两个分支对应调用方需要区分的两件事：<b>成功了</b>、<b>被拒绝了（附原因）</b>。
 * 重放不单独成一支，而是用 {@code replayed} 标记——因为调用方对成功与重放的处理
 * 通常相同（都拿到 claim 状态），但需要知道本次是否真的写了数据。
 */
public sealed interface ClaimOutcome {

    /**
     * 命令已生效（或本来就已生效）。
     *
     * @param claimId       台账记录 ID
     * @param ledgerVersion 台账版本（{@code resource_claim.version}），不是来源版本
     * @param state         当前状态
     * @param sourceVersion 来源版本
     * @param replayed      true 表示本次未改数据，返回的是既有结果
     */
    record Applied(
            UUID claimId,
            long ledgerVersion,
            ClaimState state,
            long sourceVersion,
            boolean replayed) implements ClaimOutcome {

        public Applied {
            Objects.requireNonNull(claimId, "claimId 不能为空");
            Objects.requireNonNull(state, "state 不能为空");
            if (ledgerVersion <= 0) {
                throw new IllegalArgumentException("ledgerVersion 必须大于 0");
            }
        }
    }

    /**
     * 命令被拒绝。
     *
     * <p>{@code replayed=true} 表示这是按已持久化的拒绝事实重放——<b>结果不得改变</b>，
     * 即使导致拒绝的冲突如今已经解除（技术 §7.2）。
     *
     * @param code     拒绝原因码；映射到 HTTP 状态由 {@link ClaimRejectionCode#httpStatus()} 决定
     * @param message  面向调用方的说明，不含他人身份信息
     * @param replayed 是否为重放既有裁决
     */
    record Declined(
            ClaimRejectionCode code,
            String message,
            boolean replayed) implements ClaimOutcome {

        public Declined {
            Objects.requireNonNull(code, "code 不能为空");
            Objects.requireNonNull(message, "message 不能为空");
        }

        public int httpStatus() {
            return code.httpStatus();
        }
    }
}
