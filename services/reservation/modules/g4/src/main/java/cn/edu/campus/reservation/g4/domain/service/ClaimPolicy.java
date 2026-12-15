package cn.edu.campus.reservation.g4.domain.service;

import cn.edu.campus.reservation.g4.domain.model.Interval;
import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 整室来源（WHOLE / REPAIR）创建时的冲突裁决。
 *
 * <p>纯函数，不碰数据库：输入是"同一房间内生效的整室占用"，输出是"能否建立 + 需要失效谁"。
 * 把它单独拿出来，是为了让冲突规则能被穷举测试，而不是埋在一段带锁的代码里。
 *
 * <p>规则（需求 §7.1—§7.2）：
 * <ul>
 *   <li><b>整室批准</b>（WHOLE）与任何生效的 WHOLE / REPAIR 重叠 → 冲突。
 *       维修期间不接受整室申请，审批通过也必须在这里被挡住。</li>
 *   <li><b>维修</b>（REPAIR）总是允许建立；与之重叠的 WHOLE 会被失效（系统取消），
 *       因为维修优先于已批准的整室使用。</li>
 *   <li>REPAIR 之间允许重叠：不同工单各自持有一条限制，互不吞并。</li>
 * </ul>
 *
 * <p>{@code PERSONAL} 不在本类处理：个人预约的冲突由可用性判定与预约侧负责，
 * 维修/整室对个人预约的影响走"系统取消"链路，不是简单拒绝。
 */
public final class ClaimPolicy {

    /**
     * 裁决结果。
     *
     * @param allowed               是否允许建立
     * @param wholeClaimsToInvalidate 需要置为 INVALIDATED 的 WHOLE 记录 ID（仅 REPAIR 会非空）
     */
    public record Decision(boolean allowed, List<UUID> wholeClaimsToInvalidate) {

        public Decision {
            Objects.requireNonNull(wholeClaimsToInvalidate, "wholeClaimsToInvalidate 不能为空");
            wholeClaimsToInvalidate = List.copyOf(wholeClaimsToInvalidate);
            if (!allowed && !wholeClaimsToInvalidate.isEmpty()) {
                throw new IllegalArgumentException("被拒绝的命令不应要求失效任何记录");
            }
        }

        public static Decision allow(List<UUID> invalidate) {
            return new Decision(true, invalidate);
        }

        public static Decision conflict() {
            return new Decision(false, List.of());
        }
    }

    /**
     * 一条生效中的整室占用，只保留裁决需要的字段。
     *
     * @param claimId    台账记录 ID
     * @param sourceType 来源
     * @param interval   区间；未释放的 REPAIR 由调用方按查询窗口收口后传入
     */
    public record ExistingWholeClaim(UUID claimId, SourceType sourceType, Interval interval) {

        public ExistingWholeClaim {
            Objects.requireNonNull(claimId, "claimId 不能为空");
            Objects.requireNonNull(sourceType, "sourceType 不能为空");
            Objects.requireNonNull(interval, "interval 不能为空");
            if (sourceType == SourceType.PERSONAL || sourceType == SourceType.ADMIN) {
                throw new IllegalArgumentException(sourceType + " 不是整室来源，不应参与整室裁决");
            }
        }
    }

    /**
     * 裁决一次创建。
     *
     * @param sourceType 待建立的来源，只允许 WHOLE / REPAIR
     * @param window     待建立的区间
     * @param existing   同房间内生效的整室占用（只含 ACTIVE）
     */
    public Decision decideCreate(SourceType sourceType, Interval window, List<ExistingWholeClaim> existing) {
        Objects.requireNonNull(sourceType, "sourceType 不能为空");
        Objects.requireNonNull(window, "window 不能为空");
        Objects.requireNonNull(existing, "existing 不能为空");

        if (sourceType != SourceType.WHOLE && sourceType != SourceType.REPAIR) {
            throw new IllegalArgumentException("本策略只处理 WHOLE / REPAIR，实际 " + sourceType);
        }

        List<ExistingWholeClaim> overlapping = existing.stream()
                .filter(claim -> claim.interval().overlaps(window))
                .toList();

        if (sourceType == SourceType.WHOLE) {
            // 任何重叠的整室占用（含维修）都会挡住整室批准
            return overlapping.isEmpty() ? Decision.allow(List.of()) : Decision.conflict();
        }

        // REPAIR：允许；把重叠的 WHOLE 失效。维修之间不互相失效。
        List<UUID> invalidate = new ArrayList<>();
        for (ExistingWholeClaim claim : overlapping) {
            if (claim.sourceType() == SourceType.WHOLE) {
                invalidate.add(claim.claimId());
            }
        }
        return Decision.allow(invalidate);
    }
}
