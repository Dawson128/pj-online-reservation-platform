package cn.edu.campus.maintenance.g3.persistence;

import cn.edu.campus.maintenance.g3.application.*;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Real G3 application/DB/worker. Controlled G4/G5 HTTP tests uncertainty; it is not full cross-service acceptance. */
class WorkServiceFlowIT {
    private static WorkStore store;
    private static G3Codecs json;
    private HttpServer provider;
    private ExecutorService executor;
    private WorkService service;
    private WorkWorker worker;
    private final Map<UUID, JsonNode> facts=new ConcurrentHashMap<>();
    private final AtomicInteger claimWrites=new AtomicInteger();
    private final AtomicBoolean loseActiveReply=new AtomicBoolean();
    private final UUID room=UUID.randomUUID(), reporter=UUID.randomUUID(), repairer=UUID.randomUUID(), admin=UUID.randomUUID();

    @BeforeAll static void database() {
        WorkPersistenceIT.initialize();
        store=WorkPersistenceIT.store;
        json=WorkPersistenceIT.codecs;
    }
    @BeforeEach void start() throws Exception {
        provider=HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        executor=Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(executor);
        provider.createContext("/", this::depend);
        provider.start();
        String base="http://127.0.0.1:"+provider.getAddress().getPort();
        String token="t".repeat(32);
        var env=new MockEnvironment()
                .withProperty("G4_BASE_URL", base).withProperty("G5_AUTH_BASE_URL", base).withProperty("G6_BASE_URL", base)
                .withProperty("G4_SERVICE_G3_TOKEN", token).withProperty("G5_SERVICE_G3_TOKEN", token).withProperty("G6_SERVICE_G3_TOKEN", token);
        var resources=new WorkResources(json, env);
        var access=new WorkAccess(resources);
        service=new WorkService(store, json, access, resources);
        worker=new WorkWorker(store, service, resources, (producer, raw) ->
                new cn.edu.campus.maintenance.g6.api.EventIntakePort.Receipt(UUID.randomUUID(), true, false));
    }
    @AfterEach void stop() { provider.stop(0); executor.shutdownNow(); }

