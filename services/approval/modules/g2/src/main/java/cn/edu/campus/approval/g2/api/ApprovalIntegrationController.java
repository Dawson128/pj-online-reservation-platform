package cn.edu.campus.approval.g2.api;
import cn.edu.campus.approval.g2.application.ApprovalInbox;
import cn.edu.campus.approval.g5.api.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
@RestController @G2Enabled
public class ApprovalIntegrationController {
    private final ApprovalInbox inbox;
    public ApprovalIntegrationController(ApprovalInbox inbox){this.inbox=inbox;}
    @PostMapping("/internal/integration-events") public Object receive(HttpServletRequest request){return new AuthResponses.Ok<>(inbox.accept(ApprovalBody.read(request)),AuthFilter.trace(request));}
}
