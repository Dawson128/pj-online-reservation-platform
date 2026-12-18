package cn.edu.campus.reservation.g4.api;

import java.util.*;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.sql.*;
import java.time.Instant;

/** Read projections for m1 assembly. Never expose a request digest or a private event body. */
@Component @Profile("!shell")
public class ResourceOperations {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    public ResourceOperations(JdbcTemplate db,ObjectMapper mapper){this.db=db;this.mapper=mapper;}
    /** Consume and close inside the caller's read-only snapshot. A null window selects pending metrics. */
    public Stream<Map<String,Object>> scan(Instant from,Instant to,UUID room) {
        String where=from==null ? "status in ('PENDING','RUNNING','RETRY_WAIT','BLOCKED')"
                : "created_at>=? and created_at<?";
        String sql="select * from g4_operation where "+where+(room==null?"":" and room_id=?")+" order by created_at desc,id";
        return db.queryForStream(sql,ps->{
            ps.setFetchSize(100);
            if(from!=null){ps.setTimestamp(1,Timestamp.from(from));ps.setTimestamp(2,Timestamp.from(to));}
            if(room!=null)ps.setObject(from==null?1:3,room);
        },this::map);
    }

    public Stream<Map<String,Object>> undelivered(UUID room) {
        String sql="select id,room_id,occurred_at from g4_outbox where delivered_at is null"+(room==null?"":" and room_id=?");
        return db.queryForStream(sql,ps->{
            ps.setFetchSize(100);
            if(room!=null)ps.setObject(1,room);
        },(rs,n)->{
            var row=new HashMap<String,Object>();
            row.put("ownerGroup","G4");row.put("roomId",rs.getObject("room_id",UUID.class));
            row.put("id",rs.getObject("id",UUID.class));row.put("occurredAt",time(rs,"occurred_at"));
            return row;
        });
    }

    /** First batch only. Aggregation uses scan() to exhaust the cursor. */
    public List<Map<String,Object>> list(){
        return db.query("select * from g4_operation order by created_at desc,id limit 100",this::map);
    }
    public Optional<Map<String,Object>> get(UUID id){
        return db.query("select * from g4_operation where operation_id=? or id=?",this::map,id,id).stream().findFirst();
    }
    public List<Map<String,Object>> outbox(UUID id){
        return db.query("select * from g4_outbox where "+(id==null?"delivered_at is null order by occurred_at,id limit 100":"id=?"),
            this::reference,id==null?new Object[0]:new Object[]{id});
    }
    private Map<String,Object> common(ResultSet rs)throws SQLException{
        Map<String,Object> m=new LinkedHashMap<>();
        m.put("id",rs.getObject("id"));m.put("ownerGroup","G4");
        m.put("eventId",rs.getObject("event_id"));m.put("roomId",rs.getObject("room_id"));
        m.put("attemptCount",rs.getInt("attempt_count"));
        m.put("nextRetryAt",time(rs,"next_retry_at"));
        return m;
    }
    private java.time.Instant time(ResultSet rs,String name)throws SQLException{
        Timestamp ts=rs.getTimestamp(name);return ts==null?null:ts.toInstant();
    }
    private Map<String,Object> reference(ResultSet rs,int n)throws SQLException{
        var m=common(rs);
        m.put("source",Map.of("type",rs.getString("aggregate_type"),"id",rs.getObject("aggregate_id")));
        m.put("destination",rs.getString("destination"));m.put("error",null);
        m.put("occurredAt",time(rs,"occurred_at"));m.put("acceptedAt",time(rs,"delivered_at"));
        return m;
    }
    private Map<String,Object> map(ResultSet rs,int n)throws SQLException{
        var m=common(rs);
        m.put("version",rs.getString("version"));m.put("operationId",rs.getObject("operation_id"));
        m.put("createdAt",time(rs,"created_at"));m.put("updatedAt",time(rs,"updated_at"));
        m.put("source",Map.of("type",rs.getString("source_type"),"id",rs.getObject("source_id")));
        m.put("scopeKind",rs.getString("scope_kind"));m.put("actorId",rs.getObject("actor_id"));
        m.put("category",rs.getString("category"));m.put("phase",rs.getString("phase"));
        m.put("status",rs.getString("status"));m.put("acceptedAt",time(rs,"accepted_at"));
        m.put("statusUrl",rs.getString("status_url"));m.put("needsAttention",rs.getBoolean("needs_attention"));
        String error=rs.getString("error_body");
        m.put("error",error==null?null:mapper.readTree(error));m.put("allowedActions",List.of());
        var result=new LinkedHashMap<String,Object>();
        result.put("outcome",rs.getString("result_outcome"));result.put("record",m.get("source"));
        result.put("resultVersion",rs.getString("result_version"));result.put("effectiveAt",time(rs,"effective_at"));
        m.put("result",result.get("outcome")==null?null:result);
        return m;
    }
}
