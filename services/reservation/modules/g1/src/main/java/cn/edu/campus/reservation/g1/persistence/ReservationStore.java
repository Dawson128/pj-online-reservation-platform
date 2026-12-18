package cn.edu.campus.reservation.g1.persistence;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.domain.Reservation;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;

@Component
@Profile("!shell")
public class ReservationStore {
    private final JdbcTemplate jdbc;

    public ReservationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Instant now() {
        return jdbc.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
    }

    public static ReservationTypes.Reservation map(ResultSet rs, int rowNum) throws SQLException {
        UUID sourceId = rs.getObject("source_id", UUID.class);
        return new ReservationTypes.Reservation(rs.getObject("id", UUID.class), rs.getLong("version"),
                time(rs,"created_at"), time(rs,"updated_at"), rs.getObject("owner_id", UUID.class),
                rs.getObject("room_id", UUID.class), rs.getString("room_code"), rs.getString("room_name"),
                rs.getObject("seat_id", UUID.class), rs.getString("seat_code"),
                time(rs,"start_at"), time(rs,"end_at"), rs.getString("status"), time(rs,"checkin_deadline"),
                time(rs,"checked_in_at"), time(rs,"cancelled_at"), rs.getString("cancel_reason"),
                sourceId == null ? null : new Ref(rs.getString("source_type"), sourceId),
                rs.getLong("config_version"), new ReservationRules(rs.getInt("max_hours"),
                rs.getInt("advance_days"), 15, 15), rs.getObject("violation_id", UUID.class), List.of());
    }

    private static Instant time(ResultSet rs, String name) throws SQLException {
        Timestamp t = rs.getTimestamp(name);
        return t == null ? null : t.toInstant();
    }

    public static Reservation snapshot(ReservationTypes.Reservation v) {
        return new Reservation(v.ownerId(), v.roomId(), v.start(), v.end(), v.createdAt(),
                new Reservation.Rules(v.configVersion(), v.ruleSnapshot().maxHours(), v.ruleSnapshot().advanceDays()),
                Reservation.Status.valueOf(v.status()), v.checkedInAt(),
                v.status().equals("COMPLETED") ? v.end() : v.cancelledAt());
    }

    public ReservationTypes.Reservation withActions(ReservationTypes.Reservation view, CampusPrincipal principal) {
        if (principal==null || !view.ownerId().equals(principal.userId()) || !"RESERVED".equals(view.status())) return view;
        Instant at=now();
        var actions=principal.grants().stream().map(CampusPrincipal.Grant::action).distinct()
                .filter(action -> switch(action) {
                    case "reservation:cancel" -> at.isBefore(view.start());
                    case "reservation:checkin" -> !at.isBefore(view.start().minusSeconds(900)) && at.isBefore(view.checkinDeadline());
                    default -> false;
                }).toList();
        return new ReservationTypes.Reservation(view.id(),view.version(),view.createdAt(),view.updatedAt(),view.ownerId(),
                view.roomId(),view.roomCode(),view.roomName(),view.seatId(),view.seatCode(),view.start(),view.end(),
                view.status(),view.checkinDeadline(),view.checkedInAt(),view.cancelledAt(),view.cancelReason(),
                view.source(),view.configVersion(),view.ruleSnapshot(),view.violationId(),actions);
    }

    public ReservationTypes.Reservation find(UUID id) { return lookup(id, false); }
    public ReservationTypes.Reservation lock(UUID id) { return lookup(id, true); }

    private ReservationTypes.Reservation lookup(UUID id, boolean lock) {
        return jdbc.query("select * from reservation where id=?" + (lock ? " for update" : ""),
                        ReservationStore::map, id).stream().findFirst()
                .orElseThrow(() -> new ReservationException(404,"NOT_FOUND"));
    }

    public List<Reservation> overlapping(UUID owner, CreateInput input) {
        return jdbc.query("""
                select * from reservation where owner_id=? and status in ('RESERVED','CHECKED_IN')
                and start_at < ? and end_at > ?
                """, (rs, i) -> snapshot(map(rs,i)), owner, from(input.end()), from(input.start()));
    }

