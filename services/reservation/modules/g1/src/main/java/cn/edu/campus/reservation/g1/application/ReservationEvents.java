package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;

@Component
@Profile("!shell")
public class ReservationEvents {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ReservationStore store;
    private final ReservationSecrets secrets;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX")
            .withZone(ZoneId.of("Asia/Shanghai"));

    ReservationEvents(JdbcTemplate jdbc, ObjectMapper mapper, ReservationStore store, ReservationSecrets secrets) {
        this.jdbc=jdbc;
        this.mapper=mapper;
        this.store=store;
        this.secrets=secrets;
    }

    String fingerprint(UUID id){return secrets.digest("due",mapper.writeValueAsBytes(id));}

    static Map<String,Object> notice(Reservation r) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("reservationId",r.id());
        result.put("ownerId",r.ownerId());
        result.put("roomName",r.roomName());
        result.put("seatCode",r.seatCode());
        result.put("start",TIME.format(r.start()));
        result.put("end",TIME.format(r.end()));
        result.put("deadline",TIME.format(r.checkinDeadline()));
        return result;
    }

    public void emit(String eventType, Reservation r, UUID actorId, UUID traceId, Map<String,Object> payload) {
        append(randomUUID(),eventType,eventType,new Ref("PERSONAL",r.id()),r.roomId(),r.version(),actorId,traceId,
                null,r.status(),store.now(),payload,null);
    }

    public void review(String event, String action, Reservation r, UUID actor, UUID trace,
                       String before, String after, Map<String,Object> payload) {
        append(randomUUID(),event,action,new Ref("PERSONAL",r.id()),r.roomId(),r.version(),actor,trace,before,after,
                store.now(),payload,null);
    }

    void transition(String action, Reservation r, String previous, UUID actor, UUID trace, Instant effective) {
        boolean cancelled = r.cancelledAt()!=null;
        Map<String,Object> payload = cancelled ? notice(r) : Map.of();
        if (cancelled) {
            payload.put("status",r.status());
            payload.put("reason",r.cancelReason());
            payload.put("maintenanceSource",r.source());
        }
        append(cn.edu.campus.reservation.g1.api.ReservationTypes.transitionEvent(r),cancelled ? "ReservationCancelled" : "AuditRecorded",action,new Ref("PERSONAL",r.id()),
                r.roomId(),r.version(),actor,trace,previous,r.status(),effective,payload,null);
    }

    @org.springframework.transaction.annotation.Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void accessDenied(UUID actor, UUID trace, String code, Ref target, String operation, UUID room) {
        // An unresolved target remains visible only to system auditors.
        audit(operation, target, room, actor, trace, code);
    }

    void audit(String action, Ref source, UUID room, UUID actor, UUID trace, String error) {
        append(randomUUID(),"AuditRecorded",action,source,room,1,actor,trace,null,null,store.now(),Map.of(),error);
    }

    private static List<?> fields(String status) {
        return status==null ? List.of() : List.of(Map.of("name","status","value",status));
    }

    static String actionId(String action) {
        return switch(action) {
            case "CREATE" -> "G1-P03";
            case "CANCEL" -> "G1-P06";
            case "CHECKIN" -> "G1-P07";
            case "APPEAL_CREATE" -> "G1-P10";
            case "APPEAL_DECIDE" -> "G1-P13";
            case "VIOLATION_CORRECT" -> "G1-P14";
            case "MAINTENANCE" -> "G1-L03";
            case "ReservationReminderEarly" -> "RESERVATION_EARLY";
            case "ReservationReminderLate" -> "RESERVATION_LATE";
            case "DUE" -> "RESERVATION_DUE";
            case "OPERATION_RECOVERY" -> "G4-P16c";
            default -> action;
        };
    }

    private void append(UUID event, String type, String action, Ref source, UUID room, long version, UUID actor, UUID trace,
                        String before, String after, Instant effective, Map<String,Object> payload, String error) {
        UUID operation=randomUUID();
        Instant now=store.now();
        String scope=room==null ? "SYSTEM" : "ROOM";
        var audit = new LinkedHashMap<String,Object>();
        audit.put("id",event);
        audit.put("producer","G1");
        audit.put("source",source);
        audit.put("roomId",room);
        audit.put("scopeKind",scope);
        audit.put("actorId",actor);
        audit.put("actorKind",actor==null ? "SYSTEM" : "USER");
        audit.put("action",actionId(action));
        audit.put("before",fields(before));
        audit.put("after",fields(after));
        audit.put("reason",switch(action){
            case "APPEAL_CREATE" -> "已登记申诉内容";
            case "APPEAL_DECIDE","VIOLATION_CORRECT" -> "已核对关联证据并登记处理理由";
            case "CANCEL","MAINTENANCE" -> "取消原因已记录";
            case "DUE" -> "已到预约处理时限";
            default -> null;
        });
        audit.put("result",error==null ? "SUCCESS" : "FAILURE");
        audit.put("errorCode",error);
        audit.put("effectiveAt",TIME.format(effective));
        audit.put("processedAt",TIME.format(now));
        audit.put("traceId",trace);
        audit.put("operationId",operation);
        var envelope = new LinkedHashMap<String,Object>();
        envelope.put("eventId",event);
        envelope.put("eventType",type);
        envelope.put("schemaVersion",1);
        envelope.put("producer","G1");
        envelope.put("aggregate",source);
        envelope.put("aggregateVersion",Long.toString(version));
        envelope.put("roomId",room);
        envelope.put("occurredAt",TIME.format(now));
        envelope.put("actorId",actor);
        envelope.put("actorKind",audit.get("actorKind"));
        envelope.put("traceId",trace);
        envelope.put("operationId",operation);
        envelope.put("audit",audit);
        envelope.put("payload",payload);
        jdbc.update("""
                insert into g1_operation(id,source_type,source_id,room_id,scope_kind,category,actor_id,operation_id,
                  request_digest,accepted_at,status_url,created_at,updated_at)
                values (?,?,?,?,?,'OTHER',?,?,?,?,?,?,?)
                """, operation,source.type(),source.id(),room,scope,actor,operation,
                secrets.digest("event",mapper.writeValueAsBytes(envelope)),from(now),
                "/api/m1/operations/"+operation,from(now),from(now));
        jdbc.update("""
                insert into g1_outbox(id,event_id,event_type,aggregate_id,aggregate_version,room_id,occurred_at,
                  payload,operation_id,created_at) values (?,?,?,?,?,?,?,?::jsonb,?,?)
                """,event,event,type,source.id(),version,room,from(now),mapper.writeValueAsString(envelope),operation,from(now));
    }
}
