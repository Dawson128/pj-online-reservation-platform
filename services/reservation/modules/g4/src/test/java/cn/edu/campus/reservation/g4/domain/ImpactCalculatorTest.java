package cn.edu.campus.reservation.g4.domain;

import cn.edu.campus.reservation.g4.domain.model.ImpactEffect;
import cn.edu.campus.reservation.g4.domain.model.ImpactSubject;
import cn.edu.campus.reservation.g4.domain.model.ImpactWindow;
import cn.edu.campus.reservation.g4.domain.model.ImpactedClaim;
import cn.edu.campus.reservation.g4.domain.model.LedgerEntry;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.service.ImpactCalculator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 影响判定的行为测试。
 *
 * <p>只测"哪条记录被怎样处理"，不测 SQL 与装配——那是 {@code ImpactPreviewServiceTest} 的事。
 * 这样每个用例都能一眼看出它在验证哪条业务规则。
 */
class ImpactCalculatorTest {

    private static final Instant NINE = Instant.parse("2026-12-20T01:00:00Z");      // 北京 09:00
    private static final Instant TEN = Instant.parse("2026-12-20T02:00:00Z");
    private static final Instant FOURTEEN = Instant.parse("2026-12-20T06:00:00Z");
    private static final Instant SIXTEEN = Instant.parse("2026-12-20T08:00:00Z");

    private static final UUID ROOM = id(10);
    private static final UUID SEAT_A = id(11);
    private static final UUID SEAT_B = id(12);

    private final ImpactCalculator calculator = new ImpactCalculator();

    @Test
    @DisplayName("整间停用命中个人预约与整室批准，维修与管理员限制本身不受影响")
    void wholeRoomBlockCancelsPersonalAndWhole() {
        List<LedgerEntry> entries = List.of(
                personal(SEAT_A, NINE, TEN, 1),
                whole(FOURTEEN, SIXTEEN, 2),
                repair(NINE, null, 3),
                admin(NINE, null, 4));

        List<ImpactedClaim> impacts = calculator.evaluate(entries,
                new ImpactSubject.WholeRoomBlocked(ImpactWindow.from(NINE), "维修封锁"), NINE);

        assertEquals(2, impacts.size(), "维修与管理员限制是限制来源，不是被取消的对象");
        assertEquals(List.of(SourceType.PERSONAL, SourceType.WHOLE),
                impacts.stream().map(ImpactedClaim::sourceType).toList());
        assertTrue(impacts.stream().allMatch(i -> i.effect() == ImpactEffect.CANCEL_SYSTEM));
    }

    @Test
    @DisplayName("单座停用命中该座位及相交的整室批准，保留其他座位")
    void seatBlockIncludesConflictingWholeApproval() {
        List<LedgerEntry> entries = List.of(
                personal(SEAT_A, NINE, TEN, 1),
                personal(SEAT_B, NINE, TEN, 2),
                whole(NINE, TEN, 3));

        List<ImpactedClaim> impacts = calculator.evaluate(entries,
                new ImpactSubject.SeatBlocked(SEAT_A, ImpactWindow.from(NINE), "座位损坏"), NINE);

        assertEquals(2, impacts.size());
        assertTrue(impacts.stream().anyMatch(i -> SEAT_A.equals(i.seatId())));
        assertTrue(impacts.stream().anyMatch(i -> i.sourceType() == SourceType.WHOLE));
    }

    @Test
    @DisplayName("区间端点相接不算相交：10:00 结束的预约不受 10:00 开始的停用影响")
    void adjacentWindowDoesNotAffect() {
        List<LedgerEntry> entries = List.of(personal(SEAT_A, NINE, TEN, 1));

        List<ImpactedClaim> impacts = calculator.evaluate(entries,
                new ImpactSubject.SeatBlocked(SEAT_A, ImpactWindow.between(TEN, Instant.parse("2026-12-20T03:00:00Z")), "x"),
                NINE);

        assertTrue(impacts.isEmpty());
    }

    @Test
    @DisplayName("归属变更只把个人预约纳入候选，整室申请由 G2 判定")
    void ownershipChangeOnlyPersonal() {
        List<LedgerEntry> entries = List.of(personal(SEAT_A, NINE, TEN, 1), whole(NINE, TEN, 2));

        List<ImpactedClaim> impacts = calculator.evaluate(entries,
                new ImpactSubject.OwnershipChanged("归属调整"), NINE);

        assertEquals(1, impacts.size());
        assertEquals(SourceType.PERSONAL, impacts.get(0).sourceType());
    }

    @Test
    @DisplayName("开放时间缩短：只要有一部分越界就整条取消，不截短")
    void openingShrinkCancelsWholeEntry() {
        // 周日只开 08:00-09:30，而预约是 09:00-10:00 —— 后半段越界
        OpeningCalendar opening = new OpeningCalendar(
                List.of(new OpeningCalendar.WeeklyRule(7, 480, 570)), Map.of());

        List<ImpactedClaim> impacts = calculator.evaluate(
                List.of(personal(SEAT_A, NINE, TEN, 1)),
                new ImpactSubject.OpeningReplaced(opening, "缩短开放"), NINE);

        assertEquals(1, impacts.size(), "不截短意味着整条记录进影响集合");
        assertEquals(ImpactEffect.CANCEL_SYSTEM, impacts.get(0).effect());
        assertTrue(impacts.get(0).reason().contains("不再开放"));
    }

