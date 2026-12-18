package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.application.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import static cn.edu.campus.reservation.g1.http.ReservationHttp.*;

import java.sql.Timestamp;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Component @Profile("!shell")
class RecordQueries {
    enum Kind {
        RESERVATIONS("reservation x","x.room_id","reservation:read-own","statistics:read"),
        VIOLATIONS("violation x","x.room_id","violation:read-own","violation:read"),
        APPEALS("violation_appeal x join violation v on v.id=x.violation_id","v.room_id",null,"violation:review");
        final String from,room,own,managed;
        Kind(String from,String room,String own,String managed){
            this.from=from;this.room=room;this.own=own;this.managed=managed;
        }
    }
    record Correction(UUID actorId,Instant correctedAt,String reason,JsonNode evidence,Ref source){}
    record Violation(UUID id,String version,Instant createdAt,Instant updatedAt,UUID reservationId,UUID ownerId,
        UUID roomId,Instant occurredAt,Instant processedAt,String status,String reason,Correction correction,UUID appealId){}
    record Appeal(UUID id,String version,Instant createdAt,Instant updatedAt,Violation violation,Reservation reservation,
        String text,String status,String decisionReason,UUID reviewerId,Instant decidedAt,JsonNode evidence,List<String> allowedActions){}
    private final JdbcTemplate jdbc;
    private final ReservationStore store;
    private final IdentityGateway identity;
    private final ObjectMapper json;
    private final TransactionTemplate read;
    RecordQueries(JdbcTemplate jdbc,ReservationStore store,IdentityGateway identity,ObjectMapper json,
                  PlatformTransactionManager manager){
        read=new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.jdbc=jdbc;this.store=store;this.identity=identity;this.json=json;
    }

    Violation violation(UUID id){
        return jdbc.query("""
            select v.*,a.id appeal_id,c.actor_id,c.corrected_at,c.reason correction_reason,c.evidence,c.source_id,c.source_type
              from violation v left join violation_appeal a on a.violation_id=v.id
              left join violation_correction c on c.violation_id=v.id where v.id=?
            """,(rs,i)->{
                var at=rs.getTimestamp("corrected_at");
                var sourceId=rs.getObject("source_id",UUID.class);
                var correction=at==null?null:new Correction(rs.getObject("actor_id",UUID.class),at.toInstant(),
                    rs.getString("correction_reason"),json.readTree(rs.getString("evidence")),
                    sourceId==null?null:new Ref(rs.getString("source_type"),sourceId));
                return new Violation(id,rs.getString("version"),rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("updated_at").toInstant(),rs.getObject("reservation_id",UUID.class),
                    rs.getObject("owner_id",UUID.class),rs.getObject("room_id",UUID.class),
                    rs.getTimestamp("occurred_at").toInstant(),rs.getTimestamp("processed_at").toInstant(),
                    rs.getString("status"),rs.getString("reason"),correction,rs.getObject("appeal_id",UUID.class));
            },id).stream().findFirst().orElseThrow(ReservationHttp::missing);
    }

    UUID violationFor(UUID appeal){
        return jdbc.queryForList("select violation_id from violation_appeal where id=?",UUID.class,appeal)
            .stream().findFirst().orElseThrow(ReservationHttp::missing);
    }

