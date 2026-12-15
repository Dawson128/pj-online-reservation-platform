package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 事务内的记账：操作记录（{@code g4_operation}）与发件箱（{@code g4_outbox}）。
 *
 * <p>为什么单独成接口：这两件事必须和台账写在<b>同一个事务</b>里——数据改了但没记操作、
 * 或者该发的通知没入队，都会造成"事实与通知不一致"。把写入点收敛到一个接口，
 * 协调器只要调用它，不需要知道日志表结构。
 *
 * <p>本批只做同步写入与最小发送；重试与异常收敛由发件箱的 {@code next_retry_at} 承担。
 */
public interface TransactionJournal {

    /** 记录一次已受理命令。同步路径直接写最终状态，不经过异步阶段。 */
    void recordOperation(OperationRecord record);

    /** 入队一条事件，与业务写同事务提交。 */
    void enqueue(OutboxDraft draft);

    /**
     * 操作记录。
     *
     * @param status       PENDING / RUNNING / RETRY_WAIT / SUCCEEDED / BLOCKED
     * @param outcome      APPLIED / ALREADY_APPLIED / TERMINAL / EXPIRED / REJECTED
     * @param ledgerVersion 台账版本；拒绝时可为空
     */
    record OperationRecord(
            UUID operationId,
            SourceType sourceType,
            UUID sourceId,
            UUID roomId,
            UUID actorId,
            String requestDigest,
            Instant acceptedAt,
            String status,
            String outcome,
            Long ledgerVersion,
            ClaimState resultState,
            String errorCode,
            UUID resultRefId) {

        public OperationRecord {
            Objects.requireNonNull(operationId, "operationId 不能为空");
            Objects.requireNonNull(sourceType, "sourceType 不能为空");
            Objects.requireNonNull(sourceId, "sourceId 不能为空");
            Objects.requireNonNull(roomId, "roomId 不能为空");
            Objects.requireNonNull(requestDigest, "requestDigest 不能为空");
            Objects.requireNonNull(acceptedAt, "acceptedAt 不能为空");
            Objects.requireNonNull(status, "status 不能为空");
            Objects.requireNonNull(outcome, "outcome 不能为空");
        }
    }

    /**
     * 待发事件。
     *
     * @param eventId          事件 ID；同时也是审计 ID，二者必须相等
     * @param aggregateType    聚合类型（WHOLE / REPAIR）
     * @param aggregateVersion 聚合版本（十进制字符串，与契约一致）
     * @param traceId          追踪 ID；本批用 operationId 代替，因为上游尚未传 trace
     * @param payload          完整事件信封 JSON（含 audit），由事件工厂生成
     */
    record OutboxDraft(
            UUID eventId,
            String eventType,
            String aggregateType,
            UUID aggregateId,
            long aggregateVersion,
            UUID roomId,
            Instant occurredAt,
            UUID actorId,
            String actorKind,
            UUID traceId,
            UUID operationId,
            String payload) {

        public OutboxDraft {
            Objects.requireNonNull(eventId, "eventId 不能为空");
            Objects.requireNonNull(eventType, "eventType 不能为空");
            Objects.requireNonNull(payload, "payload 不能为空");
            if (!"USER".equals(actorKind) && !"SYSTEM".equals(actorKind)) {
                throw new IllegalArgumentException("actorKind 只能是 USER / SYSTEM");
            }
        }
    }
}
