package cn.edu.campus.reservation.g4.application;

import java.util.UUID;

/**
 * 台账条目不存在，或其所属房间不在当前主体的可管理范围内。
 *
 * <p>两种情况共用 404：区分它们等于提供一套"探测台账 ID 是否存在"的接口。
 */
public class ClaimNotFoundException extends RuntimeException {

    private final UUID claimId;

    public ClaimNotFoundException(UUID claimId) {
        super("台账条目不可用：claimId=" + claimId);
        this.claimId = claimId;
    }

    public UUID claimId() {
        return claimId;
    }
}
