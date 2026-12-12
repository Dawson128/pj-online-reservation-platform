package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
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
 * 台账追溯（G4-P14 / P15）的行为测试。
 *
 * <p>重点在两件事：① {@code sourceType} 必须限定为四种资源来源，传审计来源直接 400
 * 而不是返回空页；② 追溯<b>包含终态</b>，否则"历史上被谁占过"答不全。
 */
class ClaimTraceServiceTest {

    private static final Instant START = Instant.parse("2026-12-20T00:00:00Z");
    private static final Instant END = Instant.parse("2026-12-21T00:00:00Z");
    private static final UUID ROOM = uuid(10);
    private static final UUID CLAIM = uuid(20);
    private static final UUID ME = uuid(90);
    private static final UUID DEPT = uuid(50);
    private static final UUID OTHER_DEPT = uuid(51);

    private FakeQueryRepository queries;
    private ClaimTraceService service;

    @BeforeEach
    void setUp() {
        queries = new FakeQueryRepository();
        service = new ClaimTraceService(queries);
        queries.room = new RoomRow(ROOM, 1L, "R302", "302 自习室", "三教", "东区",
                "CLASSROOM", 40, false, DEPT, true, START, START);
    }

    @Test
    @DisplayName("追溯包含终态记录，并带上每条的历史")
    void includesTerminalClaimsWithHistory() {
        queries.claims.add(detail(ClaimState.RELEASED));
        queries.histories.computeIfAbsent(CLAIM, key -> new ArrayList<>())
                .add(history(ClaimState.ACTIVE));
        queries.histories.get(CLAIM).add(history(ClaimState.RELEASED));

        PageResult<TracedClaim> result = service.searchClaims(
                tracer(), ROOM, START, END, null, null, null, PageRequest.firstPage());

        assertEquals(1, result.items().size());
        assertEquals(ClaimState.RELEASED, result.items().get(0).claim().state());
        assertEquals(2, result.items().get(0).history().size(), "历史顺序应与写入顺序一致");
    }

