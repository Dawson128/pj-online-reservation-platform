package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.ResourceChangeView.Restrict;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

class ReservationMaintenanceIT extends ReservationDatabase {
    @Test void departmentGrantCannotBeUsedWithAnUnboundOrDifferentRoomDepartment() {
        UUID dept=randomUUID();
        var manager=new cn.edu.campus.security.CampusPrincipal(owner,"管理测试",dept,"1","1",
                List.of(new cn.edu.campus.security.CampusPrincipal.Grant("room:manage",
                        Map.of("kind","DEPARTMENT","departmentId",dept.toString()))),false,"2030-01-01T00:00:00Z");
        var change=new Restrict(seat,START,null,"停用");
        for(var caller: List.of(ResourceCaller.user(manager,"room:manage",room),
                                ResourceCaller.manager(manager,room,randomUUID()))) {
            assertEquals(404,assertThrows(ReservationException.class,
                    () -> service.maintenanceTargets(room,change,caller,null)).status());
        }
        assertTrue(service.maintenanceTargets(room,change,ResourceCaller.manager(manager,room,dept),null).items().isEmpty());
    }

    private final Ref repair = new Ref("REPAIR", randomUUID());

    private ReservationTransition maintenance(Reservation r, Instant time) {
        return tx.execute(t -> service.applyMaintenance(context(null),
                List.of(new Impact(r.id(), r.version(), "维修")), repair, time).getFirst());
    }

    private void cancellationEvent(String status, String reason, Ref source) {
        var payload = json.readTree(jdbc.queryForObject("""
                select (payload->'payload')::text from g1_outbox where event_type='ReservationCancelled'
                """, String.class));
        assertEquals(status, payload.path("status").asText());
        assertEquals(reason, payload.path("reason").asText());
        assertEquals(owner.toString(), payload.path("ownerId").asText());
        if (source == null) assertTrue(payload.path("maintenanceSource").isNull());
        else {
            assertEquals(source.type(), payload.path("maintenanceSource").path("type").asText());
            assertEquals(source.id().toString(), payload.path("maintenanceSource").path("id").asText());
        }
    }

    @ParameterizedTest(name="{0}")
    @CsvSource({
            "TC-L03-09-integration,870,false,CANCELLED_SYSTEM,0",
            "TC-L03-10-integration,870,true,CANCELLED_SYSTEM,0",
            "TC-L03-11-integration,900,false,CANCELLED_NO_SHOW,1",
            "TC-L03-12-integration,900,true,CANCELLED_NO_SHOW,1",
            "TC-L03-13-integration,930,false,CANCELLED_NO_SHOW,1",
            "TC-L03-14-integration,930,true,CANCELLED_NO_SHOW,1"
    })
    void maintenanceAndDeadlineCommute(String caseId, long seconds, boolean dueFirst, String status, int violations) {
        var r = book(START);
        var location = service.locate(r.id(), ResourceCaller.due());
        var effective = START.plusSeconds(seconds);
        at(effective);
        var first = dueFirst ? due(location) : maintenance(r, effective);
        var second = dueFirst ? maintenance(first.reservation(), effective) : due(location);
        assertEquals(List.of(violations == 0 ? effective : r.checkinDeadline()),
                List.of(first, second).stream().filter(ReservationTransition::releasePersonal)
                        .map(ReservationTransition::releaseEffectiveAt).toList());
        at(START.plusSeconds(1200));
        assertFalse(due(location).releasePersonal());
        var current = store.find(r.id());
        assertEquals(status, current.status());
        assertEquals(violations == 0 ? repair : null, current.source());
        assertEquals(violations == 0 ? effective : r.checkinDeadline(), current.cancelledAt());
        assertEquals(violations, count("violation"));
        assertEquals(2, count("reservation_history"));
        assertEquals(1, count("g1_outbox where event_type='ReservationCancelled'"));
        if (violations == 1) {
            assertEquals(r.checkinDeadline(), jdbc.queryForObject("select occurred_at from violation", Timestamp.class).toInstant());
            assertEquals(effective, jdbc.queryForObject("select processed_at from violation", Timestamp.class).toInstant());
        }
    }

