package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.ReasonBody;
import cn.edu.campus.reservation.g4.application.AdminRestrictionService;
import cn.edu.campus.reservation.g4.application.TracedClaim;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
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

    public AdminRestrictionController(AdminRestrictionService service) {
        this.service = service;
    }

    @PostMapping("/restrictions/{id}/release")
    public HttpViews.OkResponse<HttpViews.ClaimView> release(
            @AuthenticationPrincipal CampusPrincipal principal,
            @PathVariable UUID id,
            @RequestBody ReasonBody body,
            HttpServletRequest request) {

        TracedClaim released = service.release(
                principal, id, body.expectedVersionAsLong(), body.reason());
        return new HttpViews.OkResponse<>(ClaimViews.of(released), TraceIds.of(request));
    }
}
