package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated G1 migrations. Only the time source is fixed, in this disposable schema. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ReservationDatabase {
    protected static final Instant START = Instant.parse("2026-10-24T01:00:00Z"); // 09:00 Asia/Shanghai
    protected final UUID room = randomUUID(), seat = randomUUID(), owner = randomUUID();
    protected final CampusPrincipal student = student(owner);
    protected final JsonMapper json = JsonMapper.builder().build();
    protected JdbcTemplate jdbc;
    protected TransactionTemplate tx;
    protected ReservationService service;
    protected ReservationStore store;
    protected ReservationEvents events;
    protected ReservationWrites writes;
    protected RoomCodes codes;
    protected ReservationJobs jobs;

    private final String schema = "g1_clock_" + randomUUID().toString().replace("-", "");
    private JdbcTemplate admin;

    protected CampusPrincipal student(UUID id) {
        return new CampusPrincipal(id, "测试学生", randomUUID(), "1", "1",
                List.of("reservation:create", "reservation:cancel", "reservation:checkin").stream()
                        .map(action -> new CampusPrincipal.Grant(action, Map.of("kind","SCHOOL"))).toList(),
                false, "2030-01-01T00:00:00Z");
    }

    @BeforeAll protected void migrate() throws Exception {
        String url = Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
        assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
        var user = System.getenv("G4_SCOPE_TEST_DB_USERNAME");
        var password = System.getenv("G4_SCOPE_TEST_DB_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        admin.execute("create schema " + schema);
        var ds = new DriverManagerDataSource(url + "?currentSchema=" + schema + ",pg_catalog&socketTimeout=20", user, password);
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        try (var files = Files.list(Path.of("../../db/m1/g1"))) {
            for (var file : files.filter(p -> p.toString().endsWith(".sql")).sorted().toList())
                jdbc.execute(Files.readString(file));
        }
        // A second committed connection advances the clock only after the waiter is visibly blocked.
        jdbc.execute("create table fixture_time(t timestamptz not null)");
        jdbc.update("insert into fixture_time values (?)", from(START));
        for (var fn : List.of("clock_timestamp", "statement_timestamp", "transaction_timestamp")) {
            jdbc.execute("create function " + schema + "." + fn + "() returns timestamptz language sql as " +
                    "$$ select t from " + schema + ".fixture_time $$");
        }
        var secrets = new ReservationSecrets(randomUUID().toString());
        store = new ReservationStore(jdbc);
        writes = new ReservationWrites(jdbc, json, tx, secrets);
        events = new ReservationEvents(jdbc, json, store, secrets);
        codes = new RoomCodes(jdbc, store, events, secrets);
        service = new ReservationService(store, writes, events, codes);
        jobs = new ReservationJobs(store, jdbc, events);
        assertEquals(START, store.now());
    }

    @AfterAll protected void dropSchema() {
        if (admin != null) admin.execute("drop schema if exists " + schema + " cascade");
    }

    @BeforeEach protected void reset() {
        jdbc.execute("truncate reservation,g1_creation_intent,g1_idempotency,g1_operation,room_code,g1_code_failure cascade");
        at(START.minusSeconds(3600));
    }

    protected void at(Instant time) {
        assertEquals(1, jdbc.update("update fixture_time set t=?", from(time)));
    }

    protected TxContext context(UUID actor) {
        return new TxContext(randomUUID(), room, actor, 1, store.now(), actor, randomUUID());
    }

    protected Reservation create(Instant start, UUID key, String digest) {
        return service.create(context(owner), student, new CreateInput(seat, start, start.plusSeconds(3600)),
                new ReservationRules(4, 7, 15, 15), 1, new Resources("R", "测试室", "A"),
                new CreationIntent(key, digest));
    }

    protected Reservation book(Instant start) {
        return tx.execute(t -> create(start, randomUUID(), "a".repeat(64)));
    }

    protected ReservationTransition check(Reservation r, String code) {
        var location = service.locate(r.id(), ResourceCaller.user(student, "reservation:checkin", null));
        return tx.execute(t -> service.apply(context(owner), r.id(), "CHECKIN", location, r.version(), null, code));
    }

    protected ReservationTransition due(ReservationLocation location) {
        return tx.execute(t -> service.apply(context(null), location.reservationId(), "DUE", location, null, null, null));
    }

    protected int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    protected <T> List<T> race(Callable<T> task) throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<T> contender = () -> {
            barrier.await(10, SECONDS);
            return task.call();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(contender);
            var second = pool.submit(contender);
            return List.of(first.get(20, SECONDS), second.get(20, SECONDS));
        }
    }
}
