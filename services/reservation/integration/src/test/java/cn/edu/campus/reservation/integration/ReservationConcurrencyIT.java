package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.api.ResourceTransactionCoordinator.Outcome;
import cn.edu.campus.reservation.g4.application.*;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.*;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** T-G1-BOOK and maintenance atomicity (v2 §§3.2, 7.2, 8.4). Real Spring transactions, no HTTP. */
class ReservationConcurrencyIT {
    @EnableTransactionManagement(proxyTargetClass = true)
    @ComponentScan(basePackages = "cn.edu.campus.reservation.g1", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = ".*[.](ReservationService|ReservationWrites|ReservationSecrets|ReservationEvents|RoomCodes|ReservationStore)"))
    static class Ports {}

    private static final String DIGEST = "a".repeat(64);
    private static final ReservationRules RULES = new ReservationRules(4, 7, 15, 15);
    private final String schema = "booking_it_" + randomUUID().toString().replace("-", "");
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate jdbc;
    private ResourceTransactionCoordinator bookings;
    private SourceClaimCoordinator sources;
    private Instant start;

    @BeforeEach void setup() throws Exception {
        String url = Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
        assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
        var ds = new DriverManagerDataSource(url, System.getenv("G4_SCOPE_TEST_DB_USERNAME"),
                System.getenv("G4_SCOPE_TEST_DB_PASSWORD"));
        new JdbcTemplate(ds).execute("create schema " + schema);
        ds.setUrl(url + "?currentSchema=" + schema + "&socketTimeout=20");
        jdbc = new JdbcTemplate(ds);
        try (var migrations = Files.walk(Path.of("../../db/m1"))) {
            for (Path file : migrations.filter(p -> p.toString().endsWith(".sql"))
                    .sorted(Comparator.comparing(Path::getFileName)).toList()) {
                jdbc.execute(Files.readString(file));
            }
        }
        var manager = new DataSourceTransactionManager(ds);
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture",
                Map.of("G1_SECRET", randomUUID().toString())));
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(JdbcClient.class, () -> JdbcClient.create(jdbc));
        context.registerBean(DataSourceTransactionManager.class, () -> manager);
        context.registerBean(TransactionTemplate.class, () -> new TransactionTemplate(manager));
        context.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
        context.register(Ports.class, ReservationCoordinator.class, PersonalLedger.class, AvailabilityService.class,
                JdbcResourceQueryRepository.class, JdbcResourceWriteRepository.class, JdbcTransactionJournal.class,
                MaintenanceLink.class, SourceClaimCoordinator.class, G4EventFactory.class);
        context.refresh();
        bookings = context.getBean(ResourceTransactionCoordinator.class);
        sources = context.getBean(SourceClaimCoordinator.class);
        start = now().truncatedTo(ChronoUnit.HOURS).plus(2, ChronoUnit.HOURS);
    }

    @AfterEach void cleanup() {
        try { context.close(); }
        finally { if (jdbc != null) jdbc.execute("drop schema " + schema + " cascade"); }
    }

    private Instant now() {
        return jdbc.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
    }

    private UUID room() {
        UUID room = randomUUID(), rule = randomUUID();
        jdbc.update("""
                insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled)
                values (?,1,?,'自习室','东楼','东','CLASSROOM',120,true,true)
                """, room, room.toString());
        jdbc.update("insert into opening_rule values (?,?,1,now())", rule, room);
        jdbc.update("insert into opening_weekly select gen_random_uuid(),?,day,1,0,1440 from generate_series(1,7) day", rule);
        return room;
    }

    private UUID seat(UUID room) {
        UUID seat = randomUUID();
        jdbc.update("insert into seat(id,version,room_id,code,socket_type,enabled) values (?,1,?,?,'FIXED',true)",
                seat, room, seat.toString());
        return seat;
    }

    private CampusPrincipal student() {
        return new CampusPrincipal(randomUUID(), "测试学生", randomUUID(), "1", "1",
                List.of("reservation:create", "reservation:cancel").stream()
                        .map(a -> new CampusPrincipal.Grant(a, Map.of("kind", "SCHOOL"))).toList(),
                false, start.plus(1, ChronoUnit.DAYS).toString());
    }

    private record Request(CampusPrincipal user, CreateInput input, UUID key) {}

    private Request request(CampusPrincipal user, UUID seat) {
        return new Request(user, new CreateInput(seat, start, start.plusSeconds(3600)), randomUUID());
    }

    private Outcome submit(Request req, boolean configured) {
        return bookings.create(req.user(), req.input(), configured ? RULES : null,
                configured ? 1L : null, req.key(), DIGEST, randomUUID());
    }

    @Test void invalidTimePrecedesSeatConflictAndDoesNotCreateIntent() {
        var seat = seat(room());
        var first = request(student(), seat);
        submit(first,true);
        var invalid = new Request(student(), new CreateInput(seat,start,start.plusSeconds(5400)),randomUUID());
        var error = assertThrows(ReservationException.class, () -> submit(invalid,true));
        assertEquals(422,error.status());
        assertEquals("TIME_RULE_VIOLATION",error.code());
        assertEquals(1,count("g1_creation_intent"));
    }

    private record Result(String code, Reservation reservation) {}

    private List<Result> race(Request first, Request second) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var results = List.of(first, second).stream().map(req -> executor.submit(() -> {
                assertEquals(new Outcome("NEEDS_CONFIG", null), submit(req, false));
                barrier.await(10, SECONDS);
                try {
                    Outcome out = submit(req, true);
                    return new Result(out.disposition(), out.reservation());
                } catch (ReservationException rejected) {
                    assertEquals(409, rejected.status());
                    return new Result(rejected.code(), null);
                }
            })).toList();
            return List.of(results.getFirst().get(25, SECONDS), results.getLast().get(25, SECONDS));
        }
    }

    private int count(String query) {
        return jdbc.queryForObject("select count(*) from " + query, Integer.class);
    }

    private Reservation assertWinner(List<Result> results, String other) {
        assertEquals(List.of("CREATED", other), results.stream().map(Result::code).sorted().toList());
        var winner = results.stream().filter(r -> r.code().equals("CREATED")).findFirst().orElseThrow().reservation();
        assertEquals("RESERVED", winner.status());
        assertEquals(List.of(winner.id()),jdbc.queryForList("""
                select id from reservation where status in ('RESERVED','CHECKED_IN')
                and (owner_id=? or seat_id=?) and start_at<? and end_at>?
                """,UUID.class,winner.ownerId(),winner.seatId(),java.sql.Timestamp.from(winner.end()),
                java.sql.Timestamp.from(winner.start())));
        assertEquals(1, count("resource_claim"));
        assertEquals(winner.id(), jdbc.queryForObject("""
                select source_id from resource_claim where source_type='PERSONAL' and state='ACTIVE'
                and room_id=? and seat_id=?
                """, UUID.class, winner.roomId(), winner.seatId()));
        assertEquals(1, count("claim_history"));
        assertEquals(1, count("claim_history h join g1_outbox e on e.event_id=h.audit_event_id " +
            "where h.event_id=h.audit_event_id and e.payload->'audit'->>'id'=h.audit_event_id::text"));
        return winner;
    }

    @Test void oneUserCannotBookOverlappingTimesAcrossRooms() throws Exception {
        var user = student();
        var left = request(user, seat(room()));
        var right = request(user, seat(room()));
        var winner = assertWinner(race(left, right), "USER_TIME_CONFLICT");
        var lost = winner.seatId().equals(left.input().seatId()) ? right : left;
        assertEquals("NEEDS_CONFIG", submit(lost, false).disposition());
        assertEquals("CREATED", submit(request(student(), lost.input().seatId()), true).disposition());
    }

    @Test void twoStudentsCannotOccupyTheSameSeatButAdjacentTimesAreAllowed() throws Exception {
        UUID seat = seat(room());
        var left = request(student(), seat);
        var right = request(student(), seat);
        var winner = assertWinner(race(left, right), "RESOURCE_CONFLICT");
        var lost = winner.ownerId().equals(left.user().userId()) ? right : left;
        assertEquals("NEEDS_CONFIG", submit(lost, false).disposition());
        var adjacent = new CreateInput(seat, winner.end(), winner.end().plusSeconds(3600));
        assertEquals("CREATED", submit(new Request(lost.user(), adjacent, randomUUID()), true).disposition());
    }

    @Test void sameKeyAfterTwoAbsentProbesReplaysEvenAfterCancellation() throws Exception {
        var req = request(student(), seat(room()));
        var results = race(req, req);
        var winner = assertWinner(results, "REPLAYED");
        results.forEach(r -> assertEquals(winner.id(), r.reservation().id()));
        bookings.apply(req.user(), winner.id(), "CANCEL", winner.version(), "计划变更", null, randomUUID(), randomUUID());
        var replay = submit(req, false);
        assertEquals("REPLAYED", replay.disposition());
        assertEquals(winner.id(), replay.reservation().id());
        assertEquals("CANCELLED_USER", replay.reservation().status());
        var changed = new CreateInput(winner.seatId(), winner.end(), winner.end().plusSeconds(3600));
        var conflict = assertThrows(ReservationException.class, () -> bookings.create(req.user(), changed, null,
                null, req.key(), "b".repeat(64), randomUUID()));
        assertEquals(409, conflict.status());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.code());
        assertEquals(1, count("resource_claim where state='RELEASED'"));
        assertEquals(2, count("claim_history"));
    }

    @Test void failedLedgerHistoryRollsBackIntentAndReservationThenSameKeySucceeds() {
        var req = request(student(), seat(room()));
        jdbc.execute("alter table claim_history add constraint fail_history check (false)");
        var failure = assertThrows(DataIntegrityViolationException.class, () -> submit(req, true));
        assertTrue(failure.getMostSpecificCause().getMessage().contains("fail_history"));
        assertEquals(0, count("resource_claim"));
        assertEquals(0, count("claim_history"));
        assertEquals("NEEDS_CONFIG", submit(req, false).disposition());
        jdbc.execute("alter table claim_history drop constraint fail_history");
        assertEquals("CREATED", submit(req, true).disposition());
        assertEquals(1, count("resource_claim"));
    }

    // 真实数据库时钟已超过签到截止，后台扫描尚未运行。两组夹具的 PERSONAL 均仍然生效。
    private UUID inProgress(UUID room, Instant from, boolean checkedIn) {
        UUID id = randomUUID(), seat = seat(room);
        Timestamp created = Timestamp.from(from.minusSeconds(600));
        Timestamp begin = Timestamp.from(from), end = Timestamp.from(from.plusSeconds(3 * 3600));
        int version = checkedIn ? 2 : 1;
        jdbc.update("""
                insert into reservation(id,owner_id,department_snapshot,room_id,room_code,room_name,seat_id,seat_code,
                    start_at,end_at,checkin_deadline,status,checked_in_at,config_version,max_hours,advance_days,
                    created_at,updated_at,version)
                values (?,?,?,?,?,'自习室',?,?,?,?,?,?,?,1,4,7,?,?,?)
                """, id, randomUUID(), randomUUID(), room, room.toString(), seat, seat.toString(),
                begin, end, Timestamp.from(from.plusSeconds(900)), checkedIn ? "CHECKED_IN" : "RESERVED",
                checkedIn ? begin : null, created, checkedIn ? begin : created, version);
        jdbc.update("""
                insert into resource_claim(id,version,room_id,seat_id,source_type,source_id,start_at,end_at,
                    state,effective_at,reason,source_version,operation_id)
                values (?,?,?,?,'PERSONAL',?,?,?,'ACTIVE',?,'个人预约',?,?)
                """, randomUUID(), version, room, seat, id, begin, end, created, version, randomUUID());
        return id;
    }

    private SourceClaimCommand.Create whole(UUID room, Instant from) {
        // 整室请求覆盖预约最后一小时；来件时间早于截止，裁决必须使用取得房间锁后的时钟。
        return new SourceClaimCommand.Create(SourceType.WHOLE, randomUUID(), room, randomUUID(), DIGEST,
                1, randomUUID(), from.plusSeconds(899), from.plusSeconds(7200), from.plusSeconds(10800), "整室批准");
    }

    private void assertNoShow(UUID id, Instant from) {
        var deadline = Timestamp.from(from.plusSeconds(900));
        assertEquals(1, jdbc.queryForObject("""
                select count(*) from reservation r join violation v on v.id=r.violation_id
                    join reservation_history h on h.reservation_id=r.id and h.version=r.version
                    join resource_claim c on c.source_type='PERSONAL' and c.source_id=r.id
                    join claim_history ch on ch.claim_id=c.id and ch.source_version=r.version
                    join g1_outbox e on e.event_id=ch.audit_event_id and e.aggregate_id=r.id
                where r.id=? and r.status='CANCELLED_NO_SHOW' and r.cancelled_at=? and v.occurred_at=?
                    and h.action='RESERVATION_DUE' and h.actor_kind='SYSTEM' and h.actor_id is null
                    and c.state='RELEASED' and c.released_at=? and ch.state='RELEASED' and ch.effective_at=?
                    and e.event_type='ReservationCancelled'
                """, Integer.class, id, deadline, deadline, deadline, deadline));
        assertEquals(1, count("violation"));
        assertEquals(1, count("g1_outbox where event_type='ReservationCancelled'"));
    }

    @Test void a4_04_wholeSettlesOverduePersonalAndTechnicalFailureRollsBackBoth() {
        UUID room = room();
        Instant from = now().minusSeconds(901).truncatedTo(ChronoUnit.HOURS);
        UUID overdue = inProgress(room, from, false);
        UUID outside = inProgress(room(), from, false);
        var command = whole(room, from);
        jdbc.execute("alter table resource_claim add constraint fail_whole check (source_type <> 'WHOLE')");
        var failure = assertThrows(DataIntegrityViolationException.class, () -> sources.execute(command));
        assertTrue(failure.getMostSpecificCause().getMessage().contains("fail_whole"));
        assertEquals(2, count("reservation where status='RESERVED'"));
        assertEquals(2, count("resource_claim where state='ACTIVE'"));
        for (String table : List.of("violation", "reservation_history", "claim_history", "g1_outbox",
                "claim_operation_result")) assertEquals(0, count(table), table);
        jdbc.execute("alter table resource_claim drop constraint fail_whole");

        var result = assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(command));
        assertFalse(result.replayed());
        assertTrue(assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(command)).replayed());
        assertEquals(1, count("resource_claim where source_type='WHOLE' and state='ACTIVE'"));
        assertEquals("RESERVED", jdbc.queryForObject("select status from reservation where id=?", String.class, outside));
        assertNoShow(overdue, from);
    }

    @Test void a4_04_checkedInStillBlocksWholeButIndependentNoShowCommits() {
        UUID room = room();
        Instant from = now().minusSeconds(901).truncatedTo(ChronoUnit.HOURS);
        UUID overdue = inProgress(room, from, false);
        UUID present = inProgress(room, from, true);
        var command = whole(room, from);
        var result = assertInstanceOf(ClaimOutcome.Declined.class, sources.execute(command));
        assertEquals(ClaimRejectionCode.RESOURCE_CONFLICT, result.code());
        assertFalse(result.replayed());
        assertTrue(assertInstanceOf(ClaimOutcome.Declined.class, sources.execute(command)).replayed());
        assertEquals(1, count("resource_claim where source_type='WHOLE' and state='REJECTED'"));
        assertEquals("CHECKED_IN", jdbc.queryForObject("select status from reservation where id=?", String.class, present));
        assertEquals("ACTIVE", jdbc.queryForObject("select state from resource_claim where source_id=?", String.class, present));
        assertNoShow(overdue, from);
    }

    @Test void lastRepairBatchFailureRollsBackBothPagesThenRetryCancelsExactly101() {
        UUID room = room();
        var requests = new HashMap<UUID, Request>();
        for (int i = 0; i < 101; i++) {
            var req = request(student(), seat(room));
            requests.put(submit(req, true).reservation().id(), req);
        }
        assertEquals(101, requests.size());
        var outside = request(student(), seat(room()));
        submit(outside, true);
        var now = now().minusSeconds(30);
        var repair = new SourceClaimCommand.Create(SourceType.REPAIR, randomUUID(), room, randomUUID(),
                DIGEST, 1, randomUUID(), now, now, null, "整室维修", randomUUID());
        // PostgreSQL UUID ordering matches the canonical string order, unlike UUID.compareTo.
        var last = requests.keySet().stream().max(Comparator.comparing(UUID::toString)).orElseThrow();
        jdbc.execute("alter table resource_claim add constraint fail_last_release check (state <> 'RELEASED' or source_id <> '"
                + last + "'::uuid)");
        var failure = assertThrows(DataIntegrityViolationException.class, () -> sources.execute(repair));
        assertTrue(failure.getMostSpecificCause().getMessage().contains("fail_last_release"));
        assertEquals(102, count("resource_claim where source_type='PERSONAL' and state='ACTIVE'"));
        assertEquals(102, count("claim_history"));
        for (String table : List.of("resource_claim where source_type='REPAIR'", "claim_operation_result",
                "g4_operation", "g4_outbox")) assertEquals(0, count(table), table);
        requests.forEach((id, req) -> assertEquals("RESERVED", submit(req, false).reservation().status()));
        jdbc.execute("alter table resource_claim drop constraint fail_last_release");
        var beforeLock=now();
        var applied = assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(repair));
        String effectiveSql="select effective_at from resource_claim where id=?";
        var effective=jdbc.queryForObject(effectiveSql,Timestamp.class,applied.claimId()).toInstant();
        assertFalse(effective.isBefore(beforeLock));
        assertFalse(applied.replayed());
        var replay = assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(repair));
        assertTrue(replay.replayed());
        assertEquals(applied.claimId(), replay.claimId());
        assertEquals(effective,jdbc.queryForObject(effectiveSql,Timestamp.class,replay.claimId()).toInstant());
        requests.forEach((id, req) -> {
            var current = submit(req, false).reservation();
            assertEquals(id, current.id());
            assertEquals("CANCELLED_SYSTEM", current.status());
            assertEquals(new Ref("REPAIR", repair.sourceId()), current.source());
            assertEquals(effective,current.cancelledAt());
        });
        assertEquals("RESERVED", submit(outside, false).reservation().status());
        assertEquals(101, count("resource_claim where source_type='PERSONAL' and state='RELEASED'"));
        assertEquals(1, count("resource_claim where source_type='REPAIR' and state='ACTIVE'"));
        assertEquals(1, count("resource_claim where source_type='PERSONAL' and state='ACTIVE'"));
        assertEquals(204, count("claim_history"));
        assertNotEquals(repair.traceId(),repair.operationId());
        assertEquals(101,jdbc.queryForObject("select count(*) from reservation_history where trace_id=?",
                Integer.class,repair.traceId()));
        assertEquals(1,jdbc.queryForObject("""
                select count(*) from g4_outbox where event_type='MaintenanceImpactApplied' and trace_id=? and operation_id=?
                and payload->>'traceId'=? and payload->'audit'->>'traceId'=?
                """, Integer.class,repair.traceId(),repair.operationId(),repair.traceId().toString(),repair.traceId().toString()));
        assertEquals(101, jdbc.queryForObject("""
                select (payload->'payload'->>'affectedPersonalCount')::int from g4_outbox
                where event_type='MaintenanceImpactApplied' and operation_id=?
                """, Integer.class, repair.operationId()));
    }
}
