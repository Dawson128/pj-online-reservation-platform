package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class WorkAccessTest {
    @Test void roomAuthorizationAcceptsG5ShanghaiOffsetAndRejectsExpiredFacts() throws Exception {
        UUID actor=UUID.randomUUID(), room=UUID.randomUUID();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/authorization/check", exchange -> {
            var body=JsonMapper.builder().build().readTree(exchange.getRequestBody());
            Instant now=Instant.now();
            String checked=OffsetDateTime.ofInstant(now, ZoneOffset.ofHours(8)).toString();
            String until=OffsetDateTime.ofInstant(now.plusSeconds(5), ZoneOffset.ofHours(8)).toString();
            var items=body.path("checks");
            var response=new StringBuilder("{\"data\":{\"actorId\":\""+actor+"\",\"accountVersion\":\"1\",\"permissionVersion\":\"1\",")
                    .append("\"checkedAt\":\"").append(checked).append("\",\"validUntil\":\"").append(until).append("\",\"items\":[");
            for(int i=0;i<items.size();i++) {
                if(i>0) response.append(',');
                var check=items.get(i);
                response.append("{\"checkId\":\"").append(check.path("checkId").asString()).append("\",\"action\":\"")
                        .append(check.path("action").asString()).append("\",\"target\":{\"kind\":\"ROOM\",\"roomId\":\"")
                        .append(room).append("\"},\"allowed\":true,\"roomVersion\":\"1\",\"reason\":null}");
            }
            response.append("]},\"traceId\":\"").append(UUID.randomUUID()).append("\"}");
            byte[] bytes=response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String token="t".repeat(32);
            var env=new MockEnvironment()
                    .withProperty("G5_AUTH_BASE_URL","http://127.0.0.1:"+server.getAddress().getPort())
                    .withProperty("G5_SERVICE_G3_TOKEN", token)
                    .withProperty("G4_SERVICE_G3_TOKEN", token)
                    .withProperty("G6_SERVICE_G3_TOKEN", token);
            var access=new WorkAccess(new WorkResources(new G3Codecs(JsonMapper.builder().build(),
                    "isolated-g3-test-key-not-a-production-credential"), env));
            var principal=new CampusPrincipal(actor, "合成管理员", UUID.randomUUID(), "1", "1",
                    List.of(new CampusPrincipal.Grant("workorder:assign", Map.of("kind","ROOM","roomId", room.toString()))),
                    false, "2030-01-01T00:00:00Z");
            var prepared=access.prepare(new WorkAccess.Context(principal, "s".repeat(32), UUID.randomUUID()),
                    List.of(room), List.of("workorder:assign"));
            assertTrue(prepared.allows(room, "workorder:assign"));
            prepared.fresh(Instant.now());
            assertEquals("AUTH_UNAVAILABLE", assertThrows(WorkFailure.class, ()->prepared.fresh(Instant.now().plusSeconds(10))).code());
        } finally { server.stop(0); }
    }
}
