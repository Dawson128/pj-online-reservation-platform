package cn.edu.campus.reservation.g4.api;

import java.util.Objects;

/**
 * 带版本的理由正文，对应契约 {@code ReasonBody = {expectedVersion, reason}}。
 *
 * <p>被 G4-P13（解除停用）与 G4-P16c（操作重试）复用，所以刻意做成独立类型而不是
 * 各自一个内部类——两处字段一旦分叉，前端就要为同一个语义写两套请求体。
 *
 * <p>{@code expectedVersion} 是十进制字符串而不是数字：版本号超过 2^53 时 JS 会丢精度，
 * 而且字符串能区分"没传"与"传了 0"。构造期就校验格式，避免 {@code "1.0"} 被悄悄截断。
 */
public record ReasonBody(String expectedVersion, String reason) {

    public ReasonBody {
        Objects.requireNonNull(expectedVersion, "expectedVersion 不能为空");
        Objects.requireNonNull(reason, "reason 不能为空");
        parseVersion(expectedVersion);
        if (reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空白");
        }
        if (reason.codePointCount(0, reason.length()) > 1000) {
            throw new IllegalArgumentException("reason 长度不能超过 1000");
        }
    }

    public long expectedVersionAsLong() {
        return parseVersion(expectedVersion);
    }

    private static long parseVersion(String value) {
        if (!value.matches("[1-9][0-9]{0,17}")) {
            throw new IllegalArgumentException("expectedVersion 必须是正整数的十进制字符串：" + value);
        }
        return Long.parseLong(value);
    }
}
