package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.application.ReservationJobs;
import cn.edu.campus.reservation.g4.api.ClaimOutcome;
import cn.edu.campus.reservation.g4.api.ClaimRejectionCode;
import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationOrderingIT extends ReservationScenario {
    // S = scheduler candidate query and settlement, M = maintenance, C = check-in.
    static Stream<Arguments> orders() {
        return Stream.of(-30, 0, 30).flatMap(offset ->
                Stream.of("SMC", "SCM", "MSC", "MCS", "CSM", "CMS").map(order -> Arguments.of(offset, order)));
    }

    @ParameterizedTest(name="T-G1-MAINT deadline{0}s {1}")
    @MethodSource("orders")
    void scanMaintenanceCheckIn(int offset, String order) {
        var id = book();
        at(DEADLINE.plusSeconds(offset));
        var code = display(manager, room);
        var command = repairCommand();
        boolean early = offset < 0;
        boolean checked = early && order.indexOf('C') < order.indexOf('M');
        for (char action : order.toCharArray()) {
            switch (action) {
                case 'S' -> {
                    var candidates = app.getBean(ReservationJobs.class).due(100);
                    boolean shouldSettle = !early && order.startsWith("S");
                    assertEquals(shouldSettle ? List.of(id) : List.of(), candidates);
                    for (var candidate : candidates) assertEquals("CANCELLED_NO_SHOW", due(candidate).status());
                }
                case 'M' -> assertFalse(assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(command)).replayed());
                case 'C' -> {
                    var response = check(u, id, "1", code);
                    if (checked) {
                        var result = response.expect(200).data();
                        assertEquals("CHECKED_IN", result.path("status").asString());
                        assertEquals(clock, Instant.parse(result.path("checkedInAt").asString()));
                        active(id);
                    } else if (order.startsWith("C")) {
                        response.error(422, "CHECKIN_WINDOW_CLOSED");
                        assertNoShow(id, clock);
                    } else {
                        response.error(409, "VERSION_CONFLICT");
                    }
                }
                default -> fail(order);
            }
        }
        assertRepair(id, command, checked);
    }

    private void assertNoShow(UUID id, Instant processed) {
        assertEquals(1, count("""
                reservation r join violation v on v.id=r.violation_id and v.reservation_id=r.id
                where r.id=? and r.status='CANCELLED_NO_SHOW' and r.cancelled_at=? and r.checked_in_at is null
                  and r.source_id is null and v.status='ACTIVE' and v.occurred_at=? and v.processed_at=?
                """, id, from(DEADLINE), from(DEADLINE), from(processed)));
        assertEquals(1, count("violation"));
        assertEquals(1, count("g1_outbox where event_type='ReservationCancelled' and aggregate_id=?", id));
        released(id, DEADLINE);
    }

    private void assertRepair(UUID id, SourceClaimCommand.Create command, boolean checked) {
        var effective = clock;
        boolean early = effective.isBefore(DEADLINE);
        assertEquals(1, count("""
                resource_claim where source_type='REPAIR' and source_id=? and state='ACTIVE'
                and start_at=? and effective_at=?
                """, command.sourceId(), from(effective), from(effective)));
        if (early) {
            assertEquals(1, count("""
                    reservation where id=? and source_type='REPAIR' and source_id=? and cancelled_at=?
                    and violation_id is null and status='CANCELLED_SYSTEM'
                    """, id, command.sourceId(), from(effective)));
            assertEquals(0, count("violation"));
            released(id, effective);
        } else assertNoShow(id, effective);
        assertEquals(1, count("""
                reservation r join reservation_history h on h.reservation_id=r.id and h.version=r.version
                where r.id=? and h.to_status=r.status and h.from_status=? and h.effective_at=r.cancelled_at
                  and h.processed_at=? and r.version=?
                """, id, checked ? "CHECKED_IN" : "RESERVED", from(effective), checked ? 3 : 2));
        if (checked) assertEquals(1, count("reservation where id=? and checked_in_at=?", id, from(effective)));
        else assertEquals(1, count("reservation where id=? and checked_in_at is null", id));
        assertEquals(1, count("g1_outbox where event_type='ReservationCancelled' and aggregate_id=?", id));
        // Verify the first outcome before retries, then check for retroactive penalties or duplicate releases.
        at(END.plusSeconds(60));
        assertTrue(assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(command)).replayed());
        assertEquals(early ? "CANCELLED_SYSTEM" : "CANCELLED_NO_SHOW", due(id).status());
        assertEquals(early ? 0 : 1, count("violation"));
        assertEquals(1, count("g1_outbox where event_type='ReservationCancelled' and aggregate_id=?", id));
        released(id, early ? effective : DEADLINE);
        var row = get(account("statistics:read"),
                "/api/m1/statistics?startDate=2026-10-24&endDate=2026-10-24&roomId=" + room)
                .path("rows").path("items").get(0);
        assertEquals(early ? 14.5 : 15.0, row.path("numeratorSeatMinutes").asDouble(-1));
        assertEquals(checked ? 1 : 0, row.path("checkedInCount").asInt(-1));
        assertEquals(early ? 0 : 1, row.path("activeViolationCount").asInt(-1));
        assertEquals(early ? 1 : 0, row.path("systemCancelledCount").asInt(-1));
    }

    // Count transitive waiters too. PostgreSQL may queue the next row locker behind the first waiter.
    private void awaitRoomWaiters(int expected) {
        long stop = System.nanoTime() + SECONDS.toNanos(8);
        while (true) {
            // The observer keeps its transaction open. Refresh PostgreSQL activity on each sample.
            db.execute("select pg_stat_clear_snapshot()");
            int actual = db.queryForObject("""
                with recursive chain(pid) as (
                    select pg_backend_pid()
                    union
                    select a.pid from pg_stat_activity a join chain c on c.pid=any(pg_blocking_pids(a.pid))
                    where a.datname=current_database()
                )
                select count(*) from chain join pg_stat_activity using(pid)
                where query ilike '%from room %' and query ilike '%for update%' and pid<>pg_backend_pid()
                """, Integer.class);
            if (actual == expected) return;
            assertTrue(System.nanoTime() < stop, "room lock waiters: expected " + expected + " but observed " + actual);
            LockSupport.parkNanos(10_000_000);
        }
    }

    private record Pending(Future<Reply> checkIn, Future<ClaimOutcome> repair, Future<String> settlement) {}

    @ParameterizedTest(name="T-G1-MAINT three room lock waiters deadline{0}s")
    @ValueSource(ints={-30, 0, 30})
    void threeWritersUseTimeAfterRoomLock(int offset) throws Exception {
        var id = book();
        at(DEADLINE.minusSeconds(60));
        var code = display(manager, room);
        var command = repairCommand();
        try (var pool = Executors.newFixedThreadPool(3)) {
            var pending = tx.execute(t -> {
                db.queryForObject("select id from room where id=? for update", UUID.class, room);
                // Exercise the DUE writer directly even when a pre-deadline scan would select no rows.
                var tasks = new Pending(pool.submit(() -> check(u, id, "1", code)),
                        pool.submit(() -> sources.execute(command)), pool.submit(() -> due(id).status()));
                awaitRoomWaiters(3);
                at(DEADLINE.plusSeconds(offset));
                return tasks;
            });
            var reply = pending.checkIn().get(15, SECONDS);
            assertFalse(assertInstanceOf(ClaimOutcome.Applied.class, pending.repair().get(15, SECONDS)).replayed());
            var settled = pending.settlement().get(15, SECONDS);
            boolean checked = reply.status() == 200;
            if (offset < 0) {
                if (checked) assertEquals("CHECKED_IN", reply.expect(200).data().path("status").asString());
                else reply.error(409, "VERSION_CONFLICT");
                assertTrue(List.of("RESERVED", "CANCELLED_SYSTEM").contains(settled) ||
                        checked && settled.equals("CHECKED_IN"));
            } else {
                if (reply.status() == 422) reply.error(422, "CHECKIN_WINDOW_CLOSED");
                else reply.error(409, "VERSION_CONFLICT");
                assertEquals("CANCELLED_NO_SHOW", settled);
            }
            assertRepair(id, command, checked);
        }
    }

    private SourceClaimCommand.Create whole(Instant start) {
        return new SourceClaimCommand.Create(SourceType.WHOLE, randomUUID(), room, randomUUID(),
                DIGEST, 1, manager.userId(), clock, start, start.plusSeconds(3600), "整室批准");
    }

    private void assertVerdict(SourceClaimCommand.Create command, ClaimOutcome outcome, boolean conflict) {
        if (conflict) {
            var refusal = assertInstanceOf(ClaimOutcome.Declined.class, outcome);
            assertFalse(refusal.replayed());
            assertEquals(ClaimRejectionCode.RESOURCE_CONFLICT, refusal.code());
            assertEquals(409, refusal.httpStatus());
        } else assertFalse(assertInstanceOf(ClaimOutcome.Applied.class, outcome).replayed());
        assertEquals(1, count("""
                resource_claim where room_id=? and source_id=? and source_type='WHOLE' and seat_id is null
                and state=? and start_at=? and end_at=?
                """, room, command.sourceId(), conflict ? "REJECTED" : "ACTIVE",
                from(command.startAt()), from(command.endAt())));
        assertEquals(1, count("claim_operation_result where operation_id=?", command.operationId()));
    }

    @ParameterizedTest(name="T-G4-CLAIMS settle on lock at deadline, present={0}")
    @ValueSource(booleans={false, true})
    void wholeSettlesUnscannedAfterLock(boolean present) throws Exception {
        // 09:00–11:00 PERSONAL overlaps the future 10:00–11:00 WHOLE.
        var end = END.plusSeconds(3600);
        var absent = UUID.fromString(create(u, seat, START, end, randomUUID()).expect(201).data().path("id").asString());
        UUID signed = null;
        if (present) {
            signed = UUID.fromString(create(v, seat(room), START, end, randomUUID()).expect(201).data().path("id").asString());
            at(START);
            check(v, signed, "1", display(manager, room)).expect(200);
        }
        at(DEADLINE.minusSeconds(1));
        var command = whole(END);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = tx.execute(t -> {
                db.queryForObject("select id from room where id=? for update", UUID.class, room);
                var f = pool.submit(() -> sources.execute(command));
                blocked(f);
                at(DEADLINE);
                active(absent);
                assertEquals(0, count("violation"));
                return f;
            });
            assertVerdict(command, pending.get(15, SECONDS), present);
        }
        assertNoShow(absent, DEADLINE);
        if (present) {
            active(signed);
            assertEquals(1, count("reservation where id=? and status='CHECKED_IN' and checked_in_at=?", signed, from(START)));
            at(end);
            assertEquals("COMPLETED", due(signed).status());
            released(signed, end);
            var replay = assertInstanceOf(ClaimOutcome.Declined.class, sources.execute(command));
            assertTrue(replay.replayed());
            assertEquals(ClaimRejectionCode.RESOURCE_CONFLICT, replay.code());
        } else assertTrue(assertInstanceOf(ClaimOutcome.Applied.class, sources.execute(command)).replayed());
        assertNoShow(absent, DEADLINE);
    }

    @ParameterizedTest(name="T-G4-CLAIMS first writer {0}")
    @ValueSource(strings={"PERSONAL", "WHOLE"})
    void wholeAndPersonalCompeteForRoom(String first) throws Exception {
        var command = whole(START);
        boolean personalFirst = first.equals("PERSONAL");
        // Pause the first transaction immediately before its ledger insert while it owns the room.
        db.execute("""
                create function hold_winner() returns trigger language plpgsql as $$
                begin
                    perform pg_advisory_xact_lock(hashtext(current_schema()));
                    return new;
                end $$;
                create trigger hold_winner before insert on resource_claim
                for each row when (new.source_type='%s') execute function hold_winner()
                """.formatted(first));
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Reply> personal = () -> create(u, seat, START, END, randomUUID());
            Callable<ClaimOutcome> whole = () -> sources.execute(command);
            record Race(Future<Reply> personal, Future<ClaimOutcome> whole) {}
            var contenders = tx.execute(t -> {
                db.query("select pg_advisory_xact_lock(hashtext(current_schema()))", rs -> {});
                Race race;
                if (personalFirst) {
                    var winner = pool.submit(personal);
                    blocked(winner);
                    race = new Race(winner, pool.submit(whole));
                } else {
                    var winner = pool.submit(whole);
                    blocked(winner);
                    race = new Race(pool.submit(personal), winner);
                }
                awaitRoomWaiters(1);
                assertEquals(0, count("resource_claim"));
                assertEquals(0, count("reservation"));
                return race;
            });
            var reply = contenders.personal().get(15, SECONDS);
            assertVerdict(command, contenders.whole().get(15, SECONDS), personalFirst);
            assertEquals(1, count("resource_claim where state='ACTIVE' and room_id=?", room));
            if (personalFirst) {
                var id = UUID.fromString(reply.expect(201).data().path("id").asString());
                active(id);
                assertEquals(1, count("reservation where id=? and status='RESERVED'", id));
                cancel(id, "1").expect(200);
                released(id, ZERO);
                var replay = assertInstanceOf(ClaimOutcome.Declined.class, sources.execute(command));
                assertTrue(replay.replayed());
                assertEquals(ClaimRejectionCode.RESOURCE_CONFLICT, replay.code());
                assertEquals(0, count("resource_claim where state='ACTIVE'"));
            } else {
                reply.error(409, "RESOURCE_CONFLICT");
                noReservation();
            }
        } finally {
            db.execute("drop function hold_winner() cascade");
        }
    }
}
