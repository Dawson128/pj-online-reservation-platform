package cn.edu.campus.reservation.g4.domain.model;

import java.util.Objects;
import java.util.UUID;

/**
 * 一次变更的<b>影响语义</b>：它会让哪些台账记录失效。
 *
 * <p>刻意与 HTTP 的 {@code ResourceChange} 分开：HTTP 那边是四种 {@code kind}，
 * 但其中 {@code ROOM_UPDATE} 的 8 个可改字段里，会影响台账的只有两件事——
 * 「被停用」和「归属变了」。把"改名字"也映射成一种影响语义毫无意义，
 * 所以这里按<b>效果</b>而不是按请求形状建模。
 *
 * <p>{@link None} 是显式取值而不是"null"：它是"这次变更不影响任何台账记录"的
 * 一个确定结论（比如只改了教室名称），与"还没算"完全不同。用 null 表示会让
 * 调用方分不清是遗漏还是结论。
 *
 * <p>本批只做预览（G4-P06/P07），提交侧（P08/P12/P13）需要 G1 取消个人预约，
 * 因此这里不建模"谁执行取消"，只建模"哪些记录会怎样"。
 */
public sealed interface ImpactSubject {

    /** 变更不影响任何台账记录。 */
    record None() implements ImpactSubject {
    }

    /**
     * 整间停用（{@code enabled=false}，或 {@code RESTRICT} 的 {@code seatId=null}）。
     *
     * <p>技术文档 §5.4「停用为注销，历史保留；恢复不复活旧记录」，因此候选是
     * 该房<b>全部</b> PERSONAL 与 WHOLE 记录，不区分座位。
     */
    record WholeRoomBlocked(ImpactWindow window, String reason) implements ImpactSubject {
        public WholeRoomBlocked {
            Objects.requireNonNull(window, "window 不能为空");
            Objects.requireNonNull(reason, "reason 不能为空");
        }
    }

    /**
     * 单座停用。
     *
     * <p>只影响该座位的 PERSONAL 记录。整间 WHOLE 记录<b>不因为单座停用而失效</b>——
     * 整室批准占的是整间，取消其中一座并不违反批准；若因此取消整室申请，反而会让
     * 一个仍然成立的批准凭空消失。
     */
    record SeatBlocked(UUID seatId, ImpactWindow window, String reason) implements ImpactSubject {
        public SeatBlocked {
            Objects.requireNonNull(seatId, "seatId 不能为空");
            Objects.requireNonNull(window, "window 不能为空");
            Objects.requireNonNull(reason, "reason 不能为空");
        }
    }

    /**
     * 房间归属变更（{@code schoolWide} 或 {@code deptId} 变化）。
     *
     * <p>候选是<b>全部 PERSONAL 记录</b>，而不是"已知会失去资格的记录"：G4 台账里只有来源 ID，
     * 没有预约人的院系；谁失去资格由 G1 在事务内判定（技术文档 §5.4 的 P08 事务顺序）。
     * G4 只负责给出候选集合并把结果落到 {@code impact_item}，不越权替 G1 裁决。
     *
     * <p>同理不含 WHOLE：整室申请本来是"有权限的人借整间"，归属变更后是否仍有资格
     * 由 G2 判定，且 WHOLE 的失效在提交时由 G4 直接做（技术文档写明"G4 变更房间并失效受影响 WHOLE"）——
     * 但那属于提交语义，不在本批预览范围内，避免给出会误导 G2 的数字。
     */
    record OwnershipChanged(String reason) implements ImpactSubject {
        public OwnershipChanged {
            Objects.requireNonNull(reason, "reason 不能为空");
        }
    }

    /**
     * 开放时间整体替换。
     *
     * <p>判定标准是"记录的任一部分落在新开放时间之外"——即
     * {@link OpeningCalendar#fullyOpen(Interval)} 为 false 就整条取消，
     * <b>不截短</b>（需求 §6.3：「缩短使记录任一部分不合法则整条取消」）。
     */
    record OpeningReplaced(OpeningCalendar opening, String reason) implements ImpactSubject {
        public OpeningReplaced {
            Objects.requireNonNull(opening, "opening 不能为空");
            Objects.requireNonNull(reason, "reason 不能为空");
        }
    }
}
