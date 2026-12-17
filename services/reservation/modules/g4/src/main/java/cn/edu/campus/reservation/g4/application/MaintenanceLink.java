package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.*;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.ResourceChangeView;
import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.*;
import java.time.Instant;

@Service
@Profile("!shell")
public class MaintenanceLink {
    private final ReservationQueryPort query;
    private final ReservationMutationPort mutations;
    private final PersonalLedger ledger;
    private final ResourceQueryRepository resources;

    public MaintenanceLink(ReservationQueryPort query, ReservationMutationPort mutations,
                           PersonalLedger ledger, ResourceQueryRepository resources) {
        this.query = query;
        this.mutations = mutations;
        this.ledger = ledger;
        this.resources = resources;
    }

    public List<Reservation> targets(UUID room, ResourceChangeView change, ResourceCaller caller) {
        List<Reservation> result = new ArrayList<>();
        UUID cursor = null;
        do {
            var page = query.maintenanceTargets(room, change, caller, cursor);
            for (var target : page.items()) {
                if (!room.equals(target.reservation().roomId())) throw new ReservationException(409, "SNAPSHOT_MISMATCH");
                result.add(target.reservation());
            }
            cursor = page.nextCursor();
        } while (cursor != null);
        return result;
    }

    Instant lockedTime() { return ledger.now(); }

    public int repair(SourceClaimCommand.Create command) {
        var room = resources.findRoom(command.roomId()).orElseThrow();
        var context = new TxContext(command.operationId(), room.id(), null, room.version(), command.now(),
                command.actorId(), command.traceId());
        var change = new ResourceChangeView.Restrict(null, command.now(), null, command.reason());
        var caller = ResourceCaller.repair(room.id(), command.sourceId(), command.operationId());
        var impacts = targets(room.id(), change, caller).stream()
                .map(r -> new Impact(r.id(), r.version(), command.reason())).toList();
        return apply(context, impacts, new Ref("REPAIR", command.sourceId()));
    }

    /** 调用方已持有房间锁。按 G1 的预约锁顺序同步释放，独立到期结算不归属于审批人。 */
    void settleBeforeWhole(RoomRow room, UUID operationId) {
        var ctx = new TxContext(operationId, room.id(), null, room.version(), ledger.now(), null, operationId);
        var settled = mutations.settleRoom(ctx);
        for (var change : settled) {
            if (!change.releasePersonal() || !room.id().equals(change.reservation().roomId())) {
                throw new ReservationException(409, "SNAPSHOT_MISMATCH");
            }
            ledger.synchronize(ctx, change);
        }
        if (!settled.isEmpty()) ledger.advanceVersion(ctx);
    }

    public boolean blocked(SourceClaimCommand.Create command) {
        return resources.findActiveClaims(command.roomId(), command.startAt(), command.endAt()).stream()
                .anyMatch(c -> c.sourceType() == SourceType.PERSONAL || c.sourceType() == SourceType.ADMIN);
    }

    public int apply(TxContext ctx, List<Impact> impacts, Ref source) {
        int cancelled = 0;
        List<Impact> ordered = impacts.stream().sorted(Comparator.comparing(i -> i.reservationId().toString())).toList();
        for (int i=0; i<ordered.size(); i+=100) {
            var batch = ordered.subList(i, Math.min(i+100, ordered.size()));
            var results = mutations.applyMaintenance(ctx, batch, source, ctx.lockedAt());
            var pending = new HashSet<UUID>();
            batch.forEach(item -> pending.add(item.reservationId()));
            for (var result : results) {
                if (!pending.remove(result.reservation().id()) || !result.releasePersonal()) {
                    throw new ReservationException(409, "SNAPSHOT_MISMATCH");
                }
                ledger.synchronize(ctx, result);
                if ("CANCELLED_SYSTEM".equals(result.reservation().status())) cancelled++;
            }
            if (!pending.isEmpty()) throw new ReservationException(409, "SNAPSHOT_MISMATCH");
        }
        return cancelled;
    }
}
