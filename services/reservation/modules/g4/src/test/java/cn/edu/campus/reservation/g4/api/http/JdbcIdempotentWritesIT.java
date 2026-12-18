package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.CreateRoomRequest;
import cn.edu.campus.reservation.g4.application.*;
import cn.edu.campus.reservation.g4.persistence.*;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Production controllers, transaction advice, business services and JDBC; only authentication is supplied by the fixture. */
class JdbcIdempotentWritesIT {
    private static com.sun.net.httpserver.HttpServer g5;
    private static volatile int g5Status=200;
    private static volatile boolean g5Enabled=true;
    private static javax.sql.DataSource database;
    private static final java.util.concurrent.atomic.AtomicInteger g5Calls=new java.util.concurrent.atomic.AtomicInteger();
    private static final UUID ACTOR = UUID.randomUUID(), D1 = UUID.randomUUID(), D2 = UUID.randomUUID();
    private static final String ROOMS = "/api/m1/admin/rooms";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MutableClock CLOCK = new MutableClock();
    private static JdbcClient jdbc;
    private static IdempotentWriteExecutor executor;
    private static MockMvc mvc;

    @BeforeAll static void database() throws Exception {
        String url = Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
        String schema = "g4_write_" + UUID.randomUUID().toString().replace("-", "");
        var ds = new DriverManagerDataSource(url, System.getenv("G4_SCOPE_TEST_DB_USERNAME"),
                System.getenv("G4_SCOPE_TEST_DB_PASSWORD"));
        try (var conn = ds.getConnection(); var statement = conn.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("SET search_path TO " + schema);
            try (var files = Files.list(Path.of("../../db/m1/g4"))) {
                for (Path file : files.filter(p -> p.toString().endsWith(".sql")).sorted().toList()) {
                    statement.execute(Files.readString(file));
                }
            }
        }
        ds.setUrl(url + "?currentSchema=" + schema);
        database=ds;
        jdbc = JdbcClient.create(ds);
        var writes = new JdbcResourceWriteRepository(jdbc);
        var queries = new JdbcResourceQueryRepository(jdbc);
        var target = new IdempotentWriteExecutor(new JdbcIdempotencyRepository(jdbc), JSON, CLOCK,
                "isolated-postgres-fixture-only-HMAC-key-123456789");
        var factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds),
                new AnnotationTransactionAttributeSource()));
        executor = (IdempotentWriteExecutor) factory.getProxy();
        var master = new ResourceMasterCoordinator(writes, JSON);
        var release = new AdminRestrictionService(writes, queries, new JdbcTransactionJournal(jdbc), CLOCK,new cn.edu.campus.reservation.g4.application.G4EventFactory(JSON));
        g5=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        g5.createContext("/internal/departments/",exchange->{
            g5Calls.incrementAndGet();
            String value=exchange.getRequestURI().getPath().substring("/internal/departments/".length());
            int status=g5Status;
            if(!"Bearer fixture-g4-service-token-123456789012345".equals(exchange.getRequestHeaders().getFirst("Authorization")))status=403;
            if(status==200&&!Set.of(D1.toString(),D2.toString()).contains(value))status=404;
            String response=JSON.writeValueAsString(status==200 ? Map.of("data",Map.of("id",value,"version","1","enabled",g5Enabled),"traceId",UUID.randomUUID())
                    : Map.of("code",status==404?"NOT_FOUND":"DEPENDENCY_UNAVAILABLE","traceId",UUID.randomUUID()));
            byte[] bytes=response.getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.sendResponseHeaders(status,bytes.length);
            try(var output=exchange.getResponseBody()){output.write(bytes);}
        });
        g5.start();
        var environment=new org.springframework.mock.env.MockEnvironment()
                .withProperty("G5_AUTH_BASE_URL","http://127.0.0.1:"+g5.getAddress().getPort())
                .withProperty("G5_SERVICE_G4_TOKEN","fixture-g4-service-token-123456789012345");
        mvc = MockMvcBuilders.standaloneSetup(new RoomAdminController(queries, master, executor,new G5DepartmentClient(environment)),
                        new AdminRestrictionController(release, executor),
                        new ImpactPreviewController(new ImpactPreviewService(queries,new JdbcImpactPreviewRepository(jdbc,JSON),JSON,CLOCK)))
                .setControllerAdvice(new G4ExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
    }

    @BeforeEach void reset() {
        g5Status=200;g5Enabled=true;g5Calls.set(0);
        // Only this test's randomly named schema; the connection's search_path never includes m1.
        jdbc.sql("TRUNCATE room,g4_idempotency,g4_creation_intent,g4_operation CASCADE").update();
        CLOCK.now.set(Instant.parse("2026-12-14T04:00:00Z"));
    }
    @AfterEach void clearPrincipal() { SecurityContextHolder.clearContext(); }
    @AfterAll static void stopG5(){if(g5!=null)g5.stop(0);}

    private static CampusPrincipal principal(UUID actor, String kind, UUID id) {
        Map<String,Object> scope = new HashMap<>();scope.put("kind", kind);
        if (kind.equals("ROOM")) scope.put("roomId", id.toString());
        if (kind.equals("DEPARTMENT")) scope.put("departmentId", id.toString());
        return new CampusPrincipal(actor, "synthetic-manager", D1, "1", "1",
                List.of(new CampusPrincipal.Grant("room:manage", scope)), false, "2030-01-01T00:00:00Z");
    }
    private static CampusPrincipal school() { return principal(ACTOR, "SCHOOL", null); }
    private static String body(String code, UUID dept) {
        return JSON.writeValueAsString(new CreateRoomRequest(code, "synthetic", "test", "test", "CLASSROOM", 10, dept == null, dept));
    }
    private static MvcResult request(CampusPrincipal actor, String path, UUID key, String body) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null, List.of()));
        try {
            var req = post(path).contentType("application/json").content(body);
            if (key != null) req.header("Idempotency-Key", key.toString());
            return mvc.perform(req).andReturn();
        } finally { SecurityContextHolder.clearContext(); }
    }
    private static JsonNode data(MvcResult result) throws Exception { return JSON.readTree(result.getResponse().getContentAsString()); }
    private static UUID id(MvcResult result) throws Exception { return UUID.fromString(data(result).path("data").path("id").asString()); }
    private static long count(String table) { return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single(); }

    @Test void scopeCreationMatchesProposedOwnershipAndRejectsRoomAndSystemGrants() throws Exception {
        for (var actor : List.of(principal(ACTOR,"DEPARTMENT",D1), principal(ACTOR,"ROOM",UUID.randomUUID()),
                principal(ACTOR,"SYSTEM",null))) {
            assertEquals(403,request(actor,ROOMS,UUID.randomUUID(),body("foreign",D2)).getResponse().getStatus());
            assertEquals(403,request(actor,ROOMS,UUID.randomUUID(),body("public",null)).getResponse().getStatus());
        }
        assertEquals(0,count("room"));assertEquals(0,count("g4_idempotency"));
        assertEquals(201,request(principal(ACTOR,"DEPARTMENT",D1),ROOMS,UUID.randomUUID(),body("own",D1)).getResponse().getStatus());
        assertEquals(201,request(school(),ROOMS,UUID.randomUUID(),body("school",D2)).getResponse().getStatus());
    }

    @Test void firstCreationAndRetryReturnOriginalSnapshotAndDifferentBodyConflicts() throws Exception {
        UUID key=UUID.randomUUID();String body=body("first",null);
        var first=request(school(),ROOMS,key,body);
        assertEquals(201,first.getResponse().getStatus());assertEquals("false",first.getResponse().getHeader("Idempotency-Replayed"));
        jdbc.sql("UPDATE room SET name='changed',version=2 WHERE id=?").param(id(first)).update();
        // Reordered JSON has the same normalized request digest.
        String reversed="{\"deptId\":null,\"schoolWide\":true,\"capacity\":10,\"type\":\"CLASSROOM\",\"area\":\"test\",\"location\":\"test\",\"name\":\"synthetic\",\"code\":\"first\"}";
        var retry=request(school(),ROOMS,key,reversed);
        assertEquals(200,retry.getResponse().getStatus());assertEquals("true",retry.getResponse().getHeader("Idempotency-Replayed"));
        assertEquals(data(first),data(retry));assertEquals(1,count("room"));assertEquals(1,count("resource_version_history"));
        var conflict=request(school(),ROOMS,key,body("other",null));
        assertEquals(409,conflict.getResponse().getStatus());assertEquals("IDEMPOTENCY_CONFLICT",data(conflict).path("code").asString());
        assertEquals(1,count("g4_creation_intent"));
    }

    @Test void expiredOrPrunedCreationCacheUsesDurableIntentAndCurrentObject() throws Exception {
        UUID key=UUID.randomUUID();String body=body("expiry",null);
        var first=request(school(),ROOMS,key,body);UUID id=id(first);
        jdbc.sql("UPDATE room SET name='current',version=2 WHERE id=?").param(id).update();
        CLOCK.now.set(CLOCK.instant().plusSeconds(86401));
        var expired=request(school(),ROOMS,key,body);
        assertEquals(200,expired.getResponse().getStatus());assertEquals(id,id(expired));
        assertEquals("current",data(expired).path("data").path("name").asString());
        assertEquals("2",data(expired).path("data").path("version").asString());
        jdbc.sql("DELETE FROM g4_idempotency").update();
        assertEquals(id,id(request(school(),ROOMS,key,body)));assertEquals(1,count("room"));
        jdbc.sql("DELETE FROM g4_idempotency").update();
        assertEquals(409,request(school(),ROOMS,key,body("new-body",null)).getResponse().getStatus());
        assertEquals(0,count("g4_idempotency"));
    }

    @Test void changedCurrentPermissionsCannotReadCachedCreationOrExpiredIntent() throws Exception {
        UUID key=UUID.randomUUID();String body=body("scope",D1);
        var first=request(principal(ACTOR,"DEPARTMENT",D1),ROOMS,key,body);
        assertEquals(201,first.getResponse().getStatus());
        assertEquals(403,request(principal(ACTOR,"ROOM",id(first)),ROOMS,key,body).getResponse().getStatus());
        jdbc.sql("UPDATE room SET dept_id=? WHERE id=?").params(D2,id(first)).update();
        for (long advance : List.of(0L,86401L)) {
            CLOCK.now.set(CLOCK.instant().plusSeconds(advance));
            assertEquals(404,request(principal(ACTOR,"DEPARTMENT",D1),ROOMS,key,body).getResponse().getStatus());
        }
    }

    @Test void unknownDepartmentAndFactFailureLeaveNoBusinessOrIdempotencyWrites() throws Exception {
        UUID key=UUID.randomUUID();String request=body("facts",UUID.randomUUID());
        assertEquals(400,request(school(),ROOMS,key,request).getResponse().getStatus());
        g5Enabled=false;
        assertEquals(400,request(school(),ROOMS,key,body("facts",D1)).getResponse().getStatus());
        g5Enabled=true;
        g5Status=503;
        assertEquals(503,request(school(),ROOMS,key,body("facts",D1)).getResponse().getStatus());
        assertEquals(0,count("room"));assertEquals(0,count("g4_idempotency"));assertEquals(0,count("g4_creation_intent"));
        g5Status=200;
        assertEquals(201,request(school(),ROOMS,key,body("facts",D1)).getResponse().getStatus());
    }

    @Test void acceptedPrivateCreationReplaysWithoutFetchingNewDepartmentFacts() throws Exception {
        UUID key=UUID.randomUUID();String body=body("replay-facts",D1);
        var first=request(school(),ROOMS,key,body);assertEquals(201,first.getResponse().getStatus());assertEquals(1,g5Calls.get());
        g5Status=503;
        assertEquals(data(first),data(request(school(),ROOMS,key,body)));
        CLOCK.now.set(CLOCK.instant().plusSeconds(86401));jdbc.sql("DELETE FROM g4_idempotency").update();
        assertEquals(id(first),id(request(school(),ROOMS,key,body)));assertEquals(1,g5Calls.get());
    }

    @Test void invalidKeysAndDuplicateHeadersDoNotWrite() throws Exception {
        assertEquals(400,request(school(),ROOMS,null,body("missing",null)).getResponse().getStatus());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(school(),null,List.of()));
        for (String[] keys : List.of(new String[]{"bad"},new String[]{UUID.randomUUID().toString(),UUID.randomUUID().toString()})) {
            var result=mvc.perform(post(ROOMS).header("Idempotency-Key",(Object[])keys).contentType("application/json").content(body("bad",null))).andReturn();
            assertEquals(400,result.getResponse().getStatus());
        }
        assertEquals(0,count("room"));assertEquals(0,count("g4_idempotency"));
    }

    @Test void concurrentSameKeyCreatesOnceAndReplaysEveryOtherRequest() throws Exception {
        UUID key=UUID.randomUUID();var start=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(6)) {
            var futures=new ArrayList<Future<MvcResult>>();
            for(int i=0;i<6;i++) futures.add(pool.submit(()->{start.await();return request(school(),ROOMS,key,body("race",null));}));
            start.countDown();Set<UUID> ids=new HashSet<>();int created=0;
            for(var future:futures) {var result=future.get(30,TimeUnit.SECONDS);ids.add(id(result));
                int status=result.getResponse().getStatus();assertTrue(status==200||status==201,result.getResponse().getContentAsString());if(status==201)created++;}
            assertEquals(1,created);assertEquals(1,ids.size());
        }
        assertEquals(1,count("room"));assertEquals(1,count("resource_version_history"));assertEquals(1,count("g4_creation_intent"));
    }

    @Test void sameKeyIsIsolatedByActorAndDifferentKeysStillRespectUniqueCode() throws Exception {
        UUID key=UUID.randomUUID();
        assertEquals(201,request(school(),ROOMS,key,body("actor-one",null)).getResponse().getStatus());
        assertEquals(201,request(principal(UUID.randomUUID(),"SCHOOL",null),ROOMS,key,body("actor-two",null)).getResponse().getStatus());
        var duplicate=request(school(),ROOMS,UUID.randomUUID(),body("actor-one",null));
        assertEquals(409,duplicate.getResponse().getStatus());assertEquals("DUPLICATE_CODE",data(duplicate).path("code").asString());
        assertEquals(2,count("g4_idempotency"));
    }

    @Test void concurrentDifferentKeysForOneCodeReturnConflictWithoutPartialWrites() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(6)) {
            var futures=new ArrayList<Future<MvcResult>>();
            for(int i=0;i<6;i++) futures.add(pool.submit(()->{start.await();return request(school(),ROOMS,UUID.randomUUID(),body("one-code",null));}));
            start.countDown();int created=0;
            for(var future:futures) {
                var result=future.get(30,TimeUnit.SECONDS);int status=result.getResponse().getStatus();
                assertTrue(status==201||status==409,result.getResponse().getContentAsString());
                if(status==201)created++;else assertEquals("DUPLICATE_CODE",data(result).path("code").asString());
            }
            assertEquals(1,created);
        }
        assertEquals(1,count("room"));assertEquals(1,count("resource_version_history"));
        assertEquals(1,count("g4_creation_intent"));assertEquals(1,count("g4_idempotency"));
    }

    @Test void failureAfterBusinessAndIntentWritesRollsBackEverythingAndOriginalKeyCanRetry() throws Exception {
        UUID key=UUID.randomUUID();
        jdbc.sql("ALTER TABLE g4_idempotency ADD CONSTRAINT fixture_response_failure CHECK(response_status IS NULL)").update();
        try {
            assertEquals(500,request(school(),ROOMS,key,body("recovered",null)).getResponse().getStatus());
        } finally {
            jdbc.sql("ALTER TABLE g4_idempotency DROP CONSTRAINT fixture_response_failure").update();
        }
        assertEquals(0,count("room"));assertEquals(0,count("g4_creation_intent"));assertEquals(0,count("g4_idempotency"));
        assertEquals(201,request(school(),ROOMS,key,body("recovered",null)).getResponse().getStatus());
    }

    @Test void releaseReplaysExactAcceptedResultBeforeCheckingVersionAndCannotBypassScope() throws Exception {
        UUID room=id(request(school(),ROOMS,UUID.randomUUID(),body("release",D1))), claim=UUID.randomUUID(), key=UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO resource_claim(id,version,room_id,source_type,source_id,start_at,state,effective_at,reason,source_version,operation_id)
                VALUES (?,1,?,'ADMIN',?,'2026-12-14T00:00:00Z','ACTIVE','2026-12-14T00:00:00Z','fixture',1,?)
                """).params(claim,room,UUID.randomUUID(),UUID.randomUUID()).update();
        String path="/api/m1/admin/restrictions/"+claim+"/release", body="{\"expectedVersion\":\"1\",\"reason\":\"finished\"}";
        String preview="/api/m1/admin/rooms/"+room+"/impact-preview";
        String previewBody="{\"expectedVersion\":\"1\",\"change\":{\"kind\":\"ROOM_UPDATE\",\"values\":{\"name\":\"new name\"}}}";
        assertEquals(200,request(school(),preview,null,previewBody).getResponse().getStatus());
        var first=request(school(),path,key,body);
        assertEquals(200,first.getResponse().getStatus(),first.getResponse().getContentAsString());
        assertEquals("false",first.getResponse().getHeader("Idempotency-Replayed"));
        assertEquals("2",data(first).path("data").path("version").asString());
        assertEquals(2L,jdbc.sql("SELECT version FROM room WHERE id=?").param(room).query(Long.class).single());
        assertEquals(409,request(school(),preview,null,previewBody).getResponse().getStatus());
        CLOCK.now.set(CLOCK.instant().plusSeconds(86401));
        var replay=request(school(),path,key,body);
        assertEquals(200,replay.getResponse().getStatus());assertEquals("true",replay.getResponse().getHeader("Idempotency-Replayed"));
        assertEquals(data(first),data(replay));assertEquals(1,count("claim_history"));assertEquals(1,count("g4_operation"));
        assertEquals(2L,jdbc.sql("SELECT version FROM room WHERE id=?").param(room).query(Long.class).single());
        assertEquals(409,request(school(),path,key,body.replace("finished","different")).getResponse().getStatus());
        assertEquals(404,request(principal(ACTOR,"DEPARTMENT",D2),path,key,body).getResponse().getStatus());
        // Reusing the same UUID at another canonical path is a separate operation.
        assertEquals(201,request(school(),ROOMS,key,body("same-key-other-path",null)).getResponse().getStatus());
    }

    private static UUID restriction(UUID room) {
        UUID claim=UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO resource_claim(id,version,room_id,source_type,source_id,start_at,state,effective_at,reason,source_version,operation_id)
                VALUES (?,1,?,'ADMIN',?,'2026-12-14T00:00:00Z','ACTIVE','2026-12-14T00:00:00Z','fixture',1,?)
                """).params(claim,room,UUID.randomUUID(),UUID.randomUUID()).update();
        return claim;
    }

    @Test void concurrentDifferentReleaseKeysChangeRoomVersionAndHistoryOnce() throws Exception {
        UUID room=id(request(school(),ROOMS,UUID.randomUUID(),body("concurrent-release",null)));
        UUID claim=restriction(room);String path="/api/m1/admin/restrictions/"+claim+"/release";
        String body="{\"expectedVersion\":\"1\",\"reason\":\"finished\"}";
        try(var pool=Executors.newFixedThreadPool(4)) {
            var start=new CountDownLatch(1);var futures=new ArrayList<Future<MvcResult>>();
            for(int i=0;i<4;i++)futures.add(pool.submit(()->{start.await();return request(school(),path,UUID.randomUUID(),body);}));
            start.countDown();for(var result:futures)assertEquals(200,result.get(30,TimeUnit.SECONDS).getResponse().getStatus());
        }
        assertEquals(2L,jdbc.sql("SELECT version FROM room WHERE id=?").param(room).query(Long.class).single());
        assertEquals(1,count("claim_history"));assertEquals(1,count("g4_operation"));
    }

    @Test void releaseWaitsForRoomLockAndFailedRoomVersionWriteRollsBackClaim() throws Exception {
        UUID room=id(request(school(),ROOMS,UUID.randomUUID(),body("locked-release",null)));
        UUID claim=restriction(room);String path="/api/m1/admin/restrictions/"+claim+"/release";
        String body="{\"expectedVersion\":\"1\",\"reason\":\"finished\"}";
        try(var connection=database.getConnection();var pool=Executors.newSingleThreadExecutor()) {
            connection.setAutoCommit(false);
            try(var statement=connection.prepareStatement("SELECT id FROM room WHERE id=? FOR UPDATE")){statement.setObject(1,room);statement.executeQuery();}
            var started=new CountDownLatch(1);
            var pending=pool.submit(()->{started.countDown();return request(school(),path,UUID.randomUUID(),body);});
            try {assertTrue(started.await(2,TimeUnit.SECONDS));assertThrows(TimeoutException.class,()->pending.get(300,TimeUnit.MILLISECONDS));}
            finally {connection.rollback();}
            assertEquals(200,pending.get(10,TimeUnit.SECONDS).getResponse().getStatus());
        }
        UUID second=restriction(room),key=UUID.randomUUID();
        jdbc.sql("ALTER TABLE room ADD CONSTRAINT fixture_version_failure CHECK(version<=2)").update();
        try {assertEquals(500,request(school(),"/api/m1/admin/restrictions/"+second+"/release",key,body).getResponse().getStatus());}
        finally {jdbc.sql("ALTER TABLE room DROP CONSTRAINT fixture_version_failure").update();}
        assertEquals("ACTIVE",jdbc.sql("SELECT state FROM resource_claim WHERE id=?").param(second).query(String.class).single());
        assertEquals(1,count("claim_history"));assertEquals(1,count("g4_operation"));
        assertEquals(0L,jdbc.sql("SELECT count(*) FROM g4_idempotency WHERE idem_key=?").param(key).query(Long.class).single());
    }

    private static class MutableClock extends Clock {
        final AtomicReference<Instant> now=new AtomicReference<>();
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return now.get();}
    }
}
