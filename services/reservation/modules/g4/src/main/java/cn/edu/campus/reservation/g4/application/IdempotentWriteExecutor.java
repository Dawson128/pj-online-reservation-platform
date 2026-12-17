package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.persistence.JdbcIdempotencyRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** P02/P13's business write, history, response and creation intent commit or roll back together. */
@Service
@Profile("!shell")
public class IdempotentWriteExecutor {
    private final JdbcIdempotencyRepository repository;
    private final ObjectMapper json;
    private final Clock clock;
    private final byte[] secret;

    public IdempotentWriteExecutor(JdbcIdempotencyRepository repository, ObjectMapper json, Clock clock,
            @Value("${G4_IDEMPOTENCY_HMAC_KEY}") String secret) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("G4_IDEMPOTENCY_HMAC_KEY 至少需要 32 字节的独立随机密钥");
        }
        this.repository = repository;
        this.json = json;
        this.clock = clock;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record Outcome(int status, UUID objectId, Object body) { }
    public record Result(int status, boolean replayed, JsonNode body) { }

    /** Only a preflight hint. Never return data without the transactional authorization and digest checks. */
    public boolean hasAcceptedUpdate(UUID actor, String method, String path, UUID key) {
        return repository.acceptedDigest(actor + "|" + method + "|" + path, key).isPresent();
    }

    /** Advisory, unlocked probe only; execute still rechecks the durable key under its transaction. */
    public boolean hasAcceptedCreation(UUID actor, String path, UUID key, Object body) {
        String digest = digest(json.writeValueAsString(body));
        var cached = repository.acceptedDigest(actor + "|POST|" + path, key);
        if (cached.isPresent()) { checkDigest(digest, cached.get()); return true; }
        var intent = repository.intent(actor, path, key);
        if (intent.isPresent()) { checkDigest(digest, intent.get().digest()); return true; }
        return false;
    }

    /** Current authorization runs before looking up accepted results; expectedVersion is checked only on a new write. */
    @Transactional
    public Result execute(UUID actor, String path, UUID key, Object requestBody, boolean createsObject,
            Runnable authorize, Consumer<UUID> authorizeResult,
            Supplier<Outcome> write, Function<UUID, Object> current) {
        return executeMethod(actor, "POST", path, key, requestBody, createsObject, authorize, authorizeResult, write, current);
    }

    @Transactional
    public Result executeMethod(UUID actor, String method, String path, UUID key, Object requestBody, boolean createsObject,
            Runnable authorize, Consumer<UUID> authorizeResult,
            Supplier<Outcome> write, Function<UUID, Object> current) {
        authorize.run();
        String scope = actor + "|" + method + "|" + path;
        String digest = digest(json.writeValueAsString(requestBody));
        var cached = repository.lock(scope, key, digest, clock.instant());
        checkDigest(digest, cached.digest());
        if (cached.status() != null && (!createsObject || cached.expiresAt().isAfter(clock.instant()))) {
            JsonNode body = json.readTree(cached.body());
            var data = body.path("data");
            authorizeResult.accept(UUID.fromString((data.has("room") ? data.path("room") : data).path("id").asString()));
            return new Result(cached.status() == 201 ? 200 : cached.status(), true, body);
        }
        if (createsObject) {
            var intent = repository.intent(actor, path, key);
            if (intent.isPresent()) {
                checkDigest(digest, intent.get().digest());
                authorizeResult.accept(intent.get().objectId());
                return new Result(200, true, json.valueToTree(current.apply(intent.get().objectId())));
            }
        }
        Outcome outcome = write.get();
        JsonNode body = json.valueToTree(outcome.body());
        if (createsObject) repository.rememberIntent(actor, path, key, digest, outcome.objectId());
        repository.save(scope, key, outcome.status(), json.writeValueAsString(body));
        return new Result(outcome.status(), false, body);
    }

    private static void checkDigest(String actual, String accepted) {
        if (!actual.equals(accepted)) throw new IdempotencyConflictException();
    }

    private String digest(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("HMAC unavailable", failure);
        }
    }
}
