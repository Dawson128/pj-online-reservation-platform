package cn.edu.campus.maintenance.g6.api;

import cn.edu.campus.security.CampusPrincipal;
import java.util.Map;
import java.util.UUID;

/** G6-L04. G6 currently has no outgoing outbox; unknown ids stay 404. */
public interface OutboxReadPort {
    Map<String,Object> get(CampusPrincipal principal, UUID id);
}
