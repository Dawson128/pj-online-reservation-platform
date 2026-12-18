package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 来源占用命令：M2（整室批准）与 M3（维修）通过它写 G4 台账。
 *
 * <p>为什么只有这两类：{@code PERSONAL} 与 {@code ADMIN} 的写入分别属于个人预约链路和
 * G4 自己的管理端，各自有独立的命令入口；这里只承载跨服务写回的两个来源，
 * 避免把不同锁序的路径混进同一个命令联合。
 *
 * <p><b>锁序</b>：本命令所有路径都从 {@code room} 行锁开始，<b>不取用户锁</b>
 * （技术 §7.1 的铁律：已持房间锁的路径不得再请求用户锁）。
 *
 * <p>不带 {@code Idempotency-Key}：内部调用以 {@code operationId} 作为幂等键，
 * 与 {@code claim_operation_result} 的主键一致。
 */
public sealed interface SourceClaimCommand {

    /** 来源类型，只允许 WHOLE / REPAIR。 */
    SourceType sourceType();

    UUID sourceId();

    UUID roomId();

    /**
     * 操作 ID。同一 ID 重投必须返回原裁决；不同正文同 ID 视为幂等冲突。
     * 由调用方（G2/G3）生成并在重试时保持不变。
     */
    UUID operationId();

    /** 请求正文摘要，用于识别"同 ID 异正文"。 */
    String requestDigest();

    /** 来源侧版本号，单调递增；低于已处理版本视为旧命令。 */
    long sourceVersion();

    /** 操作者；系统任务可为 null。 */
    UUID actorId();

    /** 本次裁决使用的"当前时刻"。由调用方传入，便于测试与重放一致性。 */
    Instant now();

    /**
     * 建立占用。
     *
     * @param startAt 占用起点
     * @param endAt   占用终点；{@code REPAIR} 未释放时为 null（持续封锁）
     * @param reason  写入台账与历史的原因文本
     */
    record Create(
            SourceType sourceType,
            UUID sourceId,
            UUID roomId,
            UUID operationId,
            String requestDigest,
            long sourceVersion,
            UUID actorId,
            Instant now,
            Instant startAt,
            Instant endAt,
            String reason,
            UUID traceId) implements SourceClaimCommand {

        /** 无 HTTP 上下文的内部调用以操作号关联追踪。 */
        public Create(SourceType sourceType, UUID sourceId, UUID roomId, UUID operationId,
                      String requestDigest, long sourceVersion, UUID actorId, Instant now,
                      Instant startAt, Instant endAt, String reason) {
            this(sourceType, sourceId, roomId, operationId, requestDigest, sourceVersion, actorId,
                    now, startAt, endAt, reason, operationId);
        }

        public Create {
            Objects.requireNonNull(traceId, "traceId 不能为空");
            ClaimCommandValidation.validateCommon(sourceType, sourceId, roomId, operationId,
                    requestDigest, sourceVersion, now, reason);
            Objects.requireNonNull(startAt, "startAt 不能为空");
            if (endAt != null && !startAt.isBefore(endAt)) {
                throw new IllegalArgumentException("startAt 必须早于 endAt");
            }
            // 整室占用来自申请快照，区间必有界；缺 end 会把整间永久锁死（与数据库 CHECK 一致）
            if (sourceType == SourceType.WHOLE && endAt == null) {
                throw new IllegalArgumentException("WHOLE 占用必须有 endAt");
            }
            requireWholeRoomSource(sourceType);
        }
    }

    /**
     * 释放占用。
     *
     * <p>只释放本来源：不得顺带释放别人的占用（需求 §7.3「解除一项不覆盖其他项」）。
     *
     * @param reason 释放原因
     */
    record Release(
            SourceType sourceType,
            UUID sourceId,
            UUID roomId,
            UUID operationId,
            String requestDigest,
            long sourceVersion,
            UUID actorId,
            Instant now,
            String reason, UUID traceId) implements SourceClaimCommand {

        public Release(SourceType sourceType,UUID sourceId,UUID roomId,UUID operationId,String requestDigest,
                long sourceVersion,UUID actorId,Instant now,String reason){
            this(sourceType,sourceId,roomId,operationId,requestDigest,sourceVersion,actorId,now,reason,operationId);
        }

        public Release {
            Objects.requireNonNull(traceId,"traceId");
            ClaimCommandValidation.validateCommon(sourceType, sourceId, roomId, operationId,
                    requestDigest, sourceVersion, now, reason);
            requireWholeRoomSource(sourceType);
        }
    }

    private static void requireWholeRoomSource(SourceType sourceType) {
        if (sourceType != SourceType.WHOLE && sourceType != SourceType.REPAIR) {
            throw new IllegalArgumentException(
                    "SourceClaimCommand 只接受 WHOLE / REPAIR，实际 " + sourceType);
        }
    }
}
