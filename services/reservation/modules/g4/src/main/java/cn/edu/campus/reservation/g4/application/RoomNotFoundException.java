package cn.edu.campus.reservation.g4.application;

import java.util.UUID;

/**
 * 房间不存在。
 *
 * <p>单独成类而不是复用 {@link IllegalStateException}：入口需要把它映射成 404，
 * 而"状态异常"映射 500。混用会让一个数据问题表现成服务器故障。
 */
public class RoomNotFoundException extends RuntimeException {

    private final UUID roomId;

    public RoomNotFoundException(UUID roomId) {
        super("房间不存在：" + roomId);
        this.roomId = roomId;
    }

    public UUID roomId() {
        return roomId;
    }
}
