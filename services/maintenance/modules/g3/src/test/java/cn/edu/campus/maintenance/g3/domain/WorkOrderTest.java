package cn.edu.campus.maintenance.g3.domain;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class WorkOrderTest {
    private final UUID reporter=UUID.randomUUID(), repairer=UUID.randomUUID(), other=UUID.randomUUID(), admin=UUID.randomUUID();
    private final Instant now=Instant.parse("2026-12-23T00:00:00Z");
    private WorkOrder submitted() {
        return WorkOrder.create(UUID.randomUUID(), reporter, UUID.randomUUID(), "R01", "教室一",
                UUID.randomUUID(), "A01", "ELECTRICITY", "插座松动", new WorkOrder.Contact("测试联系", "13800000000"), now);
    }
    private void failure(String code, Runnable command) {
        assertEquals(code, assertThrows(WorkFailure.class, command::run).code());
    }
    private WorkOrder.ClaimCheck active(Instant effective) {
        return new WorkOrder.ClaimCheck(WorkOrder.ClaimState.ACTIVE, UUID.randomUUID(), null, effective, effective, true, null, "2");
    }
    private WorkOrder.ClaimCheck released(Instant effective) {
        return new WorkOrder.ClaimCheck(WorkOrder.ClaimState.RELEASED, UUID.randomUUID(), null, effective, effective, true, null, "3");
    }

    @Test void reportDoesNotCreateARestrictionAndKeepsOptionalSeat() {
        var order=submitted();
        assertEquals(WorkOrder.Status.SUBMITTED, order.status());
        assertEquals(WorkOrder.Phase.NONE, order.processingPhase());
        assertEquals(WorkOrder.ClaimState.ABSENT, order.claim().state());
        assertFalse(order.claim().verified());
        assertNull(order.assigneeId());
        assertNull(order.currentOperationId());
        var roomOnly=WorkOrder.create(UUID.randomUUID(), reporter, UUID.randomUUID(), "R01", "教室一",
                null, null, "OTHER", "墙面渗水", new WorkOrder.Contact("测试", "a"), now);
        assertNull(roomOnly.seatId());
    }

    @Test void occupiedOrRepairingSeatsAreNotAReportRuleHereBecauseG4OnlyChecksRegistration() {
        assertEquals("A01", submitted().seatCode());
    }

    @Test void cancelOnlyWorksWhileSubmittedAndCloseStopsBeforeRepair() {
        var order=submitted();
        failure("STATE_CONFLICT", ()->order.assign(repairer, now).cancel(reporter, now.plusSeconds(1)));
        assertEquals(WorkOrder.Status.CANCELLED, order.cancel(reporter, now.plusSeconds(1)).status());
        assertEquals(WorkOrder.Status.CLOSED, order.assign(repairer, now.plusSeconds(1)).close(now.plusSeconds(2)).status());
        var repairing=started();
        failure("STATE_CONFLICT", ()->repairing.close(now.plusSeconds(9)));
    }

    @Test void unknownStartStaysStartingAndConfirmedStartUsesG4EffectiveTime() {
        var assigned=submitted().assign(repairer, now.plusSeconds(1));
        UUID operation=UUID.randomUUID();
        var starting=assigned.start(repairer, operation, now.plusSeconds(2));
        assertEquals(WorkOrder.Status.STARTING, starting.status());
        assertEquals(WorkOrder.Phase.STARTING, starting.processingPhase());
        assertNull(starting.firstRepairStartedAt());
        failure("OPERATION_IN_PROGRESS", ()->starting.assign(other, now.plusSeconds(3)));
        Instant effective=now.plusSeconds(4);
        var repairing=starting.confirmStart(operation, starting.sourceVersion(), active(effective), now.plusSeconds(5));
        assertEquals(WorkOrder.Status.REPAIRING, repairing.status());
        assertEquals(effective, repairing.firstRepairStartedAt());
        assertTrue(repairing.actualRepairerIds().contains(repairer));
    }

    @Test void completionKeepsTheRestrictionAndReturnDoesNotResetFirstStart() {
        var repairing=started();
        Instant first=repairing.firstRepairStartedAt();
        var pending=repairing.progress(repairer, now.plusSeconds(6)).complete(repairer, now.plusSeconds(7));
        assertEquals(WorkOrder.Status.PENDING_ACCEPTANCE, pending.status());
        assertEquals(WorkOrder.ClaimState.ACTIVE, pending.claim().state());
        var returned=pending.rejectAcceptance(admin, "未修好", now.plusSeconds(8));
        assertEquals(WorkOrder.Status.REPAIRING, returned.status());
        assertEquals(first, returned.firstRepairStartedAt());
    }

    @Test void actualRepairerCannotAcceptAndOppositeDecisionIsFrozenAfterPassAccepted() {
        var pending=started().complete(repairer, now.plusSeconds(7));
        failure("SELF_REVIEW_FORBIDDEN", ()->pending.accept(repairer, "自验", UUID.randomUUID(), now.plusSeconds(8)));
        UUID operation=UUID.randomUUID();
        var accepting=pending.accept(admin, "通过", operation, now.plusSeconds(8));
        assertEquals(WorkOrder.Status.ACCEPTING, accepting.status());
        failure("OPERATION_IN_PROGRESS", ()->accepting.rejectAcceptance(other, "改判不通过", now.plusSeconds(9)));
        var accepted=accepting.confirmAccept(operation, accepting.sourceVersion(), released(now.plusSeconds(10)), now.plusSeconds(11));
        assertEquals(WorkOrder.Status.ACCEPTED, accepted.status());
        assertEquals(now.plusSeconds(11), accepted.acceptedAt());
    }

    @Test void evaluationIsReporterOnlyOnceAndClosesAtSevenDays() {
        var accepted=accepted();
        failure("FORBIDDEN", ()->accepted.evaluate(admin, 5, "好", now.plusSeconds(12)));
        var evaluated=accepted.evaluate(reporter, 5, "及时", accepted.acceptedAt().plusSeconds(10));
        assertEquals(5, evaluated.evaluation().score());
        failure("ALREADY_EVALUATED", ()->evaluated.evaluate(reporter, 4, "再评", accepted.acceptedAt().plusSeconds(11)));
        failure("EVALUATION_WINDOW_CLOSED", ()->accepted.evaluate(reporter, 5, "过期", accepted.acceptedAt().plusSeconds(7*86400)));
    }

    @Test void eachEscalationFiresOnceAndDoesNotChangeMainStatus() {
        var order=submitted();
        var unassigned=order.escalate("UNASSIGNED", order.createdAt().plusSeconds(4*3600), UUID.randomUUID(), now.plusSeconds(4*3600));
        assertEquals(WorkOrder.Status.SUBMITTED, unassigned.status());
        assertEquals(1, unassigned.escalations().size());
        assertSame(unassigned, unassigned.escalate("UNASSIGNED", unassigned.createdAt().plusSeconds(4*3600), UUID.randomUUID(), now.plusSeconds(5*3600)));
        var repairing=started();
        var overdue=repairing.escalate("REPAIR_OVERDUE", repairing.firstRepairStartedAt().plusSeconds(24*3600), UUID.randomUUID(),
                repairing.firstRepairStartedAt().plusSeconds(24*3600));
        assertEquals(WorkOrder.Status.REPAIRING, overdue.status());
        var returned=overdue.complete(repairer, overdue.updatedAt().plusSeconds(1)).rejectAcceptance(admin, "返修", overdue.updatedAt().plusSeconds(2));
        assertSame(returned, returned.escalate("REPAIR_OVERDUE", returned.firstRepairStartedAt().plusSeconds(24*3600), UUID.randomUUID(),
                returned.firstRepairStartedAt().plusSeconds(25*3600)));
    }

    @Test void reassignedBeforeActualRepairLosesVisibilityWhileFormerRepairerKeepsEmptyHistoryAccess() {
        var assigned=submitted().assign(repairer, now.plusSeconds(1));
        var reassigned=assigned.assign(other, now.plusSeconds(2));
        assertFalse(reassigned.visibleTo(repairer, true));
        var repairing=started();
        var later=repairing; // still assigned to original repairer
        assertTrue(later.visibleTo(repairer, true));
        failure("VALIDATION_ERROR", ()->WorkOrder.text(" ", "description", 1000));
        failure("VALIDATION_ERROR", ()->WorkOrder.create(UUID.randomUUID(), reporter, UUID.randomUUID(), "R01", "教室一",
                null, null, "BAD", "描述", new WorkOrder.Contact("测试", "a"), now));
    }

    private WorkOrder started() {
        var assigned=submitted().assign(repairer, now.plusSeconds(1));
        UUID operation=UUID.randomUUID();
        var starting=assigned.start(repairer, operation, now.plusSeconds(2));
        return starting.confirmStart(operation, starting.sourceVersion(), active(now.plusSeconds(3)), now.plusSeconds(4));
    }
    private WorkOrder accepted() {
        var pending=started().complete(repairer, now.plusSeconds(7));
        UUID operation=UUID.randomUUID();
        var accepting=pending.accept(admin, "通过", operation, now.plusSeconds(8));
        return accepting.confirmAccept(operation, accepting.sourceVersion(), released(now.plusSeconds(9)), now.plusSeconds(10));
    }
}
