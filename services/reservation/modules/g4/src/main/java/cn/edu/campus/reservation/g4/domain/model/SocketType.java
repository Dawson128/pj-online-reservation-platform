package cn.edu.campus.reservation.g4.domain.model;

/**
 * 座位插座类型。
 *
 * <p>取值与数据库 {@code seat.socket_type} 的 CHECK 约束、契约
 * {@code contracts/common/resource-types.yaml#Socket} 三处必须逐字一致：
 * {@code NONE} 无插座、{@code FIXED} 固定插座、{@code RAIL} 移动导轨插座。
 *
 * <p>搜索时按此值筛选（需求 §3.1「靠近固定插座或移动导轨插座的座位作为搜索条件」）。
 */
public enum SocketType {

    /** 无插座。 */
    NONE,

    /** 固定插座。 */
    FIXED,

    /** 移动导轨插座。 */
    RAIL;

    /**
     * 从数据库字面量解析。
     *
     * <p>刻意不用 {@code valueOf} 直接转换：数据库若出现未知值，应当立刻暴露为
     * 明确的契约不一致，而不是抛出一个看不出上下文的 {@link IllegalArgumentException}。
     */
    public static SocketType fromDatabase(String value) {
        for (SocketType type : values()) {
            if (type.name().equals(value)) {
                return type;
            }
        }
        throw new IllegalArgumentException("未知的 socket_type: " + value);
    }
}
