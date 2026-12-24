package cn.edu.campus.maintenance.g3.persistence;

import cn.edu.campus.maintenance.g3.application.G3Codecs;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in real PostgreSQL checks; missing isolated inputs fail instead of skipping. */
class WorkPersistenceIT {
    static JdbcTemplate jdbc;
    static WorkStore store;
    static G3Codecs codecs;
    @BeforeAll static void initialize() {
        String url=required("G3_IT_DATABASE_URL");
        if(!url.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/pj_g3_[A-Za-z0-9_]+(?:\\?currentSchema=m3)?"))
            throw new IllegalArgumentException("A dedicated pj_g3_ test database on an explicit isolated port is required");
        var admin=new DriverManagerDataSource(url, System.getenv().getOrDefault("G3_IT_USERNAME","postgres"), required("G3_IT_PASSWORD"));
        new JdbcTemplate(admin).execute("create schema if not exists m3");
        String scoped=url.contains("?")?url+"&currentSchema=m3":url+"?currentSchema=m3";
        Flyway.configure().dataSource(scoped, System.getenv().getOrDefault("G3_IT_USERNAME","postgres"), required("G3_IT_PASSWORD"))
                .defaultSchema("m3").schemas("m3").locations("classpath:db/migration")
                .cleanDisabled(true).outOfOrder(false).load().migrate();
        var data=new DriverManagerDataSource(scoped, System.getenv().getOrDefault("G3_IT_USERNAME","postgres"), required("G3_IT_PASSWORD"));
        jdbc=new JdbcTemplate(data);
        codecs=new G3Codecs(JsonMapper.builder().build(), "isolated-g3-test-key-not-a-production-credential");
        store=new WorkStore(jdbc, codecs, new DataSourceTransactionManager(data));
        assertTrue(jdbc.queryForObject("select current_database()", String.class).startsWith("pj_g3_"));
    }
    private static String required(String key) {
        String value=System.getenv(key);
        if(value==null||value.isBlank()) throw new IllegalStateException("Required isolated test input missing: "+key);
        return value;
    }
    private WorkOrder submitted() {
        Instant now=store.now();
        return WorkOrder.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "R01", "合成教室",
                null, null, "ELECTRICITY", "插座松动", new WorkOrder.Contact("合成联系人","qa@example.invalid"), now);
    }
    private UUID audit(WorkOrder order) {
        UUID event=UUID.randomUUID();
        jdbc.update("insert into m3.g3_event(event_id,event_type,source_id,source_version,room_id,occurred_at,envelope) values(?,'AuditRecorded',?,?,?,?,?::jsonb)",
                event, order.id(), order.version(), order.roomId(), WorkStore.time(order.updatedAt()), "{\"fixture\":\"repository-constraint-only\"}");
        return event;
    }
    @Test void realMigrationsKeepWorkOrderTablesAndRejectHistoryRewrites() {
        assertTrue(jdbc.queryForObject("select count(*) from m3.flyway_schema_history where success and version is not null", Integer.class) >= 2);
        var order=submitted();
        store.atomic(()->{ store.insert(order); store.history(null, order, order.reporterId(), "G3-P01", order.description(), UUID.randomUUID(), audit(order)); return null; });
        var assigned=order.assign(UUID.randomUUID(), store.now());
        store.atomic(()->{ store.save(order, assigned); store.history(order, assigned, UUID.randomUUID(), "G3-P08", "首次派单", UUID.randomUUID(), audit(assigned)); return null; });
        assertEquals(WorkOrder.Status.ASSIGNED, store.find(order.id()).orElseThrow().status());
        assertEquals(2, jdbc.queryForObject("select count(*) from m3.g3_work_order_history where work_order_id=?", Integer.class, order.id()));
        assertThrows(DataAccessException.class, ()->jdbc.update("update m3.g3_work_order_history set reason='篡改' where work_order_id=?", order.id()));
        assertThrows(DataAccessException.class, ()->jdbc.update("delete from m3.g3_work_order_history where work_order_id=?", order.id()));
    }
    @Test void rollbackLeavesNoPartialWorkOrderOrAudit() {
        var order=submitted();
        assertThrows(IllegalStateException.class, ()->store.atomic(()->{
            store.insert(order); store.history(null, order, order.reporterId(), "G3-P01", order.description(), UUID.randomUUID(), audit(order));
            throw new IllegalStateException("Injected failure before commit");
        }));
        assertTrue(store.find(order.id()).isEmpty());
        assertEquals(0, jdbc.queryForObject("select count(*) from m3.g3_event where source_id=?", Integer.class, order.id()));
    }
    @Test void acceptedRequestIntentSurvivesResponseExpiryAndCannotBeDuplicated() {
        UUID actor=UUID.randomUUID(), key=UUID.randomUUID(), workOrder=UUID.randomUUID();
        String path="/api/m3/work-orders";
        store.atomic(()->{
            store.serializeRequest(actor, "POST", path, key);
            Instant now=store.now();
            store.accepted(actor, "POST", path, key, "a".repeat(64), workOrder, null, now);
            store.cache(actor, "POST", path, key, "a".repeat(64), 201, java.util.Map.of("data", java.util.Map.of("id", workOrder.toString()), "traceId", UUID.randomUUID()), now.minusSeconds(90000));
            return null;
        });
        assertTrue(store.cached(actor, "POST", path, key, store.now()).isEmpty());
        assertEquals(workOrder, store.intent(actor, "POST", path, key).orElseThrow().workOrderId());
        assertThrows(DataAccessException.class, ()->store.atomic(()->{
            store.accepted(actor, "POST", path, key, "b".repeat(64), UUID.randomUUID(), null, store.now());
            return null;
        }));
    }
    @Test void concurrentAssignmentsProduceOnlyOneAcceptedVersion() throws Exception {
        var order=submitted();
        store.atomic(()->{ store.insert(order); return null; });
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var ready=new CountDownLatch(2); var go=new CountDownLatch(1);
            Callable<Boolean> assign=()->{
                ready.countDown();
                if(!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout");
                try {
                    return store.atomic(()->{
                        var before=store.lock(order.id());
                        if(before.version()!=1) throw new WorkFailure(409,"VERSION_CONFLICT","Already assigned");
                        var after=before.assign(UUID.randomUUID(), store.now());
                        store.save(before, after);
                        return true;
                    });
                } catch(WorkFailure refusal) { assertEquals("VERSION_CONFLICT", refusal.code()); return false; }
            };
            var first=pool.submit(assign); var second=pool.submit(assign);
            assertTrue(ready.await(5, TimeUnit.SECONDS)); go.countDown();
            assertEquals(1, (first.get(15, TimeUnit.SECONDS)?1:0)+(second.get(15, TimeUnit.SECONDS)?1:0));
        }
        assertEquals(2, store.find(order.id()).orElseThrow().version());
        assertEquals(WorkOrder.Status.ASSIGNED, store.find(order.id()).orElseThrow().status());
    }
    @Test void immutableSnapshotRejectsAHiddenDescriptionChange() {
        var order=submitted();
        store.atomic(()->{ store.insert(order); return null; });
        assertThrows(DataAccessException.class, ()->jdbc.update("""
            update m3.g3_work_order set version=version+1,
            payload=jsonb_set(jsonb_set(payload,'{version}',to_jsonb(version+1)),'{description}','\"未授权更改\"'::jsonb) where id=?
            """, order.id()));
        assertEquals("插座松动", store.find(order.id()).orElseThrow().description());
    }
}
