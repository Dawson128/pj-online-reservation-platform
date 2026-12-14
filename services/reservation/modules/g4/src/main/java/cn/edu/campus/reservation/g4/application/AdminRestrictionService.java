package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.ChangeDigest;
import cn.edu.campus.reservation.g4.api.ResourceChangeView;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 解除管理员停用（G4-P13）。
 *
 * <h2>为什么不走协调器</h2>
 * 协调器（G4-L02）的存在目的是"统一锁序"，而本操作<b>不增加任何占用</b>：
 * 它只把一条 ADMIN 记录从 ACTIVE 改成 RELEASED。减少占用不会与任何建立操作冲突，
 * 用"版本条件更新"就足够——返回 0 行即表示并发改动，交给上层报 409。
 * 为它套一层房间锁，反而会让"维修释放"和"管理员停用"互相排队。
 *
 * <h2>三种结果</h2>
 * <ul>
 *   <li>{@code 403}：来源不是 ADMIN。维修与整室占用的限制不能从这里解除，
 *       否则管理员可以用一个按钮绕过维修流程；</li>
 *   <li>{@code 409}：版本不符（并发改动）；</li>
 *   <li>{@code 200}：已终态时<b>返回当前状态而不是报错</b>。管理员双击、
 *       或网络重试都会走到这里，报错等于把一个成功的操作变成一次故障。</li>
 * </ul>
 *
 * <h2>关于幂等</h2>
 * 终态保留天然幂等；公网入口另由 {@link IdempotentWriteExecutor} 原子保存并重放原键响应。
 */
@Service
@Profile("!shell")
public class AdminRestrictionService {

    private static final String ROOM_MANAGE = "room:manage";

    private final ResourceWriteRepository writes;
    private final ResourceQueryRepository queries;
    private final TransactionJournal journal;
    private final Clock clock;

    public AdminRestrictionService(ResourceWriteRepository writes,
                                   ResourceQueryRepository queries,
                                   TransactionJournal journal,
                                   Clock clock) {
        this.writes = Objects.requireNonNull(writes, "writes 不能为空");
        this.queries = Objects.requireNonNull(queries, "queries 不能为空");
        this.journal = Objects.requireNonNull(journal, "journal 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 释放一条 ADMIN 限制。
     *
     * @param expectedVersion 客户端看到的台账版本；与服务端不一致即 409
     * @throws ClaimNotFoundException            不存在，或房间不在可管理范围（404）
     * @throws RestrictionNotReleasableException 来源不是 ADMIN（403）
     * @throws StaleResourceVersionException     版本不符（409）
     */
    @Transactional
    public TracedClaim release(CampusPrincipal principal, UUID claimId, long expectedVersion, String reason) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(claimId, "claimId 不能为空");
        Objects.requireNonNull(reason, "reason 不能为空");

        Instant now = clock.instant();
        ResourceScope scope = RoomReadScope.resolve(principal, ROOM_MANAGE);

        ClaimRecord claim = writes.findClaimById(claimId)
                .orElseThrow(() -> new ClaimNotFoundException(claimId));

        // 房间范围决定"能不能看到并动这条记录"；越权与不存在同样返回 404
        RoomRow room = queries.findRoom(claim.roomId())
                .filter(row -> RoomReadScope.covers(scope, row.id(), row.schoolWide(), row.departmentId()))
                .orElseThrow(() -> new ClaimNotFoundException(claimId));

        if (claim.sourceType() != SourceType.ADMIN) {
            throw new RestrictionNotReleasableException(claimId, claim.sourceType());
        }

        // 已终态：幂等返回当前，不追加历史、不写操作记录
        if (claim.state() != ClaimState.ACTIVE) {
            return reload(claimId);
        }

        if (claim.version() != expectedVersion) {
            throw new StaleResourceVersionException(room.id(), expectedVersion);
        }

        int updated = writes.releaseClaim(claimId, expectedVersion, now, reason);
        if (updated == 0) {
            // 版本条件没命中：读与写之间被别人改了
            throw new StaleResourceVersionException(room.id(), expectedVersion);
        }

        UUID operationId = UUID.randomUUID();
        writes.insertHistory(claimId, UUID.randomUUID(), ClaimState.RELEASED, now, now,
                reason, operationId, claim.sourceVersion());

        // 写操作记录，让异常中心能查到"谁在什么时候解除了哪条限制"
        journal.recordOperation(new TransactionJournal.OperationRecord(
                operationId, SourceType.ADMIN, claim.sourceId(), claim.roomId(), principal.userId(),
                digest(claimId, expectedVersion, reason), now,
                "SUCCEEDED", "APPLIED", claim.version() + 1, ClaimState.RELEASED, null, claimId));

        return reload(claimId);
    }

    /** Replays must still pass current object and source authorization, without checking a stale expectedVersion. */
    public void authorizeRelease(CampusPrincipal principal, UUID claimId) {
        ResourceScope scope = RoomReadScope.resolve(principal, ROOM_MANAGE);
        ClaimRecord claim = writes.findClaimById(claimId)
                .orElseThrow(() -> new ClaimNotFoundException(claimId));
        queries.findRoom(claim.roomId())
                .filter(row -> RoomReadScope.covers(scope, row.id(), row.schoolWide(), row.departmentId()))
                .orElseThrow(() -> new ClaimNotFoundException(claimId));
        if (claim.sourceType() != SourceType.ADMIN) {
            throw new RestrictionNotReleasableException(claimId, claim.sourceType());
        }
    }

    private TracedClaim reload(UUID claimId) {
        return ClaimAssembler.one(queries, queries.findClaimDetail(claimId)
                .orElseThrow(() -> new ClaimNotFoundException(claimId)));
    }

    /**
     * 请求正文的规范摘要。
     *
     * <p>与影响预览用同一套摘要规则（{@link ChangeDigest}），好处是操作记录里的
     * {@code request_digest} 一眼能看出"是不是同一份请求"。值要转义：
     * 理由里出现分隔符时，`a=b;c` 与另一份正文能拼出同一串。
     */
    private static String digest(UUID claimId, long expectedVersion, String reason) {
        return ChangeDigest.ofCanonical("RELEASE|claimId=" + claimId
                + "|expectedVersion=" + expectedVersion
                + "|reason=" + ResourceChangeView.escape(reason));
    }
}
