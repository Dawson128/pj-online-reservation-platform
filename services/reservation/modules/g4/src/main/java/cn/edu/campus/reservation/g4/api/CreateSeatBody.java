package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.SocketType;

/**
 * G4-P09 的 HTTP 请求体。
 *
 * <p>与领域侧 {@link CreateSeatRequest} 分开，是因为两者的 {@code expectedVersion} 类型不同：
 * 契约 {@code Version} 是十进制<b>字符串</b>（可超过 2^53，且要能区分"没传"与"传了 0"），
 * 而领域方法直接吃 {@code long}。若让 HTTP 直接反序列化到 {@code CreateSeatRequest}，
 * 数字 {@code 1} 与字符串 {@code "1"} 都能进来、{@code 1.5} 还可能被静默截断——
 * 校验必须发生在解析之前。
 *
 * <p>字段名与契约 {@code CreateSeatRequest} 一致；{@code additionalProperties:false}
 * 在控制器边界由 Jackson 默认忽略未知字段，不额外报错（与其他 G4 请求体同一口径）。
 */
public record CreateSeatBody(String code, SocketType socketType, String expectedVersion) {

    /** 解析并交给领域层；格式非法抛 {@link IllegalArgumentException}（入口映射 400）。 */
    public CreateSeatRequest toRequest() {
        if (socketType == null) {
            throw new IllegalArgumentException("socketType 不能为空");
        }
        if (expectedVersion == null || !expectedVersion.matches("[1-9][0-9]{0,17}")) {
            throw new IllegalArgumentException("expectedVersion 必须是正整数的十进制字符串");
        }
        long version = Long.parseLong(expectedVersion);
        return new CreateSeatRequest(code, socketType, version);
    }
}