    @Test void reportDoesNotCreateAClaimAndReplayKeepsTheOriginalOrder() {
        var actor=actor(reporter, "workorder:report", "workorder:read-own", "workorder:cancel");
        UUID key=UUID.randomUUID();
        var input=createBody();
        var first=service.create(actor, key, input);
        assertEquals(201, first.status());
        UUID id=UUID.fromString(json.tree(first.body()).path("data").path("id").asString());
        assertEquals("SUBMITTED", json.tree(first.body()).path("data").path("status").asString());
        assertEquals(0, claimWrites.get());
        var replay=service.create(actor, key, input);
        assertTrue(replay.replayed());
        var changed=new HashMap<>(input); changed.put("description", "另一段描述");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(WorkFailure.class, ()->service.create(actor, key, changed)).code());
        assertEquals(WorkOrder.Status.SUBMITTED, store.find(id).orElseThrow().status());
        assertEquals(WorkOrder.ClaimState.ABSENT, store.find(id).orElseThrow().claim().state());
    }
    @Test void unknownStartStaysStartingUntilTheOriginalClaimIsConfirmed() {
        UUID id=openAssigned();
        var started=service.mutate(actor(repairer, "workorder:repair", "workorder:read-assigned"), id, UUID.randomUUID(), "start", Map.of("expectedVersion","2"));
        assertEquals(202, started.status());
        UUID operation=store.find(id).orElseThrow().currentOperationId();
        loseActiveReply.set(true);
        worker.run(operation);
        assertEquals(WorkOrder.Status.STARTING, store.find(id).orElseThrow().status());
        assertEquals("RETRY_WAIT", store.operation(operation).orElseThrow().status());
        WorkPersistenceIT.jdbc.update("update m3.g3_operation set next_retry_at=clock_timestamp()-interval '1 second' where id=?", operation);
        worker.run(operation);
        assertEquals(WorkOrder.Status.REPAIRING, store.find(id).orElseThrow().status());
        assertEquals("SUCCEEDED", store.operation(operation).orElseThrow().status());
        assertTrue(claimWrites.get()>=1);
        assertNotNull(store.find(id).orElseThrow().firstRepairStartedAt());
    }
    @Test void actualRepairerCannotAcceptAndFailedAcceptanceReturnsToRepair() {
        UUID id=repairing();
        var repairActor=actor(repairer, "workorder:repair", "workorder:read-assigned");
        service.mutate(repairActor, id, UUID.randomUUID(), "complete", Map.of("expectedVersion", Long.toString(store.find(id).orElseThrow().version()), "completionNote", "已修复"));
        assertEquals(WorkOrder.Status.PENDING_ACCEPTANCE, store.find(id).orElseThrow().status());
        assertEquals("SELF_REVIEW_FORBIDDEN", assertThrows(WorkFailure.class, ()->service.mutate(
                actor(repairer, "workorder:accept", "workorder:repair"), id, UUID.randomUUID(), "acceptance",
                Map.of("expectedVersion", Long.toString(store.find(id).orElseThrow().version()), "passed", true, "reason", "自验"))).code());
        var returned=service.mutate(actor(admin, "workorder:accept", "workorder:read"), id, UUID.randomUUID(), "acceptance",
                Map.of("expectedVersion", Long.toString(store.find(id).orElseThrow().version()), "passed", false, "reason", "未修好"));
        assertEquals(200, returned.status());
        assertEquals(WorkOrder.Status.REPAIRING, store.find(id).orElseThrow().status());
        assertEquals(WorkOrder.ClaimState.ACTIVE, store.find(id).orElseThrow().claim().state());
    }

    private UUID openAssigned() {
        UUID id=UUID.fromString(json.tree(service.create(actor(reporter, "workorder:report", "workorder:read-own"), UUID.randomUUID(), createBody()).body()).path("data").path("id").asString());
        service.mutate(actor(admin, "workorder:assign", "workorder:read"), id, UUID.randomUUID(), "assign",
                Map.of("expectedVersion","1", "reason", "首次派单", "assigneeId", repairer.toString()));
        return id;
    }
    private UUID repairing() {
        UUID id=openAssigned();
        service.mutate(actor(repairer, "workorder:repair", "workorder:read-assigned"), id, UUID.randomUUID(), "start", Map.of("expectedVersion","2"));
        worker.run(store.find(id).orElseThrow().currentOperationId());
        return id;
    }
    private Map<String,Object> createBody() {
        return new LinkedHashMap<>(Map.of("roomId", room.toString(), "category", "ELECTRICITY", "description", "插座松动",
                "contact", Map.of("name", "合成联系人", "value", "qa@example.invalid")));
    }
    private WorkAccess.Context actor(UUID id, String... actions) {
        var grants=Arrays.stream(actions).map(action->new CampusPrincipal.Grant(action, Map.of("kind","ROOM","roomId", room.toString()))).toList();
        return new WorkAccess.Context(new CampusPrincipal(id, "合成用户", UUID.randomUUID(), "1", "1", grants, false, "2030-01-01T00:00:00Z"),
                "s".repeat(32), UUID.randomUUID());
    }
    private void depend(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
        String path=exchange.getRequestURI().getPath();
        Object data; int status=200;
        Instant now=Instant.now();
        String checked=OffsetDateTime.ofInstant(now, ZoneOffset.ofHours(8)).toString();
        String until=OffsetDateTime.ofInstant(now.plusSeconds(5), ZoneOffset.ofHours(8)).toString();
        if(path.startsWith("/internal/rooms/")) {
            data=Map.of("room", Map.of("id", room.toString(), "code", "R01", "name", "合成教室", "enabled", true),
                    "checkedAt", checked, "intervalOpen", false);
        } else if(path.equals("/internal/authorization/check")) {
            var body=json.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), JsonNode.class);
            var items=new ArrayList<Map<String,Object>>();
            for(var check: body.path("checks")) {
                items.add(Map.of("checkId", check.path("checkId").asString(), "action", check.path("action").asString(),
                        "target", Map.of("kind","ROOM","roomId", room.toString()), "allowed", true, "roomVersion", "1"));
            }
            data=Map.of("actorId", body.path("actorUserId").asString(), "accountVersion", "1", "permissionVersion", "1",
                    "checkedAt", checked, "validUntil", until, "items", items);
        } else if(path.equals("/internal/maintenance/assignee-eligibility")) {
            data=Map.of("eligible", true, "checkedAt", checked, "validUntil", until);
        } else if(path.equals("/internal/authorization/eligibility")) {
            data=Map.of("eligible", true, "checkedAt", checked, "validUntil", until);
        } else if(path.startsWith("/internal/claims/M3/")) {
            UUID source=UUID.fromString(path.substring("/internal/claims/M3/".length()));
            var cmd=json.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), JsonNode.class);
            boolean active="ACTIVE".equals(cmd.path("desiredState").asString());
            if(active && loseActiveReply.getAndSet(false)) { status=503; data=Map.of("code","DEPENDENCY_UNAVAILABLE"); }
            else {
                if(active) claimWrites.incrementAndGet();
                data=Map.of("source", Map.of("type","REPAIR","id", source.toString()), "claimId", UUID.randomUUID().toString(),
                        "state", active?"ACTIVE":"RELEASED", "effectiveAt", checked, "effectiveApprovedAt", active?checked:"",
                        "resultVersion", cmd.path("sourceVersion").asString(), "impactCount", 0, "reason", "合成资源结果");
                facts.put(source, json.tree(data));
            }
        } else if(path.equals("/internal/claims/query")) {
            var body=json.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), JsonNode.class);
            var items=new ArrayList<Map<String,Object>>();
            for(var id: body.path("sourceIds")) {
                UUID source=UUID.fromString(id.asString());
                var item=new LinkedHashMap<String,Object>();
                item.put("sourceId", source.toString());
                item.put("result", facts.get(source));
                items.add(item);
            }
            data=Map.of("items", items, "asOf", checked);
        } else if(path.startsWith("/internal/operations/")) {
            status=403; data=Map.of("code","FORBIDDEN");
        } else { status=404; data=Map.of("code","NOT_FOUND"); }
        byte[] bytes=json.json(status==200?Map.of("data", data, "traceId", UUID.randomUUID()):data).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
