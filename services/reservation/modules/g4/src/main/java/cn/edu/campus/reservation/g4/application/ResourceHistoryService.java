package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.ResourceHistoryPort;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@Profile("!shell")
public class ResourceHistoryService implements ResourceHistoryPort {
    private final JdbcTemplate jdbc;
    private final ResourceDirectory directory;

    public ResourceHistoryService(JdbcTemplate jdbc, ResourceDirectory directory) {
        this.jdbc = jdbc;
        this.directory = directory;
    }

    // 变更分割房座有效期；开放规则保留每个版本，日期例外整体覆盖周规则。
    // WHOLE/REPAIR/整室 ADMIN 展开到每座，按实际作用时间截断。交并集留给 G1。
    private static final String SQL = """
            with p as (select ?::uuid rid, ?::timestamptz lo, ?::timestamptz hi),
            seats as (
                select s.id, s.created_at, s.enabled, r.enabled room_enabled, r.created_at room_created
                from p join room r on r.id=p.rid join seat s on s.room_id=r.id
                where s.created_at < p.hi and r.created_at < p.hi
            ), changes as (
                select seat_id, changed_at, version, (after_state->>'enabled')::boolean enabled,
                       (before_state->>'enabled')::boolean previous
                  from resource_version_history h join p on h.room_id=p.rid
                 where after_state->>'enabled' is not null and (seat_id is not null or action!='SEAT_CREATE')
            ), boundaries as (
                select s.id, greatest(p.lo,s.created_at,s.room_created) at_time from seats s cross join p
                union
                select s.id, c.changed_at from p cross join seats s join changes c on c.seat_id is null or c.seat_id=s.id
                 where c.changed_at > greatest(p.lo,s.created_at,s.room_created) and c.changed_at<p.hi
            ), spans as (
                select b.id,b.at_time lo,lead(b.at_time,1,p.hi) over(partition by b.id order by b.at_time) hi
                from boundaries b join seats s using(id) cross join p
            ), enabled as (
                select b.* from spans b join seats s using(id)
                 where coalesce((select enabled from changes where seat_id is null and changed_at<=b.lo
                                   order by changed_at desc,version desc limit 1),
                                (select previous from changes where seat_id is null order by changed_at,version limit 1),
                                s.room_enabled)
                   and coalesce((select enabled from changes where seat_id=b.id and changed_at<=b.lo
                                   order by changed_at desc,version desc limit 1),
                                (select previous from changes where seat_id=b.id order by changed_at,version limit 1),
                                s.enabled)
            ), rules as (
                select o.id, o.version, o.created_at lo,
                       lead(o.created_at,1,p.hi) over(order by o.created_at,o.version) hi
                  from opening_rule o join p on p.rid=o.room_id where o.created_at<p.hi
            ), days as (
                select generate_series((p.lo at time zone 'Asia/Shanghai')::date::timestamp,
                                       (p.hi at time zone 'Asia/Shanghai')::date::timestamp,interval '1 day') as day
                from p
            ), intervals as (
                select o.version,
                       greatest(o.lo,(d.day + t.start_minute * interval '1 minute') at time zone 'Asia/Shanghai') lo,
                       least(o.hi,(d.day + t.end_minute * interval '1 minute') at time zone 'Asia/Shanghai') hi
                  from rules o cross join days d join lateral (
                    select e.start_minute, e.end_minute from opening_exception e
                     where e.rule_id=o.id and e.business_date=d.day::date and not e.is_closed
                    union all
                    select w.start_minute,w.end_minute from opening_weekly w
                     where w.rule_id=o.id and w.weekday=extract(isodow from d.day)
                       and not exists (select 1 from opening_exception e where e.rule_id=o.id and e.business_date=d.day::date)
                  ) t on true
            ), slices as (
                select s.id,greatest(s.lo,o.lo) lo,least(s.hi,o.hi) hi,
                       null::varchar source_type,null::uuid source_id,o.version
                  from enabled s join intervals o on s.lo < o.hi and o.lo < s.hi
                union all
                select s.id, greatest(p.lo,c.start_at,c.effective_at,s.created_at,s.room_created),
                       least(p.hi,c.end_at,c.released_at,
                            (select min(h.effective_at) from claim_history h where h.claim_id=c.id
                                and h.state in ('RELEASED','INVALIDATED'))),
                       c.source_type,c.source_id,c.version
                  from p join resource_claim c on c.room_id=p.rid
                         join seats s on c.seat_id is null or c.seat_id=s.id
                 where c.state in ('ACTIVE','RELEASED','INVALIDATED')
                   and c.start_at<p.hi and (c.end_at is null or c.end_at>p.lo)
            )
            select id,lo,hi,source_type,source_id,version from slices
             where lo<hi order by id,lo,hi,source_type,source_id,version limit 1001 offset ?
            """;

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Slices slices(CampusPrincipal principal, UUID roomId, Instant from, Instant to, UUID cursor) {
        directory.requireStatisticsAccess(principal, roomId);
        long scope = roomId.getMostSignificantBits() ^ from.getEpochSecond() ^ Long.rotateLeft(to.getEpochSecond(), 17);
        long offset = cursor == null ? 0 : cursor.getLeastSignificantBits();
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(31)) > 0 ||
                (cursor != null && (cursor.getMostSignificantBits() != scope || offset < 0 || offset % 1000 != 0))) {
            throw new ReservationException(400, "VALIDATION_ERROR");
        }
        Instant asOf = jdbc.queryForObject("select transaction_timestamp()", Timestamp.class).toInstant();
        List<ResourceSlice> data = jdbc.query(SQL, (rs, i) -> {
            String type = rs.getString("source_type");
            return new ResourceSlice(rs.getObject("id", UUID.class), rs.getTimestamp("lo").toInstant(),
                    rs.getTimestamp("hi").toInstant(), type == null, type, rs.getObject("source_id", UUID.class),
                    type != null, rs.getLong("version"));
        }, roomId, Timestamp.from(from), Timestamp.from(to), offset);
        UUID next = data.size() > 1000 ? new UUID(scope, offset + 1000) : null;
        return new Slices(List.copyOf(data.subList(0, Math.min(1000, data.size()))), next, asOf);
    }
}