    @Test
    @DisplayName("sourceType 传审计来源直接 400，而不是返回空页")
    void rejectsAuditSourceType() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.searchClaims(tracer(), ROOM, START, END, null, "ACCOUNT", null,
                        PageRequest.firstPage()));

        assertTrue(failure.getMessage().contains("资源来源"));
    }

    @Test
    @DisplayName("sourceType 大小写不敏感，四种资源来源都接受")
    void acceptsResourceSourceTypes() {
        for (String value : List.of("PERSONAL", "personal", "WHOLE", "REPAIR", "ADMIN")) {
            assertNotNull(service.searchClaims(tracer(), ROOM, START, END, null, value, null,
                    PageRequest.firstPage()), value + " 应被接受");
        }
    }

    @Test
    @DisplayName("state 传未知值直接 400")
    void rejectsUnknownState() {
        assertThrows(IllegalArgumentException.class,
                () -> service.searchClaims(tracer(), ROOM, START, END, null, null, "DONE",
                        PageRequest.firstPage()));
    }

    @Test
    @DisplayName("start/end 必填且必须有序")
    void requiresOrderedWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> service.searchClaims(tracer(), ROOM, null, END, null, null, null,
                        PageRequest.firstPage()));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchClaims(tracer(), ROOM, END, START, null, null, null,
                        PageRequest.firstPage()));
    }

    @Test
    @DisplayName("房间越权按不存在处理")
    void outOfScopeRoomIsNotFound() {
        assertThrows(RoomNotFoundException.class,
                () -> service.searchClaims(tracerOf(OTHER_DEPT), ROOM, START, END, null, null, null,
                        PageRequest.firstPage()));
    }

    @Test
    @DisplayName("只持 audit:read 也能进（应用层任一动作即可）")
    void auditReadAloneIsEnoughAtServiceLayer() {
        assertNotNull(service.searchClaims(principalWith(List.of("audit:read")),
                ROOM, START, END, null, null, null, PageRequest.firstPage()));
    }

    @Test
    @DisplayName("两个动作都没有时拒绝，且不查库")
    void withoutAnyActionIsDenied() {
        assertThrows(AccessDeniedException.class,
                () -> service.searchClaims(principalWith(List.of("room:read")),
                        ROOM, START, END, null, null, null, PageRequest.firstPage()));
        assertEquals(0, queries.searchCalls);
    }

    @Test
    @DisplayName("历史：台账不存在返回 404 语义异常")
    void historyOfUnknownClaimIsNotFound() {
        assertThrows(ClaimNotFoundException.class,
                () -> service.readHistory(tracer(), CLAIM, PageRequest.firstPage()));
    }

    @Test
    @DisplayName("历史：越权房间返回 404 语义异常")
    void historyOfOutOfScopeRoomIsNotFound() {
        queries.claims.add(detail(ClaimState.ACTIVE));

        assertThrows(RoomNotFoundException.class,
                () -> service.readHistory(tracerOf(OTHER_DEPT), CLAIM, PageRequest.firstPage()));
    }

    @Test
    @DisplayName("历史：分页返回全部，不截断")
    void historyIsPaged() {
        queries.claims.add(detail(ClaimState.ACTIVE));
        queries.histories.computeIfAbsent(CLAIM, key -> new ArrayList<>())
                .add(history(ClaimState.ACTIVE));

        PageResult<HistoryRow> result = service.readHistory(tracer(), CLAIM, PageRequest.firstPage());

        assertEquals(1, result.items().size());
        assertEquals(1, result.total());
    }

    // ------------------------------------------------------------------

    private static UUID uuid(int suffix) {
        return UUID.fromString("00000000-0000-4000-8000-" + String.format("%012d", suffix));
    }

    private static ClaimDetail detail(ClaimState state) {
        return new ClaimDetail(CLAIM, 2L, ROOM, uuid(11), SourceType.ADMIN, uuid(30),
                START, END, state, START, null, "管理员停用", null, 1L, uuid(40), START, START);
    }

    private static HistoryRow history(ClaimState state) {
        return new HistoryRow(uuid(60), state, START, START, "历史", uuid(40), null, 1L);
    }

    private static CampusPrincipal tracer() {
        return tracerOf(DEPT);
    }

    private static CampusPrincipal tracerOf(UUID departmentId) {
        return principalWith(List.of("resource:trace"), departmentId);
    }

    private static CampusPrincipal principalWith(List<String> actions) {
        return principalWith(actions, DEPT);
    }

    private static CampusPrincipal principalWith(List<String> actions, UUID departmentId) {
        List<CampusPrincipal.Grant> grants = actions.stream()
                .map(action -> new CampusPrincipal.Grant(action,
                        Map.of("kind", "DEPARTMENT", "departmentId", departmentId.toString())))
                .toList();
        return new CampusPrincipal(ME, "追溯员", departmentId, "1", "1", grants, false,
                "2030-01-01T00:00:00Z");
    }

    // ------------------------------------------------------------------

    private static final class FakeQueryRepository implements ResourceQueryRepository {

        final List<ClaimDetail> claims = new ArrayList<>();
        final Map<UUID, List<HistoryRow>> histories = new LinkedHashMap<>();
        RoomRow room;
        int searchCalls;

        @Override
        public PageSlice<ClaimDetail> searchClaims(UUID roomId, Instant start, Instant end, UUID seatId,
                                                   SourceType sourceType, ClaimState state, PageRequest page) {
            searchCalls++;
            List<ClaimDetail> matched = claims.stream()
                    .filter(claim -> roomId.equals(claim.roomId()))
                    .filter(claim -> sourceType == null || claim.sourceType() == sourceType)
                    .filter(claim -> state == null || claim.state() == state)
                    .toList();
            return new PageSlice<>(matched, matched.size());
        }

        @Override
        public PageSlice<HistoryRow> readHistory(UUID claimId, PageRequest page) {
            List<HistoryRow> rows = histories.getOrDefault(claimId, List.of());
            return new PageSlice<>(rows, rows.size());
        }

        @Override
        public Map<UUID, List<HistoryRow>> readRecentHistory(List<UUID> claimIds, int limitPerClaim) {
            Map<UUID, List<HistoryRow>> result = new LinkedHashMap<>();
            for (UUID id : claimIds) {
                result.put(id, histories.getOrDefault(id, List.of()));
            }
            return result;
        }

        @Override
        public Optional<ClaimDetail> findClaimDetail(UUID claimId) {
            return claims.stream().filter(claim -> claim.id().equals(claimId)).findFirst();
        }

        @Override
        public Optional<RoomRow> findRoom(UUID roomId) {
            return room != null && room.id().equals(roomId) ? Optional.of(room) : Optional.empty();
        }

        @Override
        public PageSlice<RoomRow> searchRooms(ResourceScope scope, cn.edu.campus.reservation.g4.api.AvailabilityQuery query) {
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
                                                   UUID departmentId, String roomType, PageRequest page) {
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
        public List<ResourceRows.ClaimRecord> findAllActiveClaims(UUID roomId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.SeatRow> findSeat(UUID seatId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<ResourceRows.SeatDetailRow> searchAdminSeats(UUID roomId, Boolean enabled,
                                                                      String seatCode, String socketType,
                                                                      PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ResourceRows.SeatDetailRow> findSeatDetail(UUID seatId) {
            throw new UnsupportedOperationException();
        }
    }
}
