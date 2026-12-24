package cn.edu.campus.maintenance.g6.api;

import cn.edu.campus.security.CampusPrincipal;
import java.util.Map;
import java.util.UUID;

/** G6-L03. Recovery only requeues the original notification route. */
public interface OperationRecoveryPort {
    Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key);
}
