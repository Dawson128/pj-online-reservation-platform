package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.IdempotentWriteExecutor;
import cn.edu.campus.reservation.g4.persistence.JdbcIdempotencyRepository;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Only for controller mapping tests. Real transactions and retries are verified by JdbcIdempotentWritesIT. */
final class IdempotencyHttpFixture {
    static IdempotentWriteExecutor newWrite() {
        var repository = mock(JdbcIdempotencyRepository.class);
        when(repository.lock(any(), any(), any(), any())).thenAnswer(call ->
                new JdbcIdempotencyRepository.Cached(call.getArgument(2), null, null, Instant.MAX));
        return new IdempotentWriteExecutor(repository, JsonMapper.builder().build(), Clock.systemUTC(),
                "controller-fixture-only-independent-key-123456789");
    }
}
