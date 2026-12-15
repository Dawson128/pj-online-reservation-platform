package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.CreateRoomRequest;
import cn.edu.campus.reservation.g4.api.CreateSeatRequest;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatWriteRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SourceCursorRow;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 建房间 / 建座位的编排测试。
 *
 * <p>重点验证三件事：编号重复要拒绝、房间版本不符要拒绝、加座位必须让房间版本递增。
 * 真实唯一约束与版本条件更新由 SQL 真机脚本与迁移验证覆盖，这里只验证编排顺序与分支。
 */
class ResourceMasterCoordinatorTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID ACTOR = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");

    private FakeMasterRepository repository;
    private ResourceMasterCoordinator coordinator;

    @BeforeEach
    void setUp() {
        repository = new FakeMasterRepository();
        repository.room = new RoomRow(ROOM, 3L, "R302", "302 自习室", "三教", "东区",
                "CLASSROOM", 40, true, null, true, NOW, NOW);
        coordinator = new ResourceMasterCoordinator(repository, new ObjectMapper());
    }

    private static CreateRoomRequest roomRequest(String code, boolean schoolWide, UUID deptId) {
        return new CreateRoomRequest(code, "自习室", "三教", "东区", "CLASSROOM", 40, schoolWide, deptId);
    }

    @Test
    void createRoomWritesRecordAndHistory() {
        UUID id = coordinator.createRoom(roomRequest("R-900", true, null), ACTOR, NOW);

        assertEquals(1, repository.rooms.size());
        assertEquals("R-900", repository.rooms.get(0).code());
        assertEquals(1, repository.history.size(), "建房间要留一条版本历史");
        assertEquals("ROOM_CREATE", repository.history.get(0));
        assertEquals(id, repository.rooms.get(0).id());
    }

    @Test
    void duplicateRoomCodeIsRejected() {
        repository.existingRoomCodes.add("R-900");

        assertThrows(DuplicateResourceCodeException.class,
                () -> coordinator.createRoom(roomRequest("R-900", true, null), ACTOR, NOW));
        assertTrue(repository.rooms.isEmpty(), "被拒绝的请求不得写入");
    }

    @Test
    void createSeatBumpsRoomVersionAndWritesTwoHistoryRows() {
        UUID seatId = coordinator.createSeat(ROOM,
                new CreateSeatRequest("A-99", SocketType.FIXED, 3L), ACTOR, NOW);

        assertEquals(1, repository.seats.size());
        assertEquals(4L, repository.room.version(), "房内新增座位必须让房间版本递增");
        assertEquals(2, repository.history.size(), "房间级与座位级各一条历史");
        assertEquals(seatId, repository.seats.get(0).id());
    }

    @Test
    void staleRoomVersionIsRejected() {
        assertThrows(StaleResourceVersionException.class,
                () -> coordinator.createSeat(ROOM,
                        new CreateSeatRequest("A-99", SocketType.FIXED, 2L), ACTOR, NOW));
        assertTrue(repository.seats.isEmpty());
    }

    @Test
    void duplicateSeatCodeIsRejected() {
        repository.existingSeatCodes.add("A-99");

        assertThrows(DuplicateResourceCodeException.class,
                () -> coordinator.createSeat(ROOM,
                        new CreateSeatRequest("A-99", SocketType.FIXED, 3L), ACTOR, NOW));
        assertTrue(repository.seats.isEmpty());
    }

    @Test
    void missingRoomIsRejected() {
        repository.room = null;

        assertThrows(RoomNotFoundException.class,
                () -> coordinator.createSeat(ROOM,
                        new CreateSeatRequest("A-99", SocketType.FIXED, 3L), ACTOR, NOW));
    }

    @Test
    void schoolWideWithDepartmentIsRejectedAtConstruction() {
        assertThrows(IllegalArgumentException.class,
                () -> roomRequest("R-901", true, UUID.randomUUID()));
        assertThrows(IllegalArgumentException.class,
                () -> roomRequest("R-902", false, null));
    }

    /** 只实现本测试用到的主数据写入；占用相关方法抛异常，防止误用。 */
    private static final class FakeMasterRepository implements ResourceWriteRepository {

        private final List<RoomWriteRecord> rooms = new ArrayList<>();
        private final List<SeatWriteRecord> seats = new ArrayList<>();
        private final List<String> history = new ArrayList<>();
        private final List<String> existingRoomCodes = new ArrayList<>();
        private final List<String> existingSeatCodes = new ArrayList<>();
        private RoomRow room;

        @Override
        public Optional<RoomRow> lockRoom(UUID roomId) {
            return Optional.ofNullable(room);
        }

        @Override
        public boolean roomCodeExists(String code) {
            return existingRoomCodes.contains(code);
        }

        @Override
        public void insertRoom(RoomWriteRecord record) {
            rooms.add(record);
        }

        @Override
        public boolean seatCodeExists(String code) {
            return existingSeatCodes.contains(code);
        }

        @Override
        public void insertSeat(SeatWriteRecord record) {
            seats.add(record);
        }

        @Override
        public int bumpRoomVersion(UUID roomId, long expectedVersion) {
            if (room == null || room.version() != expectedVersion) {
                return 0;
            }
            room = new RoomRow(room.id(), room.version() + 1, room.code(), room.name(), room.location(),
                    room.area(), room.roomType(), room.capacity(), room.schoolWide(),
                    room.departmentId(), room.enabled(), room.createdAt(), room.updatedAt());
            return 1;
        }

        @Override
        public void insertVersionHistory(UUID roomId, UUID seatId, long version, String action,
                                         String beforeState, String afterState, UUID actorId, Instant changedAt) {
            history.add(action);
        }

        @Override
        public Optional<ClaimRecord> findClaim(SourceType sourceType, UUID sourceId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<SourceCursorRow> findCursor(SourceType sourceType, UUID sourceId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ClaimRecord> findActiveWholeClaims(UUID roomId, Instant from, Instant to) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<OperationResultRow> findOperationResult(UUID operationId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertClaim(ClaimRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int releaseClaim(UUID claimId, long expectedVersion, Instant releasedAt, String releaseReason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int invalidateClaim(UUID claimId, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertHistory(UUID claimId, UUID eventId, ClaimState state, Instant effectiveAt,
                                  Instant processedAt, String reason, UUID operationId, long sourceVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void upsertCursor(SourceType sourceType, UUID sourceId, UUID roomId, long maxVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertOperationResult(OperationResultRow row) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ClaimRecord> findClaimById(UUID claimId) {
            throw new UnsupportedOperationException("本测试不涉及按台账主键查询");
        }

    }
}
