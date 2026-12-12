package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.ClaimOutcome;
import cn.edu.campus.reservation.g4.api.ClaimRejectionCode;
import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.Interval;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.service.ClaimPolicy;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SourceCursorRow;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * G4-L02 的写路径：M2（整室批准）与 M3（维修）写台账的唯一入口。
 *
 * <p><b>本批范围</b>：只实现 {@code WHOLE} / {@code REPAIR} 两类来源的建立、释放与拒绝落痕。
 * 个人预约（{@code PERSONAL}）与管理端主数据变更尚未接入——它们各自有不同的锁序
 * （个人创建要先取用户锁），不能与这条路径混在一个命令联合里草率实现。
 *
 * <p><b>执行的固定顺序</b>（技术 §7.1—§7.3）：
 * <ol>
 *   <li>幂等重放：先按 {@code operationId} 查持久裁决，命中即返回，<b>不再取锁</b>；</li>
 *   <li>取房间行锁：{@code SELECT ... FOR UPDATE}，本路径唯一的锁；</li>
 *   <li>旧版本拒绝：来源版本不高于已处理版本时直接拒绝，不写墓碑；</li>
 *   <li>终态保护：已有终态记录的来源不得复活；</li>
 *   <li>冲突裁决：整室批准与生效的整室占用/维修重叠即拒绝；维修允许建立并失效重叠的整室批准；</li>
 *   <li>写台账 + 历史 + 游标 + 裁决结果，一次提交。</li>
 * </ol>
 *
 * <p><b>为什么先查重放再取锁</b>：重放请求不应排队等锁，也不应影响正在进行的写事务。
 * 顺序反过来会让一次网络重试把并发度拖垮。
 *
 * <p><b>未做（明确记录）</b>：受影响个人预约的系统取消由 G1 负责，本批未接，
 * 因此 E02 的 {@code affectedPersonalCount} 恒为 0；E01 目前只由维修失效整室批准触发，
 * 管理员停用（ADMIN）导致失效的事件待主数据批次补。
 */
@Service
@Profile("!shell")
public class SourceClaimCoordinator {

    /** 无结束时间（未释放的维修）在内存裁决中的上界；不会写库，只用于区间比较。 */
    private static final Instant OPEN_ENDED = Instant.MAX;

    private final ResourceWriteRepository repository;
    private final TransactionJournal journal;
    private final G4EventFactory events;
    private final ClaimPolicy policy = new ClaimPolicy();

    public SourceClaimCoordinator(ResourceWriteRepository repository,
                                  TransactionJournal journal,
                                  G4EventFactory events) {
        this.repository = Objects.requireNonNull(repository, "repository 不能为空");
        this.journal = Objects.requireNonNull(journal, "journal 不能为空");
        this.events = Objects.requireNonNull(events, "events 不能为空");
    }

    /**
     * 执行一条来源占用命令。
     *
     * <p>{@code @Transactional}：房间锁必须在事务内持有到提交，否则语句结束即释放，
     * 并发保护形同虚设。
     *
     * @throws RoomNotFoundException 房间不存在（映射 404）
     */
    @Transactional
    public ClaimOutcome execute(SourceClaimCommand command) {
        Objects.requireNonNull(command, "command 不能为空");

        Optional<OperationResultRow> stored = repository.findOperationResult(command.operationId());
        if (stored.isPresent()) {
            return replay(stored.get(), command);
        }

        Optional<RoomRow> room = repository.lockRoom(command.roomId());
        if (room.isEmpty()) {
            throw new RoomNotFoundException(command.roomId());
        }

        Optional<SourceCursorRow> cursor = repository.findCursor(command.sourceType(), command.sourceId());
        if (cursor.isPresent() && command.sourceVersion() <= cursor.get().maxVersion()) {
            // 旧命令：不写墓碑。重复投递不得产生新的台账事实。
            return new ClaimOutcome.Declined(ClaimRejectionCode.STALE_SOURCE_VERSION,
                    "来源版本 " + command.sourceVersion() + " 不高于已处理版本 "
                            + cursor.get().maxVersion(), false);
        }

        return switch (command) {
            case SourceClaimCommand.Create create -> create(create);
            case SourceClaimCommand.Release release -> release(release);
        };
    }

