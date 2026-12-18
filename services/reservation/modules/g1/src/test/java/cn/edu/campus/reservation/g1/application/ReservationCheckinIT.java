package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationCheckinIT extends ReservationDatabase {
    private static final Instant MIDNIGHT = START.minusSeconds(9 * 3600);
    private static final Instant DEADLINE = START.plusSeconds(900);

    private RoomCodes.DisplayCode display() {
        return tx.execute(t -> codes.display(room));
    }

    private void assertFirstCheck(Reservation r, String code, Instant time) {
        var result = check(r, code);
        assertNull(result.refusal());
        assertFalse(result.releasePersonal());
        assertEquals("CHECKED_IN", result.reservation().status());
        assertEquals(time, store.find(r.id()).checkedInAt());
        assertEquals(0, count("violation"));
        assertEquals(1, count("reservation_history where action='G1-P07'"));
    }

    @ParameterizedTest(name="{0}")
    @CsvSource({"TC-P07-01-integration,-900000", "TC-P07-02-integration,899999"})
    void edgesOfWindow(String caseId, int offsetMillis) {
        var r = book(START);
        var instant = START.plusMillis(offsetMillis);
        at(instant);
        assertFirstCheck(r, display().code(), instant);
    }

    @Test @DisplayName("TC-P07-05-integration")
    void previousDayCodeAt2345() {
        at(MIDNIGHT.minusSeconds(3600));
        var r = book(MIDNIGHT);
        at(MIDNIGHT.minusSeconds(900));
        var previous = display();
        assertEquals(LocalDate.of(2026, 10, 23), previous.date());
        assertEquals(MIDNIGHT, previous.validUntil());
        assertFirstCheck(r, previous.code(), MIDNIGHT.minusSeconds(900));
    }

    @Test @DisplayName("TC-P07-06-integration / TC-P07-07-integration")
    void rotateAtMidnightWithoutAcceptingStaleCode() {
        at(MIDNIGHT.minusSeconds(3600));
        var r = book(MIDNIGHT);
        at(MIDNIGHT.minusSeconds(900));
        var previous = display();
        at(MIDNIGHT);
        var current = display();
        assertEquals(MIDNIGHT, current.validFrom());
        assertEquals(LocalDate.of(2026, 10, 24), current.date());
        assertFalse(previous.code().equals(current.code()));
        var wrong = check(r, previous.code());
        assertEquals(422, wrong.refusal().status());
        assertEquals("CODE_INVALID", wrong.refusal().code());
        assertFalse(wrong.releasePersonal());
        assertEquals("RESERVED", store.find(r.id()).status());
        assertEquals(1, count("g1_code_failure"));
        assertFirstCheck(r, current.code(), MIDNIGHT);
        assertEquals(2, count("room_code"));
    }

    @Test @DisplayName("TC-P07-08-integration / TC-P07-09-integration")
    void cooldownEndsFiveMinutesAfterFifthFailure() {
        var r = book(START);
        var code = display().code();
        for (int i = 0; i < 5; i++) {
            at(START.minusSeconds(900 - 15L * i));
            var wrong = check(r, "00000000");
            assertEquals("CODE_INVALID", wrong.refusal().code());
            assertEquals(422, wrong.refusal().status());
        }
        var limited = assertThrows(ReservationException.class, () -> check(r, code));
        assertEquals(429, limited.status());
        assertEquals("RATE_LIMITED", limited.code());
        assertEquals(300, limited.retryAfterSeconds());
        at(START.minusSeconds(540).minusMillis(1));
        assertEquals(1, assertThrows(ReservationException.class, () -> check(r, code)).retryAfterSeconds());
        assertEquals(5, count("g1_code_failure"));
        at(START.minusSeconds(540));
        assertFirstCheck(r, code, START.minusSeconds(540));
    }

    @Test @DisplayName("TC-P08-03-integration")
    void concurrentDisplayCreatesOneEncryptedCode() throws Exception {
        at(MIDNIGHT);
        var reads = race(this::display);
        assertEquals(reads.getFirst(), reads.getLast());
        assertEquals(1, count("room_code"));
        var code = reads.getFirst().code();
        assertTrue(jdbc.queryForObject("""
            select octet_length(encrypted_code)>8 and encrypted_code<>convert_to(?, 'UTF8')
                   and length(code_hash)=64 from room_code
            """, Boolean.class, code));
        assertTrue(codes.match(owner, room, randomUUID(), randomUUID(), MIDNIGHT, code).matches());
        assertEquals(1, count("g1_outbox where payload->'audit'->>'action'='CODE_ROTATE'"));
    }

    @Test @DisplayName("TC-AUD-01-integration")
    void checkInAuditLinksTransitionAndOmitsSecret() {
        var r = book(START);
        at(START);
        var code = display().code();
        assertFirstCheck(r, code, START);
        var audit = json.readTree(jdbc.queryForObject("""
            select (o.payload->'audit')::text from g1_outbox o join reservation_history h
            on h.trace_id=(o.payload->>'traceId')::uuid and h.reservation_id=o.aggregate_id
            where h.action='G1-P07' and h.reservation_id=?
            """, String.class, r.id()));
        assertEquals(owner.toString(), audit.path("actorId").asText());
        assertEquals(r.id().toString(), audit.path("source").path("id").asText());
        assertEquals(room.toString(), audit.path("roomId").asText());
        assertEquals("G1-P07", audit.path("action").asText());
        assertEquals("RESERVED", audit.path("before").get(0).path("value").asText());
        assertEquals("CHECKED_IN", audit.path("after").get(0).path("value").asText());
        assertEquals("SUCCESS", audit.path("result").asText());
        for (var field : List.of("effectiveAt","processedAt"))
            assertEquals(START, OffsetDateTime.parse(audit.path(field).asText()).toInstant());
        assertFalse(audit.toString().contains(code));
        assertFalse(audit.has("roomCode"));
    }

    private void assertRejected(ReservationException e, Reservation r) {
        assertEquals(422, e.status());
        assertEquals("CHECKIN_WINDOW_CLOSED", e.code());
        assertEquals("RESERVED", store.find(r.id()).status());
        assertNull(store.find(r.id()).checkedInAt());
        assertEquals(0, count("violation"));
        var transition = due(service.locate(r.id(), ResourceCaller.due()));
        assertEquals("CANCELLED_NO_SHOW", transition.reservation().status());
        assertEquals(DEADLINE, transition.releaseEffectiveAt());
        assertTrue(transition.releasePersonal());
        assertEquals(1, count("violation"));
    }

    @Test @DisplayName("TC-P07-03-integration / TC-DUE-01-integration")
    void exactDeadlineThenIndependentSettlement() {
        var r = book(START);
        var code = display().code();
        at(DEADLINE);
        assertRejected(assertThrows(ReservationException.class, () -> check(r, code)), r);
        for (var column : List.of("occurred_at","processed_at"))
            assertEquals(DEADLINE, jdbc.queryForObject("select " + column + " from violation", Timestamp.class).toInstant());
    }

    @Test @DisplayName("TC-L02-01-integration")
    void checkInWaitsForReservationLockAndRereadsClock() throws Exception {
        var r = book(START);
        var code = display().code();
        at(DEADLINE.minusSeconds(1));
        var location = service.locate(r.id(), ResourceCaller.user(student, "reservation:checkin", null));
        var original = context(owner);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var waiter = tx.execute(t -> {
                store.lock(r.id());
                int blocker = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                var pid = new CompletableFuture<Integer>();
                var pending = pool.submit(() -> assertThrows(ReservationException.class, () ->
                        tx.execute(inner -> {
                            pid.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                            return service.apply(original, r.id(), "CHECKIN", location, 1L, null, code);
                        })));
                int waiting = pid.orTimeout(10, SECONDS).join();
                long timeout = System.nanoTime() + SECONDS.toNanos(10);
                while (!jdbc.queryForObject("select ?=any(pg_blocking_pids(?))", Boolean.class, blocker, waiting)) {
                    assertFalse(pending.isDone(), "签到没有等待预约行锁");
                    assertTrue(System.nanoTime() < timeout, "未观察到 PostgreSQL 行锁等待");
                    java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
                }
                // Advance time in the lock holder's commit. The waiter sees it only in a fresh statement.
                at(DEADLINE);
                return pending;
            });
            assertRejected(waiter.get(10, SECONDS), r);
        }
    }

    @Test @DisplayName("TC-L02-03-integration / TC-DUE-05-integration / TC-L02-02-integration")
    void oldDueSnapshotDoesNotOverrideCheckInAndRetrySettlesAtEnd() {
        var r = book(START);
        var old = service.locate(r.id(), ResourceCaller.due());
        at(START);
        var code = display().code();
        assertFirstCheck(r, code, START);
        at(DEADLINE);
        var scanned = due(old);
        assertFalse(scanned.releasePersonal());
        assertEquals("CHECKED_IN", scanned.reservation().status());
        at(START.plusSeconds(3660));
        var retry = check(r, code);
        assertEquals("COMPLETED", retry.reservation().status());
        assertEquals(START, retry.reservation().checkedInAt());
        assertTrue(retry.releasePersonal());
        assertEquals(START.plusSeconds(3600), retry.releaseEffectiveAt());
        assertEquals(0, count("violation"));
    }

    @Test @DisplayName("TC-DUE-03-integration")
    void checkedInFinishesExactlyAtEnd() {
        var r = book(START);
        at(START);
        assertFirstCheck(r, display().code(), START);
        at(r.end());
        var result = due(service.locate(r.id(), ResourceCaller.due()));
        assertEquals("COMPLETED", result.reservation().status());
        assertTrue(result.releasePersonal());
        assertEquals(r.end(), result.releaseEffectiveAt());
        assertEquals(0, count("violation"));
    }

    @Test @DisplayName("TC-DUE-02-integration / TC-DUE-04-integration / TC-E03-03-integration")
    void delayedCompetingScannersReleaseOnceAtDeadline() throws Exception {
        var r = book(START);
        var location = service.locate(r.id(), ResourceCaller.due());
        var processed = START.plusSeconds(4200);
        at(processed);
        var results = race(() -> due(location));
        assertEquals(List.of(DEADLINE), results.stream().filter(ReservationTransition::releasePersonal)
                .map(ReservationTransition::releaseEffectiveAt).toList());
        assertEquals("CANCELLED_NO_SHOW", store.find(r.id()).status());
        assertEquals(1, count("violation"));
        assertEquals(DEADLINE, jdbc.queryForObject("select occurred_at from violation", Timestamp.class).toInstant());
        assertEquals(processed, jdbc.queryForObject("select processed_at from violation", Timestamp.class).toInstant());
        assertEquals(1, count("reservation_history where action='RESERVATION_DUE'"));
        assertEquals(1, count("g1_outbox where event_type='ReservationCancelled'"));
        var notice = json.readTree(jdbc.queryForObject("""
                select (payload->'payload')::text from g1_outbox where event_type='ReservationCancelled'
                """, String.class));
        assertEquals("CANCELLED_NO_SHOW", notice.path("status").asText());
        assertEquals(owner.toString(), notice.path("ownerId").asText());
        assertEquals("未签到", notice.path("reason").asText());
        assertTrue(notice.path("maintenanceSource").isNull());
    }
}
