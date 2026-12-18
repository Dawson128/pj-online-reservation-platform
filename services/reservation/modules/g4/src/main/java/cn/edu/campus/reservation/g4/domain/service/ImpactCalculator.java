package cn.edu.campus.reservation.g4.domain.service;

import cn.edu.campus.reservation.g4.domain.model.ImpactedClaim;
import cn.edu.campus.reservation.g4.domain.model.ImpactEffect;
import cn.edu.campus.reservation.g4.domain.model.ImpactSubject;
import cn.edu.campus.reservation.g4.domain.model.LedgerEntry;
import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 影响判定内核：给定一批台账条目与一次变更，算出"哪些记录会怎样"。
 *
 * <p>纯函数、无状态、不碰数据库。它是 G4-P06 预览与 G4-P08/P12 提交<b>共用的同一段规则</b>——
 * 预览和提交各写一套判断是最容易出现的分叉：管理员看到 3 条，提交时却取消了 5 条，
 * 而两边都"测试通过"。
 *
 * <h2>两条容易写反的规则</h2>
 * <ol>
 *   <li><b>不截短</b>：开放时间缩短后，只要记录有任何一部分落在新开放时间之外，
 *       就<b>整条取消</b>，不能把它裁成"还合法的部分"（需求 §6.3）。
 *       截短会让用户的预约悄悄缩短，且预约本身的时长约束被破坏。</li>
 *   <li><b>违约不抹</b>：变更生效时刻如果已经晚于该记录的签到截止，取消它等于替用户
 *       抹掉一次未签到违约，因此结果是 {@link ImpactEffect#KEEP_NO_SHOW} 而不是取消。
 *       这跟"维护导致无法签到不追究违约"是两个方向相反的规则，判据是
 *       <b>生效时刻与签到截止的先后</b>，不是"是不是维护"。</li>
 * </ol>
 */
public final class ImpactCalculator {

    /**
     * 签到宽限：预约开始后 15 分钟内仍可签到，第 15 分钟整起不再允许。
     *
     * <p>来源：需求 §3.3「09:00 的预约，08:45 可签到，09:14:59 仍可签到，09:15 整不再允许」。
     * 与 G1 的签到截止必须一致，因此这里是常量而不是可配参数——两边各自配置迟早对不上。
     */
    public static final Duration SIGN_IN_GRACE = Duration.ofMinutes(15);

    private static final int MAX_REASON_LENGTH = 1000;

    /**
     * 计算影响集合。
     *
     * @param entries 候选台账条目（已过滤为 {@code ACTIVE}），调用方负责范围
     * @param subject 变更的影响语义
     * @param now     受理时刻；作为"影响生效时刻"，也用于与签到截止比较
     * @return 按开始时刻升序的受影响记录，顺序稳定（提交时写入 seq 依赖它）
     */
    public List<ImpactedClaim> evaluate(List<LedgerEntry> entries, ImpactSubject subject, Instant now) {
        Objects.requireNonNull(entries, "entries 不能为空");
        Objects.requireNonNull(subject, "subject 不能为空");
        Objects.requireNonNull(now, "now 不能为空");

        if (subject instanceof ImpactSubject.None) {
            return List.of();
        }

        List<LedgerEntry> affected = new ArrayList<>();
        for (LedgerEntry entry : entries) {
            // 维修与管理员限制本身不是"被取消的对象"：它们是限制的来源
            if (entry.cancellable() && affects(subject, entry)) {
                affected.add(entry);
            }
        }

        affected.sort(Comparator.comparing(LedgerEntry::startAt).thenComparing(LedgerEntry::claimId));

        List<ImpactedClaim> result = new ArrayList<>(affected.size());
        for (LedgerEntry entry : affected) {
            result.add(new ImpactedClaim(
                    entry.sourceType(),
                    entry.sourceId(),
                    entry.claimId(),
                    entry.seatId(),
                    effect(entry, now),
                    reasonFor(subject, entry),
                    now,
                    entry.version()));
        }
        return List.copyOf(result);
    }

    /** 该条目是否落在本次变更的影响范围内。 */
    private static boolean affects(ImpactSubject subject, LedgerEntry entry) {
        return switch (subject) {
            // 整间停用：房内所有个人预约与整室批准都受影响，不分座位
            case ImpactSubject.WholeRoomBlocked blocked -> blocked.window().overlaps(entry.interval());

            // 单座停用：只命中该座位的个人预约；整室批准不因单座停用而失效
            case ImpactSubject.SeatBlocked blocked ->
                    (entry.sourceType() == SourceType.WHOLE || blocked.seatId().equals(entry.seatId()))
                            && blocked.window().overlaps(entry.interval());

            // 归属变更：个人预约全部进候选，由 G1 判定谁真的失去资格
            case ImpactSubject.OwnershipChanged ignored ->
                    entry.sourceType() == SourceType.PERSONAL;

            // 开放时间替换：任一部分不再开放即整条取消
            case ImpactSubject.OpeningReplaced replaced -> !replaced.opening().fullyOpen(entry.interval());

            case ImpactSubject.None ignored -> false;
        };
    }

    /**
     * 效果判定：生效时刻是否已过签到截止。
     *
     * <p>用 {@code isBefore} 而不是 {@code !isAfter}：09:15:00 整已经不允许签到，
     * 因此这一刻属于"已过截止"，结果应是保留违约。
     */
    private static ImpactEffect effect(LedgerEntry entry, Instant effectiveAt) {
        Instant signInDeadline = entry.startAt().plus(SIGN_IN_GRACE);
        return effectiveAt.isBefore(signInDeadline) ? ImpactEffect.CANCEL_SYSTEM : ImpactEffect.KEEP_NO_SHOW;
    }

    private static String reasonFor(ImpactSubject subject, LedgerEntry entry) {
        String base = switch (subject) {
            case ImpactSubject.WholeRoomBlocked blocked -> "房间停用：" + blocked.reason();
            case ImpactSubject.SeatBlocked blocked -> "座位停用：" + blocked.reason();
            case ImpactSubject.OwnershipChanged changed -> "房间归属调整：" + changed.reason();
            case ImpactSubject.OpeningReplaced replaced -> "开放时间调整后该时段不再开放：" + replaced.reason();
            case ImpactSubject.None ignored -> "无影响";
        };
        return truncate(base);
    }

    /** 数据库列是 {@code varchar(1000)}，超长会直接抛错而不是截断，因此这里显式截断。 */
    private static String truncate(String text) {
        if (text.codePointCount(0, text.length()) <= MAX_REASON_LENGTH) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, MAX_REASON_LENGTH - 1)) + "…";
    }
}
