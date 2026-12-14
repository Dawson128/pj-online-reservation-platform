package cn.edu.campus.reservation.g4.api.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link MinuteText} 的行为测试。
 *
 * <p>重点不是"格式化成什么样"，而是<b>契约边界</b>：补零、{@code 24:00}
 * 只能作为结束位、越界必须抛错而不是输出 {@code 25:00} 这类前端无法解释的值。
 */
class MinuteTextTest {

    @Test
    void padsSingleDigitHours() {
        assertEquals("00:00", MinuteText.of(0));
        assertEquals("09:05", MinuteText.of(9 * 60 + 5));
    }

    @Test
    void keepsMidnightOfNextDayAsTwentyFour() {
        assertEquals("24:00", MinuteText.of(1440));
        assertEquals("23:59", MinuteText.of(1439));
    }

    @Test
    void rejectsOutOfRange() {
        assertThrows(IllegalArgumentException.class, () -> MinuteText.of(-1));
        assertThrows(IllegalArgumentException.class, () -> MinuteText.of(1441));
    }
}