    @Test
    @DisplayName("开放时间完全覆盖时无影响")
    void openingCoversNoImpact() {
        OpeningCalendar opening = new OpeningCalendar(
                List.of(new OpeningCalendar.WeeklyRule(7, 480, 1320)), Map.of());

        List<ImpactedClaim> impacts = calculator.evaluate(
                List.of(personal(SEAT_A, NINE, TEN, 1)),
                new ImpactSubject.OpeningReplaced(opening, "缩短开放"), NINE);

        assertTrue(impacts.isEmpty());
    }

    @Test
    @DisplayName("签到截止边界：09:14:59 仍可签到所以取消；09:15:00 起保留违约")
    void signInDeadlineBoundary() {
        LedgerEntry entry = personal(SEAT_A, NINE, TEN, 1);
        ImpactSubject subject = new ImpactSubject.SeatBlocked(SEAT_A, ImpactWindow.from(NINE), "座位损坏");

        ImpactEffect justBefore = calculator.evaluate(List.of(entry), subject,
                Instant.parse("2026-12-20T01:14:59Z")).get(0).effect();
        ImpactEffect exact = calculator.evaluate(List.of(entry), subject,
                Instant.parse("2026-12-20T01:15:00Z")).get(0).effect();

        assertEquals(ImpactEffect.CANCEL_SYSTEM, justBefore, "还没到截止，用户本可以签到，取消不该留违约");
        assertEquals(ImpactEffect.KEEP_NO_SHOW, exact, "09:15:00 整已过截止，取消会抹掉一次未签到违约");
    }

    @Test
    @DisplayName("无影响变更返回空集合")
    void noneProducesEmpty() {
        assertTrue(calculator.evaluate(List.of(personal(SEAT_A, NINE, TEN, 1)),
                new ImpactSubject.None(), NINE).isEmpty());
    }

    @Test
    @DisplayName("输出按开始时刻升序，同一时刻按 claimId 稳定排序")
    void orderingIsStable() {
        LedgerEntry later = personal(SEAT_B, FOURTEEN, SIXTEEN, 5);
        LedgerEntry earlierB = personal(SEAT_B, NINE, TEN, 9);
        LedgerEntry earlierA = personal(SEAT_A, NINE, TEN, 2);

        List<ImpactedClaim> impacts = calculator.evaluate(
                List.of(later, earlierB, earlierA),
                new ImpactSubject.WholeRoomBlocked(ImpactWindow.from(NINE), "停用"), NINE);

        assertEquals(3, impacts.size());
        // 顺序由"开始时刻 → claimId"决定，seq 写入数据库时依赖它
        assertEquals(List.of(id(102), id(109), id(105)),
                impacts.stream().map(ImpactedClaim::claimId).toList());
    }

    @Test
    @DisplayName("原因超长按列宽截断，而不是让数据库抛错")
    void longReasonIsTruncated() {
        String longReason = "x".repeat(2000);
        List<ImpactedClaim> impacts = calculator.evaluate(
                List.of(personal(SEAT_A, NINE, TEN, 1)),
                new ImpactSubject.SeatBlocked(SEAT_A, ImpactWindow.from(NINE), longReason), NINE);

        assertEquals(1000, impacts.get(0).reason().length());
    }

    @Test
    void supplementaryCharactersSurviveRestrictionAndRelease() {
        var input = "𠮷".repeat(1000);
        var reason = calculator.evaluate(List.of(personal(SEAT_A, NINE, TEN, 1)),
                new ImpactSubject.SeatBlocked(SEAT_A, ImpactWindow.from(NINE), input), NINE).get(0).reason();
        assertEquals("座位停用：" + "𠮷".repeat(994) + "…", reason);
        assertEquals(input, new cn.edu.campus.reservation.g4.api.ReasonBody("1", input).reason());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new cn.edu.campus.reservation.g4.api.ReasonBody("1", input + "𠮷"));
    }

    // ------------------------------------------------------------------

    private static UUID id(int suffix) {
        return UUID.fromString("00000000-0000-4000-8000-" + String.format("%012d", suffix));
    }

    private static LedgerEntry personal(UUID seatId, Instant start, Instant end, int seq) {
        return new LedgerEntry(id(100 + seq), 1L, SourceType.PERSONAL, id(200 + seq), seatId,
                start, end, start, "个人预约");
    }

    private static LedgerEntry whole(Instant start, Instant end, int seq) {
        return new LedgerEntry(id(100 + seq), 1L, SourceType.WHOLE, id(200 + seq), null,
                start, end, start, "整室批准");
    }

    /** 未释放的维修：{@code endAt} 为 null，正是台账里的真实形态。 */
    private static LedgerEntry repair(Instant start, Instant end, int seq) {
        return new LedgerEntry(id(100 + seq), 1L, SourceType.REPAIR, id(200 + seq), null,
                start, end, start, "维修");
    }

    private static LedgerEntry admin(Instant start, Instant end, int seq) {
        return new LedgerEntry(id(100 + seq), 1L, SourceType.ADMIN, id(200 + seq), null,
                start, end, start, "管理员停用");
    }
}