    // ------------------------------------------------------------------
    // 建立
    // ------------------------------------------------------------------

    private ClaimOutcome create(SourceClaimCommand.Create command) {
        Optional<ClaimRecord> existing = repository.findClaim(command.sourceType(), command.sourceId());
        if (existing.isPresent()) {
            ClaimRecord claim = existing.get();
            if (claim.state().active()) {
                // 同来源已生效：视为已应用，不再写第二条
                return new ClaimOutcome.Applied(claim.id(), claim.version(), claim.state(),
                        claim.sourceVersion(), true);
            }
            return new ClaimOutcome.Declined(ClaimRejectionCode.SOURCE_TERMINAL,
                    "来源已有终态记录（" + claim.state() + "），晚到的建立不得复活", false);
        }

        // 无结束时间的维修：查询不设上界，裁决用 OPEN_ENDED 表达"往后一直封锁"
        Instant queryEnd = command.endAt();
        List<ClaimRecord> activeWhole = repository.findActiveWholeClaims(
                command.roomId(), command.startAt(), queryEnd);

        List<ClaimPolicy.ExistingWholeClaim> existingForPolicy = activeWhole.stream()
                .map(row -> new ClaimPolicy.ExistingWholeClaim(
                        row.id(), row.sourceType(), ledgerInterval(row)))
                .toList();

        ClaimPolicy.Decision decision = policy.decideCreate(
                command.sourceType(), new Interval(command.startAt(),
                        command.endAt() == null ? OPEN_ENDED : command.endAt()), existingForPolicy);

        if (!decision.allowed()) {
            return declineWithTombstone(command, ClaimRejectionCode.RESOURCE_CONFLICT,
                    "该时段已被整室占用或维修封锁");
        }

        UUID claimId = UUID.randomUUID();
        ClaimRecord record = new ClaimRecord(
                claimId, 1L, command.roomId(), null, command.sourceType(), command.sourceId(),
                command.startAt(), command.endAt(), ClaimState.ACTIVE,
                command.now(), null, command.reason(), null,
                command.sourceVersion(), command.operationId());
        repository.insertClaim(record);
        repository.insertHistory(claimId, UUID.randomUUID(), ClaimState.ACTIVE,
                command.now(), command.now(), command.reason(), command.operationId(),
                command.sourceVersion());

        // 维修优先：与之重叠的整室批准失效（系统取消）。
        // 注意：受影响个人预约的系统取消由 G1 负责，本批未接；E01 事件也未发（见类注释）。
        for (UUID targetId : decision.wholeClaimsToInvalidate()) {
            ClaimRecord target = activeWhole.stream()
                    .filter(row -> row.id().equals(targetId))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("待失效记录不在本次查询结果中：" + targetId));
            int affected = repository.invalidateClaim(targetId, target.version());
            if (affected != 1) {
                throw new IllegalStateException(
                        "整室批准失效时版本已变（claim=" + targetId + "），应回滚重试");
            }
            repository.insertHistory(targetId, UUID.randomUUID(), ClaimState.INVALIDATED,
                    command.now(), command.now(), "维修占用导致整室批准失效", command.operationId(),
                    command.sourceVersion());
        }

        repository.upsertCursor(command.sourceType(), command.sourceId(), command.roomId(),
                command.sourceVersion());
        repository.insertOperationResult(appliedResult(command, ClaimState.ACTIVE, 1L));

        journal.recordOperation(new TransactionJournal.OperationRecord(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.actorId(), command.requestDigest(), command.now(),
                "SUCCEEDED", "APPLIED", 1L, ClaimState.ACTIVE, null, claimId));

