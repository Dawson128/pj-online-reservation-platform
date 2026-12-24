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
    private WorkAccess access;
    private final AtomicBoolean terminalClaim=new AtomicBoolean();
    private final Set<UUID> deniedRooms=ConcurrentHashMap.newKeySet();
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
        access=new WorkAccess(resources);
        service=new WorkService(store, json, access, resources);
        worker=new WorkWorker(store, service, resources, (producer, raw) ->
                new cn.edu.campus.maintenance.g6.api.EventIntakePort.Receipt(UUID.fromString(json.tree(json.read(raw,Object.class)).path("eventId").asString()), true, false));
    }
    @AfterEach void stop() { worker.close(); provider.stop(0); executor.shutdownNow(); }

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
    @Test void expiredOperationLeaseIsReclaimedAndStaleWorkersCannotOverwriteSuccess() {
        UUID id=openAssigned();
        service.mutate(actor(repairer,"workorder:repair"),id,UUID.randomUUID(),"start",Map.of("expectedVersion","2"));
        var operation=store.operation(store.find(id).orElseThrow().currentOperationId()).orElseThrow();
        UUID old=UUID.randomUUID(), next=UUID.randomUUID();
        assertTrue(service.markRunning(operation,old));
        assertFalse(service.markRunning(operation,next));
        WorkPersistenceIT.jdbc.update("update m3.g3_operation set lease_until=clock_timestamp()-interval '1 second' where id=?",operation.id());
        assertTrue(store.readyOperations(1000).contains(operation.id()));
        assertTrue(service.markRunning(operation,next));
        var fact=new WorkOrder.ClaimCheck(WorkOrder.ClaimState.ACTIVE,UUID.randomUUID(),store.now(),store.now(),store.now(),true,null,Long.toString(operation.sourceVersion()));
        service.confirm(operation,old,fact);
        assertEquals(WorkOrder.Status.STARTING,store.find(id).orElseThrow().status());
        service.retryLater(operation,old,"DEPENDENCY_UNAVAILABLE","stale callback",false);
        assertEquals("RUNNING",store.operation(operation.id()).orElseThrow().status());
        service.confirm(operation,next,fact);
        service.retryLater(operation,old,"DEPENDENCY_UNAVAILABLE","stale failure",false);
        assertEquals("SUCCEEDED",store.operation(operation.id()).orElseThrow().status());
        assertFalse(service.markRunning(operation,UUID.randomUUID()));
        assertEquals(WorkOrder.Status.REPAIRING,store.find(id).orElseThrow().status());
    }
    @Test void expiredStartReplayReturnsTheActualSucceededOriginalOperation() {
        UUID id=openAssigned(), key=UUID.randomUUID();
        var repair=actor(repairer,"workorder:repair");
        service.mutate(repair,id,key,"start",Map.of("expectedVersion","2"));
        UUID op=store.find(id).orElseThrow().currentOperationId();
        worker.run(op);
        assertEquals("SUCCEEDED",store.operation(op).orElseThrow().status());
        WorkPersistenceIT.jdbc.update("update m3.g3_idempotency_response set expires_at=clock_timestamp()-interval '1 second' where actor_id=? and request_key=?",repairer,key);
        var replay=service.mutate(repair,id,key,"start",Map.of("expectedVersion","2"));
        assertTrue(replay.replayed());
        var data=json.tree(replay.body()).path("data");
        assertEquals(op.toString(),data.path("operation").path("id").asString());
        assertEquals("SUCCEEDED",data.path("operation").path("status").asString());
        assertEquals("NONE",data.path("operation").path("phase").asString());
        assertEquals("REPAIRING",data.path("record").path("status").asString());
    }
    @Test void managerActionsArePreparedBeforeBothWriteAndSnapshotTransactions() {
        var manager=actor(admin,"workorder:report","workorder:read-own","workorder:read","workorder:assign");
        var created=service.create(manager,UUID.randomUUID(),createBody());
        assertTrue(json.tree(created.body()).path("data").path("allowedActions").toString().contains("workorder:assign"));
        var listed=service.list(manager,Map.of("view","MANAGED"),1,100);
        assertTrue(json.tree(listed).path("items").get(0).path("allowedActions").toString().contains("workorder:assign"));
    }
    @Test void onlyAnExactEventReceiptCompletesDeliveryAndOldOutboxLeasesAreFenced() {
        UUID id=UUID.fromString(json.tree(service.create(actor(reporter,"workorder:report"),UUID.randomUUID(),createBody()).body()).path("data").path("id").asString());
        UUID outbox=WorkPersistenceIT.jdbc.queryForObject("select o.id from m3.g3_outbox o join m3.g3_event e on e.event_id=o.event_id where e.source_id=? limit 1",UUID.class,id);
        var item=store.outbox(outbox).orElseThrow();
        UUID old=UUID.randomUUID(), next=UUID.randomUUID();
        assertTrue(store.claimOutbox(outbox,old));
        assertFalse(store.claimOutbox(outbox,next));
        WorkPersistenceIT.jdbc.update("update m3.g3_outbox set lease_until=clock_timestamp()-interval '1 second' where id=?",outbox);
        assertTrue(store.readyOutbox(10000).stream().anyMatch(row->row.id().equals(outbox)));
        assertTrue(store.claimOutbox(outbox,next));
        assertFalse(store.finishOutbox(outbox,old,true,false,null));
        assertTrue(store.finishOutbox(outbox,next,true,false,null));
        assertFalse(store.finishOutbox(outbox,old,false,false,null));
        assertEquals("DELIVERED",store.outbox(outbox).orElseThrow().status());
        UUID secondId=UUID.fromString(json.tree(service.create(actor(reporter,"workorder:report"),UUID.randomUUID(),createBody()).body()).path("data").path("id").asString());
        UUID second=WorkPersistenceIT.jdbc.queryForObject("select o.id from m3.g3_outbox o join m3.g3_event e on e.event_id=o.event_id where e.source_id=? limit 1",UUID.class,secondId);
        try(var wrong=new WorkerScope(new WorkWorker(store,service,new WorkResources(json,new MockEnvironment()),
                (producer,raw)->new cn.edu.campus.maintenance.g6.api.EventIntakePort.Receipt(UUID.randomUUID(),true,false)))) {
            wrong.worker.deliver(store.outbox(second).orElseThrow());
        }
        assertEquals("RETRY_WAIT",store.outbox(second).orElseThrow().status());
    }
    private record WorkerScope(WorkWorker worker) implements AutoCloseable { public void close(){worker.close();} }
    @Test void historicalActiveCannotOverrideCurrentTerminalClaimAndRecoveryIsIdempotent() {
        UUID id=openAssigned();
        service.mutate(actor(repairer,"workorder:repair"),id,UUID.randomUUID(),"start",Map.of("expectedVersion","2"));
        UUID operation=store.find(id).orElseThrow().currentOperationId();
        terminalClaim.set(true);
        facts.put(id,json.tree(Map.of("source",Map.of("type","REPAIR","id",id.toString()),"claimId",UUID.randomUUID(),
                "state","INVALIDATED","effectiveAt",Instant.now().toString(),"resultVersion","2")));
        worker.run(operation);
        assertEquals(WorkOrder.Status.STARTING,store.find(id).orElseThrow().status());
        var blocked=store.operation(operation).orElseThrow();
        assertEquals("BLOCKED",blocked.status());
        var manager=actor(admin,"operation:read","operation:recover");
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setCookies(new jakarta.servlet.http.Cookie("PJ_SESSION",manager.session()));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            var port=new WorkOperations(store,access,json);
            UUID key=UUID.randomUUID();
            var body=new HashMap<String,Object>(Map.of("expectedVersion",Long.toString(blocked.version()),"reason","依赖恢复后重排原命令"));
            var first=port.retry(manager.principal(),operation,body,key);
            assertEquals("PENDING",first.get("status"));
            assertEquals(json.tree(first),json.tree(port.retry(manager.principal(),operation,body,key)));
            var changed=new HashMap<>(body);changed.put("reason","另一个理由");
            assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(WorkFailure.class,()->port.retry(manager.principal(),operation,changed,key)).code());
            WorkPersistenceIT.jdbc.update("update m3.g3_idempotency_response set expires_at=clock_timestamp()-interval '1 second' where actor_id=? and request_key=?",admin,key);
            assertEquals("PENDING",port.retry(manager.principal(),operation,body,key).get("status"));
            assertEquals(blocked.version()+1,store.operation(operation).orElseThrow().version());
            assertEquals(blocked.sourceVersion(),store.operation(operation).orElseThrow().sourceVersion());
            assertEquals(1,WorkPersistenceIT.jdbc.queryForObject("select count(*) from m3.g3_event where source_id=? and envelope->'audit'->>'action'='G3-P14c'",Integer.class,id));
        } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    }
    @Test void scopedMetricsCountBeyondOnePageAndNeverIncludeAnotherRoomsOutbox() {
        UUID id=UUID.fromString(json.tree(service.create(actor(reporter,"workorder:report"),UUID.randomUUID(),createBody()).body()).path("data").path("id").asString());
        WorkPersistenceIT.jdbc.update("""
            insert into m3.g3_operation(id,version,work_order_id,room_id,source_version,actor_id,trace_id,command_kind,desired_state,
                phase,status,accepted_at,updated_at,attempt_count,request_digest,command)
            select gen_random_uuid(),1,?,?,2,?,gen_random_uuid(),'START','ACTIVE','STARTING','PENDING',clock_timestamp(),clock_timestamp(),0,?, '{}'::jsonb
            from generate_series(1,101)
            """,id,room,reporter,"a".repeat(64));
        UUID other=UUID.randomUUID();
        var order=WorkOrder.create(UUID.randomUUID(),reporter,other,"OTHER","另一房间",null,null,"OTHER","合成故障",new WorkOrder.Contact("合成","qa@example.invalid"),store.now());
        store.atomic(()->{store.insert(order);store.insertEvent(UUID.randomUUID(),"AuditRecorded",order.id(),1,other,store.now(),"{}");return null;});
        deniedRooms.addAll(store.roomIds());deniedRooms.remove(room);
        var manager=actor(admin,"operation:read");
        var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(new jakarta.servlet.http.Cookie("PJ_SESSION",manager.session()));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            var metrics=new WorkOperations(store,access,json).metrics(manager.principal(),null);
            assertEquals(102,json.tree(metrics).path("operations").path("pendingCount").asInt());
            assertEquals(1,json.tree(metrics).path("operations").path("outboxCount").asInt());
        } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    }
    @Test void blockedOutboxIsVisibleAndRecoveryRetainsTheOriginalEventAndPayload() {
        UUID id=UUID.fromString(json.tree(service.create(actor(reporter,"workorder:report"),UUID.randomUUID(),createBody()).body()).path("data").path("id").asString());
        UUID outbox=WorkPersistenceIT.jdbc.queryForObject("select o.id from m3.g3_outbox o join m3.g3_event e on e.event_id=o.event_id where e.source_id=? limit 1",UUID.class,id);
        var original=store.outbox(outbox).orElseThrow();
        UUID token=UUID.randomUUID();assertTrue(store.claimOutbox(outbox,token));
        assertTrue(store.finishOutbox(outbox,token,false,true,null));
        var blocked=store.outbox(outbox).orElseThrow();
        var manager=actor(admin,"operation:read","operation:recover");
        var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(new jakarta.servlet.http.Cookie("PJ_SESSION",manager.session()));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            var port=new WorkOperations(store,access,json);
            assertEquals("BLOCKED",port.get(manager.principal(),outbox).get("status"));
            UUID key=UUID.randomUUID();var body=Map.<String,Object>of("expectedVersion",Long.toString(blocked.version()),"reason","重新投递原事件");
            var first=port.retry(manager.principal(),outbox,body,key);
            assertEquals("PENDING",first.get("status"));
            assertEquals(json.tree(first),json.tree(port.retry(manager.principal(),outbox,body,key)));
            assertEquals(original.eventId(),store.outbox(outbox).orElseThrow().eventId());
            assertEquals(original.envelope(),store.outbox(outbox).orElseThrow().envelope());
            worker.deliver(store.outbox(outbox).orElseThrow());
            assertEquals("DELIVERED",store.outbox(outbox).orElseThrow().status());
            var done=store.outbox(outbox).orElseThrow();
            assertEquals("STATE_CONFLICT",assertThrows(WorkFailure.class,()->port.retry(manager.principal(),outbox,
                    Map.of("expectedVersion",Long.toString(done.version()),"reason","已送达不能重排"),UUID.randomUUID())).code());
        } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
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
                        "target", Map.of("kind","ROOM","roomId",check.path("target").path("roomId").asString()), "allowed", !deniedRooms.contains(UUID.fromString(check.path("target").path("roomId").asString())), "roomVersion", "1"));
            }
            data=Map.of("actorId", body.path("actorUserId").asString(), "accountVersion", "1", "permissionVersion", "1",
                    "checkedAt", checked, "validUntil", until, "items", items);
        } else if(path.equals("/internal/maintenance/assignee-eligibility")) {
            var input=json.read(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),JsonNode.class);
            String subject=path.endsWith("assignee-eligibility")?input.path("assigneeId").asString():input.path("subjectId").asString();
            data=Map.of("subjectId",subject,"eligible", true, "checkedAt", checked, "validUntil", until);
        } else if(path.equals("/internal/authorization/eligibility")) {
            var input=json.read(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),JsonNode.class);
            String subject=path.endsWith("assignee-eligibility")?input.path("assigneeId").asString():input.path("subjectId").asString();
            data=Map.of("subjectId",subject,"eligible", true, "checkedAt", checked, "validUntil", until);
        } else if(path.startsWith("/internal/claims/M3/")) {
            UUID source=UUID.fromString(path.substring("/internal/claims/M3/".length()));
            var cmd=json.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), JsonNode.class);
            boolean active="ACTIVE".equals(cmd.path("desiredState").asString());
            if(terminalClaim.get()) { status=409;data=Map.of("code","SOURCE_TERMINAL"); }
            else if(active && loseActiveReply.getAndSet(false)) { status=503; data=Map.of("code","DEPENDENCY_UNAVAILABLE"); }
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
            if(terminalClaim.get()) data=Map.of("kind","APPLIED","result",Map.of("state","ACTIVE","claimId",UUID.randomUUID(),"effectiveAt",checked,"resultVersion","2"));
            else { status=403; data=Map.of("code","FORBIDDEN"); }
        } else { status=404; data=Map.of("code","NOT_FOUND"); }
        byte[] bytes=json.json(status==200?Map.of("data", data, "traceId", UUID.randomUUID()):data).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
