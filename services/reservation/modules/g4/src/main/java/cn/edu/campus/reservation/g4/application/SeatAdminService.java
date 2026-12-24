package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.SeatAdminView;
import cn.edu.campus.reservation.g4.domain.model.AvailabilityResult;
import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatDetailRow;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 管理端座位读取（G4-P04 / G4-P05）。
 *
 * <p>为什么单独一个服务而不是塞进 {@link AvailabilityService}：两者的<b>可见性规则相反</b>。
 * 学生视图过滤掉停用房间与停用座位；管理视图必须看到它们，否则管理员既发现不了停用座位，
 * 也无法把它恢复。把两套可见性写在一个方法里，迟早会用错一个条件。
 *
 * <p>但"能不能用"的判定必须共用：带区间时调用同一个
 * {@link AvailabilityService#evaluateRoom}，不另写一套。否则学生会看到
 * "因维修不可用"，管理员却看到"可用"，两个数字对不上时没人能判断谁错。
 */
@Service
@Profile("!shell")
public class SeatAdminService {

    private static final String ROOM_MANAGE = "room:manage";

    private final ResourceQueryRepository repository;
    private final AvailabilityService availability;

    public SeatAdminService(ResourceQueryRepository repository, AvailabilityService availability) {
        this.repository = Objects.requireNonNull(repository, "repository 不能为空");
        this.availability = Objects.requireNonNull(availability, "availability 不能为空");
    }

    /**
     * 座位列表（G4-P04）。
     *
     * @param start 与 {@code end} 必须<b>成对</b>出现；都不给时 {@code reasons} 为空，
     *              语义是"未评估"，不是"可用"
     * @throws IllegalArgumentException 只给了 start 或 end 之一
     */
    public PageResult<SeatAdminView> listSeats(CampusPrincipal principal, UUID roomId,
                                               Boolean enabled, String seatCode, String socketType,
                                               Instant start, Instant end, PageRequest page) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(page, "page 不能为空");

        if ((start == null) != (end == null)) {
            throw new IllegalArgumentException("start 与 end 必须成对出现");
        }
        if (start != null && !start.isBefore(end)) {
            throw new IllegalArgumentException("start 必须早于 end");
        }

        ResourceScope scope = RoomReadScope.resolve(principal, ROOM_MANAGE);
        RoomRow room = requireRoomInScope(scope, roomId);

        PageSlice<SeatDetailRow> slice = repository.searchAdminSeats(roomId, enabled, seatCode, socketType, page);

        // 只有带了区间才评估；一次评估覆盖整间，避免逐座重复查库
        AvailabilityResult evaluation = start == null
                ? null
                : availability.evaluateRoom(room, start, end, principal.deptId());

        List<SeatAdminView> views = new ArrayList<>(slice.rows().size());
        for (SeatDetailRow row : slice.rows()) {
            List<UnavailableReason> reasons = evaluation == null
                    ? List.of()
                    : mergeReasons(evaluation, row.id());
            views.add(toView(row, reasons, principal));
        }
        return PageResult.of(views, page, slice.total());
    }

    /** 座位详情（G4-P05）。 */
    public SeatAdminView getSeat(CampusPrincipal principal, UUID seatId, Instant start, Instant end) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(seatId, "seatId 不能为空");

        if ((start == null) != (end == null)) {
            throw new IllegalArgumentException("start 与 end 必须成对出现");
        }
        if (start != null && !start.isBefore(end)) {
            throw new IllegalArgumentException("start 必须早于 end");
        }

        ResourceScope scope = RoomReadScope.resolve(principal, ROOM_MANAGE);
        SeatDetailRow row = repository.findSeatDetail(seatId)
                .orElseThrow(() -> new SeatNotFoundException(seatId));
        RoomRow room = requireRoomInScope(scope, row.roomId());

        List<UnavailableReason> reasons = start == null
                ? List.of()
                : mergeReasons(availability.evaluateRoom(room, start, end, principal.deptId()), seatId);

        return toView(row, reasons, principal);
    }

    /**
     * 管理范围校验（G4-P09 创建座位前调用）。
     *
     * <p>刻意不复用 {@link #getSeat} 的范围判断结果：创建时座位还不存在，要先证明调用方
     * 对该<b>房间</b>有管理范围；越界按房间不存在处理（404），不泄露房间是否存在。
     */
    public void requireManage(CampusPrincipal principal, UUID roomId) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        requireRoomInScope(RoomReadScope.resolve(principal, ROOM_MANAGE), roomId);
    }

    /**
     * 房间必须在范围内，否则按"不存在"处理。
     *
     * <p>返回 {@link RoomRow} 是为了把 {@code schoolWide/deptId} 带下去给判定用，
     * 避免判定阶段再查一次。
     */
    private RoomRow requireRoomInScope(ResourceScope scope, UUID roomId) {
        return repository.findRoom(roomId)
                .filter(row -> RoomReadScope.covers(scope, row.id(), row.schoolWide(), row.departmentId()))
                .orElseThrow(() -> new RoomNotFoundException(roomId));
    }

    /**
     * 合并房间级与座位级原因。
     *
     * <p>管理端要看到<b>全部</b>原因：只给座位级原因会让管理员在"整间被维修封锁"时
     * 看到每个座位都是"A 原因"，却看不到真正的阻断点，于是逐个座位去查，越查越糊涂。
     *
     * <p>用 {@link EnumSet} 而不是 {@code List.addAll}：{@code UnavailableReason} 的声明序
     * 就是契约要求的输出序，{@code EnumSet} 天然按声明序迭代，也不需要额外去重。
     */
    private static List<UnavailableReason> mergeReasons(AvailabilityResult result, UUID seatId) {
        AvailabilityResult.SeatResult seatResult = result.seats().stream()
                .filter(candidate -> candidate.seatId().equals(seatId))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "判定结果缺少座位 " + seatId + "（座位与房间不一致）"));
        EnumSet<UnavailableReason> merged = EnumSet.noneOf(UnavailableReason.class);
        merged.addAll(result.roomReasons());
        merged.addAll(seatResult.reasons());
        return List.copyOf(merged);
    }

    private static SeatAdminView toView(SeatDetailRow row, List<UnavailableReason> reasons,
                                        CampusPrincipal principal) {
        return new SeatAdminView(
                row.id(),
                Long.toString(row.version()),
                row.createdAt(),
                row.updatedAt(),
                row.code(),
                row.roomId(),
                Long.toString(row.roomVersion()),
                row.socketType().name(),
                row.enabled(),
                reasons,
                // 与房间视图同一口径：列出主体持有的 room:* 动作，供前端决定展示哪些按钮；
                // 后端每次仍独立校验，不信任前端
                principal.grants().stream()
                        .map(CampusPrincipal.Grant::action)
                        .filter(action -> action.startsWith("room:"))
                        .distinct()
                        .sorted()
                        .toList());
    }
}