        // 事件在业务事务内入队：数据改了但通知没入队，会造成两份事实不一致
        for (UUID invalidatedId : decision.wholeClaimsToInvalidate()) {
            ClaimRecord target = activeWhole.stream()
                    .filter(row -> row.id().equals(invalidatedId))
                    .findFirst()
                    .orElseThrow();
            long ledgerVersion = target.version() + 1;
            G4EventFactory.BuiltEvent built = events.claimInvalidated(command, target, ledgerVersion);
            journal.enqueue(new TransactionJournal.OutboxDraft(
                    built.eventId(), G4EventFactory.CLAIM_INVALIDATED, "WHOLE", target.sourceId(),
                    ledgerVersion, command.roomId(), command.now(), command.actorId(),
                    actorKind(command.actorId()), command.operationId(), command.operationId(),
                    built.payload()));
        }
        if (command.sourceType() == SourceType.REPAIR) {
            G4EventFactory.BuiltEvent impact = events.maintenanceImpactApplied(
                    command, decision.wholeClaimsToInvalidate().size(), 0);
            journal.enqueue(new TransactionJournal.OutboxDraft(
                    impact.eventId(), G4EventFactory.MAINTENANCE_IMPACT_APPLIED, "REPAIR",
                    command.sourceId(), 1L, command.roomId(), command.now(), command.actorId(),
                    actorKind(command.actorId()), command.operationId(), command.operationId(),
                    impact.payload()));
        }

