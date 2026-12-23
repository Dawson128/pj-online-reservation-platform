package cn.edu.campus.maintenance.g6;

import cn.edu.campus.maintenance.g6.api.OutboxReadPort;
import cn.edu.campus.maintenance.g6.api.PortFailure;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.UUID;

/** G6 consumes events and does not keep a sender outbox. */
@Component("g6OutboxPort") @Profile("!shell")
class G6Outbox implements OutboxReadPort {
    @Override public Map<String,Object> get(CampusPrincipal principal, UUID id) {
        throw new PortFailure(404, "NOT_FOUND", "记录不存在");
    }
}
