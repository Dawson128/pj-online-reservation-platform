package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.api.OutboxReadPort;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.persistence.WorkStore;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static cn.edu.campus.maintenance.g3.api.WorkWire.*;

@Service
@G3Enabled
public class WorkOutbox implements OutboxReadPort {
    private final WorkStore store;
    private final WorkAccess access;
    private final G3Codecs json;
    public WorkOutbox(WorkStore store, WorkAccess access, G3Codecs json) {
        this.store=store; this.access=access; this.json=json;
    }
    @Override public Map<String,Object> get(CampusPrincipal principal, UUID id) {
        var item=store.outbox(id).orElseThrow(WorkFailure::missing);
        WorkAccess.requireAction(principal, "operation:read");
        if(item.roomId()!=null) {
            var prepared=access.prepare(WorkOperations.context(principal), List.of(item.roomId()), List.of("operation:read"));
            if(!prepared.allows(item.roomId(),"operation:read")) throw WorkFailure.missing();
        }
        return map("id", item.id(), "eventId", item.eventId(), "source", Map.of("type","REPAIR","id", eventSource(item)),
                "roomId", item.roomId(), "ownerGroup", "G3", "destination", "G6", "occurredAt", time(item.occurredAt()),
                "acceptedAt", time(item.acceptedAt()), "attemptCount", item.attempts(), "nextRetryAt", time(item.nextRetryAt()),
                "error", item.error()==null?null:json.read(item.error(), Object.class));
    }
    private UUID eventSource(WorkStore.Outbox item) {
        @SuppressWarnings("unchecked")
        var envelope=(Map<String,Object>) json.read(item.envelope(), Map.class);
        @SuppressWarnings("unchecked") var aggregate=(Map<String,Object>) envelope.get("aggregate");
        return UUID.fromString(String.valueOf(aggregate.get("id")));
    }
}
