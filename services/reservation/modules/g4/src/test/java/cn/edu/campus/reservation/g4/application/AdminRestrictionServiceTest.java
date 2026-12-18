package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 解除管理员停用（G4-P13）的行为测试。
 *
 * <p>重点在三类拒绝的<b>区别</b>：不存在/越权 404、非 ADMIN 来源 403、版本不符 409。
 * 把它们混成一个错误码，管理员就无法判断"我是不是该刷新页面"。
 */
class AdminRestrictionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");
    private static final UUID ROOM = uuid(10);
    private static final UUID SEAT = uuid(11);
    private static final UUID CLAIM = uuid(20);
    private static final UUID SOURCE = uuid(30);
    private static final UUID ME = uuid(90);
    private static final UUID DEPT = uuid(50);
    private static final UUID OTHER_DEPT = uuid(51);

    private FakeWriteRepository writes;
    private FakeQueryRepository queries;
    private FakeJournal journal;
    private AdminRestrictionService service;

    @BeforeEach
    void setUp() {
        writes = new FakeWriteRepository();
        queries = new FakeQueryRepository(writes);
        journal = new FakeJournal();
        service = new AdminRestrictionService(writes, queries, journal,
                Clock.fixed(NOW, ZoneOffset.UTC),new G4EventFactory(new tools.jackson.databind.ObjectMapper()));

        queries.room = new RoomRow(ROOM, 1L, "R302", "302 自习室", "三教", "东区",
                "CLASSROOM", 40, false, DEPT, true, NOW, NOW);
        writes.room = queries.room;
    }

    @Test
    @DisplayName("释放 ADMIN 限制：状态转 RELEASED、版本递增、追加历史并写操作记录")
    void releasesAdminRestriction() {
        writes.claims.put(CLAIM, claim(SourceType.ADMIN, ClaimState.ACTIVE, 1L));

        TracedClaim result = service.release(manager(DEPT), CLAIM, 1L, "检修完成");

        assertEquals(ClaimState.RELEASED, result.claim().state());
        assertEquals(2L, result.claim().version());
        assertNotNull(result.claim().releasedAt());
        assertEquals("检修完成", result.claim().releaseReason());

        assertEquals(1, result.history().size(), "释放必须留下一条历史");
        assertEquals(ClaimState.RELEASED, result.history().get(0).state());
        assertEquals(1, journal.operations.size(), "操作记录供异常中心追溯");
        assertEquals("APPLIED", journal.operations.get(0).outcome());
    }

    @Test
    @DisplayName("非 ADMIN 来源返回 403 语义异常，不能从管理端绕过维修流程")
    void rejectsNonAdminSource() {
        writes.claims.put(CLAIM, claim(SourceType.REPAIR, ClaimState.ACTIVE, 1L));

        RestrictionNotReleasableException failure = assertThrows(RestrictionNotReleasableException.class,
                () -> service.release(manager(DEPT), CLAIM, 1L, "想直接解除"));

        assertEquals(SourceType.REPAIR, failure.sourceType());
        assertEquals(ClaimState.ACTIVE, writes.claims.get(CLAIM).state(), "拒绝时不能改台账");
        assertTrue(journal.operations.isEmpty());
    }

    @Test
    @DisplayName("台账不存在返回 404 语义异常")
    void unknownClaimIsNotFound() {
        assertThrows(ClaimNotFoundException.class,
                () -> service.release(manager(DEPT), CLAIM, 1L, "x"));
    }

    @Test
    @DisplayName("房间不在可管理范围时按不存在处理")
    void outOfScopeRoomIsNotFound() {
        writes.claims.put(CLAIM, claim(SourceType.ADMIN, ClaimState.ACTIVE, 1L));

        assertThrows(ClaimNotFoundException.class,
                () -> service.release(manager(OTHER_DEPT), CLAIM, 1L, "x"));
    }

    @Test
    @DisplayName("版本不符返回 409 语义异常")
    void staleVersionIsConflict() {
        writes.claims.put(CLAIM, claim(SourceType.ADMIN, ClaimState.ACTIVE, 3L));

        assertThrows(StaleResourceVersionException.class,
                () -> service.release(manager(DEPT), CLAIM, 1L, "x"));
        assertEquals(ClaimState.ACTIVE, writes.claims.get(CLAIM).state());
    }

    @Test
    @DisplayName("已终态再调用返回当前状态，不重复写历史与操作记录")
    void alreadyReleasedIsIdempotent() {
        writes.claims.put(CLAIM, claim(SourceType.ADMIN, ClaimState.RELEASED, 2L));
        writes.histories.computeIfAbsent(CLAIM, key -> new ArrayList<>())
                .add(history(ClaimState.RELEASED));

        TracedClaim result = service.release(manager(DEPT), CLAIM, 1L, "重复点击");

        assertEquals(ClaimState.RELEASED, result.claim().state());
        assertEquals(2L, result.claim().version(), "不应再递增版本");
        assertEquals(1, result.history().size(), "不应再追加历史");
        assertTrue(journal.operations.isEmpty(), "重复调用不应产生第二条操作记录");
    }

    @Test
    @DisplayName("没有 room:manage 时直接拒绝，且不读台账")
    void withoutManagePermissionIsDenied() {
        writes.claims.put(CLAIM, claim(SourceType.ADMIN, ClaimState.ACTIVE, 1L));

        assertThrows(AccessDeniedException.class,
                () -> service.release(principalWith(List.of("room:read")), CLAIM, 1L, "x"));
        assertEquals(0, writes.findClaimCalls, "权限不足时不该查库");
    }

    // ------------------------------------------------------------------

    private static UUID uuid(int suffix) {
        return UUID.fromString("00000000-0000-4000-8000-" + String.format("%012d", suffix));
    }

    private static ClaimRecord claim(SourceType type, ClaimState state, long version) {
        return new ClaimRecord(CLAIM, version, ROOM, SEAT, type, SOURCE,
                NOW, NOW.plusSeconds(7200), state, NOW, null, "管理员停用", null, 1L, uuid(40));
    }

    private static HistoryRow history(ClaimState state) {
        return new HistoryRow(uuid(60), state, NOW, NOW, "历史", uuid(40), null, 1L);
    }

    private static CampusPrincipal manager(UUID departmentId) {
        return principalWith(Map.of("kind", "DEPARTMENT", "departmentId", departmentId.toString()));
    }

    private static CampusPrincipal principalWith(List<String> actions) {
        List<CampusPrincipal.Grant> grants = actions.stream()
                .map(action -> new CampusPrincipal.Grant(action,
                        Map.of("kind", "DEPARTMENT", "departmentId", DEPT.toString())))
                .toList();
        return new CampusPrincipal(ME, "管理员", DEPT, "1", "1", grants, false, "2030-01-01T00:00:00Z");
    }

    private static CampusPrincipal principalWith(Map<String, Object> scope) {
        return new CampusPrincipal(ME, "管理员", DEPT, "1", "1",
                List.of(new CampusPrincipal.Grant("room:manage", scope)), false, "2030-01-01T00:00:00Z");
    }

    // ------------------------------------------------------------------

    private static final class FakeJournal implements TransactionJournal {

        final List<OperationRecord> operations = new ArrayList<>();

        @Override
        public void recordOperation(OperationRecord record) {
            operations.add(record);
        }

        @Override
        public void enqueue(OutboxDraft draft) {
            assertEquals("AuditRecorded",draft.eventType());
            assertTrue(draft.payload().contains("claim.state"));
        }
    }

    private static final class FakeWriteRepository implements ResourceWriteRepository {

        final Map<UUID, ClaimRecord> claims = new LinkedHashMap<>();
        final Map<UUID, List<HistoryRow>> histories = new LinkedHashMap<>();
        int findClaimCalls;
        RoomRow room;

        @Override
        public Optional<ClaimRecord> findClaimById(UUID claimId) {
            findClaimCalls++;
            return Optional.ofNullable(claims.get(claimId));
        }

        @Override
        public int releaseClaim(UUID claimId, long expectedVersion, Instant releasedAt, String releaseReason) {
            ClaimRecord current = claims.get(claimId);
            if (current == null || current.version() != expectedVersion || current.state() != ClaimState.ACTIVE) {
                return 0;
            }
            claims.put(claimId, new ClaimRecord(current.id(), current.version() + 1, current.roomId(),
                    current.seatId(), current.sourceType(), current.sourceId(), current.startAt(),
                    current.endAt(), ClaimState.RELEASED, current.effectiveAt(), releasedAt,
                    current.reason(), releaseReason, current.sourceVersion(), current.operationId()));
            return 1;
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
            histories.computeIfAbsent(claimId, key -> new ArrayList<>())
                    .add(new HistoryRow(eventId, state, effectiveAt, processedAt, reason,
                            operationId, null, sourceVersion));
        }

        @Override
        public void insertClaim(ClaimRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int invalidateClaim(UUID claimId, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.OperationResultRow> findOperationResult(UUID operationId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ClaimRecord> findActiveWholeClaims(UUID roomId, Instant from, Instant to) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.RoomRow> lockRoom(UUID roomId) {
            return Optional.ofNullable(room);
        }

        @Override
        public Optional<ClaimRecord> findClaim(SourceType sourceType, UUID sourceId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.SourceCursorRow> findCursor(SourceType sourceType, UUID sourceId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void upsertCursor(SourceType sourceType, UUID sourceId, UUID roomId, long maxVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertOperationResult(ResourceRows.OperationResultRow row) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean roomCodeExists(String code) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertRoom(ResourceRows.RoomWriteRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean seatCodeExists(String code) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertSeat(ResourceRows.SeatWriteRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int bumpRoomVersion(UUID roomId, long expectedVersion) {
            if (room.version()!=expectedVersion) return 0;
            room=new RoomRow(room.id(),room.version()+1,room.code(),room.name(),room.location(),room.area(),
                    room.roomType(),room.capacity(),room.schoolWide(),room.departmentId(),room.enabled(),room.createdAt(),NOW);
            return 1;
        }

        @Override
        public void insertVersionHistory(UUID roomId, UUID seatId, long version, String action,
                                         String beforeState, String afterState, UUID actorId, Instant changedAt) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeQueryRepository implements ResourceQueryRepository {

        private final FakeWriteRepository writes;
        RoomRow room;

        FakeQueryRepository(FakeWriteRepository writes) {
            this.writes = writes;
        }

        @Override
        public Optional<RoomRow> findRoom(UUID roomId) {
            return room != null && room.id().equals(roomId) ? Optional.of(room) : Optional.empty();
        }

        @Override
        public Optional<ClaimDetail> findClaimDetail(UUID claimId) {
            ClaimRecord record = writes.claims.get(claimId);
            if (record == null) {
                return Optional.empty();
            }
            return Optional.of(new ClaimDetail(record.id(), record.version(), record.roomId(),
                    record.seatId(), record.sourceType(), record.sourceId(), record.startAt(),
                    record.endAt(), record.state(), record.effectiveAt(), record.releasedAt(),
                    record.reason(), record.releaseReason(), record.sourceVersion(),
                    record.operationId(), NOW, NOW));
        }

        @Override
        public Map<UUID, List<HistoryRow>> readRecentHistory(List<UUID> claimIds, int limitPerClaim) {
            Map<UUID, List<HistoryRow>> result = new LinkedHashMap<>();
            for (UUID id : claimIds) {
                result.put(id, writes.histories.getOrDefault(id, List.of()));
            }
            return result;
        }

        @Override
        public PageSlice<ClaimDetail> searchClaims(UUID roomId, Instant start, Instant end, UUID seatId,
                                                   SourceType sourceType, ClaimState state,
                                                   cn.edu.campus.reservation.g4.api.PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<HistoryRow> readHistory(UUID claimId,
                                                 cn.edu.campus.reservation.g4.api.PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<RoomRow> searchRooms(ResourceScope scope,
                                              cn.edu.campus.reservation.g4.api.AvailabilityQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ResourceRows.SeatRow> findSeats(UUID roomId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<ResourceRows.SeatRow> searchSeats(ResourceScope scope,
                                                           cn.edu.campus.reservation.g4.api.AvailabilityQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<RoomRow> searchAdminRooms(ResourceScope scope, String keyword, Boolean enabled,
                                                   UUID departmentId, String roomType,
                                                   cn.edu.campus.reservation.g4.api.PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.OpeningData> loadOpening(UUID roomId, java.time.LocalDate fromDate,
                                                              java.time.LocalDate toDate) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ResourceRows.ClaimRow> findActiveClaims(UUID roomId, Instant from, Instant to) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ClaimRecord> findAllActiveClaims(UUID roomId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.SeatRow> findSeat(UUID seatId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<ResourceRows.SeatDetailRow> searchAdminSeats(UUID roomId, Boolean enabled,
                                                                      String seatCode, String socketType,
                                                                      cn.edu.campus.reservation.g4.api.PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.SeatDetailRow> findSeatDetail(UUID seatId) {
            throw new UnsupportedOperationException();
        }
    }
}
