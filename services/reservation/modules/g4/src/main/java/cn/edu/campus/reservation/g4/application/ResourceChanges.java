package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.api.ResourceChangeView.*;
import cn.edu.campus.reservation.g4.domain.model.*;
import cn.edu.campus.reservation.g4.persistence.*;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.*;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Service
@Profile("!shell")
public class ResourceChanges {
    private final ResourceWriteRepository writes;
    private final ResourceQueryRepository reads;
    private final ImpactPreviewRepository previews;
    private final ChangePlanner planner;
    private final MaintenanceLink link;
    private final ResourceTransactionCoordinator transactions;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionJournal journal;
    private final G4EventFactory events;

    public ResourceChanges(ResourceWriteRepository writes, ResourceQueryRepository reads,
                           ImpactPreviewRepository previews, ChangePlanner planner, MaintenanceLink link,
                           ResourceTransactionCoordinator transactions, JdbcTemplate jdbc, ObjectMapper json,
                           TransactionJournal journal, G4EventFactory events) {
        this.writes=writes;
        this.reads=reads;
        this.previews=previews;
        this.planner=planner;
        this.link=link;
        this.transactions=transactions;
        this.jdbc=jdbc;
        this.json=json;
        this.journal=journal;
        this.events=events;
    }

    public record Result(UUID id, int affectedCount, UUID operation) {}

    public UUID roomOf(UUID seat) {
        return reads.findSeat(seat).orElseThrow(() -> new ReservationException(404,"NOT_FOUND")).roomId();
    }

    public void authorize(CampusPrincipal user, UUID room) {
        planner.authorize(user,room);
    }

