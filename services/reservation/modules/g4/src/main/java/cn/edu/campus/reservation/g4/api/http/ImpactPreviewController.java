package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.ImpactPreviewRequest;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.application.ImpactPreviewService;
import cn.edu.campus.reservation.g4.application.ImpactPreviewService.ItemsResult;
import cn.edu.campus.reservation.g4.application.ImpactPreviewService.PreviewResult;
import cn.edu.campus.reservation.g4.domain.model.ImpactedClaim;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 影响预览：生成（G4-P06）、翻页读明细（G4-P07）。
 *
 * <p>P06 用 {@code POST} 只是因为变更正文太长放不进 query，<b>语义是只读的</b>：
 * 不改变任何房间/座位/台账，不要求幂等键，不产生 operationId。
 * 唯一写入的是预览凭证本身（五分钟有效），否则 P07 无从读取。
 *
 * <p>P07 的越权与过期<b>都返回 404</b>：区分二者等于告诉调用方"这个令牌存在过"。
 */
@RestController
@RequestMapping("/api/m1/admin")
@Profile("!shell")
public class ImpactPreviewController {

    private final ImpactPreviewService service;

    public ImpactPreviewController(ImpactPreviewService service) {
        this.service = service;
    }

    @PostMapping("/rooms/{id}/impact-preview")
    public HttpViews.OkResponse<HttpViews.ImpactPreviewView> preview(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestBody ImpactPreviewRequest body,
            HttpServletRequest request) {

        PreviewResult result = service.preview(
                principal, id, body.expectedVersionAsLong(), body.change());

        return new HttpViews.OkResponse<>(toView(result, id), TraceIds.of(request));
    }

    @GetMapping("/impact-previews/{id}/items")
    public HttpViews.OkResponse<HttpViews.PageView<HttpViews.ImpactView>> items(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize,
            HttpServletRequest request) {

        PageRequest paging = PageRequest.of(page == null ? 1 : page,
                pageSize == null ? PageRequest.DEFAULT_PAGE_SIZE : pageSize);

        ItemsResult result = service.readItems(principal, id, paging);
        List<HttpViews.ImpactView> items = result.items().items().stream()
                .map(item -> new HttpViews.ImpactView(
                        new HttpViews.RefView(item.sourceType().name(), item.sourceId().toString()),
                        result.roomId(),
                        item.seatId(),
                        item.effect().name(),
                        item.reason(),
                        item.effectiveAt()))
                .toList();

        return new HttpViews.OkResponse<>(
                new HttpViews.PageView<>(items, result.items().page(), result.items().pageSize(),
                        result.items().total(), Instant.now()),
                TraceIds.of(request));
    }

    // ------------------------------------------------------------------

    private HttpViews.ImpactPreviewView toView(PreviewResult result, UUID roomId) {
        List<HttpViews.ImpactView> items = result.firstPage().stream()
                .map(item -> impactView(item, roomId))
                .toList();
        // P06 固定返回第一页 100 条；total 给出真实总数，前端据此决定是否调 P07
        HttpViews.PageView<HttpViews.ImpactView> page = new HttpViews.PageView<>(
                items, 1, ImpactPreviewService.PREVIEW_PAGE_SIZE, result.total(), result.expiresAt());

        return new HttpViews.ImpactPreviewView(
                result.token().toString(),
                Long.toString(result.roomVersion()),
                result.affectedCount(),
                result.digest(),
                result.expiresAt(),
                page);
    }

    private static HttpViews.ImpactView impactView(ImpactedClaim item, UUID roomId) {
        return new HttpViews.ImpactView(
                new HttpViews.RefView(item.sourceType().name(), item.sourceId().toString()),
                roomId,
                item.seatId(),
                item.effect().name(),
                item.reason(),
                item.effectiveAt());
    }
}
