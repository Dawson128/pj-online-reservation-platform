package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.AvailabilityPage;
import cn.edu.campus.reservation.g4.api.AvailabilityPort;
import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.RoomAvailabilityView;
import cn.edu.campus.reservation.g4.api.SeatAvailabilityView;
import cn.edu.campus.reservation.g4.domain.model.AvailabilityResult;
import cn.edu.campus.reservation.g4.domain.model.ClaimSnapshot;
import cn.edu.campus.reservation.g4.domain.model.Interval;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.domain.model.RoomSnapshot;
import cn.edu.campus.reservation.g4.domain.model.SeatSnapshot;
import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;
import cn.edu.campus.reservation.g4.domain.service.AvailabilityEvaluator;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.Objects;
import java.util.UUID;

/**
 * G4-L01 的实现：把"查库"与"判定"接起来。
 *
 * <p>职责边界很清楚：
 * <ul>
 *   <li>仓储负责取数，不做任何业务判断；</li>
 *   <li>{@link AvailabilityEvaluator} 负责判定，不碰数据库；</li>
 *   <li>本类只做编排：解析范围 → 装配快照 → 调判定 → 转视图。</li>
 * </ul>
 *
 * 座位查询按候选页扫描，同一次查询内每间房只判定一次。只为目标页读取座位元数据，按全部可用项计数。
 */
@Service
@Profile("!shell")
public class AvailabilityService implements AvailabilityPort {

    private final ResourceQueryRepository repository;
    private final AvailabilityEvaluator evaluator = new AvailabilityEvaluator();

    public AvailabilityService(ResourceQueryRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository 不能为空");
    }

    @Override
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public AvailabilityPage search(CampusPrincipal principal, AvailabilityQuery query, Kind kind) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(query, "query 不能为空");
        Kind effectiveKind = kind == null ? Kind.ROOM : kind;
        // 先解析范围：没有 room:read 直接拒绝，不做任何查询
        ResourceScope scope = RoomReadScope.resolve(principal);