    public TracedClaim trace(UUID claim) {
        return ClaimAssembler.one(reads,reads.findClaimDetail(claim).orElseThrow());
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public Result commit(CampusPrincipal user, UUID room, long version, Long seatVersion, ResourceChangeView change,
                         UUID token, ChangePlanner.Facts facts, UUID trace) {
        return transactions.withLockedRoom(room,user.userId(),trace,
                ctx -> commitLocked(user,room,version,seatVersion,change,token,facts,ctx));
    }

    private Result commitLocked(CampusPrincipal user, UUID room, long version, Long seatVersion, ResourceChangeView change,
                                UUID token, ChangePlanner.Facts facts, TxContext ctx) {
        var before = planner.authorize(user,room);
        var preview = previews.findPreview(token).orElseThrow(ResourceChanges::changed);
        Instant now=ctx.lockedAt();
        if (version!=ctx.roomVersion() || version!=preview.roomVersion() || !room.equals(preview.roomId())
                || !user.userId().equals(preview.actorId()) || preview.expiredAt(now)
                || !preview.digest().equals(planner.digest(change,facts))) throw changed();
        if (change instanceof Restrict r && r.start().isBefore(now)) {
            if (r.start().isBefore(preview.createdAt())) throw new ReservationException(400,"VALIDATION_ERROR");
            change=new Restrict(r.seatId(),now,r.end(),r.reason());
        }
        List<ImpactedClaim> impacts=planner.plan(user,before,change,now,facts);
        if (preview.affectedCount()!=impacts.size()) throw changed();
        for (int i=0;i<impacts.size();i+=100) {
            var previous=previews.readItems(token,new PageRequest(i/100+1,100)).rows();
            if (previous.size()!=Math.min(100,impacts.size()-i)) throw changed();
            for(int j=0;j<previous.size();j++) {
                var old=previous.get(j);
                var item=impacts.get(i+j);
                if (!old.sourceId().equals(item.sourceId()) || old.sourceType()!=item.sourceType()
                        || old.sourceVersion()!=item.sourceVersion() || old.effect()!=item.effect()) throw changed();
            }
        }
        UUID source=UUID.randomUUID();
        UUID object=room;
        if (change instanceof RoomUpdate patch) {
            var v=patch.values();
            jdbc.update("""
                    update room set name=?,location=?,area=?,room_type=?,capacity=?,school_wide=?,dept_id=?,enabled=?
                     where id=?
                    """, v.getOrDefault("name",before.name()),v.getOrDefault("location",before.location()),
                    v.getOrDefault("area",before.area()),v.getOrDefault("type",before.roomType()),
                    v.getOrDefault("capacity",before.capacity()),v.getOrDefault("schoolWide",before.schoolWide()),
                    v.containsKey("deptId") ? patch.requireDeptIdIfProvided() : before.departmentId(),
                    v.getOrDefault("enabled",before.enabled()),room);
        } else if (change instanceof SeatUpdate patch) {
            var seat=reads.findSeatDetail(patch.seatId()).filter(s -> s.roomId().equals(room))
                    .orElseThrow(() -> new ReservationException(404,"NOT_FOUND"));
            if (seat.version()!=seatVersion) throw changed();
            jdbc.update("""
                    update seat set socket_type=?,enabled=?,version=version+1,updated_at=?
                     where id=?
                    """,patch.values().getOrDefault("socketType",seat.socketType().name()),
                    patch.values().getOrDefault("enabled",seat.enabled()),Timestamp.from(now),seat.id());
            writes.insertVersionHistory(room,seat.id(),seatVersion+1,change.kind(),json.writeValueAsString(seat),
                    json.writeValueAsString(reads.findSeatDetail(seat.id()).orElseThrow()),user.userId(),now);
            object=seat.id();
        } else if (change instanceof OpeningReplace replacement) {
            opening(room,version+1,replacement.opening(),now);
        } else if (change instanceof Restrict r) {
            if (r.seatId()!=null && !room.equals(roomOf(r.seatId()))) throw new ReservationException(400,"SEAT_ROOM_MISMATCH");
            object=UUID.randomUUID();
            writes.insertClaim(new ClaimRecord(object,1L,room,r.seatId(),SourceType.ADMIN,source,r.start(),r.end(),
                    ClaimState.ACTIVE,now,null,r.reason(),null,1L,ctx.transactionId()));
            ClaimAudits.append(writes,journal,events,writes.findClaimById(object).orElseThrow(),null,ClaimState.ACTIVE,
                    now,now,r.reason(),ctx.transactionId(),1L,user.userId(),ctx.traceId(),"G4-P12");
            writes.upsertCursor(SourceType.ADMIN,source,room,1L);
        }
        var personal=impacts.stream().filter(i -> i.sourceType()==SourceType.PERSONAL)
                .map(i -> new Impact(i.sourceId(),i.sourceVersion(),i.reason())).toList();
        int cancelled=link.apply(ctx,personal,new Ref("ADMIN",source));
        String action = switch (change) {
            case RoomUpdate ignored -> "G4-P08";
            case SeatUpdate ignored -> "G4-P10";
            case OpeningReplace ignored -> "G4-P11";
            case Restrict ignored -> "G4-P12";
        };
        int whole=0;
        for(var item:impacts) {
            if (item.sourceType()!=SourceType.WHOLE) continue;
            var claim=writes.findClaimById(item.claimId()).orElseThrow();
            if (writes.invalidateClaim(claim.id(),claim.version())!=1) throw changed();
            ClaimAudits.append(writes,journal,events,claim,ClaimState.ACTIVE,ClaimState.INVALIDATED,now,now,item.reason(),
                    ctx.transactionId(),claim.sourceVersion(),user.userId(),ctx.traceId(),action);
            var event=events.adminImpact(ctx,source,claim,item.reason(),0,1,action);
            enqueue(ctx,event,G4EventFactory.CLAIM_INVALIDATED,"WHOLE",item.sourceId(),claim.version()+1);
            whole++;
        }
        if (writes.bumpRoomVersion(room,version)!=1) throw changed();
        var after=reads.findRoom(room).orElseThrow();
        writes.insertVersionHistory(room,null,version+1,change.kind(),json.writeValueAsString(before),
                json.writeValueAsString(after),user.userId(),now);
        var event=events.adminImpact(ctx,source,null,change instanceof Restrict r ? r.reason() : change.kind(),cancelled,whole,action);
        enqueue(ctx,event,G4EventFactory.MAINTENANCE_IMPACT_APPLIED,"ADMIN",source,1L);
        journal.recordOperation(new TransactionJournal.OperationRecord(ctx.transactionId(),SourceType.ADMIN,source,
                room,user.userId(),preview.digest(),now,"SUCCEEDED","APPLIED",1L,ClaimState.ACTIVE,null,
                change instanceof Restrict ? object : null));
        return new Result(object,impacts.size(),ctx.transactionId());
    }

    private void enqueue(TxContext ctx,G4EventFactory.BuiltEvent event,String kind,String type,UUID source,long version) {
        journal.enqueue(new TransactionJournal.OutboxDraft(event.eventId(),kind,type,source,version,
                ctx.roomId(),ctx.lockedAt(),ctx.actorId(),"USER",ctx.traceId(),ctx.transactionId(),event.payload()));
    }

    private void opening(UUID room,long version,OpeningInput input,Instant now) {
        UUID rule=UUID.randomUUID();
        jdbc.update("insert into opening_rule(id,room_id,version,created_at) values (?,?,?,?)",
                rule,room,version,Timestamp.from(now));
        Map<Integer,Integer> seq=new HashMap<>();
        for(var w:input.weekly()) jdbc.update("insert into opening_weekly values (?,?,?,?,?,?)",
                UUID.randomUUID(),rule,w.weekday(),seq.merge(w.weekday(),1,Integer::sum),w.start(),w.end());
        for(var day:input.exceptions()) {
            int n=0;
            if(day.intervals().isEmpty()) jdbc.update("insert into opening_exception values (?,?,?,1,null,null,true)",
                    UUID.randomUUID(),rule,day.date());
            for (var t:day.intervals()) jdbc.update("insert into opening_exception values (?,?,?,?,?,?,false)",
                    UUID.randomUUID(),rule,day.date(),++n,t.start(),t.end());
        }
    }

    private static ReservationException changed() { return new ReservationException(409,"IMPACT_CHANGED"); }
}