    @Test @DisplayName("TC-L03-05-integration")
    void checkedInAtEndCompletesBeforeMaintenance() {
        var r = book(START);
        at(START);
        var checked = check(r, codes.display(room).code()).reservation();
        at(r.end());
        var result = maintenance(checked, r.end());
        assertEquals("COMPLETED", result.reservation().status());
        assertEquals(START, result.reservation().checkedInAt());
        assertTrue(result.releasePersonal());
        assertEquals(r.end(), result.releaseEffectiveAt());
        assertEquals(0, count("violation"));
        assertEquals(0, count("g1_outbox where event_type='ReservationCancelled'"));
    }

    private ReservationTransition cancel(Reservation r) {
        var location = service.locate(r.id(), ResourceCaller.user(student, "reservation:cancel", null));
        return tx.execute(t -> service.apply(context(owner), r.id(), "CANCEL", location, r.version(), "计划变更", null));
    }

    @Test @DisplayName("TC-P06-01-integration / TC-L03-07-integration / TC-DUE-06-integration / TC-E03-01-integration")
    void lastMillisecondCancellationSurvivesMaintenanceAndScan() {
        var r = book(START);
        var time = START.minusMillis(1);
        at(time);
        var cancelled = cancel(r);
        assertTrue(cancelled.releasePersonal());
        assertEquals(time, cancelled.releaseEffectiveAt());
        assertEquals(time, cancelled.reservation().cancelledAt());
        at(START);
        assertFalse(maintenance(cancelled.reservation(), START).releasePersonal());
        at(r.checkinDeadline());
        assertFalse(due(service.locate(r.id(), ResourceCaller.due())).releasePersonal());
        assertEquals("CANCELLED_USER", store.find(r.id()).status());
        assertEquals(0, count("violation"));
        assertEquals(2, count("reservation_history"));
        cancellationEvent("CANCELLED_USER", "计划变更", null);
    }

    @Test @DisplayName("TC-L03-08-integration / TC-DUE-07-integration / TC-E03-02-integration")
    void firstMaintenanceSourceSurvivesAnotherRestrictionAndUserAttempt() {
        var r = book(START);
        var effective = START.minusSeconds(600);
        at(effective);
        var cancelled = maintenance(r, effective);
        assertTrue(cancelled.releasePersonal());
        assertEquals(effective, cancelled.releaseEffectiveAt());
        var e = assertThrows(ReservationException.class, () -> cancel(cancelled.reservation()));
        assertEquals(409, e.status());
        assertEquals("STATE_CONFLICT", e.code());
        var admin = new Ref("ADMIN", randomUUID());
        var overlap = tx.execute(t -> service.applyMaintenance(context(null),
                List.of(new Impact(r.id(), 2, "停用")), admin, effective).getFirst());
        assertFalse(overlap.releasePersonal());
        at(r.checkinDeadline());
        assertFalse(due(service.locate(r.id(), ResourceCaller.due())).releasePersonal());
        assertEquals("CANCELLED_SYSTEM", store.find(r.id()).status());
        assertEquals(repair, store.find(r.id()).source());
        assertEquals(0, count("violation"));
        assertEquals(2, count("reservation_history"));
        cancellationEvent("CANCELLED_SYSTEM", "维修", repair);
    }

    private List<Impact> batch() {
        jdbc.update("""
                insert into reservation(id,owner_id,department_snapshot,room_id,room_code,room_name,seat_id,seat_code,
                  start_at,end_at,checkin_deadline,status,config_version,max_hours,advance_days,created_at,updated_at)
                select gen_random_uuid(),gen_random_uuid(),?,?, 'R','测试室',gen_random_uuid(),i::text,
                  ?,?,?,'RESERVED',1,4,7,?,? from generate_series(1,101) i
                """, student.deptId(), room, from(START), from(START.plusSeconds(3600)), from(START.plusSeconds(900)),
                from(START.minusSeconds(3600)), from(START.minusSeconds(3600)));
        return jdbc.query("select id,version from reservation order by id",
                (rs,i) -> new Impact(rs.getObject(1, UUID.class), rs.getLong(2), "维修"));
    }

