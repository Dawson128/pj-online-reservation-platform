package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.application.ClaimNotFoundException;
import cn.edu.campus.reservation.g4.application.ClaimTraceService;
import cn.edu.campus.reservation.g4.application.TracedClaim;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 台账追溯接口（G4-P14 / P15）的行为测试。 */
class ClaimTraceControllerTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID CLAIM = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID ACTOR = UUID.fromString("44444444-4444-4444-8444-444444444444");

    private ClaimTraceService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(ClaimTraceService.class);
        mvc = MockMvcBuilders.standaloneSetup(new ClaimTraceController(service))
                .setControllerAdvice(new G4ExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(tracer(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("按房间追溯返回分页台账，含历史")
    void listsClaims() throws Exception {
        when(service.searchClaims(any(), eq(ROOM), any(), any(), any(), any(), any(), any()))
                .thenReturn(PageResult.of(List.of(traced()), PageRequest.firstPage(), 1));

        mvc.perform(get("/api/m1/admin/rooms/{id}/claims", ROOM).with(asTracer())
                        .param("start", "2026-12-20T00:00:00Z")
                        .param("end", "2026-12-21T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].state").value("RELEASED"))
                .andExpect(jsonPath("$.data.items[0].history.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].releaseReason").value("检修完成"))
                .andExpect(jsonPath("$.data.items[0].history[0].reason").value("检修完成"))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @ParameterizedTest
    @CsvSource({"合成测试取消说明,个人预约已释放", "本人取消附加说明,个人预约已释放", "本人取消,本人取消",
            "未签到取消,未签到取消", "系统取消,系统取消", "到期完成,到期完成"})
    @DisplayName("A1-04 个人台账与内嵌历史只保留固定释放原因")
    void personalReleaseCategories(String stored, String expected) throws Exception {
        Instant now = Instant.parse("2026-12-20T02:00:00Z");
        ClaimDetail claim = new ClaimDetail(CLAIM, 2L, ROOM, UUID.randomUUID(), SourceType.PERSONAL,
                UUID.randomUUID(), now.plusSeconds(3600), now.plusSeconds(7200), ClaimState.RELEASED,
                now.minusSeconds(30), now, "个人预约", stored, 2L, UUID.randomUUID(), now, now);
        var row = new HistoryRow(UUID.randomUUID(), ClaimState.RELEASED, now, now, stored,
                claim.operationId(), UUID.randomUUID(), 2L);
        when(service.searchClaims(any(), eq(ROOM), any(), any(), any(), any(), any(), any()))
                .thenReturn(PageResult.of(List.of(new TracedClaim(claim, List.of(row))), PageRequest.firstPage(), 1));

        mvc.perform(get("/api/m1/admin/rooms/{id}/claims", ROOM).with(asTracer())
                        .param("start", "2026-12-20T00:00:00Z")
                        .param("end", "2026-12-21T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].releaseReason").value(expected))
                .andExpect(jsonPath("$.data.items[0].history[0].reason").value(expected))
                .andExpect(jsonPath("$.data.items[0].history[0].sourceVersion").value("2"));
    }

    @Test
    @DisplayName("缺 start 时 400（契约要求必填）")
    void missingStartIsBadRequest() throws Exception {
        mvc.perform(get("/api/m1/admin/rooms/{id}/claims", ROOM).with(asTracer())
                        .param("end", "2026-12-21T00:00:00Z"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("sourceType 传审计来源返回 400")
    void auditSourceTypeIsBadRequest() throws Exception {
        when(service.searchClaims(any(), eq(ROOM), any(), any(), any(), eq("ACCOUNT"), any(), any()))
                .thenThrow(new IllegalArgumentException("sourceType 只接受资源来源"));

        mvc.perform(get("/api/m1/admin/rooms/{id}/claims", ROOM).with(asTracer())
                        .param("start", "2026-12-20T00:00:00Z")
                        .param("end", "2026-12-21T00:00:00Z")
                        .param("sourceType", "ACCOUNT"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("历史分页返回条目")
    void readsHistory() throws Exception {
        when(service.readHistory(any(), eq(CLAIM), any()))
                .thenReturn(PageResult.of(List.of(history()), PageRequest.firstPage(), 1));

        mvc.perform(get("/api/m1/admin/claims/{id}/history", CLAIM).with(asTracer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].state").value("RELEASED"))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    @DisplayName("台账不存在返回 404")
    void missingClaimIsNotFound() throws Exception {
        when(service.readHistory(any(), eq(CLAIM), any())).thenThrow(new ClaimNotFoundException(CLAIM));

        mvc.perform(get("/api/m1/admin/claims/{id}/history", CLAIM).with(asTracer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    // ------------------------------------------------------------------

    private static TracedClaim traced() {
        Instant now = Instant.parse("2026-12-20T02:00:00Z");
        ClaimDetail claim = new ClaimDetail(CLAIM, 2L, ROOM, null, SourceType.ADMIN,
                UUID.fromString("66666666-6666-4666-8666-666666666666"),
                Instant.parse("2026-12-20T01:00:00Z"), null, ClaimState.RELEASED, now, now,
                "管理员停用", "检修完成", 1L,
                UUID.fromString("88888888-8888-4888-8888-888888888888"), now, now);
        return new TracedClaim(claim, List.of(history()));
    }

    private static HistoryRow history() {
        Instant now = Instant.parse("2026-12-20T02:00:00Z");
        return new HistoryRow(UUID.fromString("99999999-9999-4999-8999-999999999999"),
                ClaimState.RELEASED, now, now, "检修完成",
                UUID.fromString("88888888-8888-4888-8888-888888888888"), null, 1L);
    }

    private static CampusPrincipal tracer() {
        return new CampusPrincipal(ACTOR, "追溯员", null, "1", "1",
                List.of(new CampusPrincipal.Grant("resource:trace", Map.of("kind", "SCHOOL"))),
                false, "2030-01-01T00:00:00Z");
    }

    private static RequestPostProcessor asTracer() {
        return authentication(new UsernamePasswordAuthenticationToken(tracer(), null, List.of()));
    }
}
