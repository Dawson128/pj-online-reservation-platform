package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.application.OutboxQueue;
import cn.edu.campus.reservation.g4.application.OutboxQueue.ClaimedEvent;
import cn.edu.campus.reservation.g4.application.TransactionJournal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 操作记录与发件箱的 JDBC 实现，同时承担发件箱队列的领取与推进。
 *
 * <p>写入方法由协调器在业务事务内调用（{@code REQUIRED} 传播，加入既有事务）；
 * 领取方法由发送器在自己的事务内调用，用 {@code FOR UPDATE SKIP LOCKED} 避免多 worker 抢同一条。
 *
 * <p>租约用 {@code next_retry_at} 兼任：领取即把它推到"现在 + 租约"，
 * 发送成功后写 {@code delivered_at}，失败则按退避重排。进程崩溃时记录会在租约到期后重新可见，
 * 不会永久卡住——这是用现有列能做到的最小可靠方案。
 */
@Repository
@Profile("!shell")
public class JdbcTransactionJournal implements TransactionJournal, OutboxQueue {

    static final String SQL_INSERT_OPERATION = """
            INSERT INTO g4_operation (
                id, version, owner_group, source_type, source_id, room_id, scope_kind, category,
                event_id, actor_id, operation_id, status, phase, request_digest, accepted_at,
                attempt_count, next_retry_at, error_code, error_body, needs_attention,
                result_outcome, result_ref_type, result_ref_id, result_version, effective_at, status_url)
            VALUES (
                CAST(:id AS uuid), 1, 'G4', CAST(:sourceType AS varchar), CAST(:sourceId AS uuid),
                CAST(:roomId AS uuid), 'ROOM', 'RESOURCE', NULL, CAST(:actorId AS uuid),
                CAST(:operationId AS uuid), :status, 'NONE', :requestDigest,
                CAST(:acceptedAt AS timestamptz), 0, NULL, :errorCode, NULL, FALSE,
                :outcome, :refType, CAST(:refId AS uuid), :ledgerVersion,
                CAST(:effectiveAt AS timestamptz), :statusUrl)
            """;

    static final String SQL_INSERT_OUTBOX = """
            INSERT INTO g4_outbox (
                id, event_id, event_type, schema_version, producer, aggregate_type, aggregate_id,
                aggregate_version, room_id, occurred_at, actor_id, actor_kind, trace_id, operation_id,
                payload, attempt_count, next_retry_at, delivered_at, destination)
            VALUES (
                CAST(:id AS uuid), CAST(:eventId AS uuid), :eventType, 1, 'G4', :aggregateType,
                CAST(:aggregateId AS uuid), :aggregateVersion, CAST(:roomId AS uuid),
                CAST(:occurredAt AS timestamptz), CAST(:actorId AS uuid), :actorKind,
                CAST(:traceId AS uuid), CAST(:operationId AS uuid), CAST(:payload AS jsonb),
                0, now(), NULL, :destination)
            """;

    static final String SQL_CLAIM_OUTBOX = """
            SELECT o.id, o.event_id, o.event_type, o.payload, o.attempt_count, o.destination
            FROM g4_outbox o
            WHERE o.delivered_at IS NULL
              AND o.next_retry_at <= now()
            ORDER BY o.next_retry_at, o.occurred_at, o.id
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """;

    static final String SQL_TAKE_LEASE = """
            UPDATE g4_outbox
            SET attempt_count = attempt_count + 1,
                next_retry_at = CAST(:leaseUntil AS timestamptz)
            WHERE id = CAST(:id AS uuid)
            RETURNING attempt_count
            """;

    static final String SQL_MARK_DELIVERED = """
            UPDATE g4_outbox
            SET delivered_at = now(), next_retry_at = NULL
            WHERE id = CAST(:id AS uuid)
            """;

