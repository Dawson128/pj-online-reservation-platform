package cn.edu.campus.reservation.g4.application;

import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** G5-I08, called only before a new resource transaction, without sessions or cached facts. */
@Component
@Profile("!shell")
public class G5DepartmentClient {
    private final Environment environment;
    private final URI base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonMapper json = JsonMapper.builder().build();

    public G5DepartmentClient(Environment environment) {
        this.environment = environment;
        base = URI.create(environment.getProperty("G5_AUTH_BASE_URL", "http://127.0.0.1:8082"));
        boolean loopback = Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(Objects.toString(base.getHost(), ""));
        boolean allowHttp = environment.getProperty("G5_AUTH_ALLOW_HTTP", Boolean.class, false);
        if (base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || !(base.getPath().isEmpty() || base.getPath().equals("/"))
                || !("https".equals(base.getScheme()) || "http".equals(base.getScheme()) && (loopback || allowHttp))) {
            throw new IllegalArgumentException("G5 base URL requires HTTPS or explicit local development HTTP");
        }
    }

    public void requireActive(UUID department) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("G5 department facts must be prepared outside resource transactions");
        }
        String token = environment.getProperty("G5_SERVICE_G4_TOKEN");
        if (token == null || token.length() < 32 || token.length() > 256 || token.chars().anyMatch(Character::isISOControl)) {
            throw new DepartmentFactException(503);
        }
        try {
            var request = HttpRequest.newBuilder(base.resolve("/internal/departments/" + department))
                    .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json").GET().build();
            var response = http.send(request, ignored -> new LimitedBody());
            var envelope = json.readTree(response.body());
            if (response.statusCode() == 404 && "NOT_FOUND".equals(envelope.path("code").asString())) {
                throw new DepartmentFactException(400);
            }
            if (response.statusCode() != 200) throw new DepartmentFactException(503);
            var data = envelope.path("data");
            if (!UUID.fromString(envelope.path("traceId").asString()).toString().equals(envelope.path("traceId").asString())
                    || !department.toString().equals(data.path("id").asString()) || !data.path("enabled").isBoolean()
                    || !data.path("version").asString().matches("[1-9][0-9]*")) throw new DepartmentFactException(503);
            if (!data.path("enabled").asBoolean()) throw new DepartmentFactException(400);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt(); throw new DepartmentFactException(503);
        } catch (DepartmentFactException failure) { throw failure;
        } catch (IOException | RuntimeException failure) { throw new DepartmentFactException(503); }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long size;
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(Flow.Subscription value) { subscription=value; delegate.onSubscribe(value); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer:buffers) size+=buffer.remaining();
            if (size>65536) { subscription.cancel(); delegate.onError(new IOException("Oversized G5 department reply")); }
            else delegate.onNext(buffers);
        }
        public void onError(Throwable failure) { delegate.onError(failure); }
        public void onComplete() { delegate.onComplete(); }
    }
}
