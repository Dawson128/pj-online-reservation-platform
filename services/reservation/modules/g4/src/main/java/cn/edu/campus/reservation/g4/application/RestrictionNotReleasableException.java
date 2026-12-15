package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.domain.model.SourceType;

import java.util.UUID;

/**
 * 试图解除一个不是管理员自己建立的限制。
 *
 * <p>映射 <b>403</b>（契约 G4-P13「其他来源返回 403」）。
 *
 * <p>为什么这里必须 403 而不是 404：台账条目对操作者是可见的（他在追溯页看得到），
 * 假装"不存在"反而会让管理员以为数据丢了。差别在于"你看到了但不能动"，
 * 这与"房间/座位是否可管理"那类越权不同——那类用 404 是为了不泄露存在性。
 */
public class RestrictionNotReleasableException extends RuntimeException {

    private final UUID claimId;
    private final SourceType sourceType;

    public RestrictionNotReleasableException(UUID claimId, SourceType sourceType) {
        super("只能解除管理员停用：claimId=" + claimId + " sourceType=" + sourceType);
        this.claimId = claimId;
        this.sourceType = sourceType;
    }

    public UUID claimId() {
        return claimId;
    }

    public SourceType sourceType() {
        return sourceType;
    }
}
