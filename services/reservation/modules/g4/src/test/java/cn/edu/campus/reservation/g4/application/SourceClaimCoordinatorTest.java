package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.ClaimOutcome;
import cn.edu.campus.reservation.g4.api.ClaimRejectionCode;
import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SourceCursorRow;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 协调器行为测试（内存假仓储）。
 *
 * <p>覆盖的是<b>裁决与写入编排</b>：幂等、旧版本、终态保护、冲突墓碑、维修失效。
 * 真实的锁竞争由另一个测试负责（真机并发脚本），两者不能互相替代——
 * 这里证明"逻辑对"，那里证明"并发下也对"。
 */
class SourceClaimCoordinatorTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SOURCE = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID OTHER_SOURCE = UUID.fromString("55555555-5555-4555-8555-555555555556");
    private static final UUID OPERATION = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID ACTOR = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final String DIGEST = "a".repeat(64);
    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");
    private static final Instant START = Instant.parse("2026-12-20T02:00:00Z");
    private static final Instant END = Instant.parse("2026-12-20T04:00:00Z");

    private FakeWriteRepository repository;
    private RecordingJournal journal;
    private SourceClaimCoordinator coordinator;

    @BeforeEach
    void setUp() {
        repository = new FakeWriteRepository();
        journal = new RecordingJournal();
        // 事件工厂需要真实 ObjectMapper：这里用 Jackson 默认实例，序列化结果与生产一致
        coordinator = new SourceClaimCoordinator(repository, journal,
                new G4EventFactory(new tools.jackson.databind.ObjectMapper()));
    }

    private static SourceClaimCommand.Create createWhole(UUID operation, long version, Instant start, Instant end) {
        return new SourceClaimCommand.Create(SourceType.WHOLE, SOURCE, ROOM, operation, DIGEST, version,
                ACTOR, NOW, start, end, "整室批准");
    }

    private static SourceClaimCommand.Release release(UUID operation, long version) {
        return new SourceClaimCommand.Release(SourceType.WHOLE, SOURCE, ROOM, operation, DIGEST, version,
                ACTOR, NOW, "撤销申请");
    }

    // ------------------------------------------------------------------
    // 建立
    // ------------------------------------------------------------------

    @Test
    void firstCreateAppliesAndRecordsHistory() {
        ClaimOutcome outcome = coordinator.execute(createWhole(OPERATION, 1, START, END));

        ClaimOutcome.Applied applied = assertInstanceOf(ClaimOutcome.Applied.class, outcome);
        assertEquals(ClaimState.ACTIVE, applied.state());
        assertFalse(applied.replayed());
        assertEquals(1, repository.history.size());
        assertTrue(repository.results.containsKey(OPERATION), "必须留下持久裁决用于重放");
    }

    @Test
    void overlappingWholeIsDeclinedWithPermanentTombstone() {
        coordinator.execute(createWhole(OPERATION, 1, START, END));

        UUID secondOperation = UUID.randomUUID();
        SourceClaimCommand.Create second = new SourceClaimCommand.Create(
                SourceType.WHOLE, OTHER_SOURCE, ROOM, secondOperation, DIGEST, 1,
                ACTOR, NOW, START, END, "另一个申请");
        ClaimOutcome outcome = coordinator.execute(second);

        ClaimOutcome.Declined declined = assertInstanceOf(ClaimOutcome.Declined.class, outcome);
        assertEquals(ClaimRejectionCode.RESOURCE_CONFLICT, declined.code());
        assertEquals(409, declined.httpStatus());

        ClaimRecord tombstone = repository.claims.get(key(SourceType.WHOLE, OTHER_SOURCE));
        assertEquals(ClaimState.REJECTED, tombstone.state(), "拒绝必须以墓碑保留，不能只返回错误");
        assertEquals("DECLINED", repository.results.get(secondOperation).outcome());

        assertEquals(2, journal.operations.size(), "两次命令各留一条操作记录");
        assertEquals("REJECTED", journal.operations.get(1).outcome(), "被拒命令也要留下操作记录");
        assertTrue(journal.events.stream().allMatch(e->e.eventType().equals("AuditRecorded")), "拒绝不应发出任何事件");
    }

    @Test
    void replayReturnsSameOutcomeWithoutWritingAgain() {
        coordinator.execute(createWhole(OPERATION, 1, START, END));
        int historyAfterFirst = repository.history.size();
        int claimsAfterFirst = repository.claims.size();

        ClaimOutcome replay = coordinator.execute(createWhole(OPERATION, 1, START, END));

        ClaimOutcome.Applied applied = assertInstanceOf(ClaimOutcome.Applied.class, replay);
        assertTrue(applied.replayed(), "同 operationId 同正文必须重放");
        assertEquals(historyAfterFirst, repository.history.size(), "重放不得追加历史");
        assertEquals(claimsAfterFirst, repository.claims.size(), "重放不得新增台账");
    }

    @Test
    void sameOperationWithDifferentBodyConflicts() {
        coordinator.execute(createWhole(OPERATION, 1, START, END));

        SourceClaimCommand.Create sameOperationOtherBody = new SourceClaimCommand.Create(
                SourceType.WHOLE, SOURCE, ROOM, OPERATION, "b".repeat(64), 1,
                ACTOR, NOW, START, END, "改过的正文");
        ClaimOutcome outcome = coordinator.execute(sameOperationOtherBody);

        ClaimOutcome.Declined declined = assertInstanceOf(ClaimOutcome.Declined.class, outcome);
        assertEquals(ClaimRejectionCode.IDEMPOTENCY_CONFLICT, declined.code());
        assertFalse(declined.replayed(), "幂等冲突是新拒绝，不是重放");
    }

    @Test
    void staleSourceVersionIsRejectedWithoutTombstone() {
        repository.cursors.put(key(SourceType.WHOLE, SOURCE),
                new SourceCursorRow(SourceType.WHOLE, SOURCE, ROOM, 5L));

        ClaimOutcome outcome = coordinator.execute(createWhole(OPERATION, 5, START, END));

        ClaimOutcome.Declined declined = assertInstanceOf(ClaimOutcome.Declined.class, outcome);
        assertEquals(ClaimRejectionCode.STALE_SOURCE_VERSION, declined.code());
        assertFalse(repository.claims.containsKey(key(SourceType.WHOLE, SOURCE)),
                "旧命令不得产生台账事实");
        assertTrue(repository.results.isEmpty(), "旧命令也不应写裁决结果");
    }

    @Test
    void terminalSourceCannotBeRevived() {
        repository.claims.put(key(SourceType.WHOLE, SOURCE), new ClaimRecord(
                UUID.randomUUID(), 2L, ROOM, null, SourceType.WHOLE, SOURCE, START, END,
                ClaimState.RELEASED, NOW, NOW, "已撤销", "撤销申请", 1L, UUID.randomUUID()));
        repository.cursors.put(key(SourceType.WHOLE, SOURCE),
                new SourceCursorRow(SourceType.WHOLE, SOURCE, ROOM, 1L));

        ClaimOutcome outcome = coordinator.execute(createWhole(OPERATION, 2, START, END));

        ClaimOutcome.Declined declined = assertInstanceOf(ClaimOutcome.Declined.class, outcome);
        assertEquals(ClaimRejectionCode.SOURCE_TERMINAL, declined.code());
    }

    // ------------------------------------------------------------------
    // 释放
    // ------------------------------------------------------------------

    @Test
    void releaseMarksClaimReleased() {
        coordinator.execute(createWhole(OPERATION, 1, START, END));

        ClaimOutcome outcome = coordinator.execute(release(UUID.randomUUID(), 2));

        ClaimOutcome.Applied applied = assertInstanceOf(ClaimOutcome.Applied.class, outcome);
        assertEquals(ClaimState.RELEASED, applied.state());
        assertEquals(2L, applied.ledgerVersion(), "台账版本递增，与来源版本无关");
    }

    @Test
    void releaseMissingClaimReturnsNotFound() {
        ClaimOutcome outcome = coordinator.execute(release(UUID.randomUUID(), 1));

        ClaimOutcome.Declined declined = assertInstanceOf(ClaimOutcome.Declined.class, outcome);
        assertEquals(ClaimRejectionCode.SOURCE_NOT_FOUND, declined.code());
        assertEquals(404, declined.httpStatus());
    }

    // ------------------------------------------------------------------
    // 维修失效整室批准
    // ------------------------------------------------------------------

    @Test
    void repairInvalidatesOverlappingWholeClaim() {
        coordinator.execute(createWhole(OPERATION, 1, START, END));

        UUID repairOperation = UUID.randomUUID();
        SourceClaimCommand.Create repair = new SourceClaimCommand.Create(
                SourceType.REPAIR, OTHER_SOURCE, ROOM, repairOperation, DIGEST, 1,
                ACTOR, NOW, START.minusSeconds(3600), null, "空调检修");
        ClaimOutcome outcome = coordinator.execute(repair);

        assertInstanceOf(ClaimOutcome.Applied.class, outcome);
        assertEquals(ClaimState.INVALIDATED,
                repository.claims.get(key(SourceType.WHOLE, SOURCE)).state(),
                "维修期间的整室批准必须被系统取消");
        assertEquals(ClaimState.ACTIVE,
                repository.claims.get(key(SourceType.REPAIR, OTHER_SOURCE)).state());

        // 一条 E01（失效的整室批准）+ 一条 E02（维修影响汇总）
        var effects=journal.events.stream().filter(e->!e.eventType().equals("AuditRecorded")).toList();
        assertEquals(3,journal.events.stream().filter(e->e.eventType().equals("AuditRecorded")).count());
        assertEquals(2, effects.size(), "维修必须同时发出失效事件与影响汇总");
        assertEquals("ClaimInvalidated", effects.get(0).eventType());
        assertEquals("MaintenanceImpactApplied", effects.get(1).eventType());
        assertTrue(effects.get(1).payload().contains("\"affectedWholeCount\":1"),
                "影响汇总里的整室数量必须与实际失效数一致");
    }

    @Test
    void missingRoomRaisesNotFound() {
        repository.roomPresent = false;

        assertThrows(RoomNotFoundException.class,
                () -> coordinator.execute(createWhole(OPERATION, 1, START, END)));
    }

    private static String key(SourceType type, UUID sourceId) {
        return type + ":" + sourceId;
    }

    /** 记录协调器写出的操作与事件，不落库；用于断言"记账与业务同批发生"。 */
    private static final class RecordingJournal implements TransactionJournal {

        private final List<OperationRecord> operations = new ArrayList<>();
        private final List<OutboxDraft> events = new ArrayList<>();

        @Override
        public void recordOperation(OperationRecord record) {
            operations.add(record);
        }

        @Override
        public void enqueue(OutboxDraft draft) {
            events.add(draft);
        }
    }

    /**
     * 内存假仓储。
     *
     * <p>刻意实现版本检查与状态检查（而不是无条件写入），否则并发相关的断言会变成自欺。
     */
    private static final class FakeWriteRepository implements ResourceWriteRepository {

        private final Map<String, ClaimRecord> claims = new HashMap<>();
        private final Map<String, SourceCursorRow> cursors = new HashMap<>();
        private final Map<UUID, OperationResultRow> results = new HashMap<>();
        private final List<String> history = new ArrayList<>();
        private boolean roomPresent = true;

        @Override
        public Optional<RoomRow> lockRoom(UUID roomId) {
            if (!roomPresent) {
                return Optional.empty();
            }
            return Optional.of(new RoomRow(roomId, 1L, "R302", "302 自习室", "三教", "东区",
                    "CLASSROOM", 40, true, null, true, NOW, NOW));
        }

        @Override
        public Optional<ClaimRecord> findClaim(SourceType sourceType, UUID sourceId) {
            return Optional.ofNullable(claims.get(key(sourceType, sourceId)));
        }

        @Override
        public Optional<SourceCursorRow> findCursor(SourceType sourceType, UUID sourceId) {
            return Optional.ofNullable(cursors.get(key(sourceType, sourceId)));
        }

        @Override
        public List<ClaimRecord> findActiveWholeClaims(UUID roomId, Instant from, Instant to) {
            return claims.values().stream()
                    .filter(claim -> claim.roomId().equals(roomId))
                    .filter(claim -> claim.state().active())
                    .filter(claim -> claim.seatId() == null)
                    .filter(claim -> claim.endAt() == null || claim.endAt().isAfter(from))
                    .filter(claim -> to == null || claim.startAt().isBefore(to))
                    .toList();
        }

        @Override
        public Optional<OperationResultRow> findOperationResult(UUID operationId) {
            return Optional.ofNullable(results.get(operationId));
        }

        @Override
        public void insertClaim(ClaimRecord record) {
            claims.put(key(record.sourceType(), record.sourceId()), record);
        }

        @Override
        public int releaseClaim(UUID claimId, long expectedVersion, Instant releasedAt, String releaseReason) {
            for (var entry : claims.entrySet()) {
                ClaimRecord current = entry.getValue();
                if (current.id().equals(claimId) && current.version() == expectedVersion
                        && current.state().active()) {
                    entry.setValue(new ClaimRecord(current.id(), current.version() + 1, current.roomId(),
                            current.seatId(), current.sourceType(), current.sourceId(), current.startAt(),
                            current.endAt(), ClaimState.RELEASED, current.effectiveAt(), releasedAt,
                            current.reason(), releaseReason, current.sourceVersion(), current.operationId()));
                    return 1;
                }
            }
            return 0;
        }

        @Override
        public int invalidateClaim(UUID claimId, long expectedVersion) {
            for (var entry : claims.entrySet()) {
                ClaimRecord current = entry.getValue();
                if (current.id().equals(claimId) && current.version() == expectedVersion
                        && current.state().active()) {
                    entry.setValue(new ClaimRecord(current.id(), current.version() + 1, current.roomId(),
                            current.seatId(), current.sourceType(), current.sourceId(), current.startAt(),
                            current.endAt(), ClaimState.INVALIDATED, current.effectiveAt(),
                            current.releasedAt(), current.reason(), current.releaseReason(),
                            current.sourceVersion(), current.operationId()));
                    return 1;
                }
            }
            return 0;
        }

        @Override
        public void insertAuditedHistory(UUID claimId,UUID eventId,ClaimState state,Instant effectiveAt,
                Instant processedAt,String reason,UUID operationId,long sourceVersion,UUID auditEventId){
            org.junit.jupiter.api.Assertions.assertNotNull(auditEventId);
            org.junit.jupiter.api.Assertions.assertEquals(eventId,auditEventId);
            insertHistory(claimId,eventId,state,effectiveAt,processedAt,reason,operationId,sourceVersion);
        }

        @Override
        public void insertHistory(UUID claimId, UUID eventId, ClaimState state, Instant effectiveAt,
                                  Instant processedAt, String reason, UUID operationId, long sourceVersion) {
            history.add(claimId + ":" + state);
        }

        @Override
        public void upsertCursor(SourceType sourceType, UUID sourceId, UUID roomId, long maxVersion) {
            String key = key(sourceType, sourceId);
            long current = cursors.containsKey(key) ? cursors.get(key).maxVersion() : 0L;
            cursors.put(key, new SourceCursorRow(sourceType, sourceId, roomId, Math.max(current, maxVersion)));
        }

        @Override
        public void insertOperationResult(OperationResultRow row) {
            results.put(row.operationId(), row);
        }

        // 主数据写入与本测试无关，留空实现以满足接口；真正覆盖在 ResourceMasterCoordinatorTest
        @Override
        public boolean roomCodeExists(String code) {
            return false;
        }

        @Override
        public void insertRoom(cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomWriteRecord record) {
            throw new UnsupportedOperationException("本测试不涉及主数据");
        }

        @Override
        public boolean seatCodeExists(String code) {
            return false;
        }

        @Override
        public void insertSeat(cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatWriteRecord record) {
            throw new UnsupportedOperationException("本测试不涉及主数据");
        }

        @Override
        public int bumpRoomVersion(UUID roomId, long expectedVersion) {
            return 0;
        }

        @Override
        public void insertVersionHistory(UUID roomId, UUID seatId, long version, String action,
                                         String beforeState, String afterState, UUID actorId, Instant changedAt) {
            throw new UnsupportedOperationException("本测试不涉及主数据");
        }

        @Override
        public Optional<ClaimRecord> findClaimById(UUID claimId) {
            throw new UnsupportedOperationException("本测试不涉及按台账主键查询");
        }

    }
}
