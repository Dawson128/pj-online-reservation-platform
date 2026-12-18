package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.*;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.domain.Reservation;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.ResourceChangeView;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;

import java.time.Instant;
import java.util.*;

import static cn.edu.campus.reservation.g1.application.ReservationWrites.CREATE;
import static cn.edu.campus.reservation.g1.persistence.ReservationStore.snapshot;

@Component
@Profile("!shell")
public class ReservationService implements ReservationMutationPort, ReservationLocatorPort,
        ReservationCreationIntentPort, ReservationQueryPort {
    private final ReservationStore store;
    private final ReservationWrites writes;
    private final ReservationEvents events;
    private final RoomCodes codes;

    public ReservationService(ReservationStore store, ReservationWrites writes, ReservationEvents events, RoomCodes codes) {
        this.store=store;
        this.writes=writes;
        this.events=events;
        this.codes=codes;
    }

    @Override
    public ReservationLocation locate(UUID id, ResourceCaller caller) {
        var r=store.find(id);
        boolean authorized=switch(caller.kind()) {
            case "USER" -> switch (caller.action()) {
                case "reservation:cancel","reservation:checkin" ->
                    caller.principal()!=null && r.ownerId().equals(caller.principal().userId())
                    && has(caller.principal(),caller.action());
                case "room:manage" -> manager(caller,r.roomId());
                default -> false;
            };
            case "SYSTEM_DUE" -> "RESERVATION_DUE".equals(caller.action()) && caller.principal()==null;
            case "SYSTEM_REPAIR" -> repair(caller,r.roomId());
            default -> false;
        };
        if (!authorized) throw new ReservationException(404,"NOT_FOUND");
        return new ReservationLocation(id,r.roomId(),r.seatId(),r.ownerId(),r.version());
    }

    private static boolean has(CampusPrincipal p, String action) {
        return p!=null && p.grants().stream().anyMatch(g -> g.action().equals(action));
    }

    private static boolean repair(ResourceCaller caller, UUID room) {
        return "SYSTEM_REPAIR".equals(caller.kind()) && "maintenance".equals(caller.action())
                && room.equals(caller.roomId()) && caller.sourceId()!=null && caller.operationId()!=null;
    }

    // The coordinator binds roomId only after checking the current department against G4 room facts.
    private static boolean manager(ResourceCaller caller, UUID room) {
        return "USER".equals(caller.kind()) && "room:manage".equals(caller.action())
                && room.equals(caller.roomId()) && caller.principal()!=null
                && caller.principal().grants().stream().anyMatch(g -> "room:manage".equals(g.action())
                && switch (String.valueOf(g.scope().get("kind"))) {
                    case "SCHOOL" -> true;
                    case "DEPARTMENT" -> caller.roomDepartmentId()!=null
                            && caller.roomDepartmentId().toString().equals(g.scope().get("departmentId"));
                    case "ROOM" -> room.toString().equals(g.scope().get("roomId"));
                    default -> false;
                });
    }

    @Override
    public MaintenancePage maintenanceTargets(UUID room, ResourceChangeView change, ResourceCaller caller, UUID cursor) {
        if (change==null || !(manager(caller,room) || (repair(caller,room)
                && change instanceof ResourceChangeView.Restrict r && r.seatId()==null && r.end()==null)))
            throw new ReservationException(404,"NOT_FOUND");
        return store.targets(room,cursor);
    }

    @Override
    public IntentResult resolve(CampusPrincipal principal, UUID key, String digest) {
        if (!has(principal,"reservation:create")) throw new ReservationException(403,"FORBIDDEN");
        // The outer HTTP cache was already checked. Under the user lock only the permanent
        // intent decides whether a concurrent creator won after our initial ABSENT probe.
        UUID id=writes.intent(principal.userId(),CREATE,key,digest);
        if (id==null) return new IntentResult("ABSENT",null);
        var record=store.withActions(store.find(id),principal);
        writes.creationDisposition("REPLAYED");
        return new IntentResult("REPLAY",record);
    }

    @Override
    @Transactional(propagation=Propagation.MANDATORY)
    public void validateCreation(TxContext ctx, CampusPrincipal principal, CreateInput input,
                                 ReservationRules rules, long configVersion) {
        if (!principal.userId().equals(ctx.userId()) || !principal.userId().equals(ctx.actorId()))
            throw new ReservationException(409,"SNAPSHOT_MISMATCH");
        validate(ctx,input,rules,configVersion);
    }

    private Reservation validate(TxContext ctx,CreateInput input,ReservationRules rules,long configVersion) {
        try {
            return Reservation.create(ctx.userId(),ctx.roomId(),input.start(),input.end(),store.now(),
                    new Reservation.Rules(configVersion,rules.maxHours(),rules.advanceDays()),
                    store.overlapping(ctx.userId(),input));
        } catch (Reservation.Rejected e) {
            if (e.reason()==Reservation.Reason.TIME_RULE_VIOLATION)
                throw new ReservationException(422,e.reason().name(),e.getMessage()).field(e.field());
            throw reject(e.reason());
        }
    }

    @Override
    @Transactional(propagation=Propagation.MANDATORY)
    public ReservationTypes.Reservation create(TxContext ctx, CampusPrincipal principal, CreateInput input,
            ReservationRules rules, long configVersion, Resources resources, CreationIntent intent) {
        if (!principal.userId().equals(ctx.userId()) || !principal.userId().equals(ctx.actorId()))
            throw new ReservationException(409,"SNAPSHOT_MISMATCH");
        if (rules.earlyMinutes()!=15 || rules.lateMinutes()!=15)
            throw new ReservationException(400,"VALIDATION_ERROR");
        if (resolve(principal,intent.key(),intent.requestDigest()).reservation()!=null)
            throw new ReservationException(409,"IDEMPOTENCY_CONFLICT");
        var state=validate(ctx,input,rules,configVersion);
        UUID id=UUID.randomUUID();
        writes.remember(principal.userId(),CREATE,intent.key(),intent.requestDigest(),id);
        var view=store.withActions(store.insert(id,principal,input.seatId(),resources,state),principal);
        store.history(ctx,"G1-P03",null,view,state.createdAt());
        events.transition("CREATE",view,null,ctx.actorId(),ctx.traceId(),state.createdAt());
        writes.save(view);
        return view;
    }

    @Override
    @Transactional(propagation=Propagation.MANDATORY)
    public List<ReservationTransition> settleRoom(TxContext ctx) {
        if(ctx.actorId()!=null || ctx.userId()!=null) throw new ReservationException(403,"FORBIDDEN");
        var settled=new ArrayList<ReservationTransition>();
        UUID cursor=null;
        do {
            var batch=store.targets(ctx.roomId(),cursor);
            for(var target:batch.items()){
                var row=target.reservation();
                Instant due="RESERVED".equals(row.status())?row.checkinDeadline():row.end();
                if(due.isAfter(ctx.lockedAt()))continue;
                var old=store.lock(row.id());
                if(!old.roomId().equals(ctx.roomId()) || old.version()!=row.version())
                    throw new ReservationException(409,"SNAPSHOT_MISMATCH");
                var result=commit(ctx,"DUE",old,snapshot(old).settle(ctx.lockedAt()),store.now(),null,null);
                if(result.releasePersonal())settled.add(result);
            }
            cursor=batch.nextCursor();
        } while(cursor!=null);
        return List.copyOf(settled);
    }

    @Override
    @Transactional(propagation=Propagation.MANDATORY)
    public ReservationTransition apply(TxContext ctx, UUID id, String action, ReservationLocation location,
                                       Long expectedVersion, String reason, String code) {
        var old=store.lock(id);
        if (!id.equals(location.reservationId()) || !old.ownerId().equals(location.ownerId())
                || !old.seatId().equals(location.seatId()) || !old.roomId().equals(location.roomId())
                || !ctx.roomId().equals(old.roomId())) throw new ReservationException(409,"SNAPSHOT_MISMATCH");
        if ("DUE".equals(action)) {
            if (ctx.actorId()!=null || expectedVersion!=null || reason!=null || code!=null)
                throw new ReservationException(403,"FORBIDDEN");
        } else {
            if (!old.ownerId().equals(ctx.actorId())) throw new ReservationException(404,"NOT_FOUND");
            writes.replayIfPresent();
            if (expectedVersion==null) throw new ReservationException(400,"VALIDATION_ERROR");
            if (expectedVersion!=old.version() && !("CHECKIN".equals(action)&&"CHECKED_IN".equals(old.status())
                    &&expectedVersion>0&&expectedVersion<old.version())) throw ReservationException.stale(old.version());
        }
        Instant now=store.now();
        Reservation state=snapshot(old);
        Reservation.Transition transition;
        try {
            transition=switch(action) {
                case "CANCEL" -> {
                    if (reason==null || reason.isBlank() || reason.codePointCount(0,reason.length())>1000 || code!=null)
                        throw new ReservationException(400,"VALIDATION_ERROR");
                    yield state.cancel(now);
                }
                case "CHECKIN" -> {
                    if (code==null || code.codePointCount(0,code.length())!=8 || reason!=null)
                        throw new ReservationException(400,"VALIDATION_ERROR");
                    boolean inWindow=state.status()==Reservation.Status.RESERVED
                            && !now.isBefore(state.start().minusSeconds(900)) && now.isBefore(state.deadline());
                    var result=state.checkIn(now,inWindow
                            ? codes.match(old.ownerId(),old.roomId(),id,ctx.traceId(),now,code) : null);
                    if (result.failure()!=null) throw reject(result.failure());
                    yield result.transition();
                }
                case "DUE" -> state.settle(now);
                default -> throw new ReservationException(400,"VALIDATION_ERROR");
            };
        } catch (ReservationException e) {
            if ("CODE_INVALID".equals(e.code())) return new ReservationTransition(old,false,null,e);
            throw e;
        } catch (Reservation.Rejected e) {
            throw reject(e.reason());
        }
        var result=commit(ctx,action,old,transition,now,reason,null);
        if (!"DUE".equals(action)) writes.save(result.reservation());
        return result;
    }

    private static ReservationException reject(Reservation.Reason reason) {
        return new ReservationException(switch (reason) {
            case STATE_CONFLICT,USER_TIME_CONFLICT -> 409;
            default -> 422;
        },reason.name());
    }

    @Override
    @Transactional(propagation=Propagation.MANDATORY)
    public List<ReservationTransition> applyMaintenance(TxContext ctx, List<Impact> impacts,
                                                        Ref source, Instant effectiveAt) {
        if (impacts.size()>100 || source==null || !Set.of("ADMIN","REPAIR").contains(source.type())
                || effectiveAt.isAfter(store.now())) throw new ReservationException(400,"VALIDATION_ERROR");
        List<ReservationTransition> results=new ArrayList<>();
        for (Impact impact : impacts.stream().sorted(Comparator.comparing(i -> i.reservationId().toString())).toList()) {
            var old=store.lock(impact.reservationId());
            if (!old.roomId().equals(ctx.roomId())) throw new ReservationException(409,"SNAPSHOT_MISMATCH");
            if (old.version()!=impact.version()) throw new ReservationException(409,"VERSION_CONFLICT");
            results.add(commit(ctx,"MAINTENANCE",old,snapshot(old).maintenance(effectiveAt),
                    store.now(),impact.reason(),source));
        }
        return List.copyOf(results);
    }

    private ReservationTransition commit(TxContext ctx, String action, ReservationTypes.Reservation old,
            Reservation.Transition transition, Instant processed, String reason, Ref source) {
        String status=transition.next().status().name();
        if (status.equals(old.status())) return new ReservationTransition(old,false,null);
        if (transition.recordViolation()) reason="未签到";
        if (!"CANCELLED_SYSTEM".equals(status)) source=null;
        Instant effective=transition.releaseAt()==null ? processed : transition.releaseAt();
        var updated=store.update(old,transition,processed,reason,source);
        store.history(ctx,ReservationEvents.actionId(action),old.status(),updated,effective);
        events.transition(action,updated,old.status(),ctx.actorId(),ctx.traceId(),effective);
        return new ReservationTransition(updated,transition.releaseAt()!=null,transition.releaseAt());
    }
}
