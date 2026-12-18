package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * HTTP owns the request, G4 owns the transaction. Only the synchronous call stack carries this
 * context. In particular a NEEDS_CONFIG probe never opens a surrounding transaction or writes a cache.
 */
@Component
@Profile("!shell")
public class ReservationWrites {
    static final String CREATE = "/api/m1/reservations";
    public record Response(int status, UUID traceId, Object data, boolean replayed) {}
    private record Request(UUID actor, String path, UUID key, String digest, UUID trace, int status, boolean replayed) {}
    private static final class Replay extends RuntimeException {
        final Response response;
        Replay(Response response) { this.response = response; }
    }

    private final ThreadLocal<Request> current = new ThreadLocal<>();
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final ReservationSecrets secrets;

    ReservationWrites(JdbcTemplate jdbc, ObjectMapper mapper, TransactionTemplate tx, ReservationSecrets secrets) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = tx;
        this.secrets = secrets;
    }

    public String digest(Object body) {
        return secrets.digest("request", mapper.writeValueAsBytes(body));
    }

    public Response run(UUID actor, String path, UUID key, String digest, UUID trace, int status,
                        Supplier<Object> work) {
        var request = new Request(actor,path,key,digest,trace,status,false);
        current.set(request);
        try {
            replayIfPresent();
            Object data = work.get();
            Request completed = current.get();
            return new Response(completed.status,trace,data,completed.replayed);
        } catch (Replay replay) {
            return replay.response;
        } finally {
            current.remove();
        }
    }

    /** Non-resource writes use one transaction and serialize concurrent submissions of the same key. */
    public Response local(UUID actor, String path, UUID key, String digest, UUID trace, int status,
                          Supplier<Object> work, Function<UUID,Object> reload) {
        return run(actor,path,key,digest,trace,status, () -> tx.execute(t -> {
            jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))", rs -> {},
                    actor + ":POST:" + path + ":" + key);
            replayIfPresent();
            if (status == 201) {
                UUID previous = intent(actor,path,key,digest);
                if (previous != null) throw new Replay(new Response(200,trace,reload.apply(previous),true));
            }
            Object data = work.get();
            if (status == 201) remember(actor,path,key,digest,
                    UUID.fromString(mapper.valueToTree(data).path("id").asText()));
            save(data);
            return data;
        }));
    }

    void replayIfPresent() {
        Request req = current.get();
        if (req == null) return;
        jdbc.query("""
                select * from g1_idempotency where actor_id=? and method='POST' and canonical_path=?
                and idem_key=? and expires_at>clock_timestamp()
                """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            check(req.digest,rs.getString("request_digest"));
            var body = mapper.readTree(rs.getString("response_body"));
            throw new Replay(new Response(rs.getInt("response_status"),
                    UUID.fromString(body.path("traceId").asText()),body.get("data"),true));
        }, req.actor, req.path, req.key);
    }

    void save(Object data) {
        Request req = current.get();
        if (req == null) return;
        int saved = jdbc.update("""
                insert into g1_idempotency(id,actor_id,method,canonical_path,idem_key,request_digest,response_status,
                  response_body,expires_at) values (?,?,'POST',?,?,?,?,?::jsonb,clock_timestamp()+interval '24 hours')
                on conflict(actor_id,method,canonical_path,idem_key) do update set
                  request_digest=excluded.request_digest,response_status=excluded.response_status,
                  response_body=excluded.response_body,created_at=now(),expires_at=excluded.expires_at
                where g1_idempotency.expires_at<=clock_timestamp()
                """, UUID.randomUUID(),req.actor,req.path,req.key,req.digest,req.status,
                mapper.writeValueAsString(Map.of("traceId",req.trace,"data",data)));
        if (saved != 1) {
            replayIfPresent();
            throw new ReservationException(409,"OPERATION_IN_PROGRESS");
        }
    }

    UUID intent(UUID actor, String path, UUID key, String digest) {
        if (key == null || digest == null || !digest.matches("[0-9a-fA-F]{64}"))
            throw new ReservationException(400,"VALIDATION_ERROR");
        Request req = current.get();
        if (req != null) {
            check(req.digest,digest);
            if (!req.actor.equals(actor) || !req.key.equals(key) || !req.path.equals(path))
                throw new ReservationException(409,"SNAPSHOT_MISMATCH");
        }
        return jdbc.query("""
                select request_digest,object_id from g1_creation_intent
                where actor_id=? and method='POST' and canonical_path=? and idem_key=?
                """, (rs,i) -> {
            check(digest,rs.getString("request_digest"));
            return rs.getObject("object_id", UUID.class);
        },actor,path,key).stream().findFirst().orElse(null);
    }

    private static void check(String digest, String expected) {
        if (!expected.equals(digest)) throw new ReservationException(409,"IDEMPOTENCY_CONFLICT");
    }

    /** Let the coordinator finish and return its final disposition, even for a locked intent hit. */
    public void creationDisposition(String disposition) {
        Request req = current.get();
        if (req == null) return;
        boolean replayed = switch (disposition) {
            case "CREATED" -> false;
            case "REPLAYED" -> true;
            default -> throw new ReservationException(503,"DEPENDENCY_UNAVAILABLE");
        };
        current.set(new Request(req.actor,req.path,req.key,req.digest,req.trace,replayed ? 200 : 201,replayed));
    }

    void remember(UUID actor, String path, UUID key, String digest, UUID id) {
        jdbc.update("""
                insert into g1_creation_intent(id,actor_id,method,canonical_path,idem_key,request_digest,object_id)
                values (?,?,'POST',?,?,?,?)
                """, UUID.randomUUID(),actor,path,key,digest,id);
    }
}
