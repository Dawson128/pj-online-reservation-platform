package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.CreateRoomRequest;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.application.ResourceMasterCoordinator;
import cn.edu.campus.reservation.g4.application.IdempotentWriteExecutor;
import cn.edu.campus.reservation.g4.application.G5DepartmentClient;
import cn.edu.campus.reservation.g4.application.RoomNotFoundException;
import cn.edu.campus.reservation.g4.application.RoomReadScope;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningData;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * 管理端房间接口：列表（G4-P01）、详情（G4-P03）、创建（G4-P02）。
 *
 * <p>控制器的职责只有四件：取主体、解析范围、调应用服务、转视图。
 * 业务判断一律不下沉到这里——否则同一个规则会在多个入口重复实现。
 *
 * <p><b>越界一律 404</b>：对不在授权范围内的房间返回 404 而不是 403，
 * 避免通过状态码探测"这个房间是否存在"。
 */
@RestController
@RequestMapping("/api/m1/admin")
@Profile("!shell")
public class RoomAdminController {

    private static final String MANAGE = "room:manage";
    /** 详情要展示完整开放规则；按未来一年加载，足以覆盖所有例外与周规则。 */
    private static final int OPENING_HORIZON_DAYS = 365;

    private final ResourceQueryRepository queries;
    private final ResourceMasterCoordinator master;
    private final IdempotentWriteExecutor idempotency;
    private final G5DepartmentClient departments;

    public RoomAdminController(ResourceQueryRepository queries, ResourceMasterCoordinator master,
                               IdempotentWriteExecutor idempotency, G5DepartmentClient departments) {
        this.queries = queries;
        this.master = master;
        this.idempotency = idempotency;
        this.departments = departments;
    }

    @GetMapping("/rooms")
    public HttpViews.OkResponse<HttpViews.PageView<HttpViews.RoomView>> list(
            @AuthenticationPrincipal CampusPrincipal principal,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(required = false) UUID departmentId,
            @RequestParam(required = false) String type,
            HttpServletRequest request) {

        ResourceScope scope = scopeOf(principal);
        PageRequest paging = PageRequest.of(page == null ? 1 : page,
                pageSize == null ? PageRequest.DEFAULT_PAGE_SIZE : pageSize);

        PageSlice<RoomRow> slice = queries.searchAdminRooms(scope, keyword, enabled, departmentId, type, paging);
        List<HttpViews.RoomView> items = slice.rows().stream()
                .map(row -> view(row, principal))
                .toList();

        return new HttpViews.OkResponse<>(
                new HttpViews.PageView<>(items, paging.page(), paging.pageSize(), slice.total(), Instant.now()),
                TraceIds.of(request));
    }

    @GetMapping("/rooms/{id}")
    public HttpViews.OkResponse<HttpViews.RoomView> detail(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            HttpServletRequest request) {

        ResourceScope scope = scopeOf(principal);
        RoomRow room = queries.findRoom(id).filter(row -> inScope(scope, row))
                .orElseThrow(() -> new RoomNotFoundException(id));
        return new HttpViews.OkResponse<>(view(room, principal), TraceIds.of(request));
    }

    @PostMapping("/rooms")
    public ResponseEntity<JsonNode> create(
            @AuthenticationPrincipal CampusPrincipal principal,
            @RequestBody CreateRoomRequest body,
            HttpServletRequest request) {

        UUID key = IdempotentResponses.key(request);
        requireCreateScope(principal, body);
        if (body.deptId() != null && !idempotency.hasAcceptedCreation(principal.userId(), "/api/m1/admin/rooms", key, body)) {
            departments.requireActive(body.deptId());
        }
        var result = idempotency.execute(principal.userId(), "/api/m1/admin/rooms", key, body, true,
                () -> requireCreateScope(principal, body),
                id -> visibleRoom(principal, id),
                () -> {
                    UUID id = master.createRoom(body, principal.userId(), Instant.now());
                    return new IdempotentWriteExecutor.Outcome(201, id,
                            new HttpViews.OkResponse<>(view(visibleRoom(principal, id), principal), TraceIds.of(request)));
                },
                id -> new HttpViews.OkResponse<>(view(visibleRoom(principal, id), principal), TraceIds.of(request)));
        return IdempotentResponses.of(result);
    }

    // ------------------------------------------------------------------

    private ResourceScope scopeOf(CampusPrincipal principal) {
        if (principal == null) {
            throw new AccessDeniedException("缺少主体");
        }
        return RoomReadScope.resolve(principal, MANAGE);
    }

    private void requireCreateScope(CampusPrincipal principal, CreateRoomRequest body) {
        ResourceScope scope = scopeOf(principal);
        // A ROOM grant cannot authorize an object that does not exist yet.
        if (!scope.allRooms() && (body.schoolWide() || !scope.departmentIds().contains(body.deptId()))) {
            throw new AccessDeniedException("拟建房间不在可管理院系范围");
        }
    }

    private RoomRow visibleRoom(CampusPrincipal principal, UUID id) {
        ResourceScope scope = scopeOf(principal);
        return queries.findRoom(id).filter(row -> inScope(scope, row))
                .orElseThrow(() -> new RoomNotFoundException(id));
    }

    private boolean inScope(ResourceScope scope, RoomRow room) {
        return scope.covers(room.id(), room.schoolWide(), room.departmentId());
    }

    private HttpViews.RoomView view(RoomRow room, CampusPrincipal principal) {
        LocalDate today = LocalDate.now(OpeningCalendar.ZONE);
        HttpViews.OpeningView opening = queries
                .loadOpening(room.id(), today, today.plusDays(OPENING_HORIZON_DAYS))
                .map(RoomAdminController::openingView)
                // 从未配置规则 = 从不开放；不能假装成"全天开放"
                .orElseGet(() -> new HttpViews.OpeningView(1L, List.of(), List.of()));

        return new HttpViews.RoomView(
                room.id(), Long.toString(room.version()), room.createdAt(), room.updatedAt(),
                room.code(), room.name(), room.location(), room.area(), room.roomType(),
                room.capacity(), room.schoolWide(), room.departmentId(), room.enabled(),
                opening, allowedActions(principal));
    }

    private static HttpViews.OpeningView openingView(OpeningData data) {
        List<HttpViews.WeeklyView> weekly = data.weekly().stream()
                .sorted(Comparator.comparingInt(OpeningCalendar.WeeklyRule::weekday)
                        .thenComparingInt(OpeningCalendar.WeeklyRule::startMinute))
                .map(rule -> new HttpViews.WeeklyView(rule.weekday(), rule.startMinute(), rule.endMinute()))
                .toList();
        List<HttpViews.ExceptionDayView> exceptions = data.exceptions().entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> new HttpViews.ExceptionDayView(entry.getKey(),
                        entry.getValue().stream()
                                .map(range -> new HttpViews.SegmentView(range.start(), range.end()))
                                .toList()))
                .toList();
        return new HttpViews.OpeningView(data.version(), weekly, exceptions);
    }

    /** 仅用于界面展示"当前可做什么"；后端每次仍独立校验，不信任前端。 */
    private static List<String> allowedActions(CampusPrincipal principal) {
        return principal.grants().stream()
                .map(CampusPrincipal.Grant::action)
                .filter(action -> action.startsWith("room:"))
                .distinct()
                .sorted()
                .toList();
    }
}
