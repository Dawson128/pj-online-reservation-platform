package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.SeatAdminView;
import cn.edu.campus.reservation.g4.application.SeatAdminService;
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
import java.util.UUID;

/**
 * 管理端座位读取：列表（G4-P04）、详情（G4-P05）。
 *
 * <p>与 {@code RoomAdminController} 分开，不为了"少一个文件"把四组语义塞进一个类：
 * 房间、座位、影响预览的失败方式与权限要求都不一样，合在一起以后每次改动都要
 * 重新确认"这次改的是哪一组"。
 *
 * <p>{@code start}/{@code end} 成对出现；都不给时 {@code reasons} 为空，
 * 表示<b>未评估</b>而不是"可用"。这条区分如果做错，管理端会把所有座位显示成可用。
 */
@RestController
@RequestMapping("/api/m1/admin")
@Profile("!shell")
public class SeatAdminController {

    private final SeatAdminService service;

    public SeatAdminController(SeatAdminService service) {
        this.service = service;
    }

    @GetMapping("/seats")
    public HttpViews.OkResponse<HttpViews.PageView<SeatAdminView>> list(
            @AuthenticationPrincipal CampusPrincipal principal,
            @RequestParam UUID roomId,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(required = false) String seatCode,
            @RequestParam(required = false) String socketType,
            @RequestParam(required = false) Instant start,
            @RequestParam(required = false) Instant end,
            HttpServletRequest request) {

        PageRequest paging = PageRequest.of(page == null ? 1 : page,
                pageSize == null ? PageRequest.DEFAULT_PAGE_SIZE : pageSize);

        PageResult<SeatAdminView> result = service.listSeats(
                principal, roomId, enabled, seatCode, socketType, start, end, paging);

        return new HttpViews.OkResponse<>(
                new HttpViews.PageView<>(result.items(), result.page(), result.pageSize(), result.total(), Instant.now()),
                TraceIds.of(request));
    }

    @GetMapping("/seats/{id}")
    public HttpViews.OkResponse<SeatAdminView> detail(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestParam(required = false) Instant start,
            @RequestParam(required = false) Instant end,
            HttpServletRequest request) {

        return new HttpViews.OkResponse<>(
                service.getSeat(principal, id, start, end), TraceIds.of(request));
    }
}
