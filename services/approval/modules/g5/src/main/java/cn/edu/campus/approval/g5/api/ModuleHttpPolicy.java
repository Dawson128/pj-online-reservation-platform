package cn.edu.campus.approval.g5.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;

/** Explicit same-service module routes; public routes still use the G5 session and CSRF boundary. */
public interface ModuleHttpPolicy {
    boolean supports(String method,String decodedPath);
    Set<String> queryParameters(String method,String decodedPath);
    /** Only invoked for a declared internal route. Must authenticate its own allowed service identity. */
    String authenticateService(HttpServletRequest request);
}
