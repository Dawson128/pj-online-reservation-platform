package cn.edu.campus.reservation.g4.application;

import java.time.Instant;
import java.util.UUID;

/**
 * 发件箱队列的读取与状态推进。
 *
 * <p>{@code g4_outbox} 没有独立的租约列，因此用 {@code next_retry_at} 兼任租约：
 * 领取时把它推到"现在 + 租约时长"，发送完成再写 {@code delivered_at}；
 * 发送失败则按尝试次数退避。这样即使进程崩在发送途中，记录也会在租约到期后重新可见。
 */
public interface OutboxQueue {

    /**
     * 领取一条待发事件并占用租约。
     *
     * <p>实现必须使用 {@code FOR UPDATE SKIP LOCKED}，让多个 worker 不会领到同一条。
     *
     * @param lease 租约时长（秒）
     * @return 领取到的事件；没有待发记录时为空
     */
    java.util.Optional<ClaimedEvent> claimNext(int lease);

    void markDelivered(UUID outboxId);

    void scheduleRetry(UUID outboxId, int attempts, Instant nextRetryAt);

    /**
     * 已领取的事件。
     *
     * @param attempts 本次领取后的尝试次数（从 1 开始）
     */
    record ClaimedEvent(UUID outboxId, UUID eventId, String eventType, String payload, int attempts, String destination) {
        public ClaimedEvent(UUID outboxId,UUID eventId,String eventType,String payload,int attempts){
            this(outboxId,eventId,eventType,payload,attempts,"G6");
        }
    }
}
