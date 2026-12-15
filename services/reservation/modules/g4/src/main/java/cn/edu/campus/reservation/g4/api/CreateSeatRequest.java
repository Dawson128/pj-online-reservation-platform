package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.SocketType;

import java.util.Objects;

/**
 * 新建座位的请求（G4-P09 / G4-L10）。
 *
 * <p>{@code expectedVersion} 是<b>房间</b>的版本，不是座位的版本——新增座位会改变房间的
 * 可用座位集合，属于房内变更，必须让房间版本递增。带它是为了防止"两个人同时给同一间
 * 教室加座位"时互相覆盖。
 */
public record CreateSeatRequest(String code, SocketType socketType, long expectedVersion) {

    public CreateSeatRequest {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code 不能为空");
        }
        code = code.trim();
        if (code.length() > 40) {
            throw new IllegalArgumentException("code 长度不得超过 40");
        }
        Objects.requireNonNull(socketType, "socketType 不能为空");
        if (expectedVersion <= 0) {
            throw new IllegalArgumentException("expectedVersion 必须大于 0");
        }
    }
}
