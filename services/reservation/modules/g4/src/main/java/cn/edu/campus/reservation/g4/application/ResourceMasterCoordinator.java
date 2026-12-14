package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.CreateRoomRequest;
import cn.edu.campus.reservation.g4.api.CreateSeatRequest;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 管理端创建类入口（G4-L09 建房间、G4-L10 建座位）。
 *
 * <p>只做<b>创建</b>，不做修改与停用：修改房间要带影响预览令牌（G4-P08），
 * 停用要经过限制与解除（P12/P13），它们属于下一批。先把"能建"这条最基础的路打通。
 *
 * <p>两条路径的并发策略不同，刻意分开写：
 * <ul>
 *   <li>建房间：房间还不存在，没有可锁的对象，靠<b>编号唯一约束</b>兜底；</li>
 *   <li>建座位：必须锁<b>已存在</b>的房间行，并校验 {@code expectedVersion}，
 *       否则两人同时加座位会各自成功、房间版本却只涨一次。</li>
 * </ul>
 */
@Service
@Profile("!shell")
public class ResourceMasterCoordinator {

    private final ResourceWriteRepository repository;
    private final ObjectMapper json;

    public ResourceMasterCoordinator(ResourceWriteRepository repository, ObjectMapper json) {
        this.repository = Objects.requireNonNull(repository, "repository 不能为空");
        this.json = Objects.requireNonNull(json, "json 不能为空");
    }

    /**
     * 新建房间。
     *
     * @return 新房间 ID，版本恒为 1
     * @throws DuplicateResourceCodeException 编号已存在
     */
    @Transactional
    public UUID createRoom(CreateRoomRequest request, UUID actorId, Instant now) {
        Objects.requireNonNull(request, "request 不能为空");
        // 先查一次给出明确的 409；并发下仍可能同时通过，最终由唯一约束拒绝，
        // 因此调用方必须把 DataIntegrityViolation 也映射成同一个错误码。
        if (repository.roomCodeExists(request.code())) {
            throw new DuplicateResourceCodeException(request.code());
        }

        UUID roomId = UUID.randomUUID();
        try {
            repository.insertRoom(new RoomWriteRecord(
                    roomId, request.code(), request.name(), request.location(), request.area(),
                    request.type(), request.capacity(), request.schoolWide(), request.deptId(), true));
        } catch (DuplicateKeyException concurrentCreation) {
            // The preflight lookup cannot serialize different idempotency keys racing on one code.
            throw new DuplicateResourceCodeException(request.code());
        }

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("code", request.code());
        after.put("name", request.name());
        after.put("capacity", request.capacity());
        after.put("schoolWide", request.schoolWide());
        after.put("deptId", request.deptId() == null ? null : request.deptId().toString());
        after.put("enabled", true);
        repository.insertVersionHistory(roomId, null, 1L, "ROOM_CREATE",
                "{}", write(after), actorId, now);

        return roomId;
    }

    /**
     * 在既有房间内新增座位。
     *
     * @param expectedVersion 房间版本；与当前值不一致即拒绝
     * @return 新座位 ID，版本恒为 1
     * @throws RoomNotFoundException          房间不存在
     * @throws StaleResourceVersionException  房间版本已变
     * @throws DuplicateResourceCodeException 座位编号已存在
     */
    @Transactional
    public UUID createSeat(UUID roomId, CreateSeatRequest request, UUID actorId, Instant now) {
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(request, "request 不能为空");

        RoomRow room = repository.lockRoom(roomId)
                .orElseThrow(() -> new RoomNotFoundException(roomId));
        if (room.version() != request.expectedVersion()) {
            throw new StaleResourceVersionException(roomId, request.expectedVersion());
        }
        if (repository.seatCodeExists(request.code())) {
            throw new DuplicateResourceCodeException(request.code());
        }

        UUID seatId = UUID.randomUUID();
        repository.insertSeat(new SeatWriteRecord(seatId, roomId, request.code(), request.socketType(), true));

        // 房内可用座位集合变了，房间版本必须递增；版本条件更新返回 0 说明并发改动，整体回滚
        if (repository.bumpRoomVersion(roomId, request.expectedVersion()) != 1) {
            throw new StaleResourceVersionException(roomId, request.expectedVersion());
        }

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("seatId", seatId.toString());
        after.put("code", request.code());
        after.put("socketType", request.socketType().name());
        after.put("enabled", true);

        // 房间级历史：记录"这一版房间包含哪个座位"
        repository.insertVersionHistory(roomId, null, request.expectedVersion() + 1, "SEAT_CREATE",
                "{}", write(after), actorId, now);
        // 座位级历史：记录该座位自己的第 1 版
        repository.insertVersionHistory(roomId, seatId, 1L, "SEAT_CREATE",
                "{}", write(after), actorId, now);

        return seatId;
    }

    private String write(Map<String, Object> value) {
        return json.writeValueAsString(value);
    }
}
