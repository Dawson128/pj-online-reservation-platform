package cn.edu.campus.reservation.g1.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

import static java.net.http.HttpRequest.BodyPublishers.ofString;
import static java.net.http.HttpResponse.BodyHandlers;

/** The lease and the result are separate short transactions. A retry always sends the original envelope. */
@Component
@Profile("!shell")
public class OutboxDelivery {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final String base;
    private final String token;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public OutboxDelivery(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper,
                          @Value("${G6_BASE_URL:}") String base, @Value("${G6_SERVICE_G1_TOKEN:}") String token) {
        this.jdbc=jdbc;
        this.tx=tx;
        this.mapper=mapper;
        this.base=base;
        this.token=token;
    }

    private record Lease(UUID operation, UUID event, String payload, long version, long sourceVersion, int attempt) {}
    private enum Outcome { ACCEPTED, INVALID, FORBIDDEN, UNAVAILABLE }

    public int deliver(int limit) {
        int handled=0;
        long stop=System.nanoTime()+Duration.ofSeconds(5).toNanos();
        while (handled<limit && System.nanoTime()<stop && !Thread.currentThread().isInterrupted()) {
            Lease item=tx.execute(t -> lease());
            if (item==null) break;
            Outcome outcome=send(item);
            tx.executeWithoutResult(t -> finish(item,outcome));
            handled++;
        }
        return handled;
    }

    private Lease lease() {
        var items=jdbc.query("""
                select p.operation_id,p.version,p.attempt_count,o.event_id,o.aggregate_version,o.payload
                from g1_operation p join g1_outbox o on o.operation_id=p.operation_id
                where o.delivered_at is null and p.status in ('PENDING','RUNNING','RETRY_WAIT')
                and (p.next_retry_at is null or p.next_retry_at<=statement_timestamp()
                    or (p.status='RETRY_WAIT' and p.recovered_at<=statement_timestamp()-interval '5 minutes'))
                order by p.accepted_at,p.id limit 1 for update of p skip locked
                """,(rs,i) -> new Lease(rs.getObject("operation_id",UUID.class),rs.getObject("event_id",UUID.class),
                rs.getString("payload"),rs.getLong("version")+1,rs.getLong("aggregate_version"),
                rs.getInt("attempt_count")+1));
        if (items.isEmpty()) return null;
        var item=items.getFirst();
        jdbc.update("""
                update g1_operation set version=version+1,status='RUNNING',attempt_count=attempt_count+1,
                  next_retry_at=now()+interval '30 seconds',updated_at=now() where operation_id=?
                """,item.operation);
        jdbc.update("""
                update g1_outbox set attempt_count=attempt_count+1,next_retry_at=now()+interval '30 seconds'
                where operation_id=?
                """,item.operation);
        return item;
    }

    private Outcome send(Lease lease) {
        if (base.isBlank() || token.isBlank()) return Outcome.UNAVAILABLE;
        try {
            var request=HttpRequest.newBuilder(URI.create(base.replaceFirst("/+$","")+"/internal/events"))
                    .timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+token)
                    .header("Content-Type","application/json").POST(ofString(lease.payload)).build();
            var response=http.send(request,BodyHandlers.ofString());
            if (response.statusCode()==400) return Outcome.INVALID;
            if (response.statusCode()==403) return Outcome.FORBIDDEN;
            if (response.statusCode()!=200) return Outcome.UNAVAILABLE;
            var body=mapper.readTree(response.body()).path("data");
            return body.path("accepted").isBoolean() && body.path("accepted").asBoolean()
                    && body.path("duplicate").isBoolean() && lease.event.toString().equals(body.path("eventId").asText())
                    ? Outcome.ACCEPTED : Outcome.UNAVAILABLE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.UNAVAILABLE;
        } catch (IOException | RuntimeException e) {
            return Outcome.UNAVAILABLE;
        }
    }

    private String error(Lease item, String code) {
        var details=new LinkedHashMap<String,Object>();
        details.put("fields",List.of());
        details.put("conflicts",List.of());
        details.put("currentVersion",null);
        details.put("operationId",item.operation);
        details.put("retryAfterSeconds",null);
        return mapper.writeValueAsString(Map.of("code",code,"traceId",mapper.readTree(item.payload).path("traceId"),
                "message","事件未确认收件，请检查事件服务及权限","details",details));
    }

    private void finish(Lease item, Outcome outcome) {
        boolean ok=outcome==Outcome.ACCEPTED;
        // Lock only after HTTP returns. A stale lease must not override a newer decision.
        var deadlines=jdbc.query("""
                select recovered_at is not null and recovered_at<=statement_timestamp()-interval '5 minutes'
                from g1_operation where operation_id=? and version=? and status='RUNNING' for update
                """,(rs,i)->rs.getBoolean(1),item.operation,item.version);
        if (deadlines.isEmpty()) return;
        boolean blocked=!ok && (outcome!=Outcome.UNAVAILABLE || deadlines.getFirst());
        String code=switch(outcome) {
            case ACCEPTED -> null;
            case INVALID -> "VALIDATION_ERROR";
            case FORBIDDEN -> "FORBIDDEN";
            case UNAVAILABLE -> "DEPENDENCY_UNAVAILABLE";
        };
        int delay=switch(item.attempt) { case 1 -> 5; case 2 -> 15; case 3 -> 30; default -> 60; };
        int changed=jdbc.update("""
                update g1_operation set version=version+1,updated_at=now(),status=?,
                  next_retry_at=case when ? then now()+?*interval '1 second' end,
                  needs_attention=? or (not ? and now()-accepted_at>=interval '5 minutes'),
                  error_code=?,error_body=?::jsonb,result_outcome=case when ? then 'APPLIED' end,
                  result_ref_type=case when ? then source_type end,result_ref_id=case when ? then source_id end,
                  result_version=case when ? then ?::bigint end,effective_at=case when ? then now() end
                where operation_id=? and version=? and status='RUNNING'
                """,ok ? "SUCCEEDED" : blocked ? "BLOCKED" : "RETRY_WAIT",!ok && !blocked,delay,
                blocked,ok,code,ok ? null : error(item,code),ok,ok,ok,ok,item.sourceVersion,ok,item.operation,item.version);
        if (changed==1 && ok) {
            // An authenticated receipt proves EVENT_INBOX works. Liveness alone does not.
            // Do not reset this budget on later successes, failures or worker restarts.
            jdbc.update("""
                    update g1_operation set recovered_at=statement_timestamp()
                    where operation_id in (
                        select p.operation_id from g1_operation p
                        join g1_outbox o on p.operation_id=o.operation_id
                        where p.category='OTHER' and p.recovered_at is null and p.status in ('RETRY_WAIT','RUNNING')
                            and p.error_code='DEPENDENCY_UNAVAILABLE' and o.delivered_at is null
                        for update of p skip locked)
                    """);
        }
        if (changed==1) jdbc.update("""
                update g1_outbox set delivered_at=case when ? then now() end,
                  next_retry_at=case when ? then now()+?*interval '1 second' end
                where operation_id=?
                """,ok,!ok && !blocked,delay,item.operation);
    }
}
