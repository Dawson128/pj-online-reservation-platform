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
 * <p>只受理 {@code WHOLE} / {@code REPAIR} 两类来源命令。涉及本室个人预约的到期结算
 * 和维修取消由 G1 在同一事务处理，G4 同步台账。
 *
 * <p><b>执行的固定顺序</b>（技术 §7.1—§7.3）：
 * <ol>
 *   <li>幂等重放：先按 {@code operationId} 查持久裁决，命中即返回，<b>不再取锁</b>；</li>
 *   <li>取房间行锁：{@code SELECT ... FOR UPDATE}，之后才可按预约 ID 顺序锁定本室记录，禁止再取用户锁；</li>
 *   <li>旧版本拒绝：来源版本不高于已处理版本时直接拒绝，不写墓碑；</li>
 *   <li>终态保护：已有终态记录的来源不得复活；</li>
 *   <li>整室批准先结算本室到期预约，再读取有效来源，业务拒绝仍保留结算事实；</li>
 *   <li>冲突裁决：整室批准与生效的整室占用/维修重叠即拒绝；维修允许建立并失效重叠的整室批准；</li>
 *   <li>写台账 + 历史 + 游标 + 裁决结果，一次提交。</li>
 * </ol>
 *
 * <p><b>为什么先查重放再取锁</b>：重放请求不应排队等锁，也不应影响正在进行的写事务。
 * 顺序反过来会让一次网络重试把并发度拖垮。
 *
 * 维修在同一房间事务内结算个人预约并记录受影响数量。
 */
@Service
@Profile("!shell")
public class SourceClaimCoordinator {

    /** 无结束时间（未释放的维修）在内存裁决中的上界；不会写库，只用于区间比较。 */
    private static final Instant OPEN_ENDED = Instant.MAX;

    private final ResourceWriteRepository repository;
    private final TransactionJournal journal;
    private final G4EventFactory events;
    @org.springframework.beans.factory.annotation.Autowired
    private MaintenanceLink maintenance;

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
        return execute(command,null,null);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ClaimOutcome executeLocked(SourceClaimCommand command,
            cn.edu.campus.reservation.g1.api.ReservationTypes.TxContext context) {
        if (!command.roomId().equals(context.roomId())) throw new IllegalArgumentException("房间上下文不一致");
        return execute(command,context.lockedAt(),context.traceId());
    }

    private ClaimOutcome execute(SourceClaimCommand command,Instant lockedAt,UUID traceId) {
        return execute(command,lockedAt,traceId,null,null);
    }

