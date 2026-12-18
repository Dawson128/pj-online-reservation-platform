package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SourceCursorRow;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * G4 台账写入仓储。
 *
 * <p>只被 {@code SourceClaimCoordinator} 调用，<b>不得</b>从控制器或其他模块直接使用——
 * 所有写入都必须处在协调器开启的事务与已取得的房间锁内。
 *
 * <p>本接口不开启事务、不自行加锁；锁由 {@link #lockRoom(UUID)} 显式取得，
 * 顺序由调用方保证（技术 §7.1）。
 */
public interface ResourceWriteRepository {

    /**
     * 对房间行加排他锁并返回当前快照。
     *
     * <p>{@code SELECT ... FOR UPDATE}。返回空表示房间不存在。
     * 所有来源占用命令都必须先调用它——这是统一锁序的起点。
     */
    Optional<RoomRow> lockRoom(UUID roomId);

    /** 按来源取台账记录（含终态墓碑）。 */
    Optional<ClaimRecord> findClaim(SourceType sourceType, UUID sourceId);

    /** 取来源游标，用于拒绝旧命令。 */
    Optional<SourceCursorRow> findCursor(SourceType sourceType, UUID sourceId);

    /**
     * 取同房间内与窗口相交的<b>生效整室占用</b>（{@code seat_id IS NULL}）。
     *
     * <p>调用方必须已持有该房间锁，否则读到的是可能已变化的快照。
     *
     * @param to 窗口上界；传 {@code null} 表示"从此往后不设上界"（用于建立无结束时间的维修限制）
     */
    List<ClaimRecord> findActiveWholeClaims(UUID roomId, Instant from, Instant to);

    /** 取一次命令的持久裁决，用于重放。 */
    Optional<OperationResultRow> findOperationResult(UUID operationId);

    /**
     * 按台账主键取记录。
     *
     * <p>为什么需要它：其它入口都是"按来源定位"（{@code sourceType + sourceId}），
     * 而 G4-P13 解除停用的入参是 <b>claimId</b>——管理员在界面上看到的是台账条目，
     * 不是来源单据。没有这个方法就只能先查全部再内存过滤。
     */
    Optional<ClaimRecord> findClaimById(UUID claimId);

    void insertClaim(ClaimRecord record);

    /**
     * 将记录置为 RELEASED。
     *
     * @return 受影响行数；0 表示版本已变（并发），调用方应视为冲突并回滚
     */
    int releaseClaim(UUID claimId, long expectedVersion, Instant releasedAt, String releaseReason);

    /**
     * 将记录置为 INVALIDATED（维修导致整室批准失效）。
     *
     * @return 受影响行数；0 表示版本已变
     */
    int invalidateClaim(UUID claimId, long expectedVersion);

    /** 追加台账历史。只追加，不更新。 */
    void insertHistory(UUID claimId, UUID eventId, ClaimState state, Instant effectiveAt,
                       Instant processedAt, String reason, UUID operationId, long sourceVersion);

    default void insertAuditedHistory(UUID claimId, UUID eventId, ClaimState state, Instant effectiveAt,
            Instant processedAt, String reason, UUID operationId, long sourceVersion, UUID auditEventId) {
        throw new UnsupportedOperationException("Audited history is required for PERSONAL");
    }

    /** 推进来源游标；只增不减。 */
    void upsertCursor(SourceType sourceType, UUID sourceId, UUID roomId, long maxVersion);

    /** 写入命令裁决结果。 */
    void insertOperationResult(OperationResultRow row);

    // ------------------------------------------------------------------
    // 主数据写入（G4-L09 / L10）
    // ------------------------------------------------------------------

    /** 房间编号是否已存在；用于在建房间前给出 409，而不是依赖数据库异常。 */
    boolean roomCodeExists(String code);

    /** 插入房间，版本固定为 1。 */
    void insertRoom(RoomWriteRecord record);

    /** 座位编号是否已存在（全局唯一）。 */
    boolean seatCodeExists(String code);

    /** 插入座位，版本固定为 1。 */
    void insertSeat(SeatWriteRecord record);

    /**
     * 房内变更后递增房间版本。
     *
     * @return 受影响行数；0 表示版本已变或房间不存在
     */
    int bumpRoomVersion(UUID roomId, long expectedVersion);

    /**
     * 追加资源版本历史。
     *
     * @param seatId 为 null 表示房间级变更
     */
    void insertVersionHistory(UUID roomId, UUID seatId, long version, String action,
                              String beforeState, String afterState, UUID actorId, Instant changedAt);
}
