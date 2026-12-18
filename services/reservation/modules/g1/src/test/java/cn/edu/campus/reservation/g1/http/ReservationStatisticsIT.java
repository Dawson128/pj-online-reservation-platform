package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.application.ReservationDatabase;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.api.ResourceHistoryPort.*;
import cn.edu.campus.reservation.g4.api.StatisticsRoomPort.StatisticRoom;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

/** Real G1 controller, transaction, records and counts. G4 history and catalog are API boundary fixtures. */
class ReservationStatisticsIT extends ReservationDatabase {
    private static final LocalDate DAY = LocalDate.of(2026, 10, 24);
    private final CampusPrincipal reader = new CampusPrincipal(randomUUID(), "统计员", randomUUID(), "1", "1",
            List.of(new CampusPrincipal.Grant("statistics:read", Map.of("kind", "SCHOOL"))),
            false, "2030-01-01T00:00:00Z");

    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    private StatisticRoom directoryEntry(UUID id) {
        return new StatisticRoom(id, "R", "历史教室", START.minusSeconds(86400), false);
    }

    private StatisticsRoomPort oneRoom() {
        return (p, from, to, id, page) -> {
            assertEquals(reader, p);
            return PageResult.of(List.of(directoryEntry(room)), page, 1);
        };
    }

