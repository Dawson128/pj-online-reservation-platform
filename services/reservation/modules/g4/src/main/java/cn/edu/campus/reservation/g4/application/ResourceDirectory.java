package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Service
@Profile("!shell")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ResourceDirectory implements ResourceFactsPort, StatisticsRoomPort {
    private final ResourceQueryRepository queries;
    private final JdbcTemplate jdbc;

    public ResourceDirectory(ResourceQueryRepository queries, JdbcTemplate jdbc) {
        this.queries = queries;
        this.jdbc = jdbc;
    }

    @Override
    public Facts get(UUID roomId, UUID seatId) {
        RoomRow r = queries.findRoom(roomId).orElseThrow(ResourceDirectory::missing);
        Seat seat = seatId == null ? null : ResourceViews.seat(queries.findSeatDetail(seatId)
                .filter(s -> roomId.equals(s.roomId())).orElseThrow(ResourceDirectory::missing), List.of());
        return new Facts(ResourceViews.room(queries, r, List.of()), seat);
    }

    @Override
    public List<UUID> roomIds(CampusPrincipal principal, String action, boolean enabledOnly) {
        if (principal == null && action == null && enabledOnly) {
            return jdbc.queryForList("select id from room where enabled order by id", UUID.class);
        }
        var scope = RoomReadScope.resolve(principal, action);
        return jdbc.query("select id, school_wide, dept_id from room where (not ? or enabled) order by id",
                (rs, i) -> scope.covers(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getObject(3, UUID.class))
                        ? rs.getObject(1, UUID.class) : null, enabledOnly).stream().filter(java.util.Objects::nonNull).toList();
    }

    @Override
    public MaintenanceEvidence maintenanceEvidence(CampusPrincipal actor,UUID roomId,UUID seatId,UUID id,boolean workOrder){
        var scope=workOrder?RoomReadScope.resolve(actor,"workorder:read"):
            RoomReadScope.resolveAny(actor,"resource:trace","audit:read");
        var room=queries.findRoom(roomId).orElseThrow(ResourceDirectory::missing);
        if(!scope.covers(roomId,room.schoolWide(),room.departmentId()))return null;
        return jdbc.query("""
            select source_type,source_id,effective_at,released_at,start_at,end_at from resource_claim
             where room_id=? and (seat_id is null or seat_id=?) and source_type in ('REPAIR','ADMIN')
               and state in ('ACTIVE','RELEASED','INVALIDATED')
               and (state='ACTIVE' or exists (select 1 from claim_history h
                    where h.claim_id=resource_claim.id and h.state='ACTIVE')) and
            """+(workOrder?"source_type='REPAIR' and source_id=?":"id=?"),
            (rs,i)->new MaintenanceEvidence(rs.getString(1),rs.getObject(2,UUID.class),rs.getTimestamp(3).toInstant(),
                rs.getTimestamp(4)==null?null:rs.getTimestamp(4).toInstant(),rs.getTimestamp(5).toInstant(),
                rs.getTimestamp(6)==null?null:rs.getTimestamp(6).toInstant()),roomId,seatId,id)
            .stream().findFirst().orElse(null);
    }

    @Override
    public boolean hasClaimEvidence(CampusPrincipal principal, String action, UUID claimId, UUID roomId, UUID reservationId) {
        var scope = RoomReadScope.resolve(principal, action);
        return queries.findRoom(roomId).filter(r -> scope.covers(roomId, r.schoolWide(), r.departmentId()))
                .flatMap(r -> queries.findClaimDetail(claimId))
                .filter(c -> roomId.equals(c.roomId()))
                .filter(c -> c.sourceType() != SourceType.PERSONAL || reservationId.equals(c.sourceId()))
                .isPresent();
    }

    @Override
    public PageResult<StatisticRoom> list(CampusPrincipal principal, LocalDate startDate, LocalDate endDate,
                                          UUID roomId, PageRequest page) {
        var scope = RoomReadScope.resolve(principal, "statistics:read");
        if (startDate == null || endDate == null || startDate.isAfter(endDate) || endDate.isAfter(startDate.plusDays(30))) {
            throw new ReservationException(400, "VALIDATION_ERROR");
        }
        if (roomId != null) requireStatisticsAccess(principal, roomId);
        Instant to = endDate.plusDays(1).atStartOfDay(OpeningCalendar.ZONE).toInstant();
        List<StatisticRoom> matches = jdbc.query("""
                select id,code,name,created_at,enabled,school_wide,dept_id from room
                 where created_at < ? and (cast(? as uuid) is null or id=?) order by id
                """, (rs, i) -> scope.covers(rs.getObject(1, UUID.class), rs.getBoolean(6), rs.getObject(7, UUID.class))
                ? new StatisticRoom(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant(), rs.getBoolean(5)) : null, java.sql.Timestamp.from(to), roomId, roomId)
                .stream().filter(java.util.Objects::nonNull).toList();
        return PageResult.of(matches.stream().skip(page.offset()).limit(page.pageSize()).toList(), page, matches.size());
    }

    public void requireStatisticsAccess(CampusPrincipal principal, UUID roomId) {
        var scope = RoomReadScope.resolve(principal, "statistics:read");
        RoomRow r = queries.findRoom(roomId).orElseThrow(ResourceDirectory::missing);
        if (!scope.covers(roomId, r.schoolWide(), r.departmentId())) throw new ReservationException(403, "FORBIDDEN");
    }

    private static ReservationException missing() {
        return new ReservationException(404, "NOT_FOUND");
    }
}
