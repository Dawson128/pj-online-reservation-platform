package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.application.ImpactPreviewService;
import cn.edu.campus.reservation.g4.application.ImpactPreviewService.ItemsResult;
import cn.edu.campus.reservation.g4.application.ImpactPreviewService.PreviewResult;
import cn.edu.campus.reservation.g4.application.PreviewNotFoundException;
import cn.edu.campus.reservation.g4.application.StaleResourceVersionException;
import cn.edu.campus.reservation.g4.domain.model.ImpactEffect;
import cn.edu.campus.reservation.g4.domain.model.ImpactedClaim;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.ItemRow;
import cn.edu.campus.reservation.g4.api.PageResult;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 影响预览接口的行为测试：状态码、信封形状、错误映射。 */
class ImpactPreviewControllerTest {

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID TOKEN = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID ACTOR = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final String DIGEST = "0".repeat(64);

    private ImpactPreviewService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(ImpactPreviewService.class);
        mvc = MockMvcBuilders.standaloneSetup(new ImpactPreviewController(service))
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
    @DisplayName("生成预览返回 token、摘要与第一页明细")
    void previewReturnsToken() throws Exception {
        when(service.preview(any(), eq(ROOM), anyLong(), any())).thenReturn(result(1));

        mvc.perform(post("/api/m1/admin/rooms/{id}/impact-preview", ROOM).with(asManager())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"3","change":{"kind":"ROOM_UPDATE","values":{"enabled":false}}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").value(TOKEN.toString()))
                .andExpect(jsonPath("$.data.roomVersion").value("3"))
                .andExpect(jsonPath("$.data.affectedCount").value(1))
                .andExpect(jsonPath("$.data.digest").value(DIGEST))
                .andExpect(jsonPath("$.data.impacts.items[0].source.type").value("PERSONAL"))
                .andExpect(jsonPath("$.data.impacts.items[0].effect").value("CANCEL_SYSTEM"))
                .andExpect(jsonPath("$.data.impacts.total").value(1));
    }

    @Test
    @DisplayName("版本不符映射 409")
    void staleVersionMapsTo409() throws Exception {
        when(service.preview(any(), eq(ROOM), anyLong(), any()))
                .thenThrow(new StaleResourceVersionException(ROOM, 9L));

        mvc.perform(post("/api/m1/admin/rooms/{id}/impact-preview", ROOM).with(asManager())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"9","change":{"kind":"ROOM_UPDATE","values":{"enabled":false}}}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT_WITH_VERSION"));
    }

    @Test
    @DisplayName("RESTRICT 的 end 不晚于 start 映射 400")
    void illegalRestrictMapsTo400() throws Exception {
        mvc.perform(post("/api/m1/admin/rooms/{id}/impact-preview", ROOM).with(asManager())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"3","change":{"kind":"RESTRICT","seatId":null,
                                 "start":"2026-12-20T01:00:00Z","end":"2026-12-20T01:00:00Z","reason":"x"}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("expectedVersion 非数字字符串映射 400")
    void nonNumericVersionMapsTo400() throws Exception {
        mvc.perform(post("/api/m1/admin/rooms/{id}/impact-preview", ROOM).with(asManager())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":"1.0","change":{"kind":"ROOM_UPDATE","values":{"name":"x"}}}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("明细翻页返回所属房间与分页字段")
    void itemsReturnPage() throws Exception {
        when(service.readItems(any(), eq(TOKEN), any()))
                .thenReturn(new ItemsResult(ROOM, PageResult.of(List.of(itemRow()), PageRequest.firstPage(), 3)));

        mvc.perform(get("/api/m1/admin/impact-previews/{id}/items", TOKEN).with(asManager()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].roomId").value(ROOM.toString()))
                .andExpect(jsonPath("$.data.items[0].source.id").isString())
                .andExpect(jsonPath("$.data.total").value(3));
    }

    @Test
    @DisplayName("过期或他人的令牌都是 404")
    void missingPreviewReturns404() throws Exception {
        when(service.readItems(any(), eq(TOKEN), any())).thenThrow(new PreviewNotFoundException(TOKEN));

        mvc.perform(get("/api/m1/admin/impact-previews/{id}/items", TOKEN).with(asManager()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    // ------------------------------------------------------------------

    private static PreviewResult result(int withItems) {
        List<ImpactedClaim> items = withItems == 0 ? List.of() : List.of(impact());
        return new PreviewResult(TOKEN, 3L, items.size(), DIGEST,
                Instant.parse("2026-12-20T01:05:00Z"), items, items.size());
    }

    private static ItemRow itemRow() {
        return new ItemRow(1, SourceType.PERSONAL,
                UUID.fromString("66666666-6666-4666-8666-666666666666"),
                UUID.fromString("33333333-3333-4333-8333-333333333331"),
                ImpactEffect.CANCEL_SYSTEM, "房间停用：维修",
                Instant.parse("2026-12-20T01:00:00Z"), 1L);
    }

    private static ImpactedClaim impact() {
        return new ImpactedClaim(SourceType.PERSONAL,
                UUID.fromString("66666666-6666-4666-8666-666666666666"),
                UUID.fromString("77777777-7777-4777-8777-777777777777"),
                UUID.fromString("33333333-3333-4333-8333-333333333331"),
                ImpactEffect.CANCEL_SYSTEM, "房间停用：维修",
                Instant.parse("2026-12-20T01:00:00Z"), 1L);
    }

    private static CampusPrincipal manager() {
        return new CampusPrincipal(ACTOR, "管理员", null, "1", "1",
                List.of(new CampusPrincipal.Grant("room:manage", Map.of("kind", "SYSTEM"))),
                false, "2030-01-01T00:00:00Z");
    }

    private static RequestPostProcessor asManager() {
        return authentication(new UsernamePasswordAuthenticationToken(manager(), null, List.of()));
    }
}