    private Map<?, ?> query(StatisticsRoomPort directory, ResourceHistoryPort history, LocalDate end, int page) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(PlatformTransactionManager.class, tx::getTransactionManager);
            context.registerBean(StatisticsController.class, () -> new StatisticsController(history, directory, jdbc));
            context.register(Transactions.class);
            context.refresh();
            var request = new MockHttpServletRequest("GET", "/api/m1/statistics");
            request.addParameter("startDate", DAY.toString());
            request.addParameter("endDate", end.toString());
            request.addParameter("page", Integer.toString(page));
            request.addParameter("pageSize", "100");
            var result = (Map<?, ?>) context.getBean(StatisticsController.class).statistics(reader, request);
            var data = (Map<?, ?>) result.get("data");
            var rows = (Map<?, ?>) data.get("rows");
            assertEquals(data.get("asOf"), rows.get("asOf"));
            return rows;
        }
    }

    private StatisticsController.Row single(ResourceHistoryPort history) {
        var rows = query(oneRoom(), history, DAY, 1);
        assertEquals(1L, rows.get("total"));
        var items = (List<?>) rows.get("items");
        assertEquals(1, items.size());
        var row = (StatisticsController.Row) items.getFirst();
        assertEquals(room, row.roomId());
        assertEquals(DAY, row.date());
        return row;
    }

    private ResourceSlice slice(UUID seatId, int from, int to, String type, UUID source) {
        return new ResourceSlice(seatId, START.plusSeconds(from), START.plusSeconds(to),
                type == null, type, source, type != null, 1);
    }

    private ResourceSlice open(UUID seatId) {
        return slice(seatId, 0, 3600, null, null);
    }

    private void usage(StatisticsController.Row row, String used, String available, String rate) {
        assertEquals(0, new BigDecimal(used).compareTo(row.numeratorSeatMinutes()));
        assertEquals(0, new BigDecimal(available).compareTo(row.denominatorSeatMinutes()));
        if (rate == null) assertNull(row.occupancyRate());
        else assertEquals(0, new BigDecimal(rate).compareTo(row.occupancyRate()));
    }

    private Reservation checked() {
        var r = book(START);
        at(START);
        return check(r, codes.display(room).code()).reservation();
    }

    @Test @DisplayName("TC-P15-01-integration")
    void checkedSeatAndEmptySeatOnSeparateHistoryPages() {
        var r = checked();
        at(r.end());
        due(service.locate(r.id(), ResourceCaller.due()));
        var next = randomUUID();
        var row = single((p, id, from, to, cursor) -> {
            assertEquals(reader, p);
            assertEquals(room, id);
            if (cursor == null) return new Slices(List.of(open(seat)), next, r.end());
            assertEquals(next, cursor);
            return new Slices(List.of(open(randomUUID()), slice(seat, 0, 3600, "PERSONAL", r.id())), null, r.end());
        });
        assertEquals(1, row.reservationCount());
        assertEquals(1, row.checkedInCount());
        usage(row, "60", "120", "0.5");
    }

    @ParameterizedTest(name="{0}")
    @CsvSource({"TC-P15-02-integration,1800,30", "TC-P15-06-integration,30,0.5"})
    void maintenancePreservesUsedMinutes(String caseId, int seconds, String minutes) {
        var r = checked();
        var repair = new Ref("REPAIR", randomUUID());
        var effective = START.plusSeconds(seconds);
        at(effective);
        var release = tx.execute(t -> service.applyMaintenance(context(null),
                List.of(new Impact(r.id(), r.version(), "维修")), repair, effective).getFirst());
        assertEquals(effective, release.releaseEffectiveAt());
        at(r.end());
        var row = single((p, id, from, to, cursor) -> new Slices(List.of(open(seat),
                slice(seat, 0, seconds, "PERSONAL", r.id()),
                slice(seat, seconds, 3600, "REPAIR", repair.id())), null, r.end()));
        assertEquals(0, row.reservationCount());
        assertEquals(1, row.systemCancelledCount());
        assertEquals(1, row.checkedInCount());
        assertEquals(0, row.activeViolationCount());
        usage(row, minutes, minutes, "1");
    }

    @Test @DisplayName("TC-P15-03-integration")
    void closedDayStillHasRow() {
        at(START.plusSeconds(86400));
        var row = single((p, id, from, to, cursor) -> new Slices(List.of(open(seat),
                new ResourceSlice(seat, from, to, false, "ADMIN", randomUUID(), true, 1)), null, store.now()));
        assertEquals(0, row.reservationCount());
        usage(row, "0", "0", null);
    }

    @Test @DisplayName("TC-P15-04-integration")
    void currentDisabledRoomStillHasHistoricalOpening() {
        at(START.plusSeconds(3600));
        var row = single((p, id, from, to, cursor) -> new Slices(List.of(open(seat)), null, to));
        assertEquals(0, row.reservationCount());
        usage(row, "0", "60", "0");
    }

    @Test @DisplayName("TC-P15-05-integration")
    void overlappingRestrictionsAcrossPagesCountOnlyOnce() {
        at(START.plusSeconds(3600));
        var next = randomUUID();
        var row = single((p, id, from, to, cursor) -> {
            if (cursor == null) return new Slices(List.of(open(seat),
                    slice(seat, 0, 1200, "ADMIN", randomUUID())), next, to);
            assertEquals(next, cursor);
            return new Slices(List.of(slice(seat, 600, 1800, "REPAIR", randomUUID())), null, to);
        });
        usage(row, "0", "30", "0");
    }

    @Test
    void disabledSeatDoesNotSubtractTimeFromOtherSeats() {
        at(START.plusSeconds(3600));
        var other = randomUUID();
        var row = single((p, id, from, to, cursor) -> new Slices(List.of(
                open(seat), open(other), slice(seat, 0, 1800, "ADMIN", randomUUID())), null, to));
        usage(row, "0", "90", "0");
    }

    @Test @DisplayName("TC-P15-07-integration")
    void futureDayHasOnlyCounts() {
        at(START.minusSeconds(86400));
        var cancelled = book(START.plusSeconds(3600));
        var location = service.locate(cancelled.id(), ResourceCaller.user(student, "reservation:cancel", null));
        tx.execute(t -> service.apply(context(owner), cancelled.id(), "CANCEL", location,
                cancelled.version(), "计划变更", null));
        assertEquals("CANCELLED_USER", store.find(cancelled.id()).status());
        book(START);
        var row = single((p, id, from, to, cursor) -> fail("未来日期不应读取已发生占用"));
        assertEquals(1, row.futureReservationCount());
        assertEquals(1, row.reservationCount());
        usage(row, "0", "0", null);
    }

    @Test @DisplayName("TC-P15-08-integration")
    void currentDayTruncatedAtSnapshotTime() {
        var r = checked();
        at(START.plusSeconds(1800));
        var row = single((p, id, from, to, cursor) -> {
            assertEquals(START.plusSeconds(1800), to);
            assertEquals(START.minusSeconds(9 * 3600), from);
            return new Slices(List.of(slice(seat, 0, 1800, null, null),
                    slice(seat, 0, 1800, "PERSONAL", r.id())), null, to);
        });
        assertEquals(1, row.checkedInCount());
        usage(row, "30", "30", "1");
    }

    @Test @DisplayName("TC-P15-09-integration")
    void correctedAndActiveViolationsRemainSeparate() {
        var first = book(START);
        var second = book(START.plusSeconds(3600));
        at(second.end());
        var violation = due(service.locate(first.id(), ResourceCaller.due())).reservation().violationId();
        due(service.locate(second.id(), ResourceCaller.due()));
        assertEquals(1, jdbc.update("update violation set status='CORRECTED' where id=?", violation));
        var row = single((p, id, from, to, cursor) -> new Slices(List.of(open(seat),
                slice(seat, 3600, 7200, null, null), slice(seat, 0, 900, "PERSONAL", first.id()),
                slice(seat, 3600, 4500, "PERSONAL", second.id())), null, to));
        assertEquals(0, row.reservationCount());
        assertEquals(1, row.activeViolationCount());
        assertEquals(1, row.correctedViolationCount());
        usage(row, "30", "120", "0.25");
    }

    private List<StatisticRoom> catalog() {
        return IntStream.rangeClosed(1, 101).mapToObj(i -> directoryEntry(new UUID(0, i))).toList();
    }

    @Test @DisplayName("TC-P15-10-integration")
    void catalogAndRowPaginationShareOneRepeatableRead() {
        var rooms = catalog();
        var snapshot = START.plusSeconds(2 * 86400);
        at(snapshot);
        var rows = query((p, from, to, id, page) -> {
            assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            assertEquals("repeatable read", jdbc.queryForObject("show transaction_isolation", String.class));
            assertEquals(100, page.pageSize());
            if (page.page() == 1) {
                // Another connection commits a changed time. The caller must retain the original snapshot.
                CompletableFuture.runAsync(() -> at(snapshot.plusSeconds(30))).orTimeout(10, TimeUnit.SECONDS).join();
                return PageResult.of(rooms.subList(0, 100), page, 101);
            }
            assertEquals(2, page.page());
            return PageResult.of(List.of(rooms.getLast()), page, 101);
        }, (p, id, from, to, cursor) -> {
            assertEquals(snapshot, store.now());
            return new Slices(List.of(), null, snapshot);
        }, DAY.plusDays(1), 3);
        assertEquals(snapshot, rows.get("asOf"));
        assertEquals(202L, rows.get("total"));
        var items = (List<?>) rows.get("items");
        assertEquals(2, items.size());
        for (int i = 0; i < 2; i++) {
            var row = (StatisticsController.Row) items.get(i);
            assertEquals(DAY.plusDays(1), row.date());
            assertEquals(rooms.get(99 + i).roomId(), row.roomId());
        }
        assertEquals(snapshot.plusSeconds(30), store.now());
    }

    @Test @DisplayName("TC-P15-11-integration")
    void failedSecondSlicePageCannotReturnPartialUsage() {
        at(START.plusSeconds(3600));
        var next = randomUUID();
        var failure = assertThrows(ReservationException.class, () -> single((p, id, from, to, cursor) -> {
            if (cursor == null) return new Slices(List.of(open(seat)), next, to);
            assertEquals(next, cursor);
            throw ReservationHttp.unavailable();
        }));
        assertEquals(503, failure.status());
        assertEquals("DEPENDENCY_UNAVAILABLE", failure.code());
    }

    @Test @DisplayName("TC-P15-12-integration")
    void failedSecondDirectoryPageCannotReturnPartialCount() {
        var rooms = catalog();
        var failure = assertThrows(ReservationException.class, () -> query((p, from, to, id, page) -> {
            if (page.page() == 1) return PageResult.of(rooms.subList(0, 100), page, 101);
            assertEquals(2, page.page());
            throw ReservationHttp.unavailable();
        }, (p, id, from, to, cursor) -> fail("目录未完成不应统计"), DAY, 1));
        assertEquals(503, failure.status());
        assertEquals("DEPENDENCY_UNAVAILABLE", failure.code());
    }
}
