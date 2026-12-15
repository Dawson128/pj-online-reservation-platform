package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.AvailabilityPage;
import cn.edu.campus.reservation.g4.api.AvailabilityPort;
import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * <p><b>性能与已知限制</b>：座位维度查询按"页内出现的房间"逐室加载（房间、座位、
 * 开放规则、占用各一次），同一请求内用缓存避免重复。单页通常跨 1—5 间教室，可以接受；
 * 若出现"一页跨 20 间以上"的用法，应改为按 roomIds 批量查询。
 * 这条限制是显式记录的，不是忘了优化。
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
    public AvailabilityPage search(CampusPrincipal principal, AvailabilityQuery query, Kind kind) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(query, "query 不能为空");
        Kind effectiveKind = kind == null ? Kind.ROOM : kind;
        // 先解析范围：没有 room:read 直接拒绝，不做任何查询
        ResourceScope scope = RoomReadScope.resolve(principal);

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
            views.add(toView(room, query, result));
        }
        return PageResult.of(views, query.page(), slice.total());
    }

    private PageResult<SeatAvailabilityView> searchSeats(
            CampusPrincipal principal, AvailabilityQuery query, ResourceScope scope) {

        PageSlice<SeatRow> slice = repository.searchSeats(scope, query);
        // 同一页内可能多行属于同一房间，按房间缓存判定结果，避免重复查库
        Map<UUID, RoomEvaluation> cache = new HashMap<>();
        List<SeatAvailabilityView> views = new ArrayList<>(slice.rows().size());

        for (SeatRow seat : slice.rows()) {
            RoomEvaluation evaluation = cache.computeIfAbsent(seat.roomId(), roomId -> {
                RoomRow room = repository.findRoom(roomId).orElseThrow(() ->
                        new IllegalStateException("座位引用了不存在的房间：" + roomId));
                AvailabilityResult result = evaluateRoom(room, query.start(), query.end(), principal.deptId());
                return new RoomEvaluation(room, result);
            });

            AvailabilityResult.SeatResult seatResult = evaluation.result().seats().stream()
                    .filter(candidate -> candidate.seatId().equals(seat.id()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "判定结果缺少座位 " + seat.id() + "（座位与房间不一致）"));

            views.add(new SeatAvailabilityView(
                    seat.id(),
                    seat.code(),
                    seat.roomId(),
                    seat.roomName() != null ? seat.roomName() : evaluation.room().name(),
                    seat.socketType(),
                    seat.enabled(),
                    query.start(),
                    query.end(),
                    seatResult.available(),
                    seatResult.reasons()));
        }
        return PageResult.of(views, query.page(), slice.total());
    }

    /**
     * 对单间教室做一次完整判定。
     *
     * <p>开放规则缺失按"从不开放"处理：新建房间未配置开放时间时，任何时段都不可约，
     * 这比默认"全天开放"安全——后者会让管理员还没想清楚规则就先放出了教室。
     *
     * <p>包级可见：管理端座位列表（G4-P04）带区间时也要走同一段装配与判定，
     * 否则"学生看到的不可用原因"与"管理员看到的原因"会分叉。
     */
    AvailabilityResult evaluateRoom(RoomRow room, Instant start, Instant end, UUID userDepartmentId) {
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

    private RoomAvailabilityView toView(RoomRow room, AvailabilityQuery query, AvailabilityResult result) {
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
                result.roomReasons());
    }

    /** 跨午夜时，窗口起点前一天的例外也会影响结果，因此两侧各放宽一天。 */
    private static LocalDate firstBusinessDate(Instant start) {
        return start.atZone(OpeningCalendar.ZONE).toLocalDate().minusDays(1);
    }

    private static LocalDate lastBusinessDate(Instant end) {
        return end.atZone(OpeningCalendar.ZONE).toLocalDate().plusDays(1);
    }

    /** 一次房间判定的结果，随页内缓存复用。 */
    private record RoomEvaluation(RoomRow room, AvailabilityResult result) {
    }
}
