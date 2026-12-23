package cn.edu.campus.approval.g2.persistence;

import cn.edu.campus.approval.g2.application.G2Codecs;
import cn.edu.campus.approval.g2.domain.ApprovalApplication;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in real PostgreSQL checks; no missing-environment skip and no business database cleanup. */
class ApprovalPersistenceIT {
    static JdbcTemplate jdbc;
    static ApprovalStore store;
    static G2Codecs codecs;
    @BeforeAll static void initialize() {
        String url=required("G2_TEST_DB_URL");
        if(!url.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost|postgres):[0-9]+/pj_g2_[A-Za-z0-9_]+(?:\\?currentSchema=m2)?"))
            throw new IllegalArgumentException("A dedicated pj_g2_ test database on an explicit isolated port is required");
        Flyway.configure().dataSource(url,"migrate_m2",required("G2_TEST_MIGRATION_PASSWORD"))
                .defaultSchema("m2").schemas("m2").locations("classpath:db/migration")
                .cleanDisabled(true).outOfOrder(false).load().migrate();
        var data=new DriverManagerDataSource(url,"app_m2",required("G2_TEST_DB_PASSWORD"));
        jdbc=new JdbcTemplate(data);
        codecs=new G2Codecs(JsonMapper.builder().build(),"isolated-test-intent-key-not-for-any-real-environment");
        store=new ApprovalStore(jdbc,codecs,new DataSourceTransactionManager(data));
        assertTrue(jdbc.queryForObject("select current_database()",String.class).startsWith("pj_g2_"));
    }
    private static String required(String key) {
        String value=System.getenv(key);
        if(value==null||value.isBlank()) throw new IllegalStateException("Required isolated test input missing: "+key);
        return value;
    }
    private ApprovalApplication application() {
        Instant now=store.now();
        Instant start=now.plusSeconds(2*86400).truncatedTo(ChronoUnit.HOURS);
        return ApprovalApplication.create(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"QA-ROOM","隔离测试教室",
                start,start.plusSeconds(3600),"合成验收申请",2,new ApprovalApplication.Contact("合成联系人","qa@example.invalid"),"1",14,10,now);
    }
    private UUID audit(ApprovalApplication app) {
        UUID event=UUID.randomUUID();
        jdbc.update("insert into m2.g2_event(event_id,event_type,source_id,source_version,room_id,occurred_at,envelope) values(?,'AuditRecorded',?,?,?,?,?::jsonb)",
                event,app.id(),app.version(),app.roomId(),ApprovalStore.time(app.updatedAt()),"{\"fixture\":\"repository-constraint-only\"}");
        return event;
    }
    @Test void realMigrationsKeepRoleSeparationAndGiveApplicationNoDdlPrivilege() {
        assertEquals(9,jdbc.queryForObject("select count(*) from m2.flyway_schema_history where success and version is not null",Integer.class));
        assertEquals(false,jdbc.queryForObject("select has_schema_privilege(current_user,'m2','CREATE')",Boolean.class));
        assertEquals(false,jdbc.queryForObject("select has_schema_privilege(current_user,'m1','USAGE')",Boolean.class));
        assertEquals(false,jdbc.queryForObject("select has_schema_privilege(current_user,'m3','USAGE')",Boolean.class));
    }
    @Test void applicationHistoryAndDecisionAreCommittedTogetherAndCannotBeRewritten() {
        var app=application();
        store.atomic(()->{store.insert(app); store.history(null,app,app.applicantId(),"G2-P01",UUID.randomUUID(),audit(app)); return null;});
        UUID actor=UUID.randomUUID();
        store.atomic(()->{
            var before=store.lock(app.id()); var after=before.decide(actor,1,"APPROVE","一级同意",null,store.now());
            store.save(before,after); store.history(before,after,actor,"G2-P05",UUID.randomUUID(),audit(after)); return null;
        });
        assertEquals(ApprovalApplication.Status.PENDING_L2,store.find(app.id()).orElseThrow().status());
        assertEquals(2,jdbc.queryForObject("select count(*) from m2.g2_application_history where application_id=?",Integer.class,app.id()));
        assertEquals(1,jdbc.queryForObject("select count(*) from m2.g2_approval_decision where application_id=?",Integer.class,app.id()));
        assertThrows(DataAccessException.class,()->jdbc.update("update m2.g2_approval_decision set reason='篡改' where application_id=?",app.id()));
        assertThrows(DataAccessException.class,()->jdbc.update("delete from m2.g2_application_history where application_id=?",app.id()));
    }
    @Test void rollbackLeavesNoPartialApplicationOrAudit() {
        var app=application(); var trace=UUID.randomUUID();
        assertThrows(IllegalStateException.class,()->store.atomic(()->{
            store.insert(app); store.history(null,app,app.applicantId(),"G2-P01",trace,audit(app));
            throw new IllegalStateException("Injected failure before commit");
        }));
        assertTrue(store.find(app.id()).isEmpty());
        assertEquals(0,jdbc.queryForObject("select count(*) from m2.g2_event where source_id=?",Integer.class,app.id()));
    }
    @Test void acceptedRequestIntentSurvivesResponseExpiryAndCannotBeDuplicated() {
        UUID actor=UUID.randomUUID(),key=UUID.randomUUID(),application=UUID.randomUUID(); String path="/api/m2/applications";
        store.atomic(()->{
            store.serializeRequest(actor,"POST",path,key); Instant now=store.now();
            store.accepted(actor,"POST",path,key,"a".repeat(64),application,null,now);
            store.cache(actor,"POST",path,key,"a".repeat(64),201,Map.of("data",Map.of("id",application.toString()),"traceId",UUID.randomUUID()),now.minusSeconds(90000));
            return null;
        });
        assertTrue(store.cached(actor,"POST",path,key,store.now()).isEmpty());
        assertEquals(application,store.intent(actor,"POST",path,key).orElseThrow().applicationId());
        assertThrows(DataAccessException.class,()->store.atomic(()->{store.accepted(actor,"POST",path,key,"b".repeat(64),UUID.randomUUID(),null,store.now()); return null;}));
    }
    @Test void concurrentFirstLevelDecisionsProduceOnlyOneAcceptedDecision() throws Exception {
        var app=application();
        store.atomic(()->{store.insert(app);return null;});
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var ready=new CountDownLatch(2); var go=new CountDownLatch(1);
            Callable<Boolean> decide=()->{
                ready.countDown(); if(!go.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout");
                try {
                    return store.atomic(()->{
                        var before=store.lock(app.id());
                        if(before.version()!=1) throw new ApprovalFailure(409,"VERSION_CONFLICT","Already decided");
                        UUID actor=UUID.randomUUID(); var after=before.decide(actor,1,"APPROVE","并发审批",null,store.now());
                        store.save(before,after); store.history(before,after,actor,"G2-P05",UUID.randomUUID(),audit(after)); return true;
                    });
                } catch(ApprovalFailure refusal) { assertEquals("VERSION_CONFLICT",refusal.code()); return false; }
            };
            var first=pool.submit(decide); var second=pool.submit(decide); assertTrue(ready.await(5,TimeUnit.SECONDS)); go.countDown();
            assertEquals(1,(first.get(15,TimeUnit.SECONDS)?1:0)+(second.get(15,TimeUnit.SECONDS)?1:0));
        }
        assertEquals(1,jdbc.queryForObject("select count(*) from m2.g2_approval_decision where application_id=?",Integer.class,app.id()));
        assertEquals(2,store.find(app.id()).orElseThrow().version());
    }
    @Test void immutableApplicationSnapshotRejectsAHiddenPurposeChange() {
        var app=application(); store.atomic(()->{store.insert(app);return null;});
        assertThrows(DataAccessException.class,()->jdbc.update("""
            update m2.g2_application set version=version+1,
            payload=jsonb_set(jsonb_set(payload,'{version}',to_jsonb(version+1)),'{purpose}','"未授权更改"'::jsonb) where id=?
            """,app.id()));
        assertEquals("合成验收申请",store.find(app.id()).orElseThrow().purpose());
    }
}
