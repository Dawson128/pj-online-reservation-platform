package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises only G1-owned SQL. G4 coordinator tests additionally cover the owner and room locks. */
class JdbcReservationIT {
    private static final UUID owner=randomUUID(),room=randomUUID(),seat=randomUUID();
    private static final CampusPrincipal principal=new CampusPrincipal(owner,"测试学生",randomUUID(),"1","1",
            List.of("reservation:create","reservation:cancel","reservation:checkin").stream()
                    .map(a -> new CampusPrincipal.Grant(a,Map.of("kind","SCHOOL"))).toList(),false,"2030-01-01T00:00:00Z");
    private static final JsonMapper json=JsonMapper.builder().build();
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static ReservationService service;
    private static ReservationStore store;
    private static RoomCodes codes;
    private static ReservationWrites writes;
    private static ReservationJobs jobs;
    private static ReservationOperations operations;

    @BeforeAll static void setup() throws Exception {
        String url=Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
        assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
        String schema="g1_it_"+randomUUID().toString().replace("-","");
        var ds=new DriverManagerDataSource(url,System.getenv("G4_SCOPE_TEST_DB_USERNAME"),
                System.getenv("G4_SCOPE_TEST_DB_PASSWORD"));
        try (var connection=ds.getConnection(); var statement=connection.createStatement();
             var migrations=Files.list(Path.of("../../db/m1/g1"))) {
            statement.execute("create schema "+schema);
            statement.execute("set search_path to "+schema);
            for (var sql : migrations.filter(p -> p.toString().endsWith(".sql")).sorted().toList())
                statement.execute(Files.readString(sql));
        }
        ds.setUrl(url+"?currentSchema="+schema);
        jdbc=new JdbcTemplate(ds);
        var transactions=new DataSourceTransactionManager(ds);
        tx=new TransactionTemplate(transactions);
        var secrets=new ReservationSecrets(randomUUID().toString());
        store=new ReservationStore(jdbc);
        writes=new ReservationWrites(jdbc,json,tx,secrets);
        var events=new ReservationEvents(jdbc,json,store,secrets);
        codes=new RoomCodes(jdbc,store,events,secrets);
        service=new ReservationService(store,writes,events,codes);
        jobs=new ReservationJobs(store,jdbc,events);
        operations=new ReservationOperations(jdbc,json,events);
    }

    @BeforeEach void cleanFixture() {
        jdbc.execute("truncate reservation,g1_creation_intent,g1_idempotency,g1_operation,room_code,g1_code_failure cascade");
    }

    private static TxContext context(UUID actor) {
        return new TxContext(randomUUID(),room,actor,1,store.now(),actor,randomUUID());
    }

    private static Reservation create(UUID key,String digest) {
        Instant start=store.now().truncatedTo(ChronoUnit.HOURS).plusSeconds(7200);
        return service.create(context(owner),principal,new CreateInput(seat,start,start.plusSeconds(3600)),
                new ReservationRules(4,7,15,15),1,new Resources("ROOM-1","测试室","A-1"),new CreationIntent(key,digest));
    }

    private static int count(String table) { return jdbc.queryForObject("select count(*) from "+table,Integer.class); }

