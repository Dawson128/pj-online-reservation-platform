package cn.edu.campus.reservation.g4.domain;

import cn.edu.campus.reservation.g4.domain.model.Interval;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.service.ClaimPolicy;
import cn.edu.campus.reservation.g4.domain.service.ClaimPolicy.ExistingWholeClaim;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 整室冲突裁决的穷举测试。
 *
 * <p>每条规则都对应需求 §7.1—§7.2 的一句原文；判错会导致"维修期间还能批整室"
 * 这类跨模块可见的错误，因此不做参数化，逐条写清楚意图。
 */
class ClaimPolicyTest {

    private static final Instant T0 = Instant.parse("2026-12-20T01:00:00Z"); // 09:00 +08
    private final ClaimPolicy policy = new ClaimPolicy();

    private static Interval hours(int fromHour, int toHour) {
        return new Interval(T0.plusSeconds(fromHour * 3600L), T0.plusSeconds(toHour * 3600L));
    }

    private static ExistingWholeClaim claim(SourceType type, Interval interval) {
        return new ExistingWholeClaim(UUID.randomUUID(), type, interval);
    }

    @Test
    void wholeIsRejectedWhenOverlappingWholeExists() {
        ClaimPolicy.Decision decision = policy.decideCreate(SourceType.WHOLE, hours(2, 4),
                List.of(claim(SourceType.WHOLE, hours(3, 5))));

        assertFalse(decision.allowed());
        assertTrue(decision.wholeClaimsToInvalidate().isEmpty());
    }

    @Test
    void wholeIsRejectedWhenOverlappingRepairExists() {
        ClaimPolicy.Decision decision = policy.decideCreate(SourceType.WHOLE, hours(2, 4),
                List.of(claim(SourceType.REPAIR, hours(0, 9))));

        assertFalse(decision.allowed(), "维修期间不得批准整室申请");
    }

    @Test
    void adjacentIntervalsDoNotConflict() {
        ClaimPolicy.Decision decision = policy.decideCreate(SourceType.WHOLE, hours(2, 4),
                List.of(claim(SourceType.WHOLE, hours(4, 6))));

        assertTrue(decision.allowed(), "09-11 与 11-13 相邻不算重叠，半开区间语义");
    }

    @Test
    void repairIsAllowedAndInvalidatesOverlappingWhole() {
        ExistingWholeClaim whole = claim(SourceType.WHOLE, hours(2, 5));

        ClaimPolicy.Decision decision = policy.decideCreate(SourceType.REPAIR, hours(0, 9),
                List.of(whole));

        assertTrue(decision.allowed(), "维修优先，允许建立");
        assertEquals(List.of(whole.claimId()), decision.wholeClaimsToInvalidate());
    }

    @Test
    void twoRepairsDoNotInvalidateEachOther() {
        ExistingWholeClaim otherRepair = claim(SourceType.REPAIR, hours(0, 9));

        ClaimPolicy.Decision decision = policy.decideCreate(SourceType.REPAIR, hours(0, 9),
                List.of(otherRepair));

        assertTrue(decision.allowed());
        assertTrue(decision.wholeClaimsToInvalidate().isEmpty(), "维修之间互不吞并");
    }

    @Test
    void repairOnlyInvalidatesOverlappingWholeNotAll() {
        ExistingWholeClaim overlapping = claim(SourceType.WHOLE, hours(2, 5));
        ExistingWholeClaim farAway = claim(SourceType.WHOLE, hours(20, 22));

        ClaimPolicy.Decision decision = policy.decideCreate(SourceType.REPAIR, hours(0, 9),
                List.of(overlapping, farAway));

        assertEquals(List.of(overlapping.claimId()), decision.wholeClaimsToInvalidate(),
                "只失效与维修区间相交的整室批准");
    }

    @Test
    void personalIsRejectedByThisPolicy() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> policy.decideCreate(SourceType.PERSONAL, hours(2, 4), List.of()));
    }
}
