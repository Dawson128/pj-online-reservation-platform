package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.*;
import java.util.*;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

class ReservationReminderIT extends ReservationDatabase {
    private static final String EARLY = "ReservationReminderEarly";
    private static final String LATE = "ReservationReminderLate";

    private int scan() {
        // Rebuild the job instance each time. Only the committed PG records survive.
        return tx.execute(t -> new ReservationJobs(store, jdbc, events).remind(10));
    }

    private UUID notice(Reservation r, String type) {
        var payload = json.readTree(jdbc.queryForObject("""
                select payload::text from g1_outbox where aggregate_id=? and event_type=?
                """, String.class, r.id(), type));
        var data = payload.path("payload");
        assertEquals(owner.toString(), data.path("ownerId").asText());
        assertEquals(r.id().toString(), data.path("reservationId").asText());
        assertEquals(r.roomName(), data.path("roomName").asText());
        assertEquals(r.seatCode(), data.path("seatCode").asText());
        assertEquals(r.start(), OffsetDateTime.parse(data.path("start").asText()).toInstant());
        assertEquals(r.end(), OffsetDateTime.parse(data.path("end").asText()).toInstant());
        assertEquals(r.checkinDeadline(), OffsetDateTime.parse(data.path("deadline").asText()).toInstant());
        return UUID.fromString(payload.path("eventId").asText());
    }

    @Test @DisplayName("TC-E01-01-integration / TC-E01-03-integration / TC-E02-01-integration / TC-E02-05-integration")
    void bothReminderWindowsPersistIndependentKeysAcrossRescans() throws Exception {
        at(START.minusSeconds(900));
        var r = book(START);
        assertEquals(List.of(0, 1), race(this::scan).stream().sorted().toList());
        assertEquals(0, scan());
        assertEquals(0, scan());
        var early = notice(r, EARLY);
        assertTrue(jobs.eligibility(r.id(), early, EARLY).allowed());
        at(START);
        assertFalse(jobs.eligibility(r.id(), early, EARLY).allowed());
        at(START.plusSeconds(600));
        assertEquals(1, scan());
        assertEquals(0, scan());
        assertEquals(0, scan());
        var late = notice(r, LATE);
        assertNotEquals(early, late);
        assertTrue(jobs.eligibility(r.id(), late, LATE).allowed());
        assertEquals(List.of("EARLY", "LATE"), jdbc.queryForList("select kind from g1_reminder order by kind", String.class));
        at(r.checkinDeadline());
        assertFalse(jobs.eligibility(r.id(), late, LATE).allowed());
    }

    @Test @DisplayName("TC-E01-02-integration")
    void createdOneMillisecondLateDoesNotCatchUpEarlyReminder() {
        at(START.minusSeconds(900).plusMillis(1));
        var r = book(START);
        assertEquals(0, scan());
        assertEquals(0, count("g1_reminder"));
        assertEquals(0, count("g1_outbox where event_type='ReservationReminderEarly'"));
        at(START.plusSeconds(600));
        assertEquals(1, scan());
        notice(r, LATE);
    }

    @ParameterizedTest(name="{0}")
    @CsvSource({"TC-E02-02-integration / TC-I01-05-integration,CHECKED_IN", "TC-E02-03-integration / TC-I01-06-integration,CANCELLED_USER"})
    void stateChangeRevokesQueuedNoticeAndSuppressesLate(String caseId, String status) {
        var r = book(START);
        at(START.minusSeconds(900));
        assertEquals(1, scan());
        var event = notice(r, EARLY);
        at(START.minusSeconds(600));
        if ("CHECKED_IN".equals(status)) {
            check(r, codes.display(room).code());
        } else {
            var location = service.locate(r.id(), ResourceCaller.user(student, "reservation:cancel", null));
            tx.execute(t -> service.apply(context(owner), r.id(), "CANCEL", location, 1L, "计划变更", null));
        }
        var decision = jobs.eligibility(r.id(), event, EARLY);
        assertEquals(status, decision.currentStatus());
        assertFalse(decision.allowed());
        at(START.plusSeconds(600));
        assertEquals(0, scan());
        assertEquals(0, count("g1_outbox where event_type='ReservationReminderLate'"));
    }

    @Test @DisplayName("TC-E02-04-integration")
    void expiredLateReminderNeverEnqueued() {
        var r = book(START);
        at(r.checkinDeadline());
        assertEquals(0, scan());
        assertEquals(0, count("g1_outbox where event_type='ReservationReminderLate'"));
        assertEquals(List.of(r.id()), jobs.due(10));
    }

    @Test @DisplayName("TC-I01-03-integration")
    void eventForAnotherReservationDoesNotAuthorizeNotice() {
        var r = book(START);
        var other = book(START.plusSeconds(3600));
        at(START.minusSeconds(900));
        assertEquals(1, scan());
        var event = notice(r, EARLY);
        var e = assertThrows(ReservationException.class, () -> jobs.eligibility(other.id(), event, EARLY));
        assertEquals(404, e.status());
        assertEquals("NOT_FOUND", e.code());
    }
}
