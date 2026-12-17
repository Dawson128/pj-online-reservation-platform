package cn.edu.campus.reservation.g1.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static cn.edu.campus.reservation.g1.domain.Reservation.*;
import static org.junit.jupiter.api.Assertions.*;

class ReservationCreationTest {
    private static final UUID USER = new UUID(1, 1);
    private static final UUID ROOM = new UUID(2, 1);
    private static final Instant NOW = Instant.parse("2026-10-24T08:00:00+08:00");
    private static final Rules RULES = new Rules(1, 4, 7);

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        // case, start, end, hours, advance days, clock, result
        "TC-A-CREATE-01, 24T09:00, 24T10:00, 4, 7, 24T08:00, OK",
        "TC-A-CREATE-02, 24T09:30, 24T10:30, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-03, 24T09:00, 24T10:30, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-04, 24T09:00, 24T09:00, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-05, 24T10:00, 24T09:00, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-06, 24T09:00, 24T13:00, 4, 7, 24T08:00, OK",
        "TC-A-CREATE-07, 24T09:00, 24T14:00, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-08, 24T09:00, 24T17:00, 8, 7, 24T08:00, OK",
        "TC-A-CREATE-09, 24T09:00, 24T18:00, 8, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-10, 24T09:00, 24T10:00, 4, 7, 24T09:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-11, 24T09:00, 24T10:00, 4, 7, 24T09:00:00.001, TIME_RULE_VIOLATION",
        "TC-A-CREATE-12, 24T09:00, 24T10:00, 4, 7, 24T08:59:59.999, OK",
        "TC-A-CREATE-13, 31T09:00, 31T10:00, 4, 7, 24T09:00, OK",
        "TC-A-CREATE-14, 31T09:00, 31T10:00, 4, 7, 24T08:59:59.999, TIME_RULE_VIOLATION",
        "TC-A-CREATE-15, 26T09:00, 26T10:00, 4, 1, 24T09:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-16, 24T09:00, 24T13:00, 3, 7, 24T08:00, TIME_RULE_VIOLATION",
        "TC-A-CREATE-20, 24T23:00, 25T01:00, 2, 7, 24T08:00, OK",
        "CROSS_DAY_TOO_LONG, 24T23:00, 25T01:00, 1, 7, 24T08:00, TIME_RULE_VIOLATION",
        "START_MINUTE, 24T09:30, 24T11:00, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "START_SECOND, 24T09:00:01, 24T11:00, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "START_MILLI, 24T09:00:00.001, 24T11:00, 4, 7, 24T08:00, TIME_RULE_VIOLATION",
        "SUB_SECOND, 24T09:00:00.001, 24T10:00:00.001, 4, 7, 24T08:00, TIME_RULE_VIOLATION"
    })
    void timeRules(String id, String start, String end, int hours, int days, String now, String expected) {
        Rules snapshot = new Rules(2, hours, days);
        if ("OK".equals(expected)) {
            Reservation r = create(USER, ROOM, at(start), at(end), at(now), snapshot, List.of());
            assertEquals(Status.RESERVED, r.status());
            assertEquals(at(start), r.start());
            assertEquals(at(end), r.end());
            assertEquals(snapshot, r.rules());
        } else {
            var error = assertThrows(Rejected.class,
                    () -> create(USER, ROOM, at(start), at(end), at(now), snapshot, List.of()));
            assertEquals(expected, error.reason().name());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "24T09:30,24T11:00,start,整点",
        "24T09:00,24T10:30,end,整点",
        "24T08:00,24T10:00,start,晚于当前",
        "31T09:00,31T10:00,start,7 天",
        "24T09:00,24T09:00,end,至少为 1 小时",
        "24T09:00,24T14:00,end,最多为 4 小时"
    })
    void rejectionIdentifiesFieldAndReason(String start, String end, String field, String detail) {
        var e = assertThrows(Rejected.class,
                () -> create(USER, ROOM, at(start), at(end), NOW, RULES, List.of()));
        assertEquals(Reason.TIME_RULE_VIOLATION, e.reason());
        assertEquals(field, e.field());
        assertTrue(e.getMessage().contains(detail), e::getMessage);
    }

    @Test
    void TC_A_CREATE_17_snapshotSurvivesConfigChange() {
        var original = create(USER, ROOM, at("24T09:00"), at("24T13:00"), NOW, RULES, List.of());
        assertThrows(Rejected.class, () -> create(USER, ROOM, original.start(), original.end(),
                NOW, new Rules(2, 3, 7), List.of()));
        assertEquals(new Rules(1, 4, 7), original.rules());
        assertEquals(Status.RESERVED, original.status());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "TC-A-CREATE-18, 24T10:00, 24T11:00, true",
        "TC-A-CREATE-19, 24T09:00, 24T11:00, false",
        "LEFT_ADJACENT, 24T08:00, 24T09:00, true",
        "ENCLOSES, 24T08:00, 24T11:00, false"
    })
    void sameOwnerAcrossRooms(String id, String start, String end, boolean allowed) {
        var first = create(USER, ROOM, at("24T09:00"), at("24T10:00"), at("24T07:00"), RULES, List.of());
        Instant time = at("24T07:30");
        var otherRoom = new UUID(2, 2);
        if (allowed) {
            assertEquals(Status.RESERVED, create(USER, otherRoom, at(start), at(end), time,
                    RULES, List.of(first)).status());
        } else {
            assertEquals(Reason.USER_TIME_CONFLICT, assertThrows(Rejected.class, () ->
                    create(USER, otherRoom, at(start), at(end), time, RULES, List.of(first))).reason());
        }
    }

    @Test
    void checkedInStillBlocksAnotherRoom() {
        var first = create(USER, ROOM, at("24T09:00"), at("24T11:00"), NOW, RULES, List.of());
        var active = first.checkIn(at("24T08:50"),
                new CodeMatch(ROOM, java.time.LocalDate.of(2026, 10, 24), true)).transition().next();
        assertEquals(Status.CHECKED_IN, active.status());
        assertEquals(Reason.USER_TIME_CONFLICT, assertThrows(Rejected.class, () ->
                create(USER, new UUID(2, 2), at("24T10:00"), at("24T12:00"),
                        at("24T09:30"), RULES, List.of(active))).reason());
    }

    @Test
    void cancelledOrDifferentOwnerDoesNotBlock() {
        var first = create(USER, ROOM, at("24T09:00"), at("24T10:00"), NOW, RULES, List.of());
        assertDoesNotThrow(() -> create(USER, ROOM, first.start(), first.end(), NOW, RULES,
                List.of(first.cancel(NOW).next())));
        assertDoesNotThrow(() -> create(new UUID(1, 2), ROOM, first.start(), first.end(), NOW,
                RULES, List.of(first)));
    }

    @ParameterizedTest
    @CsvSource({"0,4,7", "1,0,7", "1,9,7", "1,4,0", "1,4,8"})
    void invalidConfigIsNeverSilentlyReplaced(long version, int hours, int days) {
        assertThrows(IllegalArgumentException.class, () -> new Rules(version, hours, days));
    }

    private static Instant at(String dayTime) {
        return java.time.OffsetDateTime.parse("2026-10-" + dayTime + "+08:00").toInstant();
    }
}