    public MaintenancePage targets(UUID room, UUID cursor) {
        var rows = jdbc.query("""
                select * from reservation where room_id=? and status in ('RESERVED','CHECKED_IN')
                and (?::uuid is null or id>?) order by id limit 101
                """, (rs,i) -> new MaintenanceTarget(map(rs,i), rs.getObject("department_snapshot", UUID.class)),
                room, cursor, cursor);
        return rows.size() > 100
                ? new MaintenancePage(List.copyOf(rows.subList(0,100)), rows.get(99).reservation().id())
                : new MaintenancePage(List.copyOf(rows), null);
    }

    public ReservationTypes.Reservation insert(UUID id, CampusPrincipal principal, UUID seat, Resources facts, Reservation state) {
        jdbc.update("""
                insert into reservation(id,owner_id,department_snapshot,room_id,room_code,room_name,seat_id,seat_code,
                  start_at,end_at,checkin_deadline,status,config_version,max_hours,advance_days,created_at,updated_at)
                values (?,?,?,?,?,?,?,?,?,?,?,'RESERVED',?,?,?,?,?)
                """, id, state.ownerId(), principal.deptId(), state.roomId(), facts.roomCode(), facts.roomName(),
                seat, facts.seatCode(), from(state.start()), from(state.end()), from(state.deadline()),
                state.rules().version(), state.rules().maxHours(), state.rules().advanceDays(),
                from(state.createdAt()), from(state.createdAt()));
        return find(id);
    }

    public ReservationTypes.Reservation update(ReservationTypes.Reservation old, Reservation.Transition transition,
                                  Instant processed, String reason, Ref source) {
        var state = transition.next();
        boolean cancelled = state.status().name().startsWith("CANCELLED_");
        UUID violation = transition.recordViolation() ? randomUUID() : null;
        if (violation != null) {
            jdbc.update("""
                    insert into violation(id,reservation_id,owner_id,room_id,occurred_at,processed_at,reason,created_at,updated_at)
                    values (?,?,?,?,?,?,'未在截止前签到',?,?)
                    """, violation, old.id(), old.ownerId(), old.roomId(), from(state.deadline()),
                    from(processed), from(processed), from(processed));
        }
        int changed = jdbc.update("""
                update reservation set status=?,checked_in_at=?,cancelled_at=?,cancel_reason=?,
                source_type=?,source_id=?,violation_id=?,updated_at=?,version=version+1 where id=? and version=?
                """, state.status().name(), state.checkedInAt() == null ? null : from(state.checkedInAt()),
                cancelled ? from(state.endedAt()) : null, cancelled ? reason : null,
                source == null ? null : source.type(), source == null ? null : source.id(),
                violation, from(processed), old.id(), old.version());
        if (changed != 1) throw new ReservationException(409,"VERSION_CONFLICT");
        // The room and reservation locks are still held. A maintenance transition may also settle a due row.
        if (transition.releaseAt()!=null) jdbc.update("""
                update g1_operation set status='SUCCEEDED',result_outcome='APPLIED',result_version=?,effective_at=?,
                  error_code=null,error_body=null,needs_attention=false,next_retry_at=null,version=version+1,updated_at=now()
                where category='RESOURCE' and source_id=? and status<>'SUCCEEDED'
                """,old.version()+1,from(transition.releaseAt()),old.id());
        return find(old.id());
    }

    public void history(TxContext ctx, String action, String previous, ReservationTypes.Reservation view, Instant effective) {
        jdbc.update("""
                insert into reservation_history(id,reservation_id,version,actor_id,actor_kind,action,from_status,
                  to_status,effective_at,processed_at,reason,source_type,source_id,trace_id)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, randomUUID(), view.id(), view.version(), ctx.actorId(), ctx.actorId()==null ? "SYSTEM" : "USER",
                action, previous, view.status(), from(effective), from(view.updatedAt()), view.cancelReason(),
                view.source()==null ? null : view.source().type(), view.source()==null ? null : view.source().id(), ctx.traceId());
    }
}
