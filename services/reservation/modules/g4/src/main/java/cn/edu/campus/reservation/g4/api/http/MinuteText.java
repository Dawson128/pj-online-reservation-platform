package cn.edu.campus.reservation.g4.api.http;

/**
 * 分钟数的 HTTP 文本形式。
 *
 * <p>契约 {@code Minute} 是 {@code HH:mm} 字符串，取值 {@code 00:00..24:00}，
 * 其中 {@code 24:00} 只允许出现在区间结束位。领域层与数据库用 {@code 0..1440} 的整数
 * 表示分钟（半开区间 {@code [start, end)} 便于直接做减法与比较），两者必须在 HTTP
 * 边界转换——直接把整数写进响应会让前端无法区分"480 分钟"与"4 点 80 分"，
 * 也会让契约里的 {@code pattern} 校验必定失败。
 *
 * <p>转换放在这里而不是各处 {@code String.format}：一旦某处漏掉补零，
 * {@code 9:00} 就会与契约的 {@code ^([01][0-9]|2[0-3]):[0-5][0-9]$} 不匹配，
 * 而这种错误只在极少数房间的规则上出现，人工很难发现。
 */
final class MinuteText {

    private static final int MINUTES_PER_HOUR = 60;
    private static final int FULL_DAY_END_MINUTE = 24 * MINUTES_PER_HOUR;

    private MinuteText() {
    }

    /**
     * @param minute 0..1440；1440 输出 {@code 24:00}
     * @throws IllegalArgumentException 超出范围
     */
    static String of(int minute) {
        if (minute < 0 || minute > FULL_DAY_END_MINUTE) {
            throw new IllegalArgumentException("分钟数必须在 0..1440，实际 " + minute);
        }
        return String.format("%02d:%02d", minute / MINUTES_PER_HOUR, minute % MINUTES_PER_HOUR);
    }
}