    @Test @DisplayName("TC-L06-05-integration")
    void cursorOnMaintenanceTargets() {
        var expected = batch().stream().map(Impact::reservationId).toList();
        var actor = ResourceCaller.repair(room, repair.id(), randomUUID());
        var change = new Restrict(null, store.now(), null, "维修");
        var page = service.maintenanceTargets(room, change, actor, null);
        assertEquals(expected.subList(0, 100), page.items().stream().map(t -> t.reservation().id()).toList());
        assertTrue(page.items().stream().allMatch(t -> student.deptId().equals(t.departmentSnapshot())));
        assertEquals(expected.get(99), page.nextCursor());
        var last = service.maintenanceTargets(room, change, actor, page.nextCursor());
        assertEquals(List.of(expected.getLast()), last.items().stream().map(t -> t.reservation().id()).toList());
        assertNull(last.nextCursor());
    }

    @Test @DisplayName("TC-L03-02-integration / TC-L03-03-integration")
    void failureOnLastOf101RollsBackFirst100ThenRetries() {
        var impacts = batch();
        var stale = new Impact(impacts.getLast().reservationId(), 2, "维修");
        var effective = START.plusSeconds(600);
        at(effective);
        var failure = assertThrows(ReservationException.class, () -> tx.executeWithoutResult(t -> {
            var ctx = context(null);
            service.applyMaintenance(ctx, impacts.subList(0, 100), repair, effective);
            assertEquals(100, count("reservation where status='CANCELLED_SYSTEM'"));
            service.applyMaintenance(ctx, List.of(stale), repair, effective);
        }));
        assertEquals("VERSION_CONFLICT", failure.code());
        assertEquals(101, count("reservation where status='RESERVED' and version=1"));
        for (var table : List.of("reservation_history", "g1_operation", "g1_outbox", "violation"))
            assertEquals(0, count(table));
        var results = tx.execute(t -> {
            var ctx = context(null);
            var changes = new ArrayList<>(service.applyMaintenance(ctx, impacts.subList(0, 100), repair, effective));
            changes.addAll(service.applyMaintenance(ctx, List.of(impacts.getLast()), repair, effective));
            return changes;
        });
        assertEquals(impacts.stream().map(Impact::reservationId).toList(),
                results.stream().filter(ReservationTransition::releasePersonal).map(r -> r.reservation().id()).toList());
        assertTrue(results.stream().allMatch(r -> effective.equals(r.releaseEffectiveAt()) && repair.equals(r.reservation().source())));
        assertEquals(101, count("reservation where status='CANCELLED_SYSTEM' and version=2"));
        assertEquals(101, count("reservation_history"));
        assertEquals(101, count("g1_outbox where event_type='ReservationCancelled'"));
        assertEquals(0, count("violation"));
    }

    @ParameterizedTest(name="{0}")
    @CsvSource({"TC-L02-04-integration,0", "TC-L02-05-integration,1", "TC-L02-06-integration,2", "TC-L02-07-integration,3"})
    void staleLocatorFieldsRollback(String caseId, int field) {
        var r = book(START);
        var ids = new UUID[]{r.id(), r.roomId(), r.seatId(), r.ownerId()};
        ids[field] = randomUUID();
        var bad = new ReservationLocation(ids[0], ids[1], ids[2], ids[3], 1);
        var e = assertThrows(ReservationException.class, () -> tx.execute(t -> service.apply(context(owner),
                r.id(), "CANCEL", bad, 1L, "计划变更", null)));
        assertEquals(409, e.status());
        assertEquals("SNAPSHOT_MISMATCH", e.code());
        assertEquals("RESERVED", store.find(r.id()).status());
        assertEquals(1, count("reservation_history"));
        assertEquals(1, count("g1_outbox"));
    }
}
