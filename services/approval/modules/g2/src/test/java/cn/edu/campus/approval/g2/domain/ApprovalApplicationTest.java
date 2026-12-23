package cn.edu.campus.approval.g2.domain;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.UUID;
import static cn.edu.campus.approval.g2.domain.ApprovalApplication.*;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalApplicationTest {
    private final UUID applicant=UUID.randomUUID(), first=UUID.randomUUID(), second=UUID.randomUUID();
    private final Instant now=Instant.parse("2026-12-22T00:00:00Z");
    private final Instant start=Instant.parse("2026-12-23T01:00:00Z"), end=start.plusSeconds(7200);
    private ApprovalApplication pending() {
        return ApprovalApplication.create(UUID.randomUUID(),applicant,UUID.randomUUID(),"R01","教室一",
                start,end,"课程讨论",10,new Contact("测试联系","example@example.edu"),"9",14,30,now);
    }
    private ApprovalApplication acquiring(UUID operation) {
        return pending().decide(first,1,"APPROVE","一级同意",null,now.plusSeconds(1))
                .decide(second,2,"APPROVE","二级同意",operation,now.plusSeconds(2));
    }
    private ClaimCheck active(ApprovalApplication app,Instant effective) {
        return new ClaimCheck(ClaimState.ACTIVE,UUID.randomUUID(),effective,effective,effective,true,null,""+app.sourceVersion());
    }
    private ClaimCheck released(ApprovalApplication app,Instant effective) {
        return new ClaimCheck(ClaimState.RELEASED,null,null,effective,effective,true,app.reason(),""+app.sourceVersion());
    }
    private void failure(String code, Runnable command) {
        var e=assertThrows(ApprovalFailure.class,command::run); assertEquals(code,e.code());
    }
    @Test void submissionDoesNotReserveResourcesAndFreezesItsRulesAndDeadline() {
        var app=pending();
        assertEquals(Status.PENDING_L1,app.status()); assertEquals(Phase.NONE,app.processingPhase());
        assertEquals(ClaimState.ABSENT,app.claim().state()); assertFalse(app.claim().verified());
        assertEquals(now.plusSeconds(86400),app.deadline()); assertEquals("9",app.configVersion());
        assertNull(app.currentOperationId()); assertEquals(1,app.version());
    }
    @Test void shortNoticeAndNonHourlyOrOversizedIntervalsAreRejected() {
        for(Instant bad:new Instant[]{now.plusSeconds(3599),start.plusSeconds(1)})
            failure("TIME_RULE_VIOLATION",()->ApprovalApplication.create(UUID.randomUUID(),applicant,UUID.randomUUID(),"R","房间",
                    bad,end,"讨论",1,new Contact("测试","example"),"1",14,5,now));
        failure("TIME_RULE_VIOLATION",()->ApprovalApplication.create(UUID.randomUUID(),applicant,UUID.randomUUID(),"R","房间",
                start,start.plusSeconds(9*3600),"讨论",1,new Contact("测试","example"),"1",14,5,now));
    }
    @Test void exactlyOneHourAdvanceAndEightHoursAreAllowedAndDeadlineIsStartWhenEarlier() {
        var app=ApprovalApplication.create(UUID.randomUUID(),applicant,UUID.randomUUID(),"R","房间",
                now.plusSeconds(3600),now.plusSeconds(9*3600),"讨论",5,new Contact("测试","example"),"1",14,5,now);
        assertEquals(now.plusSeconds(3600),app.deadline());
    }
    @Test void peopleCannotExceedCapacityAndTextLengthCountsUnicodeCharacters() {
        failure("TIME_RULE_VIOLATION",()->ApprovalApplication.create(UUID.randomUUID(),applicant,UUID.randomUUID(),"R","房间",
                start,end,"讨论",6,new Contact("测试","example"),"1",14,5,now));
        assertEquals(500,"😀".repeat(500).codePointCount(0,1000));
        assertEquals("😀".repeat(500),text("😀".repeat(500),"purpose",500));
        failure("VALIDATION_ERROR",()->text("😀".repeat(501),"purpose",500));
    }
    @Test void firstApprovalOnlyOpensSecondLevelAndNeverClaimsAResource() {
        var app=pending().decide(first,1,"APPROVE","同意",null,now.plusSeconds(1));
        assertEquals(Status.PENDING_L2,app.status()); assertEquals(1,app.decisions().size());
        assertEquals(ClaimState.ABSENT,app.claim().state()); assertNull(app.currentOperationId());
    }
    @Test void applicantAndSamePersonAtBothLevelsAreRejectedIndependentlyOfTheirRoles() {
        failure("SELF_REVIEW_FORBIDDEN",()->pending().decide(applicant,1,"APPROVE","同意",null,now));
        var app=pending().decide(first,1,"APPROVE","同意",null,now);
        failure("SELF_REVIEW_FORBIDDEN",()->app.decide(first,2,"APPROVE","再次同意",UUID.randomUUID(),now));
        failure("SELF_REVIEW_FORBIDDEN",()->app.decide(applicant,2,"REJECT","驳回",UUID.randomUUID(),now));
    }
    @Test void secondApprovalRequiresDurableResourceConfirmationBeforeApproved() {
        var id=UUID.randomUUID(); var app=acquiring(id);
        assertEquals(Status.ACQUIRING,app.status()); assertEquals(Phase.ACQUIRING,app.processingPhase());
        assertEquals(id,app.currentOperationId()); assertEquals(2,app.decisions().size());
        var confirmed=app.confirm(id,app.sourceVersion(),active(app,now.plusSeconds(3)),Status.APPROVED,null,now.plusSeconds(4));
        assertEquals(Status.APPROVED,confirmed.status()); assertEquals(Phase.NONE,confirmed.processingPhase());
    }
    @Test void exactDeadlineRefusesNewDecisionsAndUnknownClaimNeverConfirmsApproval() {
        var p=pending();
        failure("DEADLINE_PASSED",()->p.decide(first,1,"APPROVE","同意",null,p.deadline()));
        var id=UUID.randomUUID(); var app=acquiring(id);
        assertThrows(IllegalArgumentException.class,()->app.confirm(id,app.sourceVersion(),ClaimCheck.absent(),Status.APPROVED,null,now));
        assertThrows(IllegalArgumentException.class,()->app.confirm(id,app.sourceVersion(),active(app,app.deadline()),Status.APPROVED,null,now));
    }
    @Test void rejectionWaitsForOwnSourceReleaseEvenWhenNoClaimWasCreated() {
        var id=UUID.randomUUID(); var app=pending().decide(first,1,"REJECT","理由",id,now);
        assertEquals(Status.PENDING_L1,app.status()); assertEquals(Phase.RELEASING,app.processingPhase());
        assertEquals(Status.REJECTED,app.confirm(id,app.sourceVersion(),released(app,now),Status.REJECTED,"理由",now).status());
    }
    @Test void acceptedWithdrawalCanRecoverAfterStartButNewWithdrawalAtStartIsRejected() {
        var acquire=UUID.randomUUID(); var app=acquiring(acquire);
        failure("STATE_CONFLICT",()->app.withdraw(applicant,"撤销",UUID.randomUUID(),app.start()));
        var release=UUID.randomUUID(); var withdrawing=app.withdraw(applicant,"撤销",release,app.start().minusMillis(1));
        assertEquals(Status.WITHDRAWING,withdrawing.status());
        var late=withdrawing.confirm(acquire,app.sourceVersion(),active(app,now),Status.APPROVED,null,app.start());
        assertSame(withdrawing,late);
        assertEquals(Status.WITHDRAWN,withdrawing.confirm(release,withdrawing.sourceVersion(),released(withdrawing,app.start()),
                Status.WITHDRAWN,"撤销",app.start().plusSeconds(20)).status());
    }
    @Test void originalPreDeadlineApprovalCanBeRecoveredAfterDeadline() {
        var app=acquiring(UUID.randomUUID()); var expiry=UUID.randomUUID();
        var checking=app.expire(expiry,app.deadline());
        assertEquals(Phase.VERIFYING,checking.processingPhase());
        assertEquals(Status.APPROVED,checking.confirm(expiry,checking.sourceVersion(),active(app,app.deadline().minusMillis(1)),
                Status.APPROVED,null,app.deadline().plusSeconds(20)).status());
    }
    @Test void maintenanceInvalidationIsTerminalAndLateApprovalCannotResurrectIt() {
        var id=UUID.randomUUID(); var app=acquiring(id);
        var fact=new ClaimCheck(ClaimState.INVALIDATED,UUID.randomUUID(),now,now,now,true,"维修","2");
        var invalidated=app.invalidate(fact,"维修",now.plusSeconds(3));
        assertEquals(Status.CANCELLED_SYSTEM,invalidated.status());
        assertSame(invalidated,invalidated.confirm(id,app.sourceVersion(),active(app,now),Status.APPROVED,null,now.plusSeconds(4)));
    }
    @Test void endOfUseRequiresConfirmedReleaseAndCannotFinishEarly() {
        var id=UUID.randomUUID(); var app=acquiring(id);
        var approved=app.confirm(id,app.sourceVersion(),active(app,now.plusSeconds(3)),Status.APPROVED,null,now.plusSeconds(4));
        failure("STATE_CONFLICT",()->approved.finish(UUID.randomUUID(),approved.end().minusMillis(1)));
        var release=UUID.randomUUID(); var finishing=approved.finish(release,approved.end());
        assertEquals(Status.FINISHING,finishing.status());
        assertEquals(Status.FINISHED,finishing.confirm(release,finishing.sourceVersion(),released(finishing,finishing.end()),
                Status.FINISHED,"时段结束",finishing.end().plusSeconds(1)).status());
    }
    @Test void concurrentNewDecisionsAreFrozenWhileAnOperationIsUnresolved() {
        var app=acquiring(UUID.randomUUID());
        failure("OPERATION_IN_PROGRESS",()->app.decide(UUID.randomUUID(),2,"REJECT","驳回",UUID.randomUUID(),now));
        failure("OPERATION_IN_PROGRESS",()->app.terminate("终止",UUID.randomUUID(),now));
    }
}
