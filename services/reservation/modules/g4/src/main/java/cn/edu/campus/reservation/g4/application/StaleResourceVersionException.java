package cn.edu.campus.reservation.g4.application;

import java.util.UUID;

/** 乐观并发版本不符；入口映射 409 CONFLICT_WITH_VERSION。 */
public class StaleResourceVersionException extends RuntimeException {

    private final UUID roomId;
    private final long expectedVersion;

    public StaleResourceVersionException(UUID roomId, long expectedVersion) {
        super("房间版本已变化：roomId=" + roomId + " expectedVersion=" + expectedVersion);
        this.roomId = roomId;
        this.expectedVersion = expectedVersion;
    }

    public UUID roomId() {
        return roomId;
    }

    public long expectedVersion() {
        return expectedVersion;
    }
}