    Appeal appeal(UUID id,boolean review){
        var v=violation(violationFor(id));
        var reservation=store.find(v.reservationId());
        return jdbc.query("select * from violation_appeal where id=?",(rs,i)->{
            String state=rs.getString("status");
            Timestamp decided=rs.getTimestamp("decided_at");
            return new Appeal(id,rs.getString("version"),rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),v,reservation,rs.getString("text"),state,
                rs.getString("decision_reason"),rs.getObject("reviewer_id",UUID.class),
                decided==null?null:decided.toInstant(),json.readTree(rs.getString("evidence")),
                review&&state.equals("PENDING")?List.of("violation:review"):List.of());
        },id).getFirst();
    }

    Appeal detail(UUID id,boolean review){
        return read.execute(status -> appeal(id,review));
    }

    // Resolve room permissions before opening the local snapshot. New rooms wait for the next request.
    Object list(Kind kind,CampusPrincipal p,HttpServletRequest r){
        boolean appeals=kind==Kind.APPEALS;
        var q=appeals?query(r,"roomId","status","page","pageSize"):query(r,"roomId","status","date","view","page","pageSize");
        boolean managed=appeals||"MANAGED".equals(one(q.getOrDefault("view","OWN"),"OWN","MANAGED"));
        if(!has(p,managed?kind.managed:kind.own))throw denied();
        var paging=page(q);
        var args=new ArrayList<Object>();
        var sql=new StringBuilder(" from "+kind.from+" where true");
        if(!managed){sql.append(" and x.owner_id=?");args.add(p.userId());}
        if(room(q)!=null){
            if(managed)identity.require(p,r,kind.managed,room(q),false);
            sql.append(" and ").append(kind.room).append("=?");args.add(room(q));
        }
        if(q.containsKey("status")){
            String status=q.get("status");
            args.add(switch(kind){
                case RESERVATIONS -> one(status,"RESERVED","CHECKED_IN","COMPLETED","CANCELLED_USER","CANCELLED_NO_SHOW","CANCELLED_SYSTEM");
                case VIOLATIONS -> one(status,"ACTIVE","CORRECTED");
                case APPEALS -> one(status,"PENDING","KEPT","CORRECTED");
            });
            sql.append(" and x.status=?");
        }
        if(q.containsKey("date")){
            var day=LocalDate.parse(q.get("date")).atStartOfDay(ZONE);
            sql.append(kind==Kind.RESERVATIONS?" and x.end_at>? and x.start_at<?":" and x.occurred_at>=? and x.occurred_at<?");
            args.add(Timestamp.from(day.toInstant()));args.add(Timestamp.from(day.plusDays(1).toInstant()));
        }
        var permits=new HashMap<UUID,IdentityGateway.Permit>();
        if(managed){
            UUID cursor=null;
            while(true){
                var values=new ArrayList<>(args);
                String after="";
                if(cursor!=null){
                    after=" and "+kind.room+">?";
                    values.add(cursor);
                }
                var rooms=jdbc.queryForList("select distinct "+kind.room+sql+after+
                        " order by "+kind.room+" limit 100",UUID.class,values.toArray());
                if(rooms.isEmpty())break;
                permits.putAll(identity.allowed(p,identity.session(r),kind.managed,rooms));
                if(rooms.size()<100)break;
                cursor=rooms.getLast();
            }
        }
        return read.execute(tx -> {
            Instant at=store.now();
            permits.forEach((room,permit)->permit.verify(room,at));
            var selected=new ArrayList<UUID>();
            int[] total={0};
            // PostgreSQL streams a bounded server-side cursor inside this read-only transaction.
            jdbc.query(connection -> {
                var statement=connection.prepareStatement("select x.id,"+kind.room+sql+
                        " order by x.created_at desc,x.id");
                statement.setFetchSize(100);
                for(int i=0;i<args.size();i++)statement.setObject(i+1,args.get(i));
                return statement;
            },rs->{
                if(managed&&!permits.containsKey(rs.getObject(2,UUID.class)))return;
                if(total[0]++>=paging.offset()&&selected.size()<paging.pageSize())
                    selected.add(rs.getObject(1,UUID.class));
            });
            List<Object> rows=new ArrayList<>();
            for(UUID id:selected)rows.add(switch(kind){
                case RESERVATIONS -> store.withActions(store.find(id),p);
                case VIOLATIONS -> violation(id);
                case APPEALS -> appeal(id,true);
            });
            return paged(new PageResult<>(rows,paging.page(),paging.pageSize(),total[0]),at);
        });
    }
}
