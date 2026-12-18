package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.domain.Reservation.Reminder;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

import static java.sql.Timestamp.from;

@Component
@Profile("!shell")
public class ReservationJobs {
    private final ReservationStore store;
    private final JdbcTemplate jdbc;
    private final ReservationEvents events;

    public ReservationJobs(ReservationStore store, JdbcTemplate jdbc, ReservationEvents events) {
        this.store=store;
        this.jdbc=jdbc;
        this.events=events;
    }

    public List<UUID> overdue(UUID owner,UUID seat,Instant start,Instant end){
        return jdbc.queryForList("""
            select id from reservation where (owner_id=? or seat_id=?) and start_at<? and end_at>?
             and status='RESERVED' and checkin_deadline<=statement_timestamp() order by room_id,id
            """,UUID.class,owner,seat,from(end),from(start));
    }

    @Transactional
    public void failed(UUID id){
        if(jdbc.queryForList("select id from reservation where id=? and status in ('RESERVED','CHECKED_IN') for update",UUID.class,id).isEmpty())return;
        UUID operation=UUID.nameUUIDFromBytes(("G1-DUE:"+id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("""
            insert into g1_operation(id,source_type,source_id,room_id,scope_kind,category,operation_id,
              status,request_digest,attempt_count,next_retry_at,error_code,status_url,error_body)
            select ?,'PERSONAL',id,room_id,'ROOM','RESOURCE',?,'RETRY_WAIT',?,1,now()+interval '10 seconds',
                'DEPENDENCY_UNAVAILABLE',?,jsonb_build_object('code','DEPENDENCY_UNAVAILABLE','message','预约结算失败，将自动重试',
                 'traceId',?::uuid,'details',jsonb_build_object('fields','[]'::jsonb,'conflicts','[]'::jsonb,
                  'currentVersion',null,'operationId',?::uuid,'retryAfterSeconds',null)) from reservation where id=? and status in ('RESERVED','CHECKED_IN')
            on conflict(id) do update set version=g1_operation.version+1,attempt_count=g1_operation.attempt_count+1,
                next_retry_at=now()+interval '30 seconds',needs_attention=now()-g1_operation.accepted_at>=interval '5 minutes',
                status='RETRY_WAIT',updated_at=now(),error_code='DEPENDENCY_UNAVAILABLE',error_body=excluded.error_body
            """,operation,operation,events.fingerprint(id),
            "/api/m1/operations/"+operation,operation,operation,id);
    }

    public void reconcile(){
        jdbc.update("""
            update g1_operation o set status='SUCCEEDED',result_outcome='APPLIED',result_version=r.version,
              effective_at=coalesce(r.cancelled_at,r.end_at),error_code=null,error_body=null,needs_attention=false,
              next_retry_at=null,version=o.version+1,updated_at=now()
            from reservation r where o.category='RESOURCE' and o.source_id=r.id and o.status<>'SUCCEEDED'
              and r.status not in ('RESERVED','CHECKED_IN')
            """);
    }

    public List<UUID> due(int limit) {
        return jdbc.query("""
                select id from reservation r where ((status='RESERVED' and checkin_deadline<=statement_timestamp())
                or (status='CHECKED_IN' and end_at<=statement_timestamp()))
                and not exists(select from g1_operation o where o.category='RESOURCE' and o.source_id=r.id
                    and o.next_retry_at>statement_timestamp()) order by room_id,id limit ?
                """,(rs,i) -> rs.getObject(1,UUID.class),limit);
    }

    @Transactional
    public int remind(int limit) {
        var candidates=jdbc.query("""
                select * from reservation r where status='RESERVED' and (
                  (created_at<=start_at-interval '15 minutes' and statement_timestamp()>=start_at-interval '15 minutes'
                    and statement_timestamp()<start_at and not exists
                    (select from g1_reminder where reservation_id=r.id and kind='EARLY'))
                  or (statement_timestamp()>=start_at+interval '10 minutes' and statement_timestamp()<checkin_deadline
                    and not exists (select from g1_reminder where reservation_id=r.id and kind='LATE')))
                order by room_id,id limit ? for update skip locked
                """,ReservationStore::map,limit);
        int count=0;
        for (var view : candidates) {
            Instant now=store.now();
            var state=ReservationStore.snapshot(view);
            for (var kind : Reminder.values()) {
                if (!state.eligible(kind,now)) continue;
                boolean early=kind==Reminder.EARLY;
                Instant due=view.start().plusSeconds(early ? -900 : 600);
                int saved=jdbc.update("""
                        insert into g1_reminder(reservation_id,kind,due_at,processed_at)
                        values (?,?,?,?) on conflict do nothing
                        """,view.id(),kind.name(),from(due),from(now));
                if (saved==0) continue;
                events.emit(early ? "ReservationReminderEarly" : "ReservationReminderLate",
                        view,null,UUID.randomUUID(),ReservationEvents.notice(view));
                count++;
            }
        }
        return count;
    }

    public record Eligibility(boolean allowed, String currentStatus, Instant asOf, String reason) {}

    public Eligibility eligibility(UUID id, UUID eventId, String eventType) {
        var kind=switch (eventType) {
            case "ReservationReminderEarly" -> Reminder.EARLY;
            case "ReservationReminderLate" -> Reminder.LATE;
            default -> throw new ReservationException(400,"VALIDATION_ERROR");
        };
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select from g1_outbox where aggregate_id=? and event_id=? and event_type=?)
                """,Boolean.class,id,eventId,eventType))) throw new ReservationException(404,"NOT_FOUND");
        var view=store.find(id);
        var now=store.now();
        boolean allowed=ReservationStore.snapshot(view).eligible(kind,now);
        return new Eligibility(allowed,view.status(),now,allowed ? null : "预约状态或提醒时段已变化");
    }
}