    static final String SQL_SCHEDULE_RETRY = """
            UPDATE g4_outbox
            SET next_retry_at = CAST(:nextRetryAt AS timestamptz)
            WHERE id = CAST(:id AS uuid)
            """;

    private final JdbcClient jdbc;

    public JdbcTransactionJournal(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void recordOperation(OperationRecord record) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", UUID.randomUUID());
        params.put("sourceType", record.sourceType().name());
        params.put("sourceId", record.sourceId());
        params.put("roomId", record.roomId());
        params.put("actorId", record.actorId());
        params.put("operationId", record.operationId());
        params.put("status", record.status());
        params.put("requestDigest", record.requestDigest());
        params.put("acceptedAt", utc(record.acceptedAt()));
        params.put("errorCode", record.errorCode());
        params.put("outcome", record.outcome());
        params.put("refType", record.resultRefId() == null ? null : "CLAIM");
        params.put("refId", record.resultRefId());
        params.put("ledgerVersion", record.ledgerVersion());
        params.put("effectiveAt", utc(record.acceptedAt()));
        params.put("statusUrl", "/api/m1/operations/" + record.operationId());
        jdbc.sql(SQL_INSERT_OPERATION).params(params).update();
    }

    @Override
    public void enqueue(OutboxDraft draft) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", UUID.randomUUID());
        params.put("eventId", draft.eventId());
        params.put("eventType", draft.eventType());
        params.put("aggregateType", draft.aggregateType());
        params.put("aggregateId", draft.aggregateId());
        params.put("aggregateVersion", draft.aggregateVersion());
        params.put("roomId", draft.roomId());
        params.put("occurredAt", utc(draft.occurredAt()));
        params.put("actorId", draft.actorId());
        params.put("actorKind", draft.actorKind());
        params.put("traceId", draft.traceId());
        params.put("operationId", draft.operationId());
        params.put("payload", draft.payload());
        for(String destination : "ClaimInvalidated".equals(draft.eventType()) ? java.util.List.of("G6","G2") : java.util.List.of("G6")) {
            params.put("id",UUID.randomUUID());
            params.put("destination",destination);
            jdbc.sql(SQL_INSERT_OUTBOX).params(params).update();
        }
    }

    /** 领取必须在一个短事务内完成：先锁行，再把租约推后，避免两个 worker 领到同一条。 */
    @Override
    @Transactional
    public Optional<ClaimedEvent> claimNext(int leaseSeconds) {
        Optional<Map<String, Object>> row = jdbc.sql(SQL_CLAIM_OUTBOX)
                .query((rs, n) -> {
                    Map<String, Object> values = new HashMap<>();
                    values.put("id", rs.getObject("id", UUID.class));
                    values.put("eventId", rs.getObject("event_id", UUID.class));
                    values.put("eventType", rs.getString("event_type"));
                    values.put("payload", rs.getString("payload"));
                    values.put("destination", rs.getString("destination"));
                    return values;
                })
                .optional();
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> target = row.get();
        Map<String, Object> params = new HashMap<>();
        params.put("id", target.get("id"));
        params.put("leaseUntil", utc(Instant.now().plusSeconds(leaseSeconds)));
        Integer attempts = jdbc.sql(SQL_TAKE_LEASE).params(params)
                .query(Integer.class).single();
        return Optional.of(new ClaimedEvent(
                (UUID) target.get("id"), (UUID) target.get("eventId"),
                (String) target.get("eventType"), (String) target.get("payload"),
                attempts == null ? 1 : attempts,(String)target.get("destination")));
    }

    @Override
    public void markDelivered(UUID outboxId) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", outboxId);
        jdbc.sql(SQL_MARK_DELIVERED).params(params).update();
    }

    @Override
    public void scheduleRetry(UUID outboxId, int attempts, Instant nextRetryAt) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", outboxId);
        params.put("nextRetryAt", utc(nextRetryAt));
        jdbc.sql(SQL_SCHEDULE_RETRY).params(params).update();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
