package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;

import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationReplayIT extends ReservationDatabase {
    private final UUID key = randomUUID();

    @Test @DisplayName("TC-L08-05-integration")
    void bothProbedAbsentBeforeOneCommitted() throws Exception {
        String digest = writes.digest(List.of(seat, START.toString(), START.plusSeconds(3600).toString()));
        var bothAbsent = new CountDownLatch(2);
        var responses = race(() -> writes.run(owner, ReservationWrites.CREATE, key, digest, randomUUID(), 201, () -> {
            assertEquals("ABSENT", service.resolve(student, key, digest).kind());
            bothAbsent.countDown();
            try {
                assertTrue(bothAbsent.await(10, SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            // Model the external coordinator's per-user serialization without reading or writing G4 tables.
            return tx.execute(t -> {
                jdbc.query("select pg_advisory_xact_lock(?)", rs -> {}, owner.getLeastSignificantBits());
                var intent = service.resolve(student, key, digest);
                return intent.reservation() == null ? create(START, key, digest) : intent.reservation();
            });
        }));
        var fresh = responses.stream().filter(r -> !r.replayed()).findFirst().orElseThrow();
        var replay = responses.stream().filter(ReservationWrites.Response::replayed).findFirst().orElseThrow();
        assertEquals(201, fresh.status());
        assertEquals(1, count("reservation"));
        assertEquals(1, count("g1_creation_intent"));
        assertEquals(1, count("reservation_history"));
        assertEquals(1, count("g1_outbox"));
        assertEquals(json.valueToTree(fresh.data()).path("id").asText(), json.valueToTree(replay.data()).path("id").asText());
        assertEquals(200, replay.status(), "T-G1-BOOK 两个请求均已预查 ABSENT，锁内重放应为 200/true");
    }

    @Test @DisplayName("TC-L08-02-integration")
    void freshCacheAndLongTermReplayAreDifferent() {
        var start = START.plusSeconds(2 * 86400);
        var digest = writes.digest(List.of(seat, start.toString(), start.plusSeconds(3600).toString()));
        var first = writes.run(owner, ReservationWrites.CREATE, key, digest, randomUUID(), 201,
                () -> tx.execute(t -> create(start, key, digest)));
        var r = (Reservation) first.data();
        assertFalse(first.replayed());
        assertEquals(201, first.status());
        at(START);
        var location = service.locate(r.id(), ResourceCaller.user(student, "reservation:cancel", null));
        tx.execute(t -> service.apply(context(owner), r.id(), "CANCEL", location, 1L, "计划变更", null));
        var cached = writes.run(owner, ReservationWrites.CREATE, key, digest, randomUUID(), 201,
                () -> fail("24 小时缓存命中后不应重新进入创建流程"));
        assertTrue(cached.replayed());
        assertEquals(first.traceId(), cached.traceId());
        assertEquals(201, cached.status());
        assertEquals("RESERVED", json.valueToTree(cached.data()).path("status").asText());
        at(START.plusSeconds(86400));
        var later = writes.run(owner, ReservationWrites.CREATE, key, digest, randomUUID(), 201,
                () -> service.resolve(student, key, digest).reservation());
        assertTrue(later.replayed());
        assertEquals(200, later.status());
        assertEquals(r.id(), ((Reservation) later.data()).id());
        assertEquals("CANCELLED_USER", ((Reservation) later.data()).status());
        assertEquals(1, count("reservation"));
        assertEquals(1, count("g1_creation_intent"));
        assertEquals(2, count("reservation_history"));
    }

    @Test @DisplayName("TC-L08-03-integration")
    void differentEndAfterCacheExpiration() {
        String digest = writes.digest(List.of(seat, START.toString(), START.plusSeconds(3600).toString()));
        var first = writes.run(owner, ReservationWrites.CREATE, key, digest, randomUUID(), 201,
                () -> tx.execute(t -> create(START, key, digest)));
        at(START.minusSeconds(3600).plusSeconds(25 * 3600));
        String changed = writes.digest(List.of(seat, START.toString(), START.plusSeconds(7200).toString()));
        assertEquals(0, count("g1_idempotency where expires_at>clock_timestamp()"));
        var conflict = assertThrows(ReservationException.class, () ->
                writes.run(owner, ReservationWrites.CREATE, key, changed, randomUUID(), 201,
                        () -> service.resolve(student, key, changed)));
        assertEquals(409, conflict.status());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.code());
        assertEquals(1, count("reservation"));
        assertEquals(((Reservation)first.data()).id(),
                jdbc.queryForObject("select object_id from g1_creation_intent", UUID.class));
    }

    @Test @DisplayName("TC-L08-04-integration")
    void intentBelongsToActor() {
        tx.execute(t -> create(START, key, "a".repeat(64)));
        assertEquals(new IntentResult("ABSENT", null), service.resolve(student(randomUUID()), key, "a".repeat(64)));
        assertEquals("REPLAY", service.resolve(student, key, "a".repeat(64)).kind());
    }
}
