package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.domain.model.ClaimSnapshot;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRow;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 台账行 → 判定快照 的转换测试。
 *
 * <p>重点只有一个：<b>未释放的维修限制没有结束时间</b>，转换时必须用本次窗口上界收口。
 * 这条如果写错，会把"永久封锁"变成"到期自动放行"，线上极难排查。
 */
class ClaimRowTest {

    private static final Instant WINDOW_END = Instant.parse("2026-11-25T03:30:00Z");
    private static final Instant START = Instant.parse("2026-11-25T00:00:00Z");
    private static final UUID SEAT = UUID.fromString("33333333-3333-4333-8333-333333333331");

    @Test
    void openEndedMaintenanceIsClampedToWindowEnd() {
        ClaimRow row = new ClaimRow(SourceType.REPAIR, null, START, null, ClaimState.ACTIVE);

        ClaimSnapshot snapshot = row.toSnapshot(WINDOW_END);

        assertEquals(WINDOW_END, snapshot.interval().end(), "无结束时间的维修限制按本次窗口上界收口");
        assertEquals(true, snapshot.blocks(new cn.edu.campus.reservation.g4.domain.model.Interval(
                START.plusSeconds(3600), WINDOW_END)), "窗口落在维修期内必须被判为封锁");
    }

    @Test
    void releasedEndIsKeptAsStored() {
        Instant end = START.plusSeconds(7200);
        ClaimRow row = new ClaimRow(SourceType.PERSONAL, SEAT, START, end, ClaimState.ACTIVE);

        assertEquals(end, row.toSnapshot(WINDOW_END).interval().end(), "有结束时间时不得改写");
    }

    @Test
    void corruptIntervalIsRejectedInsteadOfSilentlyIgnored() {
        // end 早于 start 属于脏数据（数据库 CHECK 已禁止，但历史导入可能绕过）
        ClaimRow row = new ClaimRow(SourceType.PERSONAL, SEAT, START, START.minusSeconds(60), ClaimState.ACTIVE);

        assertThrows(IllegalStateException.class, () -> row.toSnapshot(WINDOW_END),
                "脏数据必须显式失败，不能当成不占用而放行");
    }

    @Test
    void openEndedButStartsAfterWindowEndIsRejected() {
        ClaimRow row = new ClaimRow(SourceType.REPAIR, null, WINDOW_END.plusSeconds(60), null, ClaimState.ACTIVE);

        assertThrows(IllegalStateException.class, () -> row.toSnapshot(WINDOW_END));
    }
}
