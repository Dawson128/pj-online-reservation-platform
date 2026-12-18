package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SourceCursorRow;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link ResourceWriteRepository} 的 JDBC 实现。
 *
 * <p>三个必须守住的东西：
 * <ol>
 *   <li><b>锁由 {@link #lockRoom(UUID)} 显式取得</b>，SQL 里写 {@code FOR UPDATE}。
 *       调用方必须处在事务中，否则语句结束即释放锁，串行化形同虚设。</li>
 *   <li><b>更新一律带版本条件</b>（{@code AND version = :expectedVersion}），
 *       返回 0 行即表示并发改动，交给上层回滚，不用"读-改-写"掩盖竞态。</li>
 *   <li><b>可空参数全部 CAST</b>：JDBC 无法为 {@code null} 推断类型。</li>
 * </ol>
 *
 * <p>与查询仓储分开：写路径只被协调器调用，读路径不参与任何锁。
 */
@Repository
@Profile("!shell")
public class JdbcResourceWriteRepository implements ResourceWriteRepository {

    static final String SQL_LOCK_ROOM = """
            SELECT r.id, r.version, r.code, r.name, r.location, r.area, r.room_type,
                   r.capacity, r.school_wide, r.dept_id, r.enabled, r.created_at, r.updated_at
            FROM room r
            WHERE r.id = CAST(:roomId AS uuid)
            FOR UPDATE
            """;

    static final String SQL_FIND_CLAIM = """
            SELECT c.id, c.version, c.room_id, c.seat_id, c.source_type, c.source_id,
                   c.start_at, c.end_at, c.state, c.effective_at, c.released_at,
                   c.reason, c.release_reason, c.source_version, c.operation_id
            FROM resource_claim c
            WHERE c.source_type = CAST(:sourceType AS varchar)
              AND c.source_id = CAST(:sourceId AS uuid)
            """;

    static final String SQL_FIND_CLAIM_BY_ID = """
            SELECT c.id, c.version, c.room_id, c.seat_id, c.source_type, c.source_id,
                   c.start_at, c.end_at, c.state, c.effective_at, c.released_at,
                   c.reason, c.release_reason, c.source_version, c.operation_id
            FROM resource_claim c
            WHERE c.id = CAST(:claimId AS uuid)
            """;

    static final String SQL_FIND_CURSOR = """
            SELECT s.source_type, s.source_id, s.room_id, s.max_version
            FROM source_cursor s
            WHERE s.source_type = CAST(:sourceType AS varchar)
              AND s.source_id = CAST(:sourceId AS uuid)
            """;

    static final String SQL_FIND_ACTIVE_WHOLE = """
            SELECT c.id, c.version, c.room_id, c.seat_id, c.source_type, c.source_id,
                   c.start_at, c.end_at, c.state, c.effective_at, c.released_at,
                   c.reason, c.release_reason, c.source_version, c.operation_id
            FROM resource_claim c
            WHERE c.room_id = CAST(:roomId AS uuid)
              AND c.state = 'ACTIVE'
              AND c.seat_id IS NULL AND c.source_type IN ('WHOLE', 'REPAIR')
              AND (c.end_at IS NULL OR c.end_at > CAST(:windowStart AS timestamptz))
              AND (CAST(:windowEnd AS timestamptz) IS NULL
                   OR c.start_at < CAST(:windowEnd AS timestamptz))
            ORDER BY c.start_at, c.id
            """;

    static final String SQL_FIND_OPERATION_RESULT = """
            SELECT r.operation_id, r.source_type, r.source_id, r.room_id, r.request_digest,
                   r.outcome, r.result_state, r.result_version, r.effective_at,
                   r.http_status, r.rejection_code, r.rejection_body
            FROM claim_operation_result r
            WHERE r.operation_id = CAST(:operationId AS uuid)
            """;

    static final String SQL_INSERT_CLAIM = """
            INSERT INTO resource_claim (
                id, version, room_id, seat_id, source_type, source_id,
                start_at, end_at, state, effective_at, released_at,
                reason, release_reason, source_version, operation_id)
            VALUES (
                CAST(:id AS uuid), :version, CAST(:roomId AS uuid), CAST(:seatId AS uuid),
                CAST(:sourceType AS varchar), CAST(:sourceId AS uuid),
                CAST(:startAt AS timestamptz), CAST(:endAt AS timestamptz),
                CAST(:state AS varchar), CAST(:effectiveAt AS timestamptz),
                CAST(:releasedAt AS timestamptz), :reason, :releaseReason,
                :sourceVersion, CAST(:operationId AS uuid))
            """;

    static final String SQL_RELEASE_CLAIM = """
            UPDATE resource_claim
            SET state = 'RELEASED',
                released_at = CAST(:releasedAt AS timestamptz),
                release_reason = :releaseReason,
                version = version + 1,
                updated_at = now()
            WHERE id = CAST(:claimId AS uuid)
              AND version = :expectedVersion
              AND state = 'ACTIVE'
            """;

    static final String SQL_INVALIDATE_CLAIM = """
            UPDATE resource_claim
            SET state = 'INVALIDATED',
                version = version + 1,
                updated_at = now()
            WHERE id = CAST(:claimId AS uuid)
              AND version = :expectedVersion
              AND state = 'ACTIVE'
            """;

    static final String SQL_INSERT_HISTORY = """
            INSERT INTO claim_history (
                id, claim_id, event_id, state, effective_at, processed_at,
                reason, operation_id, audit_event_id, source_version)
            VALUES (
                CAST(:id AS uuid), CAST(:claimId AS uuid), CAST(:eventId AS uuid),
                CAST(:state AS varchar), CAST(:effectiveAt AS timestamptz),
                CAST(:processedAt AS timestamptz), :reason,
                CAST(:operationId AS uuid), CAST(:auditEventId AS uuid), :sourceVersion)
            """;

    static final String SQL_UPSERT_CURSOR = """
            INSERT INTO source_cursor (source_type, source_id, room_id, max_version)
            VALUES (CAST(:sourceType AS varchar), CAST(:sourceId AS uuid),
                    CAST(:roomId AS uuid), :maxVersion)
            ON CONFLICT (source_type, source_id)
            DO UPDATE SET max_version = GREATEST(source_cursor.max_version, EXCLUDED.max_version),
                          updated_at = now()
            """;

    static final String SQL_INSERT_OPERATION_RESULT = """
            INSERT INTO claim_operation_result (
                operation_id, source_type, source_id, room_id, request_digest,
                outcome, result_state, result_version, effective_at,
                http_status, rejection_code, rejection_body)
            VALUES (
                CAST(:operationId AS uuid), CAST(:sourceType AS varchar), CAST(:sourceId AS uuid),
                CAST(:roomId AS uuid), :requestDigest, :outcome,
                CAST(:resultState AS varchar), :resultVersion, CAST(:effectiveAt AS timestamptz),
                :httpStatus, :rejectionCode, CAST(:rejectionBody AS jsonb))
            """;

    static final String SQL_ROOM_CODE_EXISTS = """
            SELECT EXISTS (SELECT 1 FROM room r WHERE r.code = CAST(:code AS varchar))
            """;

    static final String SQL_INSERT_ROOM = """
            INSERT INTO room (id, version, code, name, location, area, room_type,
                              capacity, school_wide, dept_id, enabled)
            VALUES (CAST(:id AS uuid), 1, :code, :name, :location, :area, :roomType,
                    :capacity, :schoolWide, CAST(:deptId AS uuid), :enabled)
            """;

    static final String SQL_SEAT_CODE_EXISTS = """
            SELECT EXISTS (SELECT 1 FROM seat s WHERE s.code = CAST(:code AS varchar))
            """;

    static final String SQL_INSERT_SEAT = """
            INSERT INTO seat (id, version, room_id, code, socket_type, enabled)
            VALUES (CAST(:id AS uuid), 1, CAST(:roomId AS uuid), :code,
                    CAST(:socketType AS varchar), :enabled)
            """;

    static final String SQL_BUMP_ROOM_VERSION = """
            UPDATE room
            SET version = version + 1, updated_at = now()
            WHERE id = CAST(:roomId AS uuid)
              AND version = :expectedVersion
            RETURNING version
            """;

    static final String SQL_INSERT_VERSION_HISTORY = """
            INSERT INTO resource_version_history
                (id, room_id, seat_id, version, changed_at, actor_id, action, before_state, after_state)
            VALUES (CAST(:id AS uuid), CAST(:roomId AS uuid), CAST(:seatId AS uuid),
                    :version, CAST(:changedAt AS timestamptz), CAST(:actorId AS uuid),
                    :action, CAST(:beforeState AS jsonb), CAST(:afterState AS jsonb))
            """;

    private static final RowMapper<RoomRow> ROOM_MAPPER = (rs, rowNum) -> new RoomRow(            rs.getObject("id", UUID.class),
            rs.getLong("version"),
            rs.getString("code"),
            rs.getString("name"),
            rs.getString("location"),
            rs.getString("area"),
            rs.getString("room_type"),
            rs.getInt("capacity"),
            rs.getBoolean("school_wide"),
            rs.getObject("dept_id", UUID.class),
            rs.getBoolean("enabled"),
            toInstant(rs.getObject("created_at", OffsetDateTime.class)),
            toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<ClaimRecord> CLAIM_MAPPER = (rs, rowNum) -> new ClaimRecord(
            rs.getObject("id", UUID.class),
            rs.getLong("version"),
            rs.getObject("room_id", UUID.class),
            rs.getObject("seat_id", UUID.class),
            SourceType.valueOf(rs.getString("source_type")),
            rs.getObject("source_id", UUID.class),
            toInstant(rs.getObject("start_at", OffsetDateTime.class)),
            toInstant(rs.getObject("end_at", OffsetDateTime.class)),
            ClaimState.valueOf(rs.getString("state")),
            toInstant(rs.getObject("effective_at", OffsetDateTime.class)),
            toInstant(rs.getObject("released_at", OffsetDateTime.class)),
            rs.getString("reason"),
            rs.getString("release_reason"),
            rs.getLong("source_version"),
            rs.getObject("operation_id", UUID.class));

    private static final RowMapper<SourceCursorRow> CURSOR_MAPPER = (rs, rowNum) -> new SourceCursorRow(
            SourceType.valueOf(rs.getString("source_type")),
            rs.getObject("source_id", UUID.class),
            rs.getObject("room_id", UUID.class),
            rs.getLong("max_version"));

    private static final RowMapper<OperationResultRow> RESULT_MAPPER = (rs, rowNum) -> new OperationResultRow(
            rs.getObject("operation_id", UUID.class),
            SourceType.valueOf(rs.getString("source_type")),
            rs.getObject("source_id", UUID.class),
            rs.getObject("room_id", UUID.class),
            rs.getString("request_digest"),
            rs.getString("outcome"),
            rs.getString("result_state") == null ? null : ClaimState.valueOf(rs.getString("result_state")),
            rs.getObject("result_version") == null ? null : rs.getLong("result_version"),
            toInstant(rs.getObject("effective_at", OffsetDateTime.class)),
            rs.getObject("http_status") == null ? null : rs.getInt("http_status"),
            rs.getString("rejection_code"),
            rs.getString("rejection_body"));

    private final JdbcClient jdbc;

    public JdbcResourceWriteRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<RoomRow> lockRoom(UUID roomId) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        return jdbc.sql(SQL_LOCK_ROOM).params(params).query(ROOM_MAPPER).optional();
    }

    @Override
    public Optional<ClaimRecord> findClaim(SourceType sourceType, UUID sourceId) {
        Map<String, Object> params = new HashMap<>();
        params.put("sourceType", sourceType.name());
        params.put("sourceId", sourceId);
        return jdbc.sql(SQL_FIND_CLAIM).params(params).query(CLAIM_MAPPER).optional();
    }

    @Override
    public Optional<ClaimRecord> findClaimById(UUID claimId) {
        Map<String, Object> params = new HashMap<>();
        params.put("claimId", claimId);
        return jdbc.sql(SQL_FIND_CLAIM_BY_ID).params(params).query(CLAIM_MAPPER).optional();
    }

    @Override
    public Optional<SourceCursorRow> findCursor(SourceType sourceType, UUID sourceId) {
        Map<String, Object> params = new HashMap<>();
        params.put("sourceType", sourceType.name());
        params.put("sourceId", sourceId);
        return jdbc.sql(SQL_FIND_CURSOR).params(params).query(CURSOR_MAPPER).optional();
    }

    @Override
    public List<ClaimRecord> findActiveWholeClaims(UUID roomId, Instant from, Instant to) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        params.put("windowStart", OffsetDateTime.ofInstant(from, java.time.ZoneOffset.UTC));
        params.put("windowEnd", to == null ? null : OffsetDateTime.ofInstant(to, java.time.ZoneOffset.UTC));
        return jdbc.sql(SQL_FIND_ACTIVE_WHOLE).params(params).query(CLAIM_MAPPER).list();
    }

    @Override
    public Optional<OperationResultRow> findOperationResult(UUID operationId) {
        Map<String, Object> params = new HashMap<>();
        params.put("operationId", operationId);
        return jdbc.sql(SQL_FIND_OPERATION_RESULT).params(params).query(RESULT_MAPPER).optional();
    }

    @Override
    public void insertClaim(ClaimRecord record) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", record.id());
        params.put("version", record.version());
        params.put("roomId", record.roomId());
        params.put("seatId", record.seatId());
        params.put("sourceType", record.sourceType().name());
        params.put("sourceId", record.sourceId());
        params.put("startAt", OffsetDateTime.ofInstant(record.startAt(), java.time.ZoneOffset.UTC));
        params.put("endAt", record.endAt() == null ? null
                : OffsetDateTime.ofInstant(record.endAt(), java.time.ZoneOffset.UTC));
        params.put("state", record.state().name());
        params.put("effectiveAt", OffsetDateTime.ofInstant(record.effectiveAt(), java.time.ZoneOffset.UTC));
        params.put("releasedAt", record.releasedAt() == null ? null
                : OffsetDateTime.ofInstant(record.releasedAt(), java.time.ZoneOffset.UTC));
        params.put("reason", record.reason());
        params.put("releaseReason", record.releaseReason());
        params.put("sourceVersion", record.sourceVersion());
        params.put("operationId", record.operationId());
        jdbc.sql(SQL_INSERT_CLAIM).params(params).update();
    }

    @Override
    public int releaseClaim(UUID claimId, long expectedVersion, Instant releasedAt, String releaseReason) {
        Map<String, Object> params = new HashMap<>();
        params.put("claimId", claimId);
        params.put("expectedVersion", expectedVersion);
        params.put("releasedAt", OffsetDateTime.ofInstant(releasedAt, java.time.ZoneOffset.UTC));
        params.put("releaseReason", releaseReason);
        return jdbc.sql(SQL_RELEASE_CLAIM).params(params).update();
    }

    @Override
    public int invalidateClaim(UUID claimId, long expectedVersion) {
        Map<String, Object> params = new HashMap<>();
        params.put("claimId", claimId);
        params.put("expectedVersion", expectedVersion);
        return jdbc.sql(SQL_INVALIDATE_CLAIM).params(params).update();
    }

    @Override
    public void insertHistory(UUID claimId, UUID eventId, ClaimState state, Instant effectiveAt,
                              Instant processedAt, String reason, UUID operationId, long sourceVersion) {
        insertAuditedHistory(claimId,eventId,state,effectiveAt,processedAt,reason,operationId,sourceVersion,null);
    }

    @Override
    public void insertAuditedHistory(UUID claimId, UUID eventId, ClaimState state, Instant effectiveAt,
            Instant processedAt, String reason, UUID operationId, long sourceVersion, UUID auditEventId) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", UUID.randomUUID());
        params.put("claimId", claimId);
        params.put("eventId", eventId);
        params.put("auditEventId",auditEventId);
        params.put("state", state.name());
        params.put("effectiveAt", OffsetDateTime.ofInstant(effectiveAt, java.time.ZoneOffset.UTC));
        params.put("processedAt", OffsetDateTime.ofInstant(processedAt, java.time.ZoneOffset.UTC));
        params.put("reason", reason);
        params.put("operationId", operationId);
        params.put("sourceVersion", sourceVersion);
        jdbc.sql(SQL_INSERT_HISTORY).params(params).update();
    }

    @Override
    public void upsertCursor(SourceType sourceType, UUID sourceId, UUID roomId, long maxVersion) {
        Map<String, Object> params = new HashMap<>();
        params.put("sourceType", sourceType.name());
        params.put("sourceId", sourceId);
        params.put("roomId", roomId);
        params.put("maxVersion", maxVersion);
        jdbc.sql(SQL_UPSERT_CURSOR).params(params).update();
    }

    @Override
    public void insertOperationResult(OperationResultRow row) {
        Map<String, Object> params = new HashMap<>();
        params.put("operationId", row.operationId());
        params.put("sourceType", row.sourceType().name());
        params.put("sourceId", row.sourceId());
        params.put("roomId", row.roomId());
        params.put("requestDigest", row.requestDigest());
        params.put("outcome", row.outcome());
        params.put("resultState", row.resultState() == null ? null : row.resultState().name());
        params.put("resultVersion", row.resultVersion());
        params.put("effectiveAt", row.effectiveAt() == null ? null
                : OffsetDateTime.ofInstant(row.effectiveAt(), java.time.ZoneOffset.UTC));
        params.put("httpStatus", row.httpStatus());
        params.put("rejectionCode", row.rejectionCode());
        params.put("rejectionBody", row.rejectionBody());
        jdbc.sql(SQL_INSERT_OPERATION_RESULT).params(params).update();
    }

    @Override
    public boolean roomCodeExists(String code) {
        Map<String, Object> params = new HashMap<>();
        params.put("code", code);
        Boolean exists = jdbc.sql(SQL_ROOM_CODE_EXISTS).params(params).query(Boolean.class).single();
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public void insertRoom(RoomWriteRecord record) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", record.id());
        params.put("code", record.code());
        params.put("name", record.name());
        params.put("location", record.location());
        params.put("area", record.area());
        params.put("roomType", record.roomType());
        params.put("capacity", record.capacity());
        params.put("schoolWide", record.schoolWide());
        params.put("deptId", record.departmentId());
        params.put("enabled", record.enabled());
        jdbc.sql(SQL_INSERT_ROOM).params(params).update();
    }

    @Override
    public boolean seatCodeExists(String code) {
        Map<String, Object> params = new HashMap<>();
        params.put("code", code);
        Boolean exists = jdbc.sql(SQL_SEAT_CODE_EXISTS).params(params).query(Boolean.class).single();
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public void insertSeat(SeatWriteRecord record) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", record.id());
        params.put("roomId", record.roomId());
        params.put("code", record.code());
        params.put("socketType", record.socketType().name());
        params.put("enabled", record.enabled());
        jdbc.sql(SQL_INSERT_SEAT).params(params).update();
    }

    @Override
    public int bumpRoomVersion(UUID roomId, long expectedVersion) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        params.put("expectedVersion", expectedVersion);
        return jdbc.sql(SQL_BUMP_ROOM_VERSION).params(params).query(Long.class).list().size();
    }

    @Override
    public void insertVersionHistory(UUID roomId, UUID seatId, long version, String action,
                                     String beforeState, String afterState, UUID actorId, Instant changedAt) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", UUID.randomUUID());
        params.put("roomId", roomId);
        params.put("seatId", seatId);
        params.put("version", version);
        params.put("changedAt", OffsetDateTime.ofInstant(changedAt, java.time.ZoneOffset.UTC));
        params.put("actorId", actorId);
        params.put("action", action);
        params.put("beforeState", beforeState == null ? "{}" : beforeState);
        params.put("afterState", afterState == null ? "{}" : afterState);
        jdbc.sql(SQL_INSERT_VERSION_HISTORY).params(params).update();
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
