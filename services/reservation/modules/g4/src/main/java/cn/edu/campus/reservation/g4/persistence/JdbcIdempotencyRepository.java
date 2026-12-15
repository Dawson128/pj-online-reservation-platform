package cn.edu.campus.reservation.g4.persistence;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** All methods join the caller's resource transaction; a key row serializes concurrent retries. */
@Repository
@Profile("!shell")
public class JdbcIdempotencyRepository {
    private final JdbcClient jdbc;

    public JdbcIdempotencyRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public record Cached(String digest, Integer status, String body, Instant expiresAt) { }
    public record Intent(String digest, UUID objectId) { }

    public Optional<String> acceptedDigest(String scope, UUID key) {
        return jdbc.sql("SELECT request_digest FROM g4_idempotency WHERE scope_key=? AND idem_key=? AND response_status IS NOT NULL")
                .params(scope, key).query(String.class).optional();
    }

    public Cached lock(String scope, UUID key, String digest, Instant now) {
        jdbc.sql("""
                INSERT INTO g4_idempotency(id,scope_key,idem_key,request_digest,expires_at)
                VALUES (?,?,?,?,?) ON CONFLICT (scope_key,idem_key) DO NOTHING
                """)
                .params(UUID.randomUUID(), scope, key, digest, OffsetDateTime.ofInstant(now.plusSeconds(86400), java.time.ZoneOffset.UTC)).update();
        return jdbc.sql("""
                SELECT request_digest,response_status,response_body::text,expires_at
                FROM g4_idempotency WHERE scope_key=? AND idem_key=? FOR UPDATE
                """).params(scope, key).query((rs, n) -> new Cached(rs.getString(1),
                        (Integer) rs.getObject(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class).toInstant())).single();
    }

    public Optional<Intent> intent(UUID actor, String path, UUID key) {
        return jdbc.sql("""
                SELECT request_digest,object_id FROM g4_creation_intent
                WHERE actor_id=? AND method='POST' AND canonical_path=? AND idem_key=?
                """).params(actor, path, key)
                .query((rs, n) -> new Intent(rs.getString(1), rs.getObject(2, UUID.class))).optional();
    }

    public void rememberIntent(UUID actor, String path, UUID key, String digest, UUID objectId) {
        jdbc.sql("""
                INSERT INTO g4_creation_intent(id,actor_id,method,canonical_path,idem_key,request_digest,object_id)
                VALUES (?,?,'POST',?,?,?,?)
                """).params(UUID.randomUUID(), actor, path, key, digest, objectId).update();
    }

    public void save(String scope, UUID key, int status, String body) {
        jdbc.sql("""
                UPDATE g4_idempotency SET response_status=?,response_body=CAST(? AS jsonb),replay_header=false
                WHERE scope_key=? AND idem_key=?
                """).params(status, body, scope, key).update();
    }
}
