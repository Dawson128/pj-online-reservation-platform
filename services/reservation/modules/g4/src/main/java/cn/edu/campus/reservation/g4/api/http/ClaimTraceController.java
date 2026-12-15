package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.application.ClaimTraceService;
import cn.edu.campus.reservation.g4.application.TracedClaim;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 台账追溯：按房间查占用来源（G4-P14）、查单条历史（G4-P15）。
 *
 * <p>{@code start}/{@code end} 在 P14 是<b>必填</b>（契约明确 required），
 * 缺任一即 400。这不是为了省性能，而是追溯必须绑定时间窗口：
 * "这个房间被谁占过"不限定时间就没有边界，可能一次拉出几年数据。
 *
 * <p>{@code sourceType} 只接受四种资源来源；{@code ACCOUNT/CONFIG/SYSTEM}
 * 传进来会 400 而不是返回空页——空页会让调用方以为"这段时间没有记录"。
 */
@RestController
@RequestMapping("/api/m1/admin")
@Profile("!shell")
public class ClaimTraceController {

    private final ClaimTraceService service;

    public ClaimTraceController(ClaimTraceService service) {
        this.service = service;
    }

    @GetMapping("/rooms/{id}/claims")
    public HttpViews.OkResponse<HttpViews.PageView<HttpViews.ClaimView>> listClaims(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestParam Instant start,
            @RequestParam Instant end,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) UUID seatId,
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String state,
            HttpServletRequest request) {

        PageRequest paging = PageRequest.of(page == null ? 1 : page,
                pageSize == null ? PageRequest.DEFAULT_PAGE_SIZE : pageSize);

        PageResult<TracedClaim> result = service.searchClaims(
                principal, id, start, end, seatId, sourceType, state, paging);

        return new HttpViews.OkResponse<>(
                new HttpViews.PageView<>(ClaimViews.ofAll(result.items()),
                        result.page(), result.pageSize(), result.total(), Instant.now()),
                TraceIds.of(request));
    }

    @GetMapping("/claims/{id}/history")
    public HttpViews.OkResponse<HttpViews.PageView<HttpViews.ClaimHistoryView>> history(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize,
            HttpServletRequest request) {

        PageRequest paging = PageRequest.of(page == null ? 1 : page,
                pageSize == null ? PageRequest.DEFAULT_PAGE_SIZE : pageSize);

        PageResult<HistoryRow> result = service.readHistory(principal, id, paging);
        List<HttpViews.ClaimHistoryView> items = ClaimViews.historyOf(result.items());

        return new HttpViews.OkResponse<>(
                new HttpViews.PageView<>(items, result.page(), result.pageSize(), result.total(), Instant.now()),
                TraceIds.of(request));
    }
}
