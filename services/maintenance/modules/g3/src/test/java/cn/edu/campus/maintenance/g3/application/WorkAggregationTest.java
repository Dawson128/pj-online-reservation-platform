package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkAggregationTest {
    @Test void listMergesG3AndG6AndKeepsNewestFirst() {
        var g3=new FakeG3();
        var g6=new FakeG6();
        var aggregation=new WorkAggregation(g3,g3,g6,g6);
        var actor=new CampusPrincipal(UUID.randomUUID(),"运维",UUID.randomUUID(),"1","1",
                List.of(new CampusPrincipal.Grant("operation:read", Map.of("kind","SCHOOL")),
                        new CampusPrincipal.Grant("notification:read", Map.of("kind","SCHOOL"))),
                false,"2030-01-01T00:00:00Z");
        var page=aggregation.list(actor, Map.of("page","1","pageSize","20"));
        @SuppressWarnings("unchecked") var items=(List<Map<String,Object>>) page.get("items");
        assertEquals(2, page.get("total"));
        assertEquals("G6", items.get(0).get("ownerGroup"));
        assertEquals("G3", items.get(1).get("ownerGroup"));
    }

    @Test void missingG3OperationFallsThroughToG6() {
        var g3=new FakeG3();
        var g6=new FakeG6();
        var aggregation=new WorkAggregation(g3,g3,g6,g6);
        var actor=new CampusPrincipal(UUID.randomUUID(),"运维",UUID.randomUUID(),"1","1",
                List.of(new CampusPrincipal.Grant("notification:read", Map.of("kind","SCHOOL"))),
                false,"2030-01-01T00:00:00Z");
        assertEquals("G6", aggregation.get(actor, g6.id).get("ownerGroup"));
        assertEquals(404, assertThrows(WorkFailure.class, ()->aggregation.get(actor, UUID.randomUUID())).status());
    }

    private static final class FakeG3 implements cn.edu.campus.maintenance.g3.api.OperationReadPort,
            cn.edu.campus.maintenance.g3.api.OperationRecoveryPort {
        final UUID id=UUID.fromString("11111111-1111-4111-8111-111111111111");
        @Override public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
            return Map.of("items", List.of(item(id,"G3", cn.edu.campus.maintenance.g3.api.WorkWire.time(java.time.Instant.now().minusSeconds(120)))), "total", 1);
        }
        @Override public Map<String,Object> get(CampusPrincipal principal, UUID id) { throw WorkFailure.missing(); }
        @Override public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) { return Map.of(); }
        @Override public Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key) {
            throw WorkFailure.missing();
        }
    }
    private static final class FakeG6 implements cn.edu.campus.maintenance.g6.api.OperationReadPort,
            cn.edu.campus.maintenance.g6.api.OperationRecoveryPort {
        final UUID id=UUID.fromString("22222222-2222-4222-8222-222222222222");
        @Override public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
            return Map.of("items", List.of(item(id,"G6", cn.edu.campus.maintenance.g3.api.WorkWire.time(java.time.Instant.now().minusSeconds(30)))), "total", 1);
        }
        @Override public Map<String,Object> get(CampusPrincipal principal, UUID target) {
            if (!id.equals(target)) throw new cn.edu.campus.maintenance.g6.api.PortFailure(404,"NOT_FOUND","记录不存在");
            return item(id,"G6", cn.edu.campus.maintenance.g3.api.WorkWire.time(java.time.Instant.now()));
        }
        @Override public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) { return Map.of(); }
        @Override public Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key) {
            throw new cn.edu.campus.maintenance.g6.api.PortFailure(404,"NOT_FOUND","记录不存在");
        }
    }
    private static Map<String,Object> item(UUID id, String owner, String createdAt) {
        return Map.of("id", id, "ownerGroup", owner, "createdAt", createdAt, "status", "PENDING",
                "category", owner.equals("G3")?"RESOURCE":"NOTIFICATION_ROUTE",
                "source", Map.of("type","REPAIR","id", id.toString()), "roomId", id.toString(), "needsAttention", false);
    }
}
