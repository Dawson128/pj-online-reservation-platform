package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.security.CampusPrincipal;
import java.util.Map;
import java.util.UUID;

/** G3-L02. Recovery only requeues the original accepted command. */
public interface OperationRecoveryPort {
    Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key);
}
