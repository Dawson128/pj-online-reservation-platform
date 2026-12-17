package cn.edu.campus.reservation.g1.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static cn.edu.campus.reservation.g1.domain.Reservation.*;
import static cn.edu.campus.reservation.g1.domain.Reservation.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ReservationLifecycleTest {
    private static final UUID ROOM = new UUID(2, 1);
    private static final Rules RULES = new Rules(1, 4, 7);
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 24);
    private static final CodeMatch MATCH = new CodeMatch(ROOM, TODAY, true);
    private final Reservation booked = book("08:00");

    private static Instant at(String time) {
        return OffsetDateTime.parse("2026-10-24T" + time + "+08:00").toInstant();
    }

    private static Reservation book(String createdAt) {
        return create(new UUID(1, 1), ROOM, at("09:00"), at("10:00"), at(createdAt), RULES, List.of());
    }

    private Reservation signed() {
        return booked.checkIn(at("08:50"), MATCH).transition().next();
    }

    private static void unchanged(Reservation original, Transition t) {
        assertEquals(original, t.next());
        assertNull(t.releaseAt());
        assertFalse(t.recordViolation());
    }

    @Test
    void TC_A_ACTION_01_cancelBeforeStart() {
        var now = at("08:59:59.999");
        var t = booked.cancel(now);
        assertEquals(CANCELLED_USER, t.next().status());
        assertEquals(now, t.releaseAt());
        assertEquals(now, t.next().endedAt());
        assertFalse(t.recordViolation());
    }

    @Test
    void TC_A_ACTION_02_atStartIsTooLateToCancel() {
        assertEquals(Reason.STATE_CONFLICT, assertThrows(Rejected.class,
                () -> booked.cancel(at("09:00"))).reason());
        assertEquals(RESERVED, booked.status());
    }

    @Test
    void TC_A_ACTION_03_noCancelAfterCheckIn() {
        assertEquals(Reason.STATE_CONFLICT, assertThrows(Rejected.class,
                () -> signed().cancel(at("08:55"))).reason());
    }

    @Test
    void TC_A_ACTION_04_newCancelCannotReleaseTwice() {
        var cancelled = booked.cancel(at("08:30")).next();
        assertEquals(Reason.STATE_CONFLICT, assertThrows(Rejected.class,
                () -> cancelled.cancel(at("08:40"))).reason());
        unchanged(cancelled, cancelled.settle(at("10:15")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "TC-A-ACTION-05,08:44:59.999,RESERVED",
        "TC-A-ACTION-06,08:45,CHECKED_IN",
        "TC-A-ACTION-07,09:14:59.999,CHECKED_IN",
        "TC-A-ACTION-08,09:15,CANCELLED_NO_SHOW",
        "TC-A-ACTION-09,09:15:00.001,CANCELLED_NO_SHOW",
        "LOCK_WAIT,09:15:00.000001,CANCELLED_NO_SHOW"
    })
    void window(String id, String time, Status expected) {
        var outcome = booked.checkIn(at(time), MATCH);
        var t = outcome.transition();
        assertEquals(expected, t.next().status());
        if (expected == CHECKED_IN) {
            assertNull(outcome.failure());
            assertEquals(at(time), t.next().checkedInAt());
            assertNull(t.releaseAt());
            assertFalse(t.recordViolation());
        } else {
            assertEquals(Reason.CHECKIN_WINDOW_CLOSED, outcome.failure());
            assertNull(t.next().checkedInAt());
            if (expected == CANCELLED_NO_SHOW) {
                assertTrue(t.recordViolation());
                assertEquals(at("09:15"), t.releaseAt());
            } else {
                unchanged(booked, t);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "TC-A-ACTION-10, 2026-10-24T23:45, 2026-10-24, true",
        "TC-A-ACTION-11, 2026-10-25T00:00, 2026-10-24, false",
        "TC-A-ACTION-12, 2026-10-25T00:00, 2026-10-25, true"
    })
    void midnight(String id, String when, String date, boolean valid) {
        var midnight = create(booked.ownerId(), ROOM, Instant.parse("2026-10-25T00:00:00+08:00"),
                Instant.parse("2026-10-25T01:00:00+08:00"), at("23:00"), RULES, List.of());
        var instant = OffsetDateTime.parse(when + "+08:00").toInstant();
        var result = midnight.checkIn(instant, new CodeMatch(ROOM, LocalDate.parse(date), true));
        assertEquals(valid ? null : Reason.CODE_INVALID, result.failure());
        assertEquals(valid ? CHECKED_IN : RESERVED, result.transition().next().status());
    }

    @Test
    void TC_A_ACTION_13_wrongRoomOrInvalidCode() {
        for (CodeMatch mismatch : List.of(new CodeMatch(new UUID(2, 2), TODAY, true),
                new CodeMatch(ROOM, TODAY, false))) {
            var result = booked.checkIn(at("08:50"), mismatch);
            assertEquals(Reason.CODE_INVALID, result.failure());
            unchanged(booked, result.transition());
        }
    }

    @Test
    void TC_A_ACTION_14_noCheckInAfterMaintenance() {
        var cancelled = booked.maintenance(at("08:45")).next();
        var result = cancelled.checkIn(at("08:50"), MATCH);
        assertEquals(Reason.STATE_CONFLICT, result.failure());
        unchanged(cancelled, result.transition());
    }

    @Test
    void TC_A_ACTION_15_repeatKeepsFirstTimestamp() {
        var first = signed();
        var repeat = first.checkIn(at("09:25"), MATCH);
        assertNull(repeat.failure());
        unchanged(first, repeat.transition());
        assertEquals(at("08:50"), repeat.transition().next().checkedInAt());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"TC-A-ACTION-16,09:15", "TC-A-ACTION-17,11:00"})
    void noShow(String id, String scan) {
        var t = booked.settle(at(scan));
        assertEquals(CANCELLED_NO_SHOW, t.next().status());
        assertTrue(t.recordViolation());
        assertEquals(at("09:15"), t.releaseAt());
        assertEquals(at("09:15"), t.next().endedAt());
    }

    @ParameterizedTest(name = "TC-A-ACTION-19 repeat at {0}")
    @ValueSource(strings = {"10:00", "10:01"})
    void repeatAfterEndAlsoSettles(String time) {
        var result = signed().checkIn(at(time), MATCH);
        assertNull(result.failure());
        var t = result.transition();
        assertEquals(COMPLETED, t.next().status());
        assertEquals(at("08:50"), t.next().checkedInAt());
        assertEquals(at("10:00"), t.releaseAt());
        assertFalse(t.recordViolation());
        unchanged(t.next(), t.next().settle(at("10:02")));
    }

    @Test
    void TC_A_ACTION_15_repeatAfterBackgroundCompletionKeepsSuccessWithoutEffects() {
        var original = signed();
        var completed = original.settle(at("10:00")).next();
        var repeat = completed.checkIn(at("10:01"), null);
        assertNull(repeat.failure());
        unchanged(completed, repeat.transition());
        assertEquals(COMPLETED, repeat.transition().next().status());
        assertEquals(at("08:50"), repeat.transition().next().checkedInAt());
        assertEquals(at("10:00"), repeat.transition().next().endedAt());
    }

    @Test
    void TC_A_ACTION_19_secondRepeatAfterEndRemainsSuccessfulWithoutSecondRelease() {
        var original = signed();
        var first = original.checkIn(at("10:01"), MATCH);
        assertNull(first.failure());
        assertEquals(at("10:00"), first.transition().releaseAt());
        var completed = first.transition().next();
        var second = completed.checkIn(at("10:02"), null);
        assertNull(second.failure());
        unchanged(completed, second.transition());
        assertEquals(at("08:50"), second.transition().next().checkedInAt());
        assertEquals(at("10:00"), second.transition().next().endedAt());
    }

    @Test
    void TC_A_ACTION_18_noRepeatedViolation() {
        var cancelled = booked.settle(at("09:15")).next();
        unchanged(cancelled, cancelled.settle(at("09:16")));
    }

    @Test
    void TC_A_ACTION_19_completionAtEnd() {
        var t = signed().settle(at("10:00"));
        assertEquals(COMPLETED, t.next().status());
        assertEquals(at("10:00"), t.releaseAt());
        assertFalse(t.recordViolation());
        assertEquals(at("08:50"), t.next().checkedInAt());
    }

    @Test
    void TC_A_ACTION_20_noEarlyCompletion() {
        var r = signed();
        unchanged(r, r.settle(at("09:59:59.999")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "TC-A-ACTION-21,08:45,08:45,EARLY,true",
        "EARLY_DELAY,08:00,08:45:10,EARLY,true",
        "BEFORE_DEADLINE,08:00,09:14:59.999,LATE,true",
        "TC-A-ACTION-22,08:45:00.001,08:46,EARLY,false",
        "TC-A-ACTION-23,08:00,09:10,LATE,true",
        "TC-A-ACTION-24,08:00,09:15,LATE,false",
        "BEFORE_EARLY,08:00,08:44:59.999,EARLY,false",
        "EXPIRED_EARLY,08:00,09:00,EARLY,false",
        "BEFORE_LATE,08:00,09:09:59.999,LATE,false",
        "LATE_BOOKING,08:55,09:10,LATE,true"
    })
    void reminders(String id, String created, String now, Reminder kind, boolean allowed) {
        assertEquals(allowed, book(created).eligible(kind, at(now)));
    }

    @Test
    void TC_A_ACTION_25_noReminderAfterCheckIn() {
        assertFalse(signed().eligible(Reminder.EARLY, at("08:51")));
        assertFalse(signed().eligible(Reminder.LATE, at("09:10")));
    }

    @Test
    void TC_A_ACTION_26_noReminderAfterCancel() {
        var r = booked.cancel(at("08:40")).next();
        assertFalse(r.eligible(Reminder.EARLY, at("08:45")));
        assertFalse(r.eligible(Reminder.LATE, at("09:10")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "TC-A-MAINT-01,09:14:30,CANCELLED_SYSTEM,09:14:30,false",
        "TC-A-MAINT-02,09:15,CANCELLED_NO_SHOW,09:15,true",
        "TC-A-MAINT-03,09:15:30,CANCELLED_NO_SHOW,09:15,true"
    })
    void maintenanceCutoff(String id, String effective, Status status, String release, boolean violation) {
        var t = booked.maintenance(at(effective));
        assertEquals(status, t.next().status());
        assertEquals(at(release), t.releaseAt());
        assertEquals(violation, t.recordViolation());
    }

    @ParameterizedTest(name = "TC-A-MAINT-04 {0}")
    @ValueSource(strings = {"09:14:30", "09:15", "09:15:30"})
    void knownImpactAndDelayedScanAgree(String effective) {
        Instant impact = at(effective);
        var first = booked.maintenance(impact);
        var scanFirst = booked.settle(at("09:16"), impact);
        assertEquals(first, scanFirst);
        unchanged(first.next(), first.next().settle(at("09:16")));
        unchanged(scanFirst.next(), scanFirst.next().maintenance(impact));
    }

    @Test
    void TC_A_MAINT_05_preserveTimeBeforeMaintenance() {
        var t = signed().maintenance(at("09:30"));
        assertEquals(CANCELLED_SYSTEM, t.next().status());
        assertEquals(at("09:30"), t.releaseAt());
        assertEquals(at("08:50"), t.next().checkedInAt());
        assertEquals(at("09:00"), t.next().start());
        assertFalse(t.recordViolation());
    }

    @Test
    void TC_A_MAINT_06_endWinsTie() {
        var t = signed().maintenance(at("10:00"));
        assertEquals(COMPLETED, t.next().status());
        assertEquals(at("10:00"), t.releaseAt());
        assertFalse(t.recordViolation());
    }

    @Test
    void TC_A_MAINT_07_noOverwriteOfTerminalState() {
        var cancelled = booked.cancel(at("08:20")).next();
        unchanged(cancelled, cancelled.maintenance(at("08:30")));
        var completed = signed().settle(at("10:00")).next();
        unchanged(completed, completed.maintenance(at("10:05")));
    }

    @Test
    void TC_A_MAINT_08_confirmationIsEffectiveImmediately() {
        var t = booked.maintenance(at("08:10"));
        assertEquals(CANCELLED_SYSTEM, t.next().status());
        assertEquals(at("08:10"), t.releaseAt());
        assertEquals(at("09:00"), t.next().start());
        assertEquals(at("10:00"), t.next().end());
    }

    @Test
    void TC_A_MAINT_09_liftingRestrictionNeverRestoresReservation() {
        var cancelled = booked.maintenance(at("08:10")).next();
        assertEquals(CANCELLED_SYSTEM, cancelled.status());
        unchanged(cancelled, cancelled.settle(at("08:50"), null));
        assertEquals(Reason.STATE_CONFLICT, cancelled.checkIn(at("08:51"), MATCH).failure());
    }
}
