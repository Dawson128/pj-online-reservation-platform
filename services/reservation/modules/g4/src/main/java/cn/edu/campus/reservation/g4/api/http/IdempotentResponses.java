package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.IdempotentWriteExecutor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.UUID;

final class IdempotentResponses {
    private IdempotentResponses() { }

    static UUID key(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders("Idempotency-Key"));
        if (values.size() != 1 || !values.getFirst().matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new IllegalArgumentException("Idempotency-Key 必须是单个 UUID");
        }
        return UUID.fromString(values.getFirst());
    }

    static ResponseEntity<JsonNode> of(IdempotentWriteExecutor.Result result) {
        return ResponseEntity.status(result.status())
                .header("Idempotency-Replayed", Boolean.toString(result.replayed()))
                .header("X-Trace-Id", result.body().path("traceId").asString()).body(result.body());
    }
}
