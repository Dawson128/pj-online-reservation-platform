package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.Application;
import cn.edu.campus.reservation.g1.api.ReservationLocatorPort;
import cn.edu.campus.reservation.g1.api.ReservationMutationPort;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.ResourceTransactionCoordinator;
import cn.edu.campus.reservation.g4.api.StatisticsRoomPort;
import cn.edu.campus.reservation.g4.application.ResourceDirectory;
import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.api.ClaimOutcome;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.application.SourceClaimCoordinator;
import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Loopback HTTP to the production reservation service. Only G5 facts and the schema clock are synthetic. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ReservationScenario {
    static final Instant START = Instant.parse("2026-10-24T01:00:00Z");
    static final Instant END = START.plusSeconds(3600), DEADLINE = START.plusSeconds(900);
    static final Instant ZERO = START.minusSeconds(3600);
    static final String PATH = "/api/m1/reservations";
    static final String DIGEST = "a".repeat(64);
    final JsonMapper json = JsonMapper.builder().build();
    final String schema = "g1_joint_" + randomUUID().toString().replace("-", "");
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final Map<String,CampusPrincipal> sessions = new ConcurrentHashMap<>();
    final Map<UUID,UUID> departments = new ConcurrentHashMap<>();
    final AtomicInteger configs = new AtomicInteger(), qualifications = new AtomicInteger();
    volatile boolean configOffline;
    volatile int maxHours=4;
    volatile Runnable afterEnumeration;
    private final String g4Token=randomUUID().toString();
    volatile Runnable beforeLocate;
    volatile java.util.function.UnaryOperator<ReservationLocation> afterLocate;
    final AtomicInteger locates = new AtomicInteger();
    volatile CyclicBarrier configBarrier;
    volatile Instant clock;
    private HttpServer server;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private String base;
    private JdbcTemplate admin;
    JdbcTemplate db;
    ConfigurableApplicationContext app;
    TransactionTemplate tx;
    ResourceTransactionCoordinator bookings;
    SourceClaimCoordinator sources;
    UUID room, seat;
    CampusPrincipal u, v, manager;

    boolean backgroundJobs() {return false;}

    @BeforeAll void startService() throws Exception {
        var url = Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
        assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
        var user = System.getenv("G4_SCOPE_TEST_DB_USERNAME");
        var password = System.getenv("G4_SCOPE_TEST_DB_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        admin.execute("create schema " + schema);
        var scoped = url + "?currentSchema=" + schema + ",pg_catalog&socketTimeout=20";
        db = new JdbcTemplate(new DriverManagerDataSource(scoped,user,password));
        try (var migrations = Files.walk(Path.of("../../db/m1"))) {
            for (Path file : migrations.filter(p -> p.toString().endsWith(".sql"))
                    .sorted(Comparator.comparing(Path::getFileName)).toList()) db.execute(Files.readString(file));
        }
        db.execute("create table fixture_time(t timestamptz not null, running_from timestamptz)");
        db.update("insert into fixture_time(t) values (?)",from(ZERO));
        for (String fn : List.of("clock_timestamp","statement_timestamp","transaction_timestamp"))
            db.execute("create function "+schema+"."+fn+"() returns timestamptz language sql as $$ select t + coalesce(pg_catalog."+fn+"()-running_from, interval '0') from "+schema+".fixture_time $$");
        clock = ZERO;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.setExecutor(workers);
        server.createContext("/",this::identity);
        server.start();
        var application = new SpringApplication(Application.class);
        application.addInitializers(ctx -> {
            var props = new HashMap<String,Object>();
            props.put("spring.datasource.url", scoped);
            props.put("spring.datasource.username",user);
            props.put("spring.datasource.password",password);
            props.put("spring.flyway.enabled",false);
            props.put("server.port",0);
            props.put("server.address","127.0.0.1");
            props.put("G4_SERVICE_G5_TOKEN",g4Token);
            props.put("G4_SERVICE_G3_TOKEN",g4Token);
            props.put("G1_JOBS_ENABLED",backgroundJobs());
            props.put("G4_OUTBOX_ENABLED",false);
            props.put("G5_AUTH_BASE_URL","http://127.0.0.1:"+server.getAddress().getPort());
            props.put("G6_BASE_URL",props.get("G5_AUTH_BASE_URL"));
            props.put("G6_SERVICE_G1_TOKEN",randomUUID().toString());
            for (var name : List.of("G5_SERVICE_G1_TOKEN","G5_SERVICE_G4_TOKEN","G4_IDEMPOTENCY_HMAC_KEY","G1_SECRET"))
                props.put(name,randomUUID().toString());
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("joint",props));
            ((GenericApplicationContext)ctx).registerBean("observedDirectory",StatisticsRoomPort.class,
                    () -> (principal,start,end,roomId,page) -> {
                        var result=ctx.getBean(ResourceDirectory.class).list(principal,start,end,roomId,page);
                        if (result.page()*result.pageSize()>=result.total()) afterEnumeration.run();
                        return result;
                    }, def -> def.setPrimary(true));
            // The locator delegates to the real G1 service. Hooks reproduce stale reads and storage failures.
            ((GenericApplicationContext)ctx).registerBean("scenarioLocator",ReservationLocatorPort.class,() -> (id,caller) -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                locates.incrementAndGet();
                beforeLocate.run();
                var real=(ReservationLocatorPort)ctx.getBean(ReservationMutationPort.class);
                return afterLocate.apply(real.locate(id,caller));
            }, def -> def.setPrimary(true));
            ((GenericApplicationContext)ctx).registerBean("scenarioClock",Clock.class,() -> new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.fixed(clock,zone); }
                public Instant instant() { return clock; }
            }, def -> def.setPrimary(true));
        });
        app = application.run();
        base = "http://127.0.0.1:"+app.getEnvironment().getRequiredProperty("local.server.port");
        db = app.getBean(JdbcTemplate.class);
        assertEquals(schema,db.queryForObject("select current_schema()",String.class));
        tx = app.getBean(TransactionTemplate.class);
        bookings = app.getBean(ResourceTransactionCoordinator.class);
        sources = app.getBean(SourceClaimCoordinator.class);
    }

    @AfterAll void stopService() {
        try {
            if (app!=null) app.close();
        } finally {
            if (server!=null) server.stop(0);
            workers.shutdownNow();
            if (admin!=null) admin.execute("drop schema if exists "+schema+" cascade");
        }
    }

    @BeforeEach void reset() {
        var tables = db.queryForList("select tablename from pg_tables where schemaname=? and tablename<>'fixture_time'",
                String.class,schema);
        if (backgroundJobs()) assertEquals(0,count("reservation"));
        else db.execute("truncate "+String.join(",",tables)+" cascade");
        at(ZERO);
        sessions.clear();
        departments.clear();
        configs.set(0);
        locates.set(0);
        beforeLocate=()->{};
        afterLocate=value->value;
        qualifications.set(0);
        configOffline=false;
        maxHours=4;
        afterEnumeration=()->{};
        configBarrier=null;
        u=student(); v=student(); manager=manager();
        room=room(); seat=seat(room);
    }

    private void identity(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            var req = json.readTree(exchange.getRequestBody().readAllBytes());
            Object data;
            Object trace=randomUUID();
            if (path.equals("/internal/events")) {
                data=Map.of("accepted",true,"duplicate",false,"eventId",req.path("eventId"));
            } else if (path.equals("/internal/auth/introspect")) {
                data=sessions.get(req.path("sessionToken").asString());
            } else if (path.equals("/internal/config")) {
                configs.incrementAndGet();
                if (configOffline) { exchange.sendResponseHeaders(503,-1); return; }
                var gate = configBarrier;
                if (gate!=null) {
                    try { gate.await(4,SECONDS); }
                    catch (Exception failure) { exchange.sendResponseHeaders(503,-1); return; }
                }
                data=Map.of("version",maxHours==4?"7":"8","effectiveAt",ZERO.minusSeconds(86400).toString(),
                        "values",Map.of("reservationMaxHours",maxHours,"reservationAdvanceDays",7,"scanIntervalSeconds",10));
            } else if (path.equals("/internal/authorization/check")) {
                var p=sessions.get(exchange.getRequestHeaders().getFirst("X-Actor-Session"));
                data=authorization(p,req);
                if(data==null){exchange.sendResponseHeaders(409,-1);return;}
                if(data instanceof Integer status){exchange.sendResponseHeaders(status,-1);return;}
            } else if (path.startsWith("/internal/departments/")) {
                data=Map.of("id",path.substring(path.lastIndexOf('/')+1),"enabled",true,"version","1");
            } else if (path.equals("/internal/accounts/qualification-facts")) {
                qualifications.incrementAndGet();
                trace=req.path("traceId");
                var items=new ArrayList<Object>();
                for(var id:req.path("userIds")) items.add(Map.of("userId",id,"accountVersion","2","enabled",true,
                        "departmentId",departments.get(UUID.fromString(id.asString()))));
                data=Map.of("checkedAt",clock.toString(),"validUntil",clock.plusSeconds(5).toString(),"items",items);
            } else { exchange.sendResponseHeaders(404,-1); return; }
            var body=json.writeValueAsBytes(Map.of("traceId",trace,"data",data));
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            exchange.getResponseBody().write(body);
        }
    }

    Object authorization(CampusPrincipal p,JsonNode req) {
        var checked=Instant.now();
        var answers=new ArrayList<Object>();
        for(var check:req.path("checks")) answers.add(Map.of("action",check.path("action"),
                "checkId",check.path("checkId"),"target",check.path("target"),"allowed",
                p.grants().stream().anyMatch(g -> g.action().equals(check.path("action").asString()))));
        return Map.of("actorId",p.userId(),"accountVersion",p.accountVersion(),"permissionVersion",p.permissionVersion(),
                "items",answers,"checkedAt",checked.toString(),"validUntil",checked.plusSeconds(5).toString());
    }

    Reply scopeFacts(List<String> rooms) {
        var request=HttpRequest.newBuilder(URI.create(base+"/internal/rooms/scope-facts/query"))
                .header("Authorization","Bearer "+g4Token).header("Content-Type","application/json")
                .timeout(Duration.ofSeconds(8)).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(
                        Map.of("purpose","AUTHORIZATION","roomIds",rooms,"traceId",randomUUID())))).build();
        try {
            var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
            return new Reply(response.statusCode(),json.readTree(response.body()),"");
        } catch(IOException|InterruptedException failure){throw new AssertionError(failure);}
    }

    void at(Instant instant) {
        db.update("update fixture_time set t=?,running_from=null",from(instant));
        assertEquals(instant,db.queryForObject("select clock_timestamp()",Timestamp.class).toInstant());
        clock=instant;
    }

    CampusPrincipal account(String... actions) {
        var p = new CampusPrincipal(randomUUID(),"集成测试",randomUUID(),"1","1",
                Arrays.stream(actions).map(a->new CampusPrincipal.Grant(a,Map.of("kind","SCHOOL"))).toList(),
                false,"2035-01-01T00:00:00Z");
        sessions.put(p.userId().toString(),p);
        departments.put(p.userId(),p.deptId());
        return p;
    }

    CampusPrincipal student() {
        return account("reservation:create","reservation:checkin","reservation:cancel","reservation:read-own","room:read");
    }
    CampusPrincipal manager() { return account("room:display","room:manage"); }

    UUID room() {
        var id=randomUUID();
        var rule=randomUUID();
        db.update("""
                insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled,created_at)
                values (?,1,?,'自习室','东楼','东','CLASSROOM',120,true,true,clock_timestamp()-interval '1 day')
                """,id,id.toString());
        db.update("insert into opening_rule values (?,?,1,clock_timestamp()-interval '1 day')",rule,id);
        db.update("insert into opening_weekly select gen_random_uuid(),?,day,1,0,1440 from generate_series(1,7) day",rule);
        return id;
    }

    UUID seat(UUID id) {
        var s=randomUUID();
        db.update("insert into seat(id,version,room_id,code,socket_type,enabled,created_at) values (?,1,?,?,'FIXED',true,clock_timestamp()-interval '1 day')",s,id,s.toString());
        return s;
    }

    record Reply(int status,JsonNode body,String replay) {
        JsonNode data(){return body.path("data");}
        Reply expect(int expected) {
            assertEquals(expected,status,()->"error code="+body.path("code").asString(""));
            assertFalse(body.path("traceId").asString("").isBlank());
            return this;
        }
        void error(int expected,String code) {
            expect(expected);
            assertEquals(code,body.path("code").asString());
        }
    }

    Reply request(CampusPrincipal actor,String method,String path,UUID key,Object payload) {
        var builder=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(20))
                .header("Cookie","PJ_SESSION="+actor.userId()).header("X-CSRF-Token",randomUUID().toString());
        if (key!=null) builder.header("Idempotency-Key",key.toString());
        if (payload!=null) builder.header("Content-Type","application/json")
                .method(method,HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
        try {
            var response=client.send(builder.build(),HttpResponse.BodyHandlers.ofByteArray());
            return new Reply(response.statusCode(),json.readTree(response.body()),
                    response.headers().firstValue("Idempotency-Replayed").orElse(""));
        } catch (IOException|InterruptedException e) {throw new AssertionError(e);}
    }

    JsonNode get(CampusPrincipal actor,String path) { return request(actor,"GET",path,null,null).expect(200).data(); }
    Reply create(CampusPrincipal actor,UUID seat,Instant start,Instant end,UUID key) {
        return request(actor,"POST",PATH,key,Map.of("seatId",seat,"start",start.toString(),"end",end.toString()));
    }
    UUID book(CampusPrincipal actor,UUID seat,Instant start) {
        var reply=create(actor,seat,start,start.plusSeconds(3600),randomUUID()).expect(201);
        assertEquals("RESERVED",reply.data().path("status").asString());
        return UUID.fromString(reply.data().path("id").asString());
    }
    UUID book() {return book(u,seat,START);}
    String display(CampusPrincipal d,UUID room) {
        return get(d,"/api/m1/rooms/"+room+"/display-code").path("code").asString();
    }
    Reply check(CampusPrincipal actor,UUID id,String version,String value) {
        return request(actor,"POST",PATH+"/"+id+"/check-in",randomUUID(),Map.of("expectedVersion",version,"roomCode",value));
    }
    Reply cancel(UUID id,String version) {
        return request(u,"POST",PATH+"/"+id+"/cancel",randomUUID(),Map.of("expectedVersion",version,"reason","课程调整"));
    }
    Reservation due(UUID id) { return bookings.apply(null,id,"DUE",null,null,null,randomUUID(),randomUUID()); }
    int count(String query,Object... args) {
        return db.queryForObject("select count(*) from "+query,Integer.class,args);
    }
    void active(UUID id) {
        assertEquals(1,count("resource_claim where source_type='PERSONAL' and source_id=? and state='ACTIVE'",id));
    }
    void released(UUID id,Instant when) {
        assertEquals(1,count("resource_claim where source_type='PERSONAL' and source_id=? and state='RELEASED' and released_at=?",id,from(when)));
        assertEquals(1,count("claim_history h join resource_claim c on h.claim_id=c.id where c.source_id=? and h.state='RELEASED'",id));
        assertEquals(1,count("claim_history h join resource_claim c on h.claim_id=c.id where c.source_id=? and h.state='RELEASED' and h.effective_at=?",id,from(when)));
    }

    <T> List<T> race(Callable<T> task) throws Exception {
        var barrier=new CyclicBarrier(2);
        Callable<T> run=()->{barrier.await(5,SECONDS); return task.call();};
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(run);
            var b=pool.submit(run);
            return List.of(a.get(25,SECONDS),b.get(25,SECONDS));
        }
    }

    // Observe the actual blocker in PostgreSQL before releasing a transaction, never just sleep.
    void blocked(Future<?> pending) {
        var limit=System.nanoTime()+SECONDS.toNanos(8);
        while(true) {
            // A worker connection can start after our first activity snapshot in this transaction.
            db.execute("select pg_stat_clear_snapshot()");
            if(db.queryForObject("""
                    select exists(select 1 from pg_stat_activity
                        where datname=current_database() and pg_backend_pid()=any(pg_blocking_pids(pid)))
                    """,Boolean.class)) return;
            assertFalse(pending.isDone(),"expected wait for database lock");
            assertTrue(System.nanoTime()<limit,"lock wait not observed");
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
        }
    }

    void noReservation() {
        for(var table:List.of("reservation","reservation_history","g1_creation_intent",
                "resource_claim where source_type='PERSONAL'","g1_outbox where payload->'audit'->>'result'='SUCCESS'"))
            assertEquals(0,count(table),table);
    }
    SourceClaimCommand.Create repairCommand() {
        return new SourceClaimCommand.Create(SourceType.REPAIR,randomUUID(),room,randomUUID(),DIGEST,1,
                randomUUID(),clock,clock,null,"整室维修",randomUUID());
    }

    SourceClaimCommand.Create repair() {
        var command=repairCommand();
        assertFalse(assertInstanceOf(ClaimOutcome.Applied.class,sources.execute(command)).replayed());
        return command;
    }

    void release(SourceClaimCommand.Create command) {
        var result=sources.execute(new SourceClaimCommand.Release(command.sourceType(),command.sourceId(),room,
                randomUUID(),DIGEST,2,command.actorId(),clock,"维修完成"));
        assertFalse(assertInstanceOf(ClaimOutcome.Applied.class,result).replayed());
        assertEquals(1,count("resource_claim where source_id=? and state='RELEASED'",command.sourceId()));
    }

    String roomPath() {return "/api/m1/admin/rooms/"+room;}
    String seatPath() {return "/api/m1/admin/seats/"+seat;}

    Map<String,Object> opening(String start,String end) {
        var weekly=get(manager,roomPath()).path("opening").path("weekly");
        return Map.of("weekly",weekly,"exceptions",List.of(Map.of("date","2026-10-24","intervals",
                List.of(Map.of("start",start,"end",end)))));
    }

    Map<String,Object> restriction(UUID target,Instant start) {
        var change=new HashMap<String,Object>();
        change.put("kind","RESTRICT");
        change.put("start",start.toString());
        change.put("end",END.toString());
        change.put("reason","停用");
        change.put("seatId",target);
        return change;
    }

    JsonNode preview(Map<String,Object> change,int expected) {
        var version=get(manager,roomPath()).path("version").asString();
        var data=request(manager,"POST",roomPath()+"/impact-preview",null,
                Map.of("expectedVersion",version,"change",change)).expect(200).data();
        assertEquals(version,data.path("roomVersion").asString());
        assertEquals(expected,data.path("affectedCount").asInt(-1));
        return data;
    }

    Reply confirm(Map<String,Object> change,JsonNode preview) {
        var submit=new HashMap<>(change);
        submit.put("expectedVersion",preview.path("roomVersion").asString());
        submit.put("impactToken",preview.path("token").asString());
        return switch(submit.remove("kind").toString()) {
            case "ROOM_UPDATE" -> request(manager,"PATCH",roomPath(),randomUUID(),submit);
            case "SEAT_UPDATE" -> {
                assertEquals(seat,submit.remove("seatId"));
                submit.put("roomVersion",submit.get("expectedVersion"));
                submit.put("expectedVersion",get(manager,seatPath()).path("version").asString());
                yield request(manager,"PATCH",seatPath(),randomUUID(),submit);
            }
            case "OPENING_REPLACE" -> request(manager,"PUT",roomPath()+"/opening-rules",randomUUID(),submit);
            case "RESTRICT" -> request(manager,"POST",roomPath()+"/restrictions",randomUUID(),submit);
            default -> throw new AssertionError();
        };
    }

    JsonNode commit(Map<String,Object> change,int expected) {
        return confirm(change,preview(change,expected)).expect("RESTRICT".equals(change.get("kind"))?201:200).data();
    }
}
