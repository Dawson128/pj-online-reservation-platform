package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.ResourceLedgerPort;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.*;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** G4-L05 PERSONAL。锁与台账读写加入协调器事务，按协调器指示获取用户锁或房间锁。 */
@Service
@Profile("!shell")
@Transactional(propagation = Propagation.MANDATORY)
public class PersonalLedger implements ResourceLedgerPort {
    private static final Map<String, String> RELEASE_REASONS = Map.of(
            "CANCELLED_USER", "本人取消",
            "CANCELLED_NO_SHOW", "未签到取消",
            "CANCELLED_SYSTEM", "系统取消",
            "COMPLETED", "到期完成");
    private static final String RELEASED = "个人预约已释放";

    public static String visibleReleaseReason(String reason) {
        if (reason == null) return null;
        return RELEASE_REASONS.containsValue(reason) ? reason : RELEASED;
    }

    private final JdbcTemplate jdbc;
    private final ResourceWriteRepository writes;
    private final ResourceQueryRepository queries;
    private final AvailabilityService availability;

    public PersonalLedger(JdbcTemplate jdbc, ResourceWriteRepository writes, ResourceQueryRepository queries,
                          AvailabilityService availability) {
        this.jdbc = jdbc;
        this.writes = writes;
        this.queries = queries;
        this.availability = availability;
    }

    @Override
    @Transactional(propagation = Propagation.NEVER)
    public void requireCreateGrant(CampusPrincipal principal) {
        RoomReadScope.resolve(principal, "reservation:create");
    }

    @Override
    public void lockUser(UUID id) {
        jdbc.update("insert into reservation_user_lock(user_id) values (?) on conflict do nothing", id);
        jdbc.queryForObject("select user_id from reservation_user_lock where user_id=? for update", UUID.class, id);
    }

    public Instant now() {
        return jdbc.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
    }

    @Override
    public TxContext lockRoom(UUID roomId, UUID userId, UUID actorId, UUID traceId) {
        var r = writes.lockRoom(roomId).orElseThrow(() -> new ReservationException(404, "NOT_FOUND"));
        return new TxContext(UUID.randomUUID(), roomId, userId, r.version(), now(), actorId, traceId);
    }

    @Override
    public TxContext lockSeatRoom(CampusPrincipal user, UUID seatId, UUID traceId) {
        var seat = queries.findSeat(seatId).orElseThrow(() -> new ReservationException(404, "NOT_FOUND"));
        return lockRoom(seat.roomId(), user.userId(), user.userId(), traceId);
    }

    @Override
    public void authorize(TxContext ctx, CampusPrincipal principal, CreateInput input) {
        var room = queries.findRoom(ctx.roomId()).orElseThrow();
        if (!RoomReadScope.resolve(principal, "reservation:create").covers(room.id(), room.schoolWide(), room.departmentId())) {
            throw new ReservationException(403, "FORBIDDEN");
        }
        if (!input.start().isBefore(input.end())) throw new ReservationException(422, "TIME_RULE_VIOLATION","结束时间须晚于开始时间").field("end");
    }

    @Override
    public Resources check(TxContext ctx, CampusPrincipal principal, CreateInput input) {
        authorize(ctx, principal, input);
        var room = queries.findRoom(ctx.roomId()).orElseThrow();
        var seat = queries.findSeat(input.seatId()).filter(s -> room.id().equals(s.roomId()))
                .orElseThrow(() -> new ReservationException(409, "SNAPSHOT_MISMATCH"));
        var result = availability.evaluateRoom(room, input.start(), input.end(), principal.deptId());
        var target=result.seats().stream().filter(s->s.seatId().equals(input.seatId())).findFirst().orElseThrow();
        if (!target.available()) {
            var conflicts=target.reasons().stream().map(category -> java.util.Map.of("category",category,
                "roomId",room.id(),"seatId",input.seatId(),"start",input.start(),"end",input.end())).toList();
            throw new ReservationException(409, "RESOURCE_CONFLICT").conflicts(conflicts);
        }
        return new Resources(room.code(), room.name(), seat.code());
    }

    @Override
    public void advanceVersion(TxContext ctx) {
        if(writes.bumpRoomVersion(ctx.roomId(),ctx.roomVersion())!=1)mismatch();
    }

    @Override
    public void activate(TxContext ctx, Reservation r) {
        if (!r.roomId().equals(ctx.roomId()) || !r.ownerId().equals(ctx.userId())) mismatch();
        UUID claim = UUID.randomUUID();
        writes.insertClaim(new ClaimRecord(claim, 1, r.roomId(), r.seatId(), SourceType.PERSONAL, r.id(),
                r.start(), r.end(), ClaimState.ACTIVE, r.createdAt(), null, "个人预约", null,
                r.version(), ctx.transactionId()));
        record(ctx, r, claim, ClaimState.ACTIVE, r.createdAt(), "个人预约");
    }

    @Override
    public void synchronize(TxContext ctx, ReservationTransition transition) {
        Reservation r = transition.reservation();
        if (!ctx.roomId().equals(r.roomId())) mismatch();
        if (!transition.releasePersonal() && !"CHECKED_IN".equals(r.status())) return;
        var current = writes.findClaim(SourceType.PERSONAL, r.id())
                .orElseThrow(() -> new ReservationException(409, "SNAPSHOT_MISMATCH"));
        if (!r.roomId().equals(current.roomId()) || !r.seatId().equals(current.seatId())
                || current.state() != ClaimState.ACTIVE) mismatch();
        if (!transition.releasePersonal() && current.sourceVersion() == r.version()) return;
        boolean release = transition.releasePersonal();
        // 取消原文由 G1 保留，资源追溯权限不授予个人预约详情访问权。
        String reason = release ? RELEASE_REASONS.getOrDefault(r.status(), RELEASED) : "预约签到";
        Instant effective = release ? transition.releaseEffectiveAt() : r.checkedInAt();
        ClaimState state = release ? ClaimState.RELEASED : ClaimState.ACTIVE;
        int count = jdbc.update("""
                update resource_claim set state=?,version=version+1,source_version=?,operation_id=?,
                       released_at=?,release_reason=?,updated_at=clock_timestamp()
                 where id=? and state='ACTIVE' and version=? and source_version < ?
                """, state.name(), r.version(), ctx.transactionId(), release ? Timestamp.from(effective) : null,
                release ? reason : null, current.id(), current.version(), r.version());
        if (count != 1) mismatch();
        record(ctx, r, current.id(), state, effective, reason);
    }

    private void record(TxContext ctx, Reservation r, UUID claim, ClaimState state, Instant effective, String reason) {
        var event=cn.edu.campus.reservation.g1.api.ReservationTypes.transitionEvent(r);
        writes.insertAuditedHistory(claim,event,state,effective,now(),reason,ctx.transactionId(),r.version(),event);
        writes.upsertCursor(SourceType.PERSONAL, r.id(), r.roomId(), r.version());
    }

    private static void mismatch() {
        throw new ReservationException(409, "SNAPSHOT_MISMATCH");
    }
}
