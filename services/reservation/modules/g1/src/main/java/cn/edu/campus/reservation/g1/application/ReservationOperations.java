package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.Ref;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

/** Internal projections. The HTTP adapter applies current room authorization before filtering and paging. */
@Component
@Profile("!shell")
public class ReservationOperations {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ReservationEvents events;

    public ReservationOperations(JdbcTemplate jdbc, ObjectMapper mapper, ReservationEvents events) {
        this.jdbc=jdbc;
        this.mapper=mapper;
        this.events=events;
    }

    public Map<String,Object> get(UUID id) {
        return jdbc.query("select * from g1_operation where id=?",this::operation,id).stream().findFirst()
                .orElseThrow(() -> new ReservationException(404,"NOT_FOUND"));
    }

    public Instant asOf() {
        return jdbc.queryForObject("select transaction_timestamp()",Timestamp.class).toInstant();
    }

    /** Consume and close inside the caller's read-only snapshot. A null window selects pending metrics. */
    public Stream<Map<String,Object>> scan(Instant from,Instant to,UUID room) {
        String where=from==null ? "status in ('PENDING','RUNNING','RETRY_WAIT','BLOCKED')"
                : "created_at>=? and created_at<?";
        String sql="select * from g1_operation where "+where+(room==null?"":" and room_id=?")+" order by created_at desc,id";
        return jdbc.queryForStream(sql,ps->{
            ps.setFetchSize(100);
            if(from!=null){ps.setTimestamp(1,Timestamp.from(from));ps.setTimestamp(2,Timestamp.from(to));}
            if(room!=null)ps.setObject(from==null?1:3,room);
        },this::operation);
    }

    public Stream<Map<String,Object>> undelivered(UUID room) {
        String sql="select id,room_id,occurred_at from g1_outbox where delivered_at is null"+(room==null?"":" and room_id=?");
        return jdbc.queryForStream(sql,ps->{
            ps.setFetchSize(100);
            if(room!=null)ps.setObject(1,room);
        },(rs,n)->{
            var row=new HashMap<String,Object>();
            row.put("ownerGroup","G1");row.put("roomId",rs.getObject("room_id",UUID.class));
            row.put("id",rs.getObject("id",UUID.class));row.put("occurredAt",time(rs,"occurred_at"));
            return row;
        });
    }

    /** First batch only. Aggregation uses scan() to exhaust the cursor. */
    public List<Map<String,Object>> list() {
        return jdbc.query("select * from g1_operation order by created_at desc,id limit 100",this::operation);
    }

    private static final String REFERENCES = """
            select o.*,p.source_type,p.source_id,p.error_body from g1_outbox o
            join g1_operation p on o.operation_id=p.operation_id
            """;

    public Map<String,Object> outbox(UUID id) {
        return jdbc.query(REFERENCES+" where o.id=?",this::reference,id).stream().findFirst()
                .orElseThrow(() -> new ReservationException(404,"NOT_FOUND"));
    }

    public List<Map<String,Object>> listOutbox() {
        return jdbc.query(REFERENCES+" where o.delivered_at is null order by o.occurred_at,o.id limit 100",this::reference);
    }

    private static Instant time(ResultSet rs, String key) throws SQLException {
        var timestamp=rs.getTimestamp(key);
        return timestamp==null ? null : timestamp.toInstant();
    }

    private Map<String,Object> common(ResultSet rs) throws SQLException {
        var result=new LinkedHashMap<String,Object>();
        result.put("id",rs.getObject("id",UUID.class));
        result.put("eventId",rs.getObject("event_id",UUID.class));
        result.put("source",new Ref(rs.getString("source_type"),rs.getObject("source_id",UUID.class)));
        result.put("roomId",rs.getObject("room_id",UUID.class));
        result.put("ownerGroup","G1");
        result.put("attemptCount",rs.getInt("attempt_count"));
        result.put("nextRetryAt",time(rs,"next_retry_at"));
        String error=rs.getString("error_body");
        result.put("error",error==null ? null : mapper.readTree(error));
        return result;
    }

    private Map<String,Object> reference(ResultSet rs, int index) throws SQLException {
        var result=common(rs);
        result.put("destination","G6");
        result.put("occurredAt",time(rs,"occurred_at"));
        result.put("acceptedAt",time(rs,"delivered_at"));
        return result;
    }

    private Map<String,Object> operation(ResultSet rs, int index) throws SQLException {
        var result=common(rs);
        result.put("version",rs.getString("version"));
        result.put("createdAt",time(rs,"created_at"));
        result.put("updatedAt",time(rs,"updated_at"));
        result.put("scopeKind",rs.getString("scope_kind"));
        result.put("category",rs.getString("category"));
        result.put("actorId",rs.getObject("actor_id",UUID.class));
        result.put("operationId",rs.getObject("operation_id",UUID.class));
        result.put("status",rs.getString("status"));
        result.put("phase",rs.getString("phase"));
        result.put("acceptedAt",time(rs,"accepted_at"));
        result.put("needsAttention",rs.getBoolean("needs_attention"));
        String outcome=rs.getString("result_outcome");
        result.put("result",outcome==null ? null : Map.of("outcome",outcome,"record",result.get("source"),
                "resultVersion",rs.getString("result_version"),"effectiveAt",time(rs,"effective_at")));
        result.put("statusUrl",rs.getString("status_url"));
        result.put("allowedActions",List.of());
        return result;
    }

    @Transactional
    public Map<String,Object> retry(UUID id, long expectedVersion, String reason, UUID actor, UUID trace) {
        if (reason==null || reason.isBlank() || reason.codePointCount(0,reason.length())>1000)
            throw new ReservationException(400,"VALIDATION_ERROR");
        int updated=jdbc.update("""
                update g1_operation set status='PENDING',version=version+1,updated_at=clock_timestamp(),
                  needs_attention=false,next_retry_at=null,error_code=null,error_body=null,recovered_at=null
                where id=? and version=? and status in ('BLOCKED','RETRY_WAIT')
                """,id,expectedVersion);
        var record=get(id);
        if (updated==0) {
            long current=Long.parseLong((String)record.get("version"));
            if (current!=expectedVersion) throw ReservationException.stale(current);
            throw new ReservationException(409,"STATE_CONFLICT");
        }
        jdbc.update("update g1_outbox set next_retry_at=null where operation_id=?",id);
        jdbc.update("""
                insert into g1_operation_retry(id,operation_id,actor_id,trace_id,reason) values (?,?,?,?,?)
                """,UUID.randomUUID(),id,actor,trace,reason);
        events.audit("OPERATION_RECOVERY",(Ref)record.get("source"),(UUID)record.get("roomId"),actor,trace,null);
        return record;
    }
}
