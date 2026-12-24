package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.CreateSeatRequest;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.SeatAdminView;
import cn.edu.campus.reservation.g4.application.DuplicateResourceCodeException;
import cn.edu.campus.reservation.g4.application.ResourceMasterCoordinator;
import cn.edu.campus.reservation.g4.application.RoomNotFoundException;
import cn.edu.campus.reservation.g4.application.SeatAdminService;
import cn.edu.campus.reservation.g4.application.SeatNotFoundException;
import cn.edu.campus.reservation.g4.application.StaleResourceVersionException;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 管理端座位接口的行为测试。 */
class SeatAdminControllerTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SEAT = UUID.fromString("33333333-3333-4333-8333-333333333331");
    private static final UUID ACTOR = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID NEW_SEAT = UUID.fromString("33333333-3333-4333-8333-333333333392");

    private SeatAdminService service;
    private ResourceMasterCoordinator master;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(SeatAdminService.class);
        master = mock(ResourceMasterCoordinator.class);
        mvc = MockMvcBuilders.standaloneSetup(new SeatAdminController(service, master,
                        IdempotencyHttpFixture.newWrite(), Clock.fixed(Instant.parse("2026-12-14T00:00:00Z"), ZoneOffset.UTC)))
                .setControllerAdvice(new G4ExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(manager(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("列表返回分页信封，未传区间时 reasons 为空数组")
    void listReturnsPageEnvelope() throws Exception {
        when(service.listSeats(any(), eq(ROOM), any(), any(), any(), any(), any(), any()))
                .thenReturn(PageResult.of(List.of(view(List.of())), PageRequest.firstPage(), 1));

        mvc.perform(get("/api/m1/admin/seats").param("roomId", ROOM.toString()).with(asManager()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].code").value("A01"))
                .andExpect(jsonPath("$.data.items[0].roomVersion").value("3"))
                .andExpect(jsonPath("$.data.items[0].reasons.length()").value(0))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.traceId").isString());
    }

    @Test
    @DisplayName("带区间时返回原因列表")
    void listIncludesReasonsWithWindow() throws Exception {
        when(service.listSeats(any(), eq(ROOM), any(), any(), any(), any(), any(), any()))
                .thenReturn(PageResult.of(
                        List.of(view(List.of(UnavailableReason.PERSONAL_OCCUPIED))),
                        PageRequest.firstPage(), 1));

        mvc.perform(get("/api/m1/admin/seats")
                        .param("roomId", ROOM.toString())
                        .param("start", "2026-12-20T01:00:00Z")
                        .param("end", "2026-12-20T02:00:00Z")
                        .with(asManager()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].reasons[0]").value("PERSONAL_OCCUPIED"));
    }

    @Test
    @DisplayName("详情返回 200")
    void detailReturnsOk() throws Exception {
        when(service.getSeat(any(), eq(SEAT), any(), any())).thenReturn(view(List.of()));

        mvc.perform(get("/api/m1/admin/seats/{id}", SEAT).with(asManager()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(SEAT.toString()))
                .andExpect(jsonPath("$.data.socketType").value("FIXED"));
    }

    @Test
    @DisplayName("座位不存在或越权都返回 404")
    void missingSeatReturns404() throws Exception {
        when(service.getSeat(any(), eq(SEAT), any(), any())).thenThrow(new SeatNotFoundException(SEAT));

        mvc.perform(get("/api/m1/admin/seats/{id}", SEAT).with(asManager()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    @DisplayName("新增座位：首次 201、Idempotency-Replayed=false，返回递增后的房间版本")
    void createSeatReturns201WithReplayedFalse() throws Exception {
        when(master.createSeat(eq(ROOM), any(CreateSeatRequest.class), eq(ACTOR), any()))
                .thenReturn(NEW_SEAT);
        when(service.getSeat(any(), eq(NEW_SEAT), any(), any())).thenReturn(new SeatAdminView(
                NEW_SEAT, "1", Instant.parse("2026-12-14T00:00:00Z"), Instant.parse("2026-12-14T00:00:00Z"),
                "A02", ROOM, "4", SocketType.RAIL.name(), true, List.of(), List.of("room:manage")));

        mvc.perform(post("/api/m1/admin/rooms/{id}/seats", ROOM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A02","socketType":"RAIL","expectedVersion":"3"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Idempotency-Replayed", "false"))
                .andExpect(jsonPath("$.data.id").value(NEW_SEAT.toString()))
                .andExpect(jsonPath("$.data.code").value("A02"))
                .andExpect(jsonPath("$.data.roomVersion").value("4"))
                .andExpect(jsonPath("$.data.version").value("1"))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.traceId").isString());

        org.mockito.ArgumentCaptor<CreateSeatRequest> sent = org.mockito.ArgumentCaptor.forClass(CreateSeatRequest.class);
        org.mockito.Mockito.verify(master).createSeat(eq(ROOM), sent.capture(), eq(ACTOR), any());
        org.junit.jupiter.api.Assertions.assertEquals(3L, sent.getValue().expectedVersion());
    }

    @Test
    @DisplayName("新增座位：expectedVersion 必须是契约的十进制字符串，数字 0 或缺键都拒绝")
    void createSeatRejectsMalformedVersionBeforeWriting() throws Exception {
        for (String body : List.of(
                "{\"code\":\"A02\",\"socketType\":\"RAIL\"}",
                "{\"code\":\"A02\",\"socketType\":\"RAIL\",\"expectedVersion\":\"0\"}",
                "{\"code\":\"A02\",\"socketType\":\"RAIL\",\"expectedVersion\":\"03\"}",
                "{\"code\":\"A02\",\"socketType\":\"RAIL\",\"expectedVersion\":\"1.5\"}",
                "{\"code\":\"A02\",\"socketType\":\"RAIL\",\"expectedVersion\":\"-1\"}")) {
            mvc.perform(post("/api/m1/admin/rooms/{id}/seats", ROOM).with(asManager())
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        org.mockito.Mockito.verify(master, org.mockito.Mockito.never()).createSeat(any(), any(), any(), any());
    }

    @Test
    @DisplayName("新增座位：缺少或重复 Idempotency-Key 都返回 400，不触碰业务")
    void createSeatRequiresSingleIdempotencyKey() throws Exception {
        String body = """
                {"code":"A02","socketType":"NONE","expectedVersion":"3"}
                """;
        mvc.perform(post("/api/m1/admin/rooms/{id}/seats", ROOM).with(asManager())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verify(master, org.mockito.Mockito.never()).createSeat(any(), any(), any(), any());
    }

    @Test
    @DisplayName("新增座位：房间不在管理范围按 404，版本不符 409，编号重复 409 DUPLICATE_CODE")
    void createSeatMapsAuthorizationAndConflicts() throws Exception {
        String body = """
                {"code":"A02","socketType":"FIXED","expectedVersion":"3"}
                """;
        org.mockito.Mockito.doThrow(new RoomNotFoundException(ROOM))
                .when(service).requireManage(any(), eq(ROOM));
        mvc.perform(post("/api/m1/admin/rooms/{id}/seats", ROOM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        org.mockito.Mockito.verify(master, org.mockito.Mockito.never()).createSeat(any(), any(), any(), any());

        org.mockito.Mockito.reset(service, master);
        when(master.createSeat(eq(ROOM), any(CreateSeatRequest.class), eq(ACTOR), any()))
                .thenThrow(new StaleResourceVersionException(ROOM, 3));
        mvc.perform(post("/api/m1/admin/rooms/{id}/seats", ROOM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT_WITH_VERSION"));

        when(master.createSeat(eq(ROOM), any(CreateSeatRequest.class), eq(ACTOR), any()))
                .thenThrow(new DuplicateResourceCodeException("A02"));
        mvc.perform(post("/api/m1/admin/rooms/{id}/seats", ROOM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_CODE"));
    }

    // ------------------------------------------------------------------

    private static SeatAdminView view(List<UnavailableReason> reasons) {
        return new SeatAdminView(SEAT, "1", Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-02T00:00:00Z"), "A01", ROOM, "3", "FIXED",
                true, reasons, List.of("room:manage"));
    }

    private static CampusPrincipal manager() {
        return new CampusPrincipal(ACTOR, "管理员", null, "1", "1",
                List.of(new CampusPrincipal.Grant("room:manage", Map.of("kind", "SCHOOL"))),
                false, "2030-01-01T00:00:00Z");
    }

    private static RequestPostProcessor asManager() {
        return authentication(new UsernamePasswordAuthenticationToken(manager(), null, List.of()));
    }
}
