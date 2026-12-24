package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.CreateSeatBody;
import cn.edu.campus.reservation.g4.api.CreateSeatRequest;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.SeatAdminView;
import cn.edu.campus.reservation.g4.application.IdempotentWriteExecutor;
import cn.edu.campus.reservation.g4.application.ResourceMasterCoordinator;
import cn.edu.campus.reservation.g4.application.SeatAdminService;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * 管理端座位：读取（G4-P04 / P05）与新增（G4-P09）。
 *
 * <p>与 {@code RoomAdminController} 分开，不为了"少一个文件"把四组语义塞进一个类：
 * 房间、座位、影响预览的失败方式与权限要求都不一样，合在一起以后每次改动都要
 * 重新确认"这次改的是哪一组"。
 *
 * <p>{@code start}/{@code end} 成对出现；都不给时 {@code reasons} 为空，
 * 表示<b>未评估</b>而不是"可用"。这条区分如果做错，管理端会把所有座位显示成可用。
 *
 * <p>新增座位（P09）与 P02 共用同一套幂等语义：要求单个 UUID 的
 * {@code Idempotency-Key}，首次 201，同键同正文重放 200，作用域为
 * 「操作者 + POST + 请求路径」。写事务只包含座位、房间版本递增与两条版本历史，
 * 授权在进入事务前、以及重放返回前各检查一次。
 */
@RestController
@RequestMapping("/api/m1/admin")
@Profile("!shell")
public class SeatAdminController {

    private final SeatAdminService service;
    private final ResourceMasterCoordinator master;
    private final IdempotentWriteExecutor idempotency;
    private final Clock clock;

    public SeatAdminController(SeatAdminService service,
                               ResourceMasterCoordinator master,
                               IdempotentWriteExecutor idempotency,
                               Clock clock) {
        this.service = service;
        this.master = master;
        this.idempotency = idempotency;
        this.clock = clock;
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

    /**
     * 在房间下新增座位（G4-P09）。
     *
     * <p>{@code expectedVersion} 是<b>房间</b>版本：新增会改变房内座位集合，房间版本必须递增；
     * 版本不符返回 409，由调用方重新读取房间后再提交。成功时返回新座位，其中
     * {@code roomVersion} 已经是递增后的房间版本。
     */
    @PostMapping("/rooms/{id}/seats")
    public ResponseEntity<JsonNode> create(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestBody CreateSeatBody body,
            HttpServletRequest request) {

        UUID key = IdempotentResponses.key(request);
        CreateSeatRequest input = body.toRequest();
        UUID trace = TraceIds.of(request);
        String path = request.getRequestURI();

        var result = idempotency.execute(principal.userId(), path, key, input, true,
                // 当前授权先于重放：授权已被收回时，原幂等键也不能再拿到结果
                () -> service.requireManage(principal, id),
                seatId -> service.getSeat(principal, seatId, null, null),
                () -> {
                    UUID seatId = master.createSeat(id, input, principal.userId(), clock.instant());
                    SeatAdminView view = service.getSeat(principal, seatId, null, null);
                    return new IdempotentWriteExecutor.Outcome(201, seatId,
                            new HttpViews.OkResponse<>(view, trace));
                },
                seatId -> new HttpViews.OkResponse<>(service.getSeat(principal, seatId, null, null), trace));
        return IdempotentResponses.of(result);
    }
}
