package cn.edu.campus.reservation.g4.domain.model;

/**
 * 变更对某条台账记录的实际效果。
 *
 * <p>三个取值不是"三种处理方式"，而是<b>三个互斥的事实</b>：
 * <ul>
 *   <li>{@link #CANCEL_SYSTEM} —— 整条系统取消。记录仍在账本里，不删除、不截短、不改签。
 *       用户没有任何损失，系统把这段时间收回。</li>
 *   <li>{@link #KEEP_NO_SHOW} —— 保留一次未签到违约。只有当变更生效时刻<b>已经晚于</b>
 *       该记录的签到截止时才会出现：那段时间用户本来就没签到，事后取消等于替他抹掉违约，
 *       这与需求 §7.4「维护导致无法签到时不追究违约」是两个相反方向的规则，不能混。</li>
 *   <li>{@link #KEEP_COMPLETED} —— 已完成记录不追溯删除。</li>
 * </ul>
 *
 * <p><b>本实现不会产出 {@link #KEEP_COMPLETED}</b>：已完成的记录在台账里是
 * {@code RELEASED}（正常结束/提前离开都会释放），不会进入 {@code ACTIVE} 候选集合，
 * 因此"不追溯删除"是<b>天然成立</b>而不是靠一个分支保证。保留该取值是因为契约枚举里
 * 有它，且后续若引入"已签到但未释放"的中间态时需要用。
 */
public enum ImpactEffect {
    CANCEL_SYSTEM,
    KEEP_NO_SHOW,
    KEEP_COMPLETED
}
