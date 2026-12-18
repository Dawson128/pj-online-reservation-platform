package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.AdminRestrictionService;
import cn.edu.campus.reservation.g4.application.ClaimNotFoundException;
import cn.edu.campus.reservation.g4.application.RestrictionNotReleasableException;
import cn.edu.campus.reservation.g4.application.StaleResourceVersionException;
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
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 解除停用接口（G4-P13）的行为测试。 */
class AdminRestrictionControllerTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID CLAIM = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID ACTOR = UUID.fromString("44444444-4444-4444-8444-444444444444");

    private AdminRestrictionService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(AdminRestrictionService.class);
        mvc = MockMvcBuilders.standaloneSetup(new AdminRestrictionController(service, IdempotencyHttpFixture.newWrite()))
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
    @DisplayName("释放成功返回 200 与释放后的台账")
    void releaseReturnsClaim() throws Exception {
        when(service.release(any(), eq(CLAIM), anyLong(), any(),any())).thenReturn(traced());

        mvc.perform(post("/api/m1/admin/restrictions/{id}/release", CLAIM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"1","reason":"检修完成"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(CLAIM.toString()))
                .andExpect(jsonPath("$.data.state").value("RELEASED"))
                .andExpect(jsonPath("$.data.version").value("2"))
                .andExpect(jsonPath("$.data.source.type").value("ADMIN"))
                .andExpect(jsonPath("$.data.history.length()").value(1))
                .andExpect(jsonPath("$.traceId").isString());
    }

    @Test
    @DisplayName("非 ADMIN 来源映射 403")
    void nonAdminSourceMapsTo403() throws Exception {
        when(service.release(any(), eq(CLAIM), anyLong(), any(),any()))
                .thenThrow(new RestrictionNotReleasableException(CLAIM, SourceType.REPAIR));

        mvc.perform(post("/api/m1/admin/restrictions/{id}/release", CLAIM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"1","reason":"想直接解除"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SOURCE_NOT_RELEASABLE"));
    }

    @Test
    @DisplayName("版本不符映射 409")
    void staleVersionMapsTo409() throws Exception {
        when(service.release(any(), eq(CLAIM), anyLong(), any(),any()))
                .thenThrow(new StaleResourceVersionException(ROOM, 9L));

        mvc.perform(post("/api/m1/admin/restrictions/{id}/release", CLAIM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"9","reason":"x"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT_WITH_VERSION"));
    }

    @Test
    @DisplayName("台账不存在映射 404")
    void missingClaimMapsTo404() throws Exception {
        when(service.release(any(), eq(CLAIM), anyLong(), any(),any()))
                .thenThrow(new ClaimNotFoundException(CLAIM));

        mvc.perform(post("/api/m1/admin/restrictions/{id}/release", CLAIM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"1","reason":"x"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    @DisplayName("理由为空白映射 400")
    void blankReasonMapsTo400() throws Exception {
        mvc.perform(post("/api/m1/admin/restrictions/{id}/release", CLAIM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"1","reason":"   "}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("版本号不是十进制数字映射 400")
    void nonNumericVersionMapsTo400() throws Exception {
        mvc.perform(post("/api/m1/admin/restrictions/{id}/release", CLAIM).with(asManager())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"1.0","reason":"x"}
                                """))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------

    private static TracedClaim traced() {
        Instant now = Instant.parse("2026-12-20T02:00:00Z");
        ClaimDetail claim = new ClaimDetail(CLAIM, 2L, ROOM, null, SourceType.ADMIN,
                UUID.fromString("66666666-6666-4666-8666-666666666666"),
                Instant.parse("2026-12-20T01:00:00Z"), null, ClaimState.RELEASED, now, now,
                "管理员停用", "检修完成", 1L,
                UUID.fromString("88888888-8888-4888-8888-888888888888"), now, now);
        HistoryRow history = new HistoryRow(
                UUID.fromString("99999999-9999-4999-8999-999999999999"), ClaimState.RELEASED,
                now, now, "检修完成",
                UUID.fromString("88888888-8888-4888-8888-888888888888"), null, 1L);
        return new TracedClaim(claim, List.of(history));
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
