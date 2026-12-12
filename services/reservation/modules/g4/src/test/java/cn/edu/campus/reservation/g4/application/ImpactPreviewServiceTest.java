package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.ResourceChangeView;
import cn.edu.campus.reservation.g4.persistence.ImpactPreviewRepository;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.ItemRow;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.PreviewRow;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningData;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatDetailRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.ImpactEffect;
import cn.edu.campus.reservation.g4.domain.model.ImpactedClaim;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDate;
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
 * 预览编排：范围、版本、凭证生命周期。
 *
 * <p>这些用例的价值在于把三类"看起来都对"的错误挡住：
 * 越权房间用 404 而不是 403、过期令牌可读、他人的令牌可读。
 */
class ImpactPreviewServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");
    private static final UUID ROOM = uuid(10);
    private static final UUID SEAT = uuid(11);
    private static final UUID ME = uuid(90);
    private static final UUID OTHER = uuid(91);
    private static final UUID DEPT = uuid(50);
    private static final UUID OTHER_DEPT = uuid(51);

    private FakeQueryRepository queries;
    private FakePreviewRepository previews;
    private ImpactPreviewService service;

    @BeforeEach
    void setUp() {
        queries = new FakeQueryRepository();
        previews = new FakePreviewRepository();
        service = new ImpactPreviewService(queries, previews, JsonMapper.builder().build(), fixedAt(NOW));

        queries.room = new RoomRow(ROOM, 1L, "R302", "302 自习室", "三教", "东区",
                "CLASSROOM", 40, false, DEPT, true, NOW, NOW);
        queries.claims = List.of(
                claim(SEAT, NOW, NOW.plusSeconds(3600), SourceType.PERSONAL, 1),
                claim(null, NOW.plusSeconds(7200), NOW.plusSeconds(10800), SourceType.WHOLE, 2));
    }

    @Test
    @DisplayName("生成预览：写入凭证与明细，数量与摘要正确")
    void previewWritesHeaderAndItems() {
        var result = service.preview(manager(DEPT), ROOM, 1L,
                new ResourceChangeView.RoomUpdate(Map.of("enabled", false)));

        assertNotNull(result.token());
        assertEquals(2, result.affectedCount());
        assertEquals(1L, result.roomVersion());
        assertEquals(64, result.digest().length());
        assertEquals(2, result.firstPage().size());

        PreviewRow header = previews.headers.get(result.token());
        assertNotNull(header, "凭证必须落库，否则 P07 读不到");
        assertEquals(2, header.affectedCount());
        assertEquals(2, previews.items.get(result.token()).size());

        assertTrue(result.firstPage().stream()
                .allMatch(item -> item.effect() == ImpactEffect.CANCEL_SYSTEM));
    }

    @Test
    @DisplayName("房间不存在返回 404 语义的异常")
    void missingRoomIsNotFound() {
        assertThrows(RoomNotFoundException.class,
                () -> service.preview(manager(DEPT), uuid(999), 1L,
                        new ResourceChangeView.RoomUpdate(Map.of("enabled", false))));
    }

    @Test
    @DisplayName("版本不符拒绝：不能让预览基于旧版本生成")
    void staleVersionRejected() {
        assertThrows(StaleResourceVersionException.class,
                () -> service.preview(manager(DEPT), ROOM, 2L,
                        new ResourceChangeView.RoomUpdate(Map.of("enabled", false))));
    }

    @Test
    @DisplayName("不在范围的房间按不存在处理，不泄露存在性")
    void outOfScopeRoomIsNotFound() {
        // 房间属 DEPT，主体只有 OTHER_DEPT 的 room:manage
        assertThrows(RoomNotFoundException.class,
                () -> service.preview(manager(OTHER_DEPT), ROOM, 1L,
                        new ResourceChangeView.RoomUpdate(Map.of("enabled", false))));
    }

    @Test
    @DisplayName("没有任何影响的变更仍要发凭证：管理员需要一个明确的 0 条确认")
    void noImpactStillIssuesToken() {
        var result = service.preview(manager(DEPT), ROOM, 1L,
                new ResourceChangeView.RoomUpdate(Map.of("name", "改名")));

        assertEquals(0, result.affectedCount());
        assertNotNull(previews.headers.get(result.token()));
        assertTrue(previews.items.get(result.token()).isEmpty());
    }

    @Test
    @DisplayName("明细：过期令牌不可读")
    void expiredTokenIsNotReadable() {
        var result = service.preview(manager(DEPT), ROOM, 1L,
                new ResourceChangeView.RoomUpdate(Map.of("enabled", false)));

        ImpactPreviewService laterService = new ImpactPreviewService(queries, previews,
                JsonMapper.builder().build(),
                fixedAt(NOW.plus(ImpactPreviewService.TOKEN_TTL).plusSeconds(1)));

        assertThrows(PreviewNotFoundException.class,
                () -> laterService.readItems(manager(DEPT), result.token(), PageRequest.firstPage()));
    }

    @Test
    @DisplayName("明细：他人令牌不可读")
    void otherActorTokenIsNotReadable() {
        var result = service.preview(manager(DEPT), ROOM, 1L,
                new ResourceChangeView.RoomUpdate(Map.of("enabled", false)));

        assertThrows(PreviewNotFoundException.class,
                () -> service.readItems(principal(OTHER, DEPT), result.token(), PageRequest.firstPage()));
    }

    @Test
    @DisplayName("明细分页返回所属房间与总数")
    void readItemsReturnsPage() {
        var result = service.preview(manager(DEPT), ROOM, 1L,
                new ResourceChangeView.RoomUpdate(Map.of("enabled", false)));

        ImpactPreviewService.ItemsResult items = service.readItems(
                manager(DEPT), result.token(), PageRequest.of(1, 1));

        assertEquals(ROOM, items.roomId());
        assertEquals(1, items.items().items().size());
        assertEquals(2, items.items().total());
    }

    // ------------------------------------------------------------------

    private static Clock fixedAt(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static UUID uuid(int suffix) {
        return UUID.fromString("00000000-0000-4000-8000-" + String.format("%012d", suffix));
    }

    private static CampusPrincipal manager(UUID departmentId) {
        return principal(ME, departmentId);
    }

    private static CampusPrincipal principal(UUID userId, UUID departmentId) {
        List<CampusPrincipal.Grant> grants = List.of(new CampusPrincipal.Grant("room:manage",
                Map.of("kind", "DEPARTMENT", "departmentId", departmentId.toString())));
        return new CampusPrincipal(userId, "管理员", departmentId, "1", "1", grants, false,
                "2030-01-01T00:00:00Z");
    }

    private static ClaimRecord claim(UUID seatId, Instant start, Instant end,
                                     SourceType sourceType, int seq) {
        return new ClaimRecord(uuid(100 + seq), 1L, ROOM, seatId, sourceType, uuid(200 + seq),
                start, end, ClaimState.ACTIVE, start, null, "来源", null, 1L, uuid(300 + seq));
    }

    private static final class FakePreviewRepository implements ImpactPreviewRepository {

        final Map<UUID, PreviewRow> headers = new LinkedHashMap<>();
        final Map<UUID, List<ItemRow>> items = new LinkedHashMap<>();

        @Override
        public void insertPreview(PreviewRow preview, List<ItemRow> rows) {
            headers.put(preview.id(), preview);
            items.put(preview.id(), List.copyOf(rows));
        }

        @Override
        public Optional<PreviewRow> findPreview(UUID previewId) {
            return Optional.ofNullable(headers.get(previewId));
        }

        @Override
        public PageSlice<ItemRow> readItems(UUID previewId, PageRequest page) {
            List<ItemRow> all = items.getOrDefault(previewId, List.of());
            List<ItemRow> slice = all.stream().skip(page.offset()).limit(page.pageSize()).toList();
            return new PageSlice<>(slice, all.size());
        }

        @Override
        public int deleteExpired(Instant now) {
            return 0;
        }
    }

    private static final class FakeQueryRepository implements ResourceQueryRepository {

        RoomRow room;
        List<ClaimRecord> claims = new ArrayList<>();

        @Override
        public PageSlice<RoomRow> searchRooms(ResourceScope scope, AvailabilityQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<RoomRow> findRoom(UUID roomId) {
            return room != null && room.id().equals(roomId) ? Optional.of(room) : Optional.empty();
        }

        @Override
        public List<SeatRow> findSeats(UUID roomId) {
            return List.of();
        }

        @Override
        public PageSlice<SeatRow> searchSeats(ResourceScope scope, AvailabilityQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<RoomRow> searchAdminRooms(ResourceScope scope, String keyword, Boolean enabled,
                                                   UUID departmentId, String roomType, PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<OpeningData> loadOpening(UUID roomId, LocalDate fromDate, LocalDate toDate) {
            return Optional.empty();
        }

        @Override
        public List<ClaimRow> findActiveClaims(UUID roomId, Instant from, Instant to) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ClaimRecord> findAllActiveClaims(UUID roomId) {
            return claims;
        }

        @Override
        public Optional<SeatRow> findSeat(UUID seatId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<SeatDetailRow> searchAdminSeats(UUID roomId, Boolean enabled, String seatCode,
                                                         String socketType, PageRequest page) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<SeatDetailRow> findSeatDetail(UUID seatId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PageSlice<ClaimDetail> searchClaims(UUID roomId, Instant start, Instant end,
                UUID seatId, SourceType sourceType, ClaimState state, PageRequest page) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

        @Override
        public Optional<ClaimDetail> findClaimDetail(UUID claimId) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

        @Override
        public PageSlice<HistoryRow> readHistory(UUID claimId, PageRequest page) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

        @Override
        public Map<UUID, List<HistoryRow>> readRecentHistory(List<UUID> claimIds, int limitPerClaim) {
            throw new UnsupportedOperationException("本测试不涉及追溯查询");
        }

    }
}
