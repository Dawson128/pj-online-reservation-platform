package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.AvailabilityPage;
import cn.edu.campus.reservation.g4.api.AvailabilityPort.Kind;
import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.RoomAvailabilityView;
import cn.edu.campus.reservation.g4.api.SeatAvailabilityView;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ExceptionRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningData;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.WeeklyRow;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G4-L01 编排层的行为测试。
 *
 * <p>这里<b>不连数据库</b>：仓储用内存假实现替代，目的是验证"范围解析 → 快照装配 →
 * 判定 → 视图"这条链路本身。SQL 的正确性由另一层负责（真机 PREPARE 校验），
 * 两者都不可互相替代——这正是任务书要求"测试必须验证行为"的落点。
 */
class AvailabilityServiceTest {

    private static final ZoneId ZONE = OpeningCalendar.ZONE;
    private static final UUID DEPT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SEAT_1 = UUID.fromString("33333333-3333-4333-8333-333333333331");
    private static final UUID SEAT_2 = UUID.fromString("33333333-3333-4333-8333-333333333332");

    /** 2026-11-25 周三。 */
    private static final LocalDate DAY = LocalDate.of(2026, 11, 25);
    private static final Instant WINDOW_START = at("10:30");
    private static final Instant WINDOW_END = at("11:30");

    private static Instant at(String time) {
        return LocalDateTime.of(DAY, java.time.LocalTime.parse(time)).atZone(ZONE).toInstant();
    }

    private static CampusPrincipal principal(List<CampusPrincipal.Grant> grants) {
        return new CampusPrincipal(
                UUID.fromString("44444444-4444-4444-8444-444444444444"),
                "测试用户", DEPT, "1", "1", grants, false, "2030-01-01T00:00:00Z");
    }

    private static CampusPrincipal.Grant grant(String action, String kind) {
        return new CampusPrincipal.Grant(action, Map.of("kind", kind));
    }

    /** 默认：全校授权 + 本校院系，能看到全校开放房间与本院系房间。 */
    private static CampusPrincipal schoolUser() {
        return principal(List.of(grant("room:read", "SCHOOL")));
    }

    private static AvailabilityQuery query() {
        return new AvailabilityQuery(PageRequest.firstPage(), WINDOW_START, WINDOW_END, null, null, null, List.of());
    }

    private static RoomRow room(boolean schoolWide, UUID departmentId) {
        return new RoomRow(ROOM, 3L, "R302", "302 自习室", "三教", "东区",
                "CLASSROOM", 40, schoolWide, departmentId, true, WINDOW_START, WINDOW_START);
    }

    private static SeatRow seat(UUID id, String code) {
        return new SeatRow(id, ROOM, code, SocketType.FIXED, true, "302 自习室");
    }

    /** 每天 08:00—22:00 开放。 */
    private static OpeningData openAllDay() {
        return new OpeningData(1L,
                List.of(new OpeningCalendar.WeeklyRule(1, 480, 1320),
                        new OpeningCalendar.WeeklyRule(2, 480, 1320),
                        new OpeningCalendar.WeeklyRule(3, 480, 1320),
                        new OpeningCalendar.WeeklyRule(4, 480, 1320),
                        new OpeningCalendar.WeeklyRule(5, 480, 1320),
                        new OpeningCalendar.WeeklyRule(6, 480, 1320),
                        new OpeningCalendar.WeeklyRule(7, 480, 1320)),
                Map.of());
    }

    // ------------------------------------------------------------------
    // 房间维度
    // ------------------------------------------------------------------

    @Test
    void roomViewCountsOnlySeatsWithoutReasons() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.addAll(List.of(seat(SEAT_1, "A01"), seat(SEAT_2, "A02")));
        repo.opening = Optional.of(openAllDay());
        // A01 被人约了 10:00—11:00，与查询窗口相交
        repo.claims.add(new ClaimRow(SourceType.PERSONAL, SEAT_1,
                at("10:00"), at("11:00"), ClaimState.ACTIVE));

        AvailabilityPage.Rooms page = (AvailabilityPage.Rooms) new AvailabilityService(repo)
                .search(schoolUser(), query(), Kind.ROOM);

