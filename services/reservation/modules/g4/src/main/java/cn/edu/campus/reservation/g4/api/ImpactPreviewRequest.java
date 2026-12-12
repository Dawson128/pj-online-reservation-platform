package cn.edu.campus.reservation.g4.api;

import java.util.Objects;

/**
 * 生成影响预览的请求体（G4-P06），对应契约 {@code ImpactPreviewRequest}。
 *
 * <p>{@code expectedVersion} 是 {@code Version} 类型——<b>十进制字符串</b>而不是数字：
 * 金额以外的版本号在 JS 里也会丢精度（超过 2^53），而且字符串形式能明确区分
 * "没传"与"传了 0"。这里在构造期就校验格式，避免把 {@code "1.0"} 之类
 * 悄悄 {@code parseLong} 掉一半。
 *
 * <p>本接口是 {@code POST} 但<b>按只读语义处理</b>：不要求幂等键、不产生 operationId。
 */
public record ImpactPreviewRequest(String expectedVersion, ResourceChangeView change) {

    public ImpactPreviewRequest {
        Objects.requireNonNull(expectedVersion, "expectedVersion 不能为空");
        Objects.requireNonNull(change, "change 不能为空");
        parseVersion(expectedVersion);
    }

    /** 解析成数值版本，供服务比对。 */
    public long expectedVersionAsLong() {
        return parseVersion(expectedVersion);
    }

    private static long parseVersion(String value) {
        if (!value.matches("[1-9][0-9]{0,17}")) {
            throw new IllegalArgumentException("expectedVersion 必须是正整数的十进制字符串：" + value);
        }
        long parsed = Long.parseLong(value);
        if (parsed <= 0) {
            throw new IllegalArgumentException("expectedVersion 必须大于 0");
        }
        return parsed;
    }
}
