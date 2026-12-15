package cn.edu.campus.reservation.g4.api;

/**
 * 台账命令被拒绝时的原因码。
 *
 * <p>这些码是<b>持久化事实</b>的一部分：拒绝结果要能原样重放，即使后来冲突已解除，
 * 同 {@code operationId} 仍必须返回当初的结论（技术 §7.2）。
 * 因此码值一旦发布就不可随意改名——它会被写进 {@code claim_operation_result}。
 */
public enum ClaimRejectionCode {

    /**
     * 与同一房间内生效的整室占用/维修冲突。
     *
     * <p>确定性业务拒绝：写 REJECTED 墓碑后正常提交，映射 409。
     */
    RESOURCE_CONFLICT(409),

    /**
     * 来源资格已被撤销（例如申请人失去申请权限）。
     *
     * <p>确定性业务拒绝：写墓碑，映射 409。
     */
    QUALIFICATION_REVOKED(409),

    /**
     * 审批/操作已过截止时刻。
     *
     * <p>这是"已裁决"的结果，不是技术失败：写墓碑，映射 422。
     */
    DEADLINE_PASSED(422),

    /**
     * 命令携带的来源版本低于已处理版本。
     *
     * <p>不是业务裁决，<b>不写墓碑</b>：旧命令不应产生新的台账事实，
     * 否则重复投递会污染追溯。映射 409。
     */
    STALE_SOURCE_VERSION(409),

    /**
     * 来源已有终态记录（RELEASED / INVALIDATED / REJECTED / EXPIRED），晚到的 ACTIVE 不得复活。
     *
     * <p>墓碑保护：不新增记录、不改原记录，直接拒绝并映射 409。
     */
    SOURCE_TERMINAL(409),

    /**
     * 同一 {@code operationId} 携带了不同正文。
     *
     * <p>幂等冲突：不写任何业务事实，映射 409。
     */
    IDEMPOTENCY_CONFLICT(409),

    /**
     * 命令指向的来源在台账中不存在（例如释放一个从未建立的占用）。
     *
     * <p>不写墓碑：没有可保护的既有事实。映射 404。
     */
    SOURCE_NOT_FOUND(404);

    private final int httpStatus;

    ClaimRejectionCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    /** 该拒绝映射的 HTTP 状态码。由契约固定，不在业务层随意决定。 */
    public int httpStatus() {
        return httpStatus;
    }

    /** 是否需要写 REJECTED 墓碑。仅"确定性业务拒绝"需要，技术性拒绝不得污染台账。 */
    public boolean recordsTombstone() {
        return this == RESOURCE_CONFLICT || this == QUALIFICATION_REVOKED;
    }
}
