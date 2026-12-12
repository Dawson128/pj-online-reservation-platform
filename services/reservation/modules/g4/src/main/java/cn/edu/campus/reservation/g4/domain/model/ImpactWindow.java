package cn.edu.campus.reservation.g4.domain.model;

import java.time.Instant;
import java.util.Objects;

/**
 * 影响判定用的时间窗口：上界可以为 {@code null}，表示<b>无期限</b>。
 *
 * <p>为什么不用 {@link Interval}：{@code Interval} 要求两端都是具体时刻，而
 * "停用到管理员解除为止"是真实存在的业务（契约 {@code ResourceChangeRestrict.end}
 * 就允许为 {@code null}）。用一个 {@code 9999-12-31} 之类的假日期去凑，
 * 会让"无期限"在下游被当成"到某天为止"，是最难排查的那类错误——
 * 它不会报错，只会在某个遥远的日子悄悄放行。
 *
 * <p>本类型只回答一个问题：<b>它和某个具体区间是否相交</b>，不参与其他运算。
 */
public record ImpactWindow(Instant start, Instant end) {

    public ImpactWindow {
        Objects.requireNonNull(start, "start 不能为空");
        if (end != null && !start.isBefore(end)) {
            throw new IllegalArgumentException("窗口下界必须早于上界");
        }
    }

    /** 无上界窗口（无期限停用）。 */
    public static ImpactWindow from(Instant start) {
        return new ImpactWindow(start, null);
    }

    /** 有界窗口。 */
    public static ImpactWindow between(Instant start, Instant end) {
        return new ImpactWindow(start, end);
    }

    /**
     * 与具体区间是否相交。
     *
     * <p>两个区间都是半开 {@code [start, end)}，因此端点相接<b>不算</b>相交：
     * 10:00 结束的预约不会被 10:00 开始的停用影响。
     */
    public boolean overlaps(Interval interval) {
        Objects.requireNonNull(interval, "interval 不能为空");
        boolean startsBeforeIntervalEnd = start.isBefore(interval.end());
        boolean endsAfterIntervalStart = end == null || interval.start().isBefore(end);
        return startsBeforeIntervalEnd && endsAfterIntervalStart;
    }
}