        RoomAvailabilityView view = page.page().items().get(0);
        assertEquals(1, view.availableSeatCount(), "只有 A02 可约，不能用登记座位总数 2 代替");
        assertEquals(List.of(), view.reasons(), "房间本身没有任何限制");
        assertEquals(1, page.page().total());
    }

    @Test
    void a1_01_studentRoomSummarizesDistinctRestrictionsOnlyWhenFull() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.addAll(List.of(seat(SEAT_1, "A01"), seat(SEAT_2, "A02"),
                new SeatRow(UUID.randomUUID(), ROOM, "A03", SocketType.NONE, false, "302 自习室")));
        repo.opening = Optional.of(openAllDay());
        repo.claims.add(new ClaimRow(SourceType.PERSONAL, SEAT_1, at("10:00"), at("11:00"), ClaimState.ACTIVE));
        repo.claims.add(new ClaimRow(SourceType.PERSONAL, SEAT_2, at("10:00"), at("11:00"), ClaimState.ACTIVE));
        repo.claims.add(new ClaimRow(SourceType.ADMIN, SEAT_2, at("11:00"), at("12:00"), ClaimState.ACTIVE));
        var student = AvailabilityQuery.fromStrings(PageRequest.firstPage(), WINDOW_START, WINDOW_END,
                null, null, null, List.of());
        var service = new AvailabilityService(repo);
        var full = ((AvailabilityPage.Rooms) service.search(schoolUser(), student, Kind.ROOM)).page().items().getFirst();
        assertEquals(0, full.availableSeatCount());
        assertEquals(List.of(UnavailableReason.SEAT_DISABLED, UnavailableReason.ADMIN_RESTRICTION,
                UnavailableReason.PERSONAL_OCCUPIED), full.reasons());
        var diagnostic = ((AvailabilityPage.Rooms) service.search(schoolUser(), query(), Kind.ROOM)).page();
        assertEquals(List.of(), diagnostic.items().getFirst().reasons());

        repo.claims.removeFirst();
        var partial = ((AvailabilityPage.Rooms) service.search(schoolUser(), student, Kind.ROOM)).page().items().getFirst();
        assertEquals(1, partial.availableSeatCount());
        assertTrue(partial.reasons().isEmpty());
    }

    @Test
    void wholeRepairWithoutEndBlocksWholeRoom() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.addAll(List.of(seat(SEAT_1, "A01"), seat(SEAT_2, "A02")));
        repo.opening = Optional.of(openAllDay());
        // 维修未释放：end_at 为 NULL。窗口内必须被判定为封锁，不能因为"没有结束时间"放行
        repo.claims.add(new ClaimRow(SourceType.REPAIR, null, at("08:00"), null, ClaimState.ACTIVE));

        RoomAvailabilityView view = ((AvailabilityPage.Rooms) new AvailabilityService(repo)
                .search(schoolUser(), query(), Kind.ROOM)).page().items().get(0);

        assertEquals(0, view.availableSeatCount(), "整间维修期间所有座位都不可约");
        assertTrue(view.reasons().contains(UnavailableReason.REPAIR_RESTRICTION));
    }

    @Test
    void closedDayExceptionOverridesWeeklyRule() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.add(seat(SEAT_1, "A01"));
        // 周规则说每天开放，但当天整日关闭（模拟国庆闭馆）
        repo.opening = Optional.of(new OpeningData(1L, openAllDay().weekly(),
                Map.of(DAY, List.of())));

        RoomAvailabilityView view = ((AvailabilityPage.Rooms) new AvailabilityService(repo)
                .search(schoolUser(), query(), Kind.ROOM)).page().items().get(0);

        assertEquals(0, view.availableSeatCount());
        assertTrue(view.reasons().contains(UnavailableReason.CLOSED_HOURS),
                "整日关闭必须走例外覆盖，不能被周规则放行");
    }

    @Test
    void missingOpeningRuleIsTreatedAsNeverOpen() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.add(seat(SEAT_1, "A01"));
        repo.opening = Optional.empty();

        RoomAvailabilityView view = ((AvailabilityPage.Rooms) new AvailabilityService(repo)
                .search(schoolUser(), query(), Kind.ROOM)).page().items().get(0);

        assertEquals(0, view.availableSeatCount());
        assertTrue(view.reasons().contains(UnavailableReason.CLOSED_HOURS));
    }

    // ------------------------------------------------------------------
    // 座位维度
    // ------------------------------------------------------------------

    @Test
    void seatViewCarriesRoomLevelAndSeatLevelReasonsTogether() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.addAll(List.of(seat(SEAT_1, "A01"), seat(SEAT_2, "A02")));
        repo.opening = Optional.of(openAllDay());
        repo.claims.add(new ClaimRow(SourceType.WHOLE, null, at("10:00"), at("12:00"), ClaimState.ACTIVE));
        repo.claims.add(new ClaimRow(SourceType.PERSONAL, SEAT_1, at("10:00"), at("11:00"), ClaimState.ACTIVE));

        AvailabilityPage.Seats page = (AvailabilityPage.Seats) new AvailabilityService(repo)
                .search(schoolUser(), query(), Kind.SEAT);

        SeatAvailabilityView first = page.page().items().get(0);
        assertFalse(first.available());
        assertTrue(first.reasons().contains(UnavailableReason.WHOLE_OCCUPIED), "房间级原因要一起返回");
        assertTrue(first.reasons().contains(UnavailableReason.PERSONAL_OCCUPIED), "座位级原因也要返回，且不能短路");
        // 原因顺序按枚举声明顺序：ADMIN → REPAIR → WHOLE → PERSONAL
        assertEquals(List.of(UnavailableReason.WHOLE_OCCUPIED, UnavailableReason.PERSONAL_OCCUPIED),
                first.reasons());
        assertEquals("302 自习室", first.roomName(), "座位结果要能直接展示房间名");
    }

    @Test
    void a1_03_interleavedRoomsAreEvaluatedOncePerStudentSearch() {
        FakeRepository repo = new FakeRepository();
        UUID other = UUID.randomUUID();
        UUID middle = UUID.randomUUID();
        repo.rooms.add(room(true, null));
        repo.rooms.add(new RoomRow(other, 1L, "R101", "101 自习室", "一教", "东区",
                "CLASSROOM", 10, true, null, true, WINDOW_START, WINDOW_START));
        repo.opening = Optional.of(openAllDay());
        repo.seats.addAll(List.of(seat(SEAT_1, "A01"),
                new SeatRow(middle, other, "A02", SocketType.NONE, true, "101 自习室"), seat(SEAT_2, "A03")));
        var student = AvailabilityQuery.fromStrings(PageRequest.firstPage(), WINDOW_START, WINDOW_END,
                null, null, null, List.of());
        var service = new AvailabilityService(repo);
        var first = ((AvailabilityPage.Seats) service.search(schoolUser(), student, Kind.SEAT)).page();
        assertEquals(List.of(SEAT_1, middle, SEAT_2), first.items().stream().map(SeatAvailabilityView::seatId).toList());
        assertEquals(2, repo.seatLoads);
        repo.claims.add(new ClaimRow(SourceType.PERSONAL, SEAT_1, at("10:00"), at("11:00"), ClaimState.ACTIVE));
        var refreshed = ((AvailabilityPage.Seats) service.search(schoolUser(), student, Kind.SEAT)).page();
        assertEquals(List.of(middle, SEAT_2), refreshed.items().stream().map(SeatAvailabilityView::seatId).toList());
        assertEquals(4, repo.seatLoads);
    }

    @Test
    void paginationCarriesTotalNotPageSize() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.add(seat(SEAT_1, "A01"));
        repo.opening = Optional.of(openAllDay());
        repo.totalOverride = 57L;

        PageResult<RoomAvailabilityView> page = ((AvailabilityPage.Rooms) new AvailabilityService(repo)
                .search(schoolUser(), query(), Kind.ROOM)).page();

        assertEquals(57L, page.total());
        assertEquals(1, page.page());
        assertEquals(20, page.pageSize());
    }

    // ------------------------------------------------------------------
    // 授权
    // ------------------------------------------------------------------

    @Test
    void missingRoomReadIsDeniedInsteadOfReturningEmpty() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));

        CampusPrincipal noGrant = principal(List.of(grant("room:apply", "SCHOOL")));

        assertThrows(AccessDeniedException.class,
                () -> new AvailabilityService(repo).search(noGrant, query(), Kind.ROOM));
        assertFalse(repo.queried, "拒绝应发生在查询之前，不能先查库再拒绝");
    }

    @Test
    void nullKindDefaultsToRoom() {
        FakeRepository repo = new FakeRepository();
        repo.rooms.add(room(true, null));
        repo.seats.add(seat(SEAT_1, "A01"));
        repo.opening = Optional.of(openAllDay());

        AvailabilityPage page = new AvailabilityService(repo).search(schoolUser(), query(), null);

        assertTrue(page instanceof AvailabilityPage.Rooms, "kind 为空按房间维度处理");
    }

    /**
     * 内存假仓储。
     *
     * <p>只实现本测试需要的行为。刻意保留"按范围过滤"的最小实现：
     * 房间维度按 {@code accessibleBy} 过滤，座位维度按房间是否可见过滤。
     */
    private static final class FakeRepository implements ResourceQueryRepository {

        private final List<RoomRow> rooms = new ArrayList<>();
        private final List<SeatRow> seats = new ArrayList<>();
        private final List<ClaimRow> claims = new ArrayList<>();
        private Optional<OpeningData> opening = Optional.empty();
        private long totalOverride = -1L;
        private boolean queried;
        private int seatLoads;

        @Override
        public PageSlice<RoomRow> searchRooms(ResourceScope scope, AvailabilityQuery query) {
            queried = true;
            List<RoomRow> visible = rooms.stream().filter(room -> visible(room, scope)).toList();
            // 模拟分页上限：只返回第一页
            List<RoomRow> page = visible.stream().limit(query.page().pageSize()).toList();
            return new PageSlice<>(page, totalOverride >= 0 ? totalOverride : visible.size());
        }

        @Override
        public Optional<RoomRow> findRoom(UUID roomId) {
            return rooms.stream().filter(room -> room.id().equals(roomId)).findFirst();
        }

        @Override
        public List<SeatRow> findSeats(UUID roomId) {
            seatLoads++;
            return seats.stream().filter(seat -> seat.roomId().equals(roomId)).toList();
        }

        @Override
        public PageSlice<SeatRow> searchSeats(ResourceScope scope, AvailabilityQuery query) {
            queried = true;
            Map<UUID, Boolean> visibleRooms = new HashMap<>();
            rooms.forEach(room -> visibleRooms.put(room.id(), visible(room, scope)));
            List<SeatRow> visible = seats.stream()
                    .filter(seat -> Boolean.TRUE.equals(visibleRooms.get(seat.roomId())))
                    .toList();
            return new PageSlice<>(visible.stream().limit(query.page().pageSize()).toList(), visible.size());
        }

        @Override
        public Optional<OpeningData> loadOpening(UUID roomId, LocalDate fromDate, LocalDate toDate) {
            return opening;
        }

        @Override
        public PageSlice<RoomRow> searchAdminRooms(ResourceScope scope, String keyword, Boolean enabled,
                                                   UUID departmentId, String roomType, PageRequest page) {
            throw new UnsupportedOperationException("可用性测试不使用管理端筛选");
        }

        @Override
        public List<ClaimRow> findActiveClaims(UUID roomId, Instant from, Instant to) {
            return claims.stream()
                    .filter(claim -> claim.state().active())
                    .filter(claim -> claim.endAt() == null || claim.endAt().isAfter(from))
                    .toList();
        }

        @Override
        public List<ResourceRows.ClaimRecord> findAllActiveClaims(UUID roomId) {
            throw new UnsupportedOperationException("可用性测试不使用影响预览");
        }

        @Override
        public Optional<SeatRow> findSeat(UUID seatId) {
            return seats.stream().filter(seat -> seat.id().equals(seatId)).findFirst();
        }

        @Override
        public PageSlice<ResourceRows.SeatDetailRow> searchAdminSeats(UUID roomId, Boolean enabled,
                                                                      String seatCode, String socketType,
                                                                      PageRequest page) {
            throw new UnsupportedOperationException("可用性测试不使用管理端座位列表");
        }

        @Override
        public Optional<ResourceRows.SeatDetailRow> findSeatDetail(UUID seatId) {
            return findSeat(seatId).map(s -> new ResourceRows.SeatDetailRow(s.id(), 1L, s.roomId(), 1L,
                    s.code(), s.socketType(), s.enabled(), WINDOW_START, WINDOW_START));
        }

        /** Test double only; real JDBC scope/count/page behaviour is covered by JdbcResourceScopeIT. */
        private static boolean visible(RoomRow room, ResourceScope scope) {
            boolean granted = scope.allRooms()
                    || (!room.schoolWide() && scope.departmentIds().contains(room.departmentId()))
                    || scope.roomIds().contains(room.id());
            boolean accessible = room.schoolWide()
                    || (scope.accessDepartmentId() != null && scope.accessDepartmentId().equals(room.departmentId()));
            return room.enabled() && granted && accessible;
        }

        @Override
        public PageSlice<ResourceRows.ClaimDetail> searchClaims(UUID roomId, Instant start, Instant end,
                UUID seatId, SourceType sourceType, ClaimState state, PageRequest page) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

        @Override
        public Optional<ResourceRows.ClaimDetail> findClaimDetail(UUID claimId) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

        @Override
        public PageSlice<ResourceRows.HistoryRow> readHistory(UUID claimId, PageRequest page) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

        @Override
        public Map<UUID, List<ResourceRows.HistoryRow>> readRecentHistory(List<UUID> claimIds, int limitPerClaim) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

    }
}
