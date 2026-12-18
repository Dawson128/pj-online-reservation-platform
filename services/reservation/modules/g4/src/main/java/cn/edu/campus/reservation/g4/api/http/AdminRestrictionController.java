package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.ReasonBody;
import cn.edu.campus.reservation.g4.application.AdminRestrictionService;
import cn.edu.campus.reservation.g4.application.IdempotentWriteExecutor;
import cn.edu.campus.reservation.g4.application.TracedClaim;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 解除管理员停用（G4-P13）。
 *
 * <p>路径是 {@code /admin/restrictions/{id}/release}，{@code id} 是<b>台账 ID</b>，
 * 不是来源单据 ID：管理员在追溯页看到的是台账条目，用台账 ID 才能避免"同一个工单
 * 产生多条限制时该解除哪一条"的二义性。
 */
@RestController
@RequestMapping("/api/m1/admin")
@Profile("!shell")
public class AdminRestrictionController {

    private final AdminRestrictionService service;
    private final IdempotentWriteExecutor idempotency;

    public AdminRestrictionController(AdminRestrictionService service, IdempotentWriteExecutor idempotency) {
        this.service = service;
        this.idempotency = idempotency;
    }

    @PostMapping("/restrictions/{id}/release")
    public ResponseEntity<JsonNode> release(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestBody ReasonBody body,
            HttpServletRequest request) {

        UUID key = IdempotentResponses.key(request);
        var result = idempotency.execute(principal.userId(), "/api/m1/admin/restrictions/" + id + "/release",
                key, body, false, () -> service.authorizeRelease(principal, id),
                ignored -> service.authorizeRelease(principal, id),
                () -> {
                    TracedClaim released = service.release(principal, id, body.expectedVersionAsLong(), body.reason(),TraceIds.of(request));
                    return new IdempotentWriteExecutor.Outcome(200, id,
                            new HttpViews.OkResponse<>(ClaimViews.of(released), TraceIds.of(request)));
                }, ignored -> { throw new IllegalStateException("release is not a creation"); });
        return IdempotentResponses.of(result);
    }
}
