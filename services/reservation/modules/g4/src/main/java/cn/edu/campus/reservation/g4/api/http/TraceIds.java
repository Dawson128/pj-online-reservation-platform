package cn.edu.campus.reservation.g4.api.http;

import jakarta.servlet.http.HttpServletRequest;

import java.util.UUID;

/** traceId 的统一来源：优先用上游传入的 X-Trace-Id，缺失时才生成。 */
final class TraceIds {

    private static final String HEADER = "X-Trace-Id";

    private TraceIds() {
    }

    static UUID of(HttpServletRequest request) {
        String value = request.getHeader(HEADER);
        if (value != null) {
            try {
                return UUID.fromString(value.trim());
            } catch (IllegalArgumentException invalid) {
                // 上游传了非法值：落到生成，不因一个坏 header 让请求失败
            }
        }
        return UUID.randomUUID();
    }
}
