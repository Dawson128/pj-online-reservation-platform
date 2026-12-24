package cn.edu.campus.maintenance.g3.persistence;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.application.G3Codecs;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** G3-only SQL. Network adapters are forbidden inside these transactions. */
@Repository
@G3Enabled
public class WorkStore {
    private final JdbcTemplate jdbc;
    private final G3Codecs codecs;
    private final TransactionTemplate writes;
    private final TransactionTemplate snapshots;
    public WorkStore(JdbcTemplate jdbc, G3Codecs codecs, PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.codecs=codecs;
        writes=new TransactionTemplate(manager); writes.setTimeout(15);
        snapshots=new TransactionTemplate(manager); snapshots.setReadOnly(true);
        snapshots.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ); snapshots.setTimeout(15);
    }
    public <T> T atomic(Supplier<T> action) { return writes.execute(ignored->action.get()); }
    public <T> T snapshot(Supplier<T> action) { return snapshots.execute(ignored->action.get()); }
    public Instant now() {
        return jdbc.query("select clock_timestamp()",(rs,i)->rs.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)).getFirst();
    }
    public Instant snapshotTime() {
        requireTransaction();
        return jdbc.queryForObject("select transaction_timestamp()",Timestamp.class).toInstant();
    }
    public Optional<WorkOrder> find(UUID id) {
        return jdbc.query("select payload::text from m3.g3_work_order where id=?",(rs,i)->
                codecs.read(rs.getString(1), WorkOrder.class), id).stream().findFirst();
    }
    public WorkOrder lock(UUID id) {
        requireTransaction();
        return jdbc.query("select payload::text from m3.g3_work_order where id=? for update",(rs,i)->
                codecs.read(rs.getString(1), WorkOrder.class), id).stream().findFirst()
                .orElseThrow(WorkFailure::missing);
    }
    public void insert(WorkOrder order) {
        requireTransaction();
        jdbc.update("""
            insert into m3.g3_work_order(id,version,reporter_id,room_id,seat_id,status,phase,assignee_id,source_version,
              current_operation_id,created_at,updated_at,first_repair_started_at,accepted_at,payload)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
            """, order.id(), order.version(), order.reporterId(), order.roomId(), order.seatId(), order.status().name(),
                order.processingPhase().name(), order.assigneeId(), order.sourceVersion(), order.currentOperationId(),
                time(order.createdAt()), time(order.updatedAt()), time(order.firstRepairStartedAt()), time(order.acceptedAt()),
                codecs.json(order));
    }
    public void save(WorkOrder before, WorkOrder after) {
        requireTransaction();
        if(before==after) return;
        if(!before.id().equals(after.id())||after.version()!=Math.addExact(before.version(),1))
            throw new IllegalArgumentException("A locked work order transition must advance exactly one version");
        int count=jdbc.update("""
            update m3.g3_work_order set version=?,status=?,phase=?,assignee_id=?,source_version=?,current_operation_id=?,
              updated_at=?,first_repair_started_at=?,accepted_at=?,payload=?::jsonb
            where id=? and version=?
            """, after.version(), after.status().name(), after.processingPhase().name(), after.assigneeId(), after.sourceVersion(),
                after.currentOperationId(), time(after.updatedAt()), time(after.firstRepairStartedAt()), time(after.acceptedAt()),
                codecs.json(after), after.id(), before.version());
        if(count!=1) throw new WorkFailure(409,"VERSION_CONFLICT","工单版本已变化");
    }
    public void history(WorkOrder before, WorkOrder after, UUID actor, String action, String reason, UUID trace, UUID auditEvent) {
        requireTransaction();
        jdbc.update("""
            insert into m3.g3_work_order_history(id,work_order_id,aggregate_version,actor_id,action,previous_status,next_status,
              previous_phase,next_phase,reason,occurred_at,trace_id,operation_id,audit_event_id)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, UUID.randomUUID(), after.id(), after.version(), actor, action, before==null?null:before.status().name(),
                after.status().name(), before==null?null:before.processingPhase().name(), after.processingPhase().name(),
                reason, time(after.updatedAt()), trace, after.currentOperationId()!=null?after.currentOperationId():
                before==null?null:before.currentOperationId(), auditEvent);
    }
    public List<Map<String,Object>> history(UUID workOrder) {
        return jdbc.query("""
            select * from m3.g3_work_order_history where work_order_id=? order by occurred_at,id
            """, (r,i)-> cn.edu.campus.maintenance.g3.api.WorkWire.map(
                "id", r.getObject("id", UUID.class), "actorId", r.getObject("actor_id", UUID.class),
                "actorKind", r.getObject("actor_id")==null?"SYSTEM":"USER", "action", r.getString("action"),
                "fromStatus", r.getString("previous_status"), "toStatus", r.getString("next_status"),
                "effectiveAt", cn.edu.campus.maintenance.g3.api.WorkWire.time(r.getTimestamp("occurred_at").toInstant()),
                "processedAt", cn.edu.campus.maintenance.g3.api.WorkWire.time(r.getTimestamp("occurred_at").toInstant()),
                "reason", r.getString("reason"), "operationId", r.getObject("operation_id", UUID.class),
                "source", Map.of("type","REPAIR","id", workOrder)), workOrder);
    }
    public List<UUID> roomIds() {
        return jdbc.query("select distinct room_id from m3.g3_work_order order by room_id",(rs,i)->rs.getObject(1,UUID.class));
    }
    public record Listing(String view, UUID actor, UUID room, String status, String escalation, java.time.LocalDate date, Set<UUID> managedRooms) {}
    public record OrderPage(List<WorkOrder> items, long total) {}
    public OrderPage orders(Listing filter, int page, int size) {
        requireTransaction();
        var where=new StringBuilder(" where "); var args=new ArrayList<Object>();
        switch(filter.view()) {
            case "OWN" -> { where.append("w.reporter_id=?"); args.add(filter.actor()); }
            case "ASSIGNED" -> {
                where.append("(w.assignee_id=? or exists (select 1 from jsonb_array_elements_text(w.payload->'actualRepairerIds') r where r=?))");
                args.add(filter.actor()); args.add(filter.actor().toString());
            }
            case "MANAGED" -> rooms(where, args, filter.managedRooms());
            default -> throw new IllegalArgumentException("Unknown work order view");
        }
        if(filter.room()!=null){ where.append(" and w.room_id=?"); args.add(filter.room()); }
        if(filter.status()!=null){ where.append(" and w.status=?"); args.add(filter.status()); }
        if(filter.escalation()!=null){ where.append(" and w.payload->'escalations' @> ?::jsonb"); args.add("[{\"type\":\""+filter.escalation()+"\"}]"); }
        if(filter.date()!=null){
            where.append(" and w.created_at>=? and w.created_at<?");
            args.add(time(filter.date().atStartOfDay().toInstant(java.time.ZoneOffset.ofHours(8))));
            args.add(time(filter.date().plusDays(1).atStartOfDay().toInstant(java.time.ZoneOffset.ofHours(8))));
        }
        long total=jdbc.queryForObject("select count(*) from m3.g3_work_order w"+where, Long.class, args.toArray());
        args.add(size); args.add((long)(page-1)*size);
        var items=jdbc.query("select w.payload::text from m3.g3_work_order w"+where+" order by w.created_at desc,w.id limit ? offset ?",
                (rs,i)->codecs.read(rs.getString(1), WorkOrder.class), args.toArray());
        return new OrderPage(items, total);
    }
    private static void rooms(StringBuilder sql, List<Object> args, Set<UUID> rooms) {
        if(rooms.isEmpty()){ sql.append("false"); return; }
        sql.append("w.room_id in (").append(String.join(",", Collections.nCopies(rooms.size(),"?"))).append(")");
        args.addAll(rooms);
    }
    public void serializeRequest(UUID actor, String method, String path, UUID key) {
        requireTransaction();
        jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))", rs->{}, actor+"|"+method+"|"+path+"|"+key);
    }
    public record Intent(String digest, UUID workOrderId, UUID operationId) {}
    public Optional<Intent> intent(UUID actor, String method, String path, UUID key) {
        return jdbc.query("select request_digest,work_order_id,operation_id from m3.g3_request_intent where actor_id=? and method=? and path=? and request_key=?",
                (rs,i)->new Intent(rs.getString(1), rs.getObject(2,UUID.class), rs.getObject(3,UUID.class)),
                actor, method, path, key).stream().findFirst();
    }
    public void accepted(UUID actor, String method, String path, UUID key, String digest, UUID workOrder, UUID operation, Instant now) {
        requireTransaction();
        jdbc.update("insert into m3.g3_request_intent(actor_id,method,path,request_key,request_digest,work_order_id,operation_id,created_at) values(?,?,?,?,?,?,?,?)",
                actor, method, path, key, digest, workOrder, operation, time(now));
    }
    public record Cached(String digest, int status, String response) {}
    public Optional<Cached> cached(UUID actor, String method, String path, UUID key, Instant now) {
        return jdbc.query("select request_digest,http_status,response::text from m3.g3_idempotency_response where actor_id=? and method=? and path=? and request_key=? and expires_at>?",
                (rs,i)->new Cached(rs.getString(1), rs.getInt(2), rs.getString(3)), actor, method, path, key, time(now)).stream().findFirst();
    }
    public void cache(UUID actor, String method, String path, UUID key, String digest, int status, Object response, Instant now) {
        requireTransaction();
        jdbc.update("""
            insert into m3.g3_idempotency_response(actor_id,method,path,request_key,request_digest,http_status,response,expires_at)
            values(?,?,?,?,?,?,?::jsonb,?) on conflict(actor_id,method,path,request_key)
            do update set request_digest=excluded.request_digest,http_status=excluded.http_status,response=excluded.response,expires_at=excluded.expires_at
            """, actor, method, path, key, digest, status, codecs.json(response), time(now.plusSeconds(86400)));
    }
    public record Operation(UUID id, long version, UUID workOrderId, UUID roomId, long sourceVersion, UUID actorId, UUID traceId,
                            String kind, String desiredState, String phase, String status, Instant acceptedAt, Instant updatedAt,
                            int attemptCount, Instant nextRetryAt, String digest, String command, String error, String result,
                            boolean needsAttention) {}
    public void insertOperation(Operation operation) {
        requireTransaction();
        jdbc.update("""
            insert into m3.g3_operation(id,version,work_order_id,room_id,source_version,actor_id,trace_id,command_kind,desired_state,
              phase,status,accepted_at,updated_at,attempt_count,next_retry_at,request_digest,command,needs_attention)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?)
            """, operation.id(), operation.version(), operation.workOrderId(), operation.roomId(), operation.sourceVersion(),
                operation.actorId(), operation.traceId(), operation.kind(), operation.desiredState(), operation.phase(),
                operation.status(), time(operation.acceptedAt()), time(operation.updatedAt()), operation.attemptCount(),
                time(operation.nextRetryAt()), operation.digest(), operation.command(), operation.needsAttention());
    }
    public Optional<Operation> operation(UUID id) {
        return jdbc.query("select * from m3.g3_operation where id=?", (rs,i)->operation(rs), id).stream().findFirst();
    }
    public Operation lockOperation(UUID id) {
        requireTransaction();
        return jdbc.query("select * from m3.g3_operation where id=? for update",(rs,i)->operation(rs), id).stream().findFirst()
                .orElseThrow(WorkFailure::missing);
    }
    public List<UUID> readyOperations(int limit) {
        return jdbc.query("""
            select id from m3.g3_operation
            where (status in ('PENDING','RETRY_WAIT') and (next_retry_at is null or next_retry_at<=clock_timestamp()))
               or (status='RUNNING' and lease_until<=clock_timestamp())
            order by accepted_at,id limit ?
            """, (rs,i)->rs.getObject(1,UUID.class), limit);
    }
    public void updateOperation(UUID id, long version, String status, int attempts, Instant nextRetry, UUID token, Instant lease,
                                String error, String result, boolean attention, Instant now) {
        requireTransaction();
        int count=jdbc.update("""
            update m3.g3_operation set version=?,status=?,attempt_count=?,next_retry_at=?,worker_token=?,lease_until=?,
              error=?::jsonb,result=?::jsonb,needs_attention=?,updated_at=?
            where id=? and version=?
            """, version, status, attempts, time(nextRetry), token, time(lease), error, result, attention, time(now), id, version-1);
        if(count!=1) throw new WorkFailure(409,"VERSION_CONFLICT","操作版本已变化");
    }
    public boolean operationRunnable(UUID id) {
        requireTransaction();
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            select (status in ('PENDING','RETRY_WAIT') and (next_retry_at is null or next_retry_at<=clock_timestamp()))
                or (status='RUNNING' and lease_until<=clock_timestamp()) from m3.g3_operation where id=?
            """, Boolean.class, id));
    }
    public boolean ownsOperation(UUID id, UUID token) {
        requireTransaction();
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            select status='RUNNING' and worker_token=? and lease_until>clock_timestamp()
            from m3.g3_operation where id=?
            """, Boolean.class, token, id));
    }
    public boolean renewOperation(UUID id, UUID token) {
        return jdbc.update("""
            update m3.g3_operation set lease_until=clock_timestamp()+interval '30 seconds'
            where id=? and status='RUNNING' and worker_token=? and lease_until>clock_timestamp()
            """, id, token)==1;
    }
    public List<Operation> operations(Set<UUID> rooms, String status, Boolean attention, Instant from, Instant to,
                                      String sourceType, UUID sourceId, UUID roomId) {
        var sql=new StringBuilder("select * from m3.g3_operation where true");
        var args=new ArrayList<Object>();
        if(rooms!=null) {
            if(rooms.isEmpty()) return List.of();
            sql.append(" and room_id in (").append(String.join(",", Collections.nCopies(rooms.size(),"?"))).append(")");
            args.addAll(rooms);
        }
        if(status!=null){ sql.append(" and status=?"); args.add(status); }
        if(attention!=null){ sql.append(" and needs_attention=?"); args.add(attention); }
        if(from!=null){ sql.append(" and accepted_at>=?"); args.add(time(from)); }
        if(to!=null){ sql.append(" and accepted_at<?"); args.add(time(to)); }
        if(sourceId!=null){ sql.append(" and work_order_id=?"); args.add(sourceId); }
        if(roomId!=null){ sql.append(" and room_id=?"); args.add(roomId); }
        if(sourceType!=null && !"REPAIR".equals(sourceType)) return List.of();
        sql.append(" order by accepted_at desc,id");
        return jdbc.query(sql.toString(), (rs,i)->operation(rs), args.toArray());
    }
    public void insertEvent(UUID eventId, String type, UUID source, long version, UUID room, Instant occurred, String envelope) {
        requireTransaction();
        jdbc.update("insert into m3.g3_event(event_id,event_type,source_id,source_version,room_id,occurred_at,envelope) values(?,?,?,?,?,?,?::jsonb)",
                eventId, type, source, version, room, time(occurred), envelope);
        jdbc.update("insert into m3.g3_outbox(id,event_id,status,next_retry_at) values(?,?, 'PENDING', ?)",
                UUID.randomUUID(), eventId, time(occurred));
    }
    public record Outbox(UUID id, UUID eventId, UUID roomId, Instant occurredAt, Instant acceptedAt, int attempts,
                         Instant nextRetryAt, String status, String error, String envelope, long version, Instant updatedAt) {}
    public Optional<Outbox> outbox(UUID id) {
        return jdbc.query("""
            select o.id,o.event_id,e.room_id,e.occurred_at,o.accepted_at,o.attempt_count,o.next_retry_at,o.status,o.error::text,e.envelope::text,o.version,o.updated_at
            from m3.g3_outbox o join m3.g3_event e on e.event_id=o.event_id where o.id=?
            """, (rs,i)->new Outbox(rs.getObject(1,UUID.class), rs.getObject(2,UUID.class), rs.getObject(3,UUID.class),
                rs.getTimestamp(4).toInstant(), rs.getTimestamp(5)==null?null:rs.getTimestamp(5).toInstant(),
                rs.getInt(6), rs.getTimestamp(7)==null?null:rs.getTimestamp(7).toInstant(), rs.getString(8),
                rs.getString(9), rs.getString(10),rs.getLong(11),rs.getTimestamp(12).toInstant()), id).stream().findFirst();
    }
    public List<Outbox> readyOutbox(int limit) {
        return jdbc.query("""
            select o.id,o.event_id,e.room_id,e.occurred_at,o.accepted_at,o.attempt_count,o.next_retry_at,o.status,o.error::text,e.envelope::text,o.version,o.updated_at
            from m3.g3_outbox o join m3.g3_event e on e.event_id=o.event_id
            where (o.status in ('PENDING','RETRY_WAIT') and (o.next_retry_at is null or o.next_retry_at<=clock_timestamp()))
               or (o.status='RUNNING' and o.lease_until<=clock_timestamp())
            order by e.occurred_at,o.id limit ?
            """, (rs,i)->new Outbox(rs.getObject(1,UUID.class), rs.getObject(2,UUID.class), rs.getObject(3,UUID.class),
                rs.getTimestamp(4).toInstant(), rs.getTimestamp(5)==null?null:rs.getTimestamp(5).toInstant(),
                rs.getInt(6), rs.getTimestamp(7)==null?null:rs.getTimestamp(7).toInstant(), rs.getString(8),
                rs.getString(9), rs.getString(10),rs.getLong(11),rs.getTimestamp(12).toInstant()), limit);
    }
    public boolean claimOutbox(UUID id, UUID token) {
        return jdbc.update("""
            update m3.g3_outbox set version=version+1,updated_at=clock_timestamp(),status='RUNNING',worker_token=?,lease_until=clock_timestamp()+interval '30 seconds',next_retry_at=null
            where id=? and ((status in ('PENDING','RETRY_WAIT') and (next_retry_at is null or next_retry_at<=clock_timestamp()))
                or (status='RUNNING' and lease_until<=clock_timestamp()))
            """, token, id)==1;
    }
    public boolean renewOutbox(UUID id, UUID token) {
        return jdbc.update("""
            update m3.g3_outbox set lease_until=clock_timestamp()+interval '30 seconds'
            where id=? and status='RUNNING' and worker_token=? and lease_until>clock_timestamp()
            """, id, token)==1;
    }
    public boolean finishOutbox(UUID id, UUID token, boolean delivered, boolean blocked, String error) {
        return jdbc.update("""
            update m3.g3_outbox set version=version+1,updated_at=clock_timestamp(),status=?,attempt_count=attempt_count+1,worker_token=null,lease_until=null,
              accepted_at=case when ? then clock_timestamp() else accepted_at end,error=?::jsonb,
              next_retry_at=case when ? then null else clock_timestamp()+make_interval(secs=>
                case attempt_count when 0 then 5 when 1 then 15 when 2 then 30 else 60 end) end
            where id=? and status='RUNNING' and worker_token=? and lease_until>clock_timestamp()
            """, delivered?"DELIVERED":blocked?"BLOCKED":"RETRY_WAIT", delivered, error, delivered||blocked, id, token)==1;
    }
    public List<WorkOrder> dueEscalations(Instant now, int limit) {
        return jdbc.query("""
            select payload::text from m3.g3_work_order
            where (status='SUBMITTED' and assignee_id is null and created_at<=? and not payload->'escalations' @> '[{"type":"UNASSIGNED"}]'::jsonb)
               or (first_repair_started_at is not null and status<>'ACCEPTED' and first_repair_started_at<=?
                   and not payload->'escalations' @> '[{"type":"REPAIR_OVERDUE"}]'::jsonb)
            order by created_at,id limit ?
            """, (rs,i)->codecs.read(rs.getString(1), WorkOrder.class),
                time(now.minusSeconds(4*3600)), time(now.minusSeconds(24*3600)), limit);
    }
    public Outbox lockOutbox(UUID id) {
        requireTransaction();
        jdbc.queryForObject("select id from m3.g3_outbox where id=? for update",UUID.class,id);
        return outbox(id).orElseThrow(WorkFailure::missing);
    }
    public void retryOutbox(Outbox item) {
        requireTransaction();
        int changed=jdbc.update("""
            update m3.g3_outbox set version=version+1,updated_at=clock_timestamp(),status='PENDING',next_retry_at=clock_timestamp(),worker_token=null,lease_until=null
            where id=? and version=? and status in ('BLOCKED','RETRY_WAIT')
            """,item.id(),item.version());
        if(changed!=1) throw new WorkFailure(409,"VERSION_CONFLICT","投递版本已变化");
    }
    public List<Outbox> outboxes(Set<UUID> rooms) { return outboxRows(rooms,false); }
    public List<Outbox> pendingOutbox(Set<UUID> rooms) { return outboxRows(rooms,true); }
    private List<Outbox> outboxRows(Set<UUID> rooms, boolean pending) {
        var sql=new StringBuilder("""
            select o.id,o.event_id,e.room_id,e.occurred_at,o.accepted_at,o.attempt_count,o.next_retry_at,o.status,o.error::text,e.envelope::text,o.version,o.updated_at
            from m3.g3_outbox o join m3.g3_event e on e.event_id=o.event_id where true
            """);
        var args=new ArrayList<Object>();
        if(pending) sql.append(" and o.status<>'DELIVERED'");
        if(rooms!=null) {
            if(rooms.isEmpty()) return List.of();
            sql.append(" and e.room_id in (").append(String.join(",", Collections.nCopies(rooms.size(),"?"))).append(")");
            args.addAll(rooms);
        }
        sql.append(" order by e.occurred_at,o.id");
        return jdbc.query(sql.toString(), (rs,i)->new Outbox(rs.getObject(1,UUID.class), rs.getObject(2,UUID.class), rs.getObject(3,UUID.class),
                rs.getTimestamp(4).toInstant(), rs.getTimestamp(5)==null?null:rs.getTimestamp(5).toInstant(),
                rs.getInt(6), rs.getTimestamp(7)==null?null:rs.getTimestamp(7).toInstant(), rs.getString(8),
                rs.getString(9), rs.getString(10),rs.getLong(11),rs.getTimestamp(12).toInstant()), args.toArray());
    }
    private static Operation operation(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Operation(rs.getObject("id",UUID.class), rs.getLong("version"), rs.getObject("work_order_id",UUID.class),
                rs.getObject("room_id",UUID.class), rs.getLong("source_version"), rs.getObject("actor_id",UUID.class),
                rs.getObject("trace_id",UUID.class), rs.getString("command_kind"), rs.getString("desired_state"),
                rs.getString("phase"), rs.getString("status"), rs.getTimestamp("accepted_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(), rs.getInt("attempt_count"),
                rs.getTimestamp("next_retry_at")==null?null:rs.getTimestamp("next_retry_at").toInstant(),
                rs.getString("request_digest"), rs.getString("command"), rs.getString("error"), rs.getString("result"),
                rs.getBoolean("needs_attention"));
    }
    public static Timestamp time(Instant time) { return time==null?null:Timestamp.from(time); }
    private static void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("G3 write requires an explicit transaction");
    }
}
