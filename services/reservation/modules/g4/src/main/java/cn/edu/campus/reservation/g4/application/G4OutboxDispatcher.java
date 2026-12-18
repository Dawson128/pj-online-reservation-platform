package cn.edu.campus.reservation.g4.application;

import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * G4 发件箱发送器：把 {@code g4_outbox} 中的事件推给 G6 的 {@code /internal/events}。
 *
 * <p>与 G5 的 {@code OutboxDispatcher} 保持同一传输约定：Bearer 令牌、单条 JSON 信封、
 * 成功回执必须带回同一个 {@code eventId}。刻意不引入消息中间件——项目里没有，
 * 多一个组件就多一套运维。
 *
 * <p>可靠性靠三件事：
 * <ol>
 *   <li>领取在独立事务里完成，用 {@code FOR UPDATE SKIP LOCKED} 避免多实例抢同一条；</li>
 *   <li>领取即把 {@code next_retry_at} 推到"现在 + 租约"，进程崩溃后不会永久卡住；</li>
 *   <li>失败按尝试次数指数退避，永久性拒绝（4xx）退避更久，避免打爆对端。</li>
 * </ol>
 *
 * <p>默认关闭条件：{@code G4_OUTBOX_ENABLED=false}，或未配置 {@code G6_BASE_URL} /
 * {@code G6_SERVICE_G4_TOKEN}。未配置时只写不送，不视为故障——本地开发没有 G6。
 */
@Component
@Profile("!shell")
public class G4OutboxDispatcher implements SmartLifecycle {

    private static final System.Logger LOG = System.getLogger(G4OutboxDispatcher.class.getName());
    private static final int LEASE_SECONDS = 60;
    private static final int MAX_BACKOFF_SECONDS = 300;

    private final OutboxQueue queue;
    private final Environment environment;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean scanning = new AtomicBoolean();
    private ScheduledExecutorService scheduler;

    public G4OutboxDispatcher(OutboxQueue queue, Environment environment, ObjectMapper json,
                              PlatformTransactionManager transactionManager) {
        this.queue = queue;
        this.environment = environment;
        this.json = json;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void start() {
        if (!environment.getProperty("G4_OUTBOX_ENABLED", Boolean.class, true)) {
            LOG.log(System.Logger.Level.INFO, "G4 发件箱发送器未启用（G4_OUTBOX_ENABLED=false）");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "g4-outbox");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
        LOG.log(System.Logger.Level.INFO, "G4 发件箱发送器已启动");
    }

    @Override
    public void stop() {
        running.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void tick() {
        if (!running.get() || !scanning.compareAndSet(false, true)) {
            return;
        }
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            for (int sent = 0; sent < 20 && running.get()
                    && System.nanoTime() < deadline - Duration.ofSeconds(3).toNanos(); sent++) {
                Optional<OutboxQueue.ClaimedEvent> claimed =
                        transaction.execute(status -> queue.claimNext(LEASE_SECONDS));
                if (claimed.isEmpty()) {
                    return;
                }
                var event=claimed.get();
                var base=origin(event.destination());
                String token=environment.getProperty(event.destination()+"_SERVICE_G4_TOKEN");
                if(base.isEmpty()||token==null||token.isBlank()||token.length()<32||token.length()>256){
                    retryLater(event,MAX_BACKOFF_SECONDS);
                    continue;
                }
                deliver(base.get(),token,event);
            }
        } catch (RuntimeException failure) {
            // 只记类型，不记正文与凭据，避免把令牌或业务数据写进日志
            LOG.log(System.Logger.Level.WARNING, "G4 发件箱扫描失败：" + failure.getClass().getSimpleName());
        } finally {
            scanning.set(false);
        }
    }

    private void deliver(URI base, String token, OutboxQueue.ClaimedEvent event) {
        int status;
        String body = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(base.resolve("G2".equals(event.destination()) ? "/internal/integration-events" : "/internal/events"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(event.payload()))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            body = response.body();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception transport) {
            retryLater(event, backoffSeconds(event.attempts()));
            return;
        }

        if (status == 200 && receiptMatches(body, event)) {
            transaction.executeWithoutResult(s -> queue.markDelivered(event.outboxId()));
            return;
        }
        if (Set.of(400, 403, 409, 422).contains(status)) {
            // 对端明确拒绝：重排到较远的时间，保留数据供人工排查，不当作成功
            LOG.log(System.Logger.Level.WARNING,
                    "G4 事件被对端拒绝：" + event.eventType() + " status=" + status);
            retryLater(event, MAX_BACKOFF_SECONDS);
            return;
        }
        retryLater(event, backoffSeconds(event.attempts()));
    }

    /** 回执必须带回同一个 eventId，否则视为未送达——避免"发错了但以为成功"。 */
    private boolean receiptMatches(String body, OutboxQueue.ClaimedEvent event) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            var envelope = json.readTree(body);
            String eventId = envelope.path("data").path("eventId").asString(null);
            var data=envelope.path("data");
            return event.eventId().toString().equals(eventId) && data.path("accepted").isBoolean()
                    && data.path("accepted").asBoolean() && data.path("duplicate").isBoolean();
        } catch (RuntimeException invalidReceipt) {
            return false;
        }
    }

    private int backoffSeconds(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 8);
        return Math.min(MAX_BACKOFF_SECONDS, 1 << exponent);
    }

    private void retryLater(OutboxQueue.ClaimedEvent event, int seconds) {
        Instant next = Instant.now().plusSeconds(seconds);
        transaction.executeWithoutResult(s -> queue.scheduleRetry(event.outboxId(), event.attempts(), next));
    }

    private Optional<URI> origin(String destination) {
        if(!Set.of("G2","G6").contains(destination)) return Optional.empty();
        String value = environment.getProperty(destination+"_BASE_URL");
        if (value == null) {
            return Optional.empty();
        }
        try {
            URI base = URI.create(value);
            boolean plain = Set.of("http", "https").contains(base.getScheme());
            if (!plain || base.getHost() == null || base.getUserInfo() != null
                    || base.getQuery() != null || base.getFragment() != null
                    || !Set.of("", "/").contains(base.getPath())) {
                return Optional.empty();
            }
            return Optional.of(base);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }
}