    /** WHOLE's final decision time is taken after settling/checking conflicts, while the room is locked. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ClaimOutcome executeWholeLocked(SourceClaimCommand.Create command,
            cn.edu.campus.reservation.g1.api.ReservationTypes.TxContext context,Instant deadline,Instant eligibilityUntil) {
        if(command.sourceType()!=SourceType.WHOLE||!command.roomId().equals(context.roomId()))throw new IllegalArgumentException("整室上下文不一致");
        return execute(command,context.lockedAt(),context.traceId(),deadline,eligibilityUntil);
    }

    private ClaimOutcome execute(SourceClaimCommand command,Instant lockedAt,UUID traceId,Instant deadline,Instant eligibilityUntil) {
        Objects.requireNonNull(command, "command 不能为空");

        Optional<OperationResultRow> stored = repository.findOperationResult(command.operationId());
        if (stored.isPresent()) {
            return replay(stored.get(), command);
        }

        Optional<RoomRow> room = repository.lockRoom(command.roomId());
        if (room.isEmpty()) {
            throw new RoomNotFoundException(command.roomId());
        }

        stored = repository.findOperationResult(command.operationId());
        if (stored.isPresent()) return replay(stored.get(), command);
        Optional<SourceCursorRow> cursor = repository.findCursor(command.sourceType(), command.sourceId());
        if (cursor.isPresent() && command.sourceVersion() <= cursor.get().maxVersion()) {
            // 旧命令：不写墓碑。重复投递不得产生新的台账事实。
            return new ClaimOutcome.Declined(ClaimRejectionCode.STALE_SOURCE_VERSION,
                    "来源版本 " + command.sourceVersion() + " 不高于已处理版本 "
                            + cursor.get().maxVersion(), false);
        }

        return switch (command) {
            case SourceClaimCommand.Create c -> {
                if (c.sourceType()!=SourceType.REPAIR || maintenance==null) yield create(c, room.get(),deadline,eligibilityUntil);
                // HTTP already owns the room lock. Direct calls must discard pre-lock timestamps.
                Instant effective=lockedAt==null?maintenance.lockedTime():lockedAt;
                yield create(new SourceClaimCommand.Create(c.sourceType(),c.sourceId(),c.roomId(),c.operationId(),
                        c.requestDigest(),c.sourceVersion(),c.actorId(),effective,effective,c.endAt(),c.reason(),
                        traceId == null ? c.traceId() : traceId), room.get());
            }
            case SourceClaimCommand.Release release -> release(release);
        };
    }

    // ------------------------------------------------------------------
    // 建立
    // ------------------------------------------------------------------

    private ClaimOutcome create(SourceClaimCommand.Create command, RoomRow room) {
        return create(command,room,null,null);
    }
    private ClaimOutcome create(SourceClaimCommand.Create command, RoomRow room,Instant deadline,Instant eligibilityUntil) {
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

        if (command.sourceType() == SourceType.WHOLE && maintenance != null) {
            maintenance.settleBeforeWhole(room, command.operationId());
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

        boolean personalBlocked=command.sourceType()==SourceType.WHOLE&&maintenance!=null&&maintenance.blocked(command);
        if(deadline!=null){
            Instant decisionAt=maintenance.lockedTime();
            command=new SourceClaimCommand.Create(command.sourceType(),command.sourceId(),command.roomId(),command.operationId(),command.requestDigest(),
                command.sourceVersion(),command.actorId(),decisionAt,command.startAt(),command.endAt(),command.reason(),command.traceId());
            if(!decisionAt.isBefore(deadline))return declineWithTombstone(command,ClaimRejectionCode.DEADLINE_PASSED,"最终裁决时已到达审批截止时刻");
            if(eligibilityUntil==null||!decisionAt.isBefore(eligibilityUntil))throw new cn.edu.campus.reservation.g1.api.ReservationException(503,"DEPENDENCY_UNAVAILABLE");
        }

        if (!decision.allowed() || personalBlocked) {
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
        ClaimAudits.append(repository,journal,events,record,null,ClaimState.ACTIVE,command.now(),command.now(),
                command.reason(),command.operationId(),command.sourceVersion(),command.actorId(),command.traceId(),"G4-I04");

        // 维修优先：与之重叠的整室批准失效（系统取消）。
        int personalCount = command.sourceType() == SourceType.REPAIR && maintenance != null
                ? maintenance.repair(command) : 0;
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
            ClaimAudits.append(repository,journal,events,target,ClaimState.ACTIVE,ClaimState.INVALIDATED,
                    command.now(),command.now(), "维修占用导致整室批准失效", command.operationId(),
                    target.sourceVersion(),command.actorId(),command.traceId(),"G4-I04");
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
                    actorKind(command.actorId()), command.traceId(), command.operationId(),
                    built.payload()));
        }
        if (command.sourceType() == SourceType.REPAIR) {
            G4EventFactory.BuiltEvent impact = events.maintenanceImpactApplied(
                    command, decision.wholeClaimsToInvalidate().size(), personalCount);
            journal.enqueue(new TransactionJournal.OutboxDraft(
                    impact.eventId(), G4EventFactory.MAINTENANCE_IMPACT_APPLIED, "REPAIR",
                    command.sourceId(), 1L, command.roomId(), command.now(), command.actorId(),
                    actorKind(command.actorId()), command.traceId(), command.operationId(),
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
        ClaimAudits.append(repository,journal,events,claim,ClaimState.ACTIVE,ClaimState.RELEASED,
                command.now(),command.now(),command.reason(),command.operationId(),command.sourceVersion(),
                command.actorId(),command.traceId(),"G4-I04");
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
        ClaimState terminal=code==ClaimRejectionCode.DEADLINE_PASSED?ClaimState.EXPIRED:ClaimState.REJECTED;
        ClaimRecord tombstone = new ClaimRecord(
                claimId, 1L, command.roomId(), null, command.sourceType(), command.sourceId(),
                command.startAt(), command.endAt(), terminal,
                command.now(), null, message, null,
                command.sourceVersion(), command.operationId());
        repository.insertClaim(tombstone);
        ClaimAudits.append(repository,journal,events,tombstone,null,terminal,
                command.now(),command.now(),message,command.operationId(),command.sourceVersion(),
                command.actorId(),command.traceId(),"G4-I04");
        repository.upsertCursor(command.sourceType(), command.sourceId(), command.roomId(),
                command.sourceVersion());
        repository.insertOperationResult(new OperationResultRow(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.requestDigest(), "DECLINED", terminal, 1L,
                command.now(), code.httpStatus(), code.name(),
                rejectionBody(code, command.operationId())));

        journal.recordOperation(new TransactionJournal.OperationRecord(
                command.operationId(), command.sourceType(), command.sourceId(), command.roomId(),
                command.actorId(), command.requestDigest(), command.now(),
                "SUCCEEDED", "REJECTED", 1L, terminal, code.name(), claimId));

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