        if (query.availableOnly() && query.roomId() != null) {
            repository.findRoom(query.roomId()).ifPresent(room -> {
                if (!scope.covers(room.id(), room.schoolWide(), room.departmentId()))
                    throw new org.springframework.security.access.AccessDeniedException("筛选教室不在当前范围");
            });
        }
        return switch (effectiveKind) {
            case ROOM -> new AvailabilityPage.Rooms(searchRooms(principal, query, scope));
            case SEAT -> new AvailabilityPage.Seats(searchSeats(principal, query, scope));
        };
    }

    private PageResult<RoomAvailabilityView> searchRooms(
            CampusPrincipal principal, AvailabilityQuery query, ResourceScope scope) {

        PageSlice<RoomRow> slice = repository.searchRooms(scope, query);
        List<RoomAvailabilityView> views = new ArrayList<>(slice.rows().size());
        for (RoomRow room : slice.rows()) {
            AvailabilityResult result = evaluateRoom(room, query.start(), query.end(), principal.deptId());
            views.add(toView(room, query, result, principal));
        }
        return PageResult.of(views, query.page(), slice.total());
    }

    private PageResult<SeatAvailabilityView> searchSeats(
            CampusPrincipal principal, AvailabilityQuery query, ResourceScope scope) {

        List<SeatAvailabilityView> views = new ArrayList<>();
        // 学生按座位编号跨房间排序，同一房间可能跨页反复出现。缓存只在当前窗口和用户下有效。
        record EvaluatedRoom(RoomRow room, Map<UUID, AvailabilityResult.SeatResult> seats) {}
        Map<UUID, EvaluatedRoom> evaluated = new HashMap<>();
        long total = 0;
        for (int n = 1; ; n++) {
            var scan = new AvailabilityQuery(new PageRequest(n, 100), query.start(), query.end(),
                    query.roomId(), query.seatCode(), query.area(), query.socketTypes(), query.availableOnly());
            PageSlice<SeatRow> slice = repository.searchSeats(scope, scan);
            for (SeatRow seat : slice.rows()) {
                var snapshot = evaluated.computeIfAbsent(seat.roomId(), id -> {
                    RoomRow row = repository.findRoom(id).orElseThrow();
                    var seats = evaluateRoom(row, query.start(), query.end(), principal.deptId()).seats()
                            .stream().collect(Collectors.toMap(AvailabilityResult.SeatResult::seatId, x -> x));
                    return new EvaluatedRoom(row, seats);
                });
                RoomRow room = snapshot.room();
                var result = snapshot.seats().get(seat.id());
                if (query.availableOnly() && !result.available()) continue;
                if (total++ < query.page().offset() || views.size() == query.page().pageSize()) continue;
                var detail = query.availableOnly() ? repository.findSeatDetail(seat.id()).orElseThrow() : null;
                views.add(new SeatAvailabilityView(seat.id(), seat.code(), room.id(), room.name(), seat.socketType(),
                        seat.enabled(), query.start(), query.end(), result.available(), result.reasons(),
                        detail == null ? null : ResourceViews.seat(detail, ResourceViews.bookingActions(principal, room))));
            }
            if (slice.rows().isEmpty() || (long)n * 100 >= slice.total()) break;
        }
        return PageResult.of(views, query.page(), total);
    }

    public AvailabilityResult evaluateRoom(RoomRow room, Instant start, Instant end, UUID userDepartmentId) {
        RoomSnapshot snapshot = new RoomSnapshot(
                room.id(), room.code(), room.enabled(), room.schoolWide(), room.departmentId(), room.capacity());

        List<SeatSnapshot> seats = repository.findSeats(room.id()).stream()
                .map(row -> new SeatSnapshot(row.id(), row.code(), row.enabled()))
                .toList();

        OpeningCalendar calendar = repository
                .loadOpening(room.id(), firstBusinessDate(start), lastBusinessDate(end))
                .map(ResourceRows.OpeningData::toCalendar)
                .orElseGet(OpeningCalendar::neverOpen);

        // 未释放的维护限制 end_at 为 NULL，按本次窗口上界收口（快照与窗口绑定）
        List<ClaimSnapshot> claims = repository.findActiveClaims(room.id(), start, end).stream()
                .map(row -> row.toSnapshot(end))
                .toList();

        return evaluator.evaluate(snapshot, seats, calendar, claims,
                new Interval(start, end), userDepartmentId);
    }

    private RoomAvailabilityView toView(RoomRow room, AvailabilityQuery query, AvailabilityResult result, CampusPrincipal principal) {
        List<UnavailableReason> reasons = result.roomReasons();
        if (query.availableOnly() && result.availableSeatCount() == 0) {
            // G1-P01 只公开限制类别，按判定顺序去重，整室限制在未登记座位时仍保留。
            var all = EnumSet.noneOf(UnavailableReason.class);
            all.addAll(reasons);
            result.seats().forEach(seat -> all.addAll(seat.reasons()));
            reasons = List.copyOf(all);
        }
        return new RoomAvailabilityView(
                room.id(),
                room.version(),
                room.code(),
                room.name(),
                room.location(),
                room.area(),
                room.roomType(),
                room.capacity(),
                room.schoolWide(),
                room.departmentId(),
                query.start(),
                query.end(),
                result.availableSeatCount(),
                reasons,
                ResourceViews.room(repository, room, result.availableSeatCount() > 0
                        ? ResourceViews.bookingActions(principal, room) : List.of()));
    }

    /** 跨午夜时，窗口起点前一天的例外也会影响结果，因此两侧各放宽一天。 */
    private static LocalDate firstBusinessDate(Instant start) {
        return start.atZone(OpeningCalendar.ZONE).toLocalDate().minusDays(1);
    }

    private static LocalDate lastBusinessDate(Instant end) {
        return end.atZone(OpeningCalendar.ZONE).toLocalDate().plusDays(1);
    }

}