    @Test void atomicWriteAndLongTermReplay() {
        UUID key=randomUUID();
        String digest=writes.digest(Map.of("test",1));
        tx.executeWithoutResult(t -> {
            create(key,digest);
            t.setRollbackOnly();
        });
        for (String table : List.of("reservation","reservation_history","g1_creation_intent","g1_outbox","g1_operation"))
            assertEquals(0,count(table));
        var first=writes.run(owner,ReservationWrites.CREATE,key,digest,randomUUID(),201,
                () -> tx.execute(t -> create(key,digest)));
        var r=(Reservation)first.data();
        assertEquals(List.of("reservation:cancel"),r.allowedActions());
        assertTrue(json.valueToTree(r).path("version").isString());
        var cached=writes.run(owner,ReservationWrites.CREATE,key,digest,randomUUID(),201,
                () -> fail("cached request executed twice"));
        assertEquals(first.traceId(),cached.traceId());
        assertTrue(cached.replayed());
        assertEquals("USER_TIME_CONFLICT",assertThrows(ReservationException.class,
                () -> tx.execute(t -> create(randomUUID(),digest))).code());
        var location=service.locate(r.id(),ResourceCaller.user(principal,"reservation:cancel",null));
        assertTrue(tx.execute(t -> service.apply(context(owner),r.id(),"CANCEL",location,1L,"变更计划",null)).releasePersonal());
        assertEquals(List.of("G1-P03","G1-P06"),jdbc.queryForList(
                "select action from reservation_history where reservation_id=? order by version",String.class,r.id()));
        assertEquals(1,count("g1_outbox where event_type='ReservationCancelled' and payload#>>'{audit,action}'='G1-P06'"));
        jdbc.update("update g1_idempotency set expires_at=now()-interval '1 hour'");
        var replay=writes.run(owner,ReservationWrites.CREATE,key,digest,randomUUID(),201,
                () -> service.resolve(principal,key,digest).reservation());
        assertEquals(200,replay.status());
        assertEquals("CANCELLED_USER",((Reservation)replay.data()).status());
        assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(ReservationException.class,
                () -> service.resolve(principal,key,"a".repeat(64))).code());
        assertEquals(1,count("reservation"));
        assertEquals(2,count("reservation_history"));
    }

    @Test void dueAndMaintenanceAreIdempotent() {
        var r=tx.execute(t -> create(randomUUID(),"a".repeat(64)));
        Instant start=store.now().truncatedTo(ChronoUnit.HOURS).minusSeconds(3600);
        jdbc.update("""
                update reservation set created_at=?,start_at=?,end_at=?,checkin_deadline=? where id=?
                """,from(start.minusSeconds(120)),from(start),from(start.plusSeconds(3600)),from(start.plusSeconds(900)),r.id());
        assertEquals(List.of(r.id()),jobs.due(10));
        jobs.failed(r.id());
        assertTrue(jobs.due(10).isEmpty());
        assertEquals("DEPENDENCY_UNAVAILABLE",jdbc.queryForObject(
            "select error_body->>'code' from g1_operation where category='RESOURCE'",String.class));
        var result=tx.execute(t -> service.applyMaintenance(context(null),List.of(new Impact(r.id(),1,"维护")),
                new Ref("REPAIR",randomUUID()),store.now()));
        assertEquals(start.plusSeconds(900),result.getFirst().releaseEffectiveAt());
        jobs.failed(r.id());
        assertEquals("SUCCEEDED",jdbc.queryForObject("select status from g1_operation where category='RESOURCE'",String.class));
        jdbc.update("update g1_operation set status='PENDING' where category='RESOURCE'");
        jobs.reconcile();
        assertEquals("SUCCEEDED",jdbc.queryForObject("select status from g1_operation where category='RESOURCE'",String.class));
        var location=service.locate(r.id(),ResourceCaller.due());
        assertFalse(tx.execute(t -> service.apply(context(null),r.id(),"DUE",location,null,null,null)).releasePersonal());
        assertEquals(1,count("violation"));
        assertEquals(2,count("reservation_history"));
        assertTrue(jobs.due(10).isEmpty());
    }

    @Test void codeProtectedAndErrorsPersistAcrossRollback() {
        var display=tx.execute(t -> codes.display(room));
        assertEquals(display.code(),codes.display(room).code());
        assertNotEquals(display.code(),codes.display(randomUUID()).code());
        assertFalse(display.toString().contains(display.code()));
        assertTrue(codes.match(owner,room,randomUUID(),randomUUID(),store.now(),display.code()).matches());
        for (int n=0;n<5;n++) {
            tx.executeWithoutResult(t -> {
                assertFalse(codes.match(owner,room,randomUUID(),randomUUID(),store.now(),"00000000").matches());
            });
        }
        assertEquals(5,count("g1_code_failure"));
        assertEquals(429,assertThrows(ReservationException.class,() ->
                codes.match(owner,room,randomUUID(),randomUUID(),store.now(),display.code())).status());
        assertFalse(jdbc.queryForObject("select string_agg(payload::text,'') from g1_outbox",String.class)
                .contains(display.code()));
    }

    private static final class Destination implements AutoCloseable {
        private final HttpServer server;
        final OutboxDelivery delivery;
        final Queue<String> envelopes=new ConcurrentLinkedQueue<>();
        volatile int response;

        Destination(int response) throws Exception {
            this.response=response;
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/internal/events",exchange -> {
                try (exchange) {
                    var envelope=json.readTree(exchange.getRequestBody());
                    envelopes.add(envelope.toString());
                    int status=this.response;
                    byte[] body=status==200
                            ? json.writeValueAsBytes(Map.of("data",Map.of("accepted",true,"duplicate",true,
                                    "eventId",envelope.path("eventId").asText())))
                            : json.writeValueAsBytes(Map.of("code",switch (status) {
                                case 400 -> "VALIDATION_ERROR";
                                case 403 -> "FORBIDDEN";
                                default -> "DEPENDENCY_UNAVAILABLE";
                            }));
                    exchange.getResponseHeaders().set("Content-Type","application/json");
                    exchange.sendResponseHeaders(status,body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            delivery=new OutboxDelivery(jdbc,tx,json,"http://127.0.0.1:"+server.getAddress().getPort(),"fixture");
        }

        void assertSameEvent(UUID event,int attempts) {
            assertEquals(attempts,envelopes.size());
            assertEquals(1,new HashSet<>(envelopes).size());
            assertEquals(event.toString(),json.readTree(envelopes.element()).path("eventId").asText());
        }

        @Override public void close() { server.stop(0); }
    }

    @Test @DisplayName("TC-L05-03-integration / HTTP 400")
    void receiptRequiredAndManualRetryKeepsEvent() throws Exception {
        rejectThenRetry(400,"VALIDATION_ERROR");
    }

    @Test @DisplayName("TC-L05-03-integration / HTTP 403")
    void forbiddenBlocksWithDistinctErrorAndRetainsEvent() throws Exception {
        rejectThenRetry(403,"FORBIDDEN");
    }

    private void rejectThenRetry(int status,String code) throws Exception {
        tx.execute(t -> create(randomUUID(),"b".repeat(64)));
        UUID event=(UUID)operations.listOutbox().getFirst().get("eventId");
        try (var destination=new Destination(status)) {
            assertEquals(1,destination.delivery.deliver(1));
            var op=operations.list().getFirst();
            var id=(UUID)op.get("id");
            assertEquals("BLOCKED",op.get("status"));
            assertEquals(true,op.get("needsAttention"));
            assertEquals(code,jdbc.queryForObject("select error_code from g1_operation where id=?",String.class,id));
            assertEquals(code,json.valueToTree(op.get("error")).path("code").asText());
            assertNull(op.get("nextRetryAt"));
            assertNull(operations.outbox(event).get("acceptedAt"));
            assertEquals(0,destination.delivery.deliver(1));
            var queued=tx.execute(t -> operations.retry(id,Long.parseLong((String)op.get("version")),
                    "核验事件",owner,randomUUID()));
            assertEquals("PENDING",queued.get("status"));
            assertEquals(id,queued.get("id"));
            assertEquals(op.get("source"),queued.get("source"));
            destination.response=200;
            assertEquals(1,destination.delivery.deliver(1));
            assertEquals("SUCCEEDED",operations.get(id).get("status"));
            assertNull(operations.get(id).get("error"));
            assertNotNull(operations.outbox(event).get("acceptedAt"));
            destination.assertSameEvent(event,2);
        }
    }

    private static void retryDue() {
        tx.executeWithoutResult(t -> {
            assertEquals(1,jdbc.update("update g1_operation set next_retry_at=now()-interval '1 second' where status='RETRY_WAIT'"));
            assertEquals(1,jdbc.update("update g1_outbox set next_retry_at=now()-interval '1 second' where delivered_at is null"));
        });
    }

    private static java.sql.Timestamp recoveredAt() {
        return jdbc.queryForObject("select recovered_at from g1_operation where status='RETRY_WAIT'",java.sql.Timestamp.class);
    }

    @Test @DisplayName("技术 v2 §7 503 重试间隔和依赖恢复后确认")
    void unavailableBackoffAndRecoveryKeepsOriginalEnvelope() throws Exception {
        tx.execute(t -> create(randomUUID(),"b".repeat(64)));
        UUID event=(UUID)operations.listOutbox().getFirst().get("eventId");
        try (var destination=new Destination(503)) {
            int attempts=0;
            for (int delay : List.of(5,15,30,60,60)) {
                if (attempts>0) retryDue();
                assertEquals(1,destination.delivery.deliver(1));
                var op=operations.list().getFirst();
                assertEquals("RETRY_WAIT",op.get("status"));
                assertEquals(++attempts,op.get("attemptCount"));
                assertEquals("DEPENDENCY_UNAVAILABLE",json.valueToTree(op.get("error")).path("code").asText());
                assertEquals(delay,Duration.between((Instant)op.get("updatedAt"),(Instant)op.get("nextRetryAt"))
                        .toMillis()/1000.0,0.05);
                assertEquals(op.get("nextRetryAt"),operations.outbox(event).get("nextRetryAt"));
                assertNull(operations.outbox(event).get("acceptedAt"));
                assertNull(recoveredAt());
            }
            destination.response=200;
            retryDue();
            assertEquals(1,destination.delivery.deliver(1));
            assertEquals("SUCCEEDED",operations.list().getFirst().get("status"));
            assertNotNull(operations.outbox(event).get("acceptedAt"));
            assertEquals(0,destination.delivery.deliver(1));
            destination.assertSameEvent(event,6);
        }
    }

    private static void acknowledgeIndependentEvent(Destination destination) {
        // Do not make the original envelope eligible while a separate, valid event is being delivered.
        jdbc.update("update g1_operation set next_retry_at=now()+interval '60 seconds' where status='RETRY_WAIT'");
        tx.executeWithoutResult(t -> codes.rotate(randomUUID()));
        destination.response=200;
        assertEquals(1,destination.delivery.deliver(1));
        destination.response=503;
    }

    @Test @DisplayName("技术 v2 L767 首次恢复后五分钟仍未确认须阻断")
    void firstSuccessfulReceiptStartsPersistentFiveMinuteBudget() throws Exception {
        tx.execute(t -> create(randomUUID(),"c".repeat(64)));
        UUID event=(UUID)operations.listOutbox().getFirst().get("eventId");
        UUID id=(UUID)operations.list().getFirst().get("id");
        try (var destination=new Destination(503)) {
            assertEquals(1,destination.delivery.deliver(1));
            assertNull(recoveredAt());
            // A long outage before the first receipt cannot consume the recovery budget.
            jdbc.update("update g1_operation set accepted_at=now()-interval '20 minutes'");
            var before=store.now();
            acknowledgeIndependentEvent(destination);
            assertEquals(1,count("g1_outbox where delivered_at is not null"));
            var first=recoveredAt();
            assertNotNull(first);
            assertFalse(first.toInstant().isBefore(before));
            assertFalse(first.toInstant().isAfter(store.now()));
            assertEquals("RETRY_WAIT",operations.get(id).get("status"));
            retryDue();
            assertEquals(1,destination.delivery.deliver(1));
            assertEquals(first,recoveredAt());
            acknowledgeIndependentEvent(destination);
            assertEquals(2,count("g1_outbox where delivered_at is not null"));
            assertEquals(first,recoveredAt());
            assertEquals("RETRY_WAIT",operations.get(id).get("status"));

            // The five-minute deadline takes priority over the outstanding 60-second backoff.
            assertEquals(1,jdbc.update("update g1_operation set recovered_at=now()-interval '5 minutes' where id=?",id));
            assertEquals(1,destination.delivery.deliver(1));
            var blocked=operations.get(id);
            assertEquals("BLOCKED",blocked.get("status"));
            assertEquals(true,blocked.get("needsAttention"));
            assertEquals("DEPENDENCY_UNAVAILABLE",json.valueToTree(blocked.get("error")).path("code").asText());
            assertNull(blocked.get("nextRetryAt"));
            assertNull(operations.outbox(event).get("acceptedAt"));
            assertNull(operations.outbox(event).get("nextRetryAt"));
            assertEquals(0,destination.delivery.deliver(1));
            assertEquals(3,destination.envelopes.stream()
                    .filter(s -> event.toString().equals(json.readTree(s).path("eventId").asText())).count());
        }
    }
}