        return new ClaimOutcome.Applied(claimId, 1L, ClaimState.ACTIVE, command.sourceVersion(), false);
    }

    // ------------------------------------------------------------------
    // 释放
    // ------------------------------------------------------------------

    private ClaimOutcome release(SourceClaimCommand.Release command) {
        Optional<ClaimRecord> existing = repository.findClaim(command.sourceType(), command.sourceId());
        if (existing.isEmpty()) {
            return new ClaimOutcome.Declined(ClaimRejectionCode.SOURCE_NOT_FOUND,
                    "来源没有对应的台账记录，无法释放", false);
        }
        ClaimRecord claim = existing.get();
        if (!claim.state().active()) {
            // 已是终态：释放是幂等的，返回当前状态
            return new ClaimOutcome.Applied(claim.id(), claim.version(), claim.state(),
                    claim.sourceVersion(), true);
        }

        int affected = repository.releaseClaim(claim.id(), claim.version(), command.now(), command.reason());
        if (affected != 1) {
            throw new IllegalStateException(
                    "释放时版本已变（claim=" + claim.id() + "），应回滚重试");
        }
        repository.insertHistory(claim.id(), UUID.randomUUID(), ClaimState.RELEASED,
                command.now(), command.now(), command.reason(), command.operationId(),
                command.sourceVersion());
        repository.upsertCursor(command.sourceType(), command.sourceId(), command.roomId(),
                command.sourceVersion());
        repository.insertOperationResult(appliedResult(command, ClaimState.RELEASED, claim.version() + 1));

        journal.recordOperation(new TransactionJournal.OperationRecord(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.actorId(), command.requestDigest(), command.now(),
                "SUCCEEDED", "APPLIED", claim.version() + 1, ClaimState.RELEASED, null, claim.id()));

        return new ClaimOutcome.Applied(claim.id(), claim.version() + 1, ClaimState.RELEASED,
                command.sourceVersion(), false);
    }

    // ------------------------------------------------------------------
    // 重放与拒绝
    // ------------------------------------------------------------------

    private ClaimOutcome replay(OperationResultRow stored, SourceClaimCommand command) {
        if (!stored.requestDigest().equals(command.requestDigest())) {
            return new ClaimOutcome.Declined(ClaimRejectionCode.IDEMPOTENCY_CONFLICT,
                    "同一 operationId 的请求正文不一致", false);
        }
        if ("APPLIED".equals(stored.outcome())) {
            ClaimRecord claim = repository.findClaim(stored.sourceType(), stored.sourceId())
                    .orElseThrow(() -> new IllegalStateException(
                            "裁决为 APPLIED 但台账记录缺失：" + stored.sourceId()));
            return new ClaimOutcome.Applied(claim.id(), claim.version(), claim.state(),
                    claim.sourceVersion(), true);
        }
        ClaimRejectionCode code = stored.rejectionCode() == null
                ? ClaimRejectionCode.DEADLINE_PASSED
                : ClaimRejectionCode.valueOf(stored.rejectionCode());
        // 拒绝说明从墓碑取，避免重放时凭空编造一段新文案
        String message = repository.findClaim(stored.sourceType(), stored.sourceId())
                .map(ClaimRecord::reason)
                .orElse("命令已被拒绝");
        return new ClaimOutcome.Declined(code, message, true);
    }

    /**
     * 确定性业务拒绝：写 REJECTED 墓碑 + 历史 + 游标 + 裁决结果，然后正常提交。
     *
     * <p>不抛异常——抛异常会回滚，墓碑也就没了，而"已裁决的拒绝"本身是必须保留的事实。
     */
    private ClaimOutcome declineWithTombstone(
            SourceClaimCommand.Create command, ClaimRejectionCode code, String message) {

        UUID claimId = UUID.randomUUID();
        ClaimRecord tombstone = new ClaimRecord(
                claimId, 1L, command.roomId(), null, command.sourceType(), command.sourceId(),
                command.startAt(), command.endAt(), ClaimState.REJECTED,
                command.now(), null, message, null,
                command.sourceVersion(), command.operationId());
        repository.insertClaim(tombstone);
        repository.insertHistory(claimId, UUID.randomUUID(), ClaimState.REJECTED,
                command.now(), command.now(), message, command.operationId(), command.sourceVersion());
        repository.upsertCursor(command.sourceType(), command.sourceId(), command.roomId(),
                command.sourceVersion());
        repository.insertOperationResult(new OperationResultRow(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.requestDigest(), "DECLINED", ClaimState.REJECTED, 1L,
                command.now(), code.httpStatus(), code.name(),
                rejectionBody(code, command.operationId())));

        journal.recordOperation(new TransactionJournal.OperationRecord(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.actorId(), command.requestDigest(), command.now(),
                "SUCCEEDED", "REJECTED", 1L, ClaimState.REJECTED, code.name(), claimId));

        return new ClaimOutcome.Declined(code, message, false);
    }

    private OperationResultRow appliedResult(SourceClaimCommand command, ClaimState state, long ledgerVersion) {
        return new OperationResultRow(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.requestDigest(), "APPLIED", state, ledgerVersion,
                command.now(), null, null, null);
    }

    /** 只放码与 operationId，不放自由文本——避免转义问题，也避免把内部措辞固化进契约。 */
    private static String rejectionBody(ClaimRejectionCode code, UUID operationId) {
        return "{\"code\":\"" + code.name() + "\",\"operationId\":\"" + operationId + "\"}";
    }

    /** 台账记录 → 裁决用区间；未释放的维修按 OPEN_ENDED 收口。 */
    private static Interval ledgerInterval(ClaimRecord claim) {
        Instant end = claim.endAt() == null ? OPEN_ENDED : claim.endAt();
        return new Interval(claim.startAt(), end);
    }

    /** 有操作者即用户，否则按系统任务记录——审计里这两类责任不同。 */
    private static String actorKind(UUID actorId) {
        return actorId == null ? "SYSTEM" : "USER";
    }

    /** 供上层拼装错误响应；调用方通常是 HTTP 层。 */
    public static int httpStatusOf(ClaimRejectionCode code) {
        return code.httpStatus();
    }

    /** 明确暴露来源类型限制，避免调用方把 PERSONAL 传进来后才发现。 */
    public boolean supports(SourceType sourceType) {
        return sourceType == SourceType.WHOLE || sourceType == SourceType.REPAIR;
    }
}
