package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.security.CampusPrincipal;
import java.util.Map;
import java.util.UUID;

/** G3-L03. Owner port only projects G3 outbox metadata; it never returns the private envelope. */
public interface OutboxReadPort {
    Map<String,Object> get(CampusPrincipal principal, UUID id);
}
