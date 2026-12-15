package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.CreateRoomRequest;
import cn.edu.campus.reservation.g4.application.DuplicateResourceCodeException;
import cn.edu.campus.reservation.g4.application.ResourceMasterCoordinator;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理端房间接口的行为测试（MockMvc standalone）。
 *
 * <p>不启动 Spring 上下文、不连库：只验证 URL 映射、参数解析、JSON 形状与错误映射。
 * 真实的授权过滤由 security 过滤器负责，这里用注入主体模拟"已通过门禁"。
 */
class RoomAdminControllerTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID ACTOR = UUID.fromString("44444444-4444-4444-8444-444444444444");

    private ResourceQueryRepository queries;
    private ResourceMasterCoordinator master;
    private MockMvc mvc;

    private static final RoomRow ROOM_ROW = new RoomRow(
            ROOM, 3L, "R302", "302 自习室", "三教", "东区",
            "CLASSROOM", 40, true, null, true,
            Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-02T00:00:00Z"));

    @BeforeEach
    void setUp() {
        queries = mock(ResourceQueryRepository.class);
        master = mock(ResourceMasterCoordinator.class);
        mvc = MockMvcBuilders.standaloneSetup(new RoomAdminController(queries, master, IdempotencyHttpFixture.newWrite(),
                        mock(cn.edu.campus.reservation.g4.application.G5DepartmentClient.class)))
                .setControllerAdvice(new G4ExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        // standalone MockMvc 不经过 security 过滤器，主体需要直接放进上下文
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(manager(), null, List.of()));
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static CampusPrincipal manager() {
        return new CampusPrincipal(ACTOR, "管理员", null, "1", "1",
                List.of(new CampusPrincipal.Grant("room:manage", Map.of("kind", "SCHOOL"))),
                false, "2030-01-01T00:00:00Z");
    }

    private static RequestPostProcessor asManager() {
        CampusPrincipal principal = manager();
        return authentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @Test
    void systemScopeDoesNotGrantRoomBusinessAccess() throws Exception {
        for (String action : List.of("system:manage", "room:manage")) {
            CampusPrincipal principal = new CampusPrincipal(ACTOR, "system fixture", null, "1", "1",
                    List.of(new CampusPrincipal.Grant(action, Map.of("kind", "SYSTEM"))), false,
                    "2030-01-01T00:00:00Z");
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(principal, null, List.of()));
            mvc.perform(get("/api/m1/admin/rooms/{id}", ROOM)).andExpect(status().isForbidden());
        }
        org.mockito.Mockito.verify(queries, org.mockito.Mockito.never()).findRoom(any());
    }

    @Test
    void detailReturnsOkEnvelopeWithStringVersion() throws Exception {
        when(queries.findRoom(ROOM)).thenReturn(Optional.of(ROOM_ROW));
        when(queries.loadOpening(any(), any(), any())).thenReturn(Optional.empty());

        mvc.perform(get("/api/m1/admin/rooms/{id}", ROOM).with(asManager()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("R302"))
                .andExpect(jsonPath("$.data.version").value("3"))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.opening.version").value(1))
                .andExpect(jsonPath("$.traceId").isString());
    }

    @Test
    void unknownRoomReturns404() throws Exception {
        when(queries.findRoom(ROOM)).thenReturn(Optional.empty());

        mvc.perform(get("/api/m1/admin/rooms/{id}", ROOM).with(asManager()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void createReturns201WithCreatedRoom() throws Exception {
        when(master.createRoom(any(CreateRoomRequest.class), any(), any())).thenReturn(ROOM);
        when(queries.findRoom(ROOM)).thenReturn(Optional.of(ROOM_ROW));
        when(queries.loadOpening(any(), any(), any())).thenReturn(Optional.empty());

        String body = """
                {"code":"R302","name":"302 自习室","location":"三教","area":"东区",
                 "type":"CLASSROOM","capacity":40,"schoolWide":true,"deptId":null}
                """;

        mvc.perform(post("/api/m1/admin/rooms").with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(ROOM.toString()));
    }

    @Test
    void duplicateCodeMapsTo409() throws Exception {
        when(master.createRoom(any(CreateRoomRequest.class), any(), any()))
                .thenThrow(new DuplicateResourceCodeException("R302"));

        String body = """
                {"code":"R302","name":"302 自习室","location":"三教","area":"东区",
                 "type":"CLASSROOM","capacity":40,"schoolWide":true,"deptId":null}
                """;

        mvc.perform(post("/api/m1/admin/rooms").with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_CODE"));
    }

    @Test
    void invalidBodyMapsTo400() throws Exception {
        // schoolWide=true 却带院系：构造期就该拒绝
        String body = """
                {"code":"R302","name":"302 自习室","location":"三教","area":"东区",
                 "type":"CLASSROOM","capacity":40,"schoolWide":true,
                 "deptId":"11111111-1111-4111-8111-111111111111"}
                """;

        mvc.perform(post("/api/m1/admin/rooms").with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listReturnsPageEnvelope() throws Exception {
        when(queries.searchAdminRooms(any(), any(), any(), any(), any(), any()))
                .thenReturn(new PageSlice<>(List.of(ROOM_ROW), 1));
        when(queries.loadOpening(any(), any(), any())).thenReturn(Optional.empty());

        mvc.perform(get("/api/m1/admin/rooms").with(asManager()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.asOf").isString());
    }
}
