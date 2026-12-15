package cn.edu.campus.reservation.g4.application;

import java.util.UUID;

/**
 * 座位不存在，或其所属房间不在当前主体的可管理范围内。
 *
 * <p>两种情况共用同一个异常与 <b>404</b>：若"越权"返回 403、"不存在"返回 404，
 * 就成了一套"探测哪些座位 ID 存在"的接口。
 */
public class SeatNotFoundException extends RuntimeException {

    private final UUID seatId;

    public SeatNotFoundException(UUID seatId) {
        super("座位不可用：seatId=" + seatId);
        this.seatId = seatId;
    }

    public UUID seatId() {
        return seatId;
    }
}
