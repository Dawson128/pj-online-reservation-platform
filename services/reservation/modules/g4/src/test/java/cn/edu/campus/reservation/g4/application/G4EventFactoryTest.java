package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件信封生成测试。
 *
 * <p>这里只校验"信封形状"（必填字段、类型、ID 一致性），不做全文快照比对——
 * 快照会在无关字段变化时频繁失败。字段齐全性由契约 schema 定义，实现必须逐项对上。
 */
class G4EventFactoryTest {

    private final ObjectMapper json = new ObjectMapper();
    private final G4EventFactory factory = new G4EventFactory(json);

    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID REPAIR_SOURCE = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID WHOLE_SOURCE = UUID.fromString("55555555-5555-4555-8555-555555555556");
    private static final UUID OPERATION = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID ACTOR = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");

    private static SourceClaimCommand.Create repair() {
        return new SourceClaimCommand.Create(
                SourceType.REPAIR, REPAIR_SOURCE, ROOM, OPERATION, "a".repeat(64), 3, ACTOR, NOW,
                NOW, null, "空调检修");
    }

    private static ClaimRecord wholeClaim() {
        return new ClaimRecord(
                UUID.fromString("77777777-7777-4777-8777-777777777777"), 2L, ROOM, null,
                SourceType.WHOLE, WHOLE_SOURCE, NOW, NOW.plusSeconds(7200),
                ClaimState.ACTIVE, NOW, null, "整室批准", null, 5L, UUID.randomUUID());
    }

    @Test
    void claimInvalidatedCarriesEveryRequiredEnvelopeField() {
        var built = factory.claimInvalidated(repair(), wholeClaim(), 3L);
        var node = json.readTree(built.payload());

        Set<String> required = Set.of("eventId", "eventType", "schemaVersion", "producer", "aggregate",
                "aggregateVersion", "roomId", "occurredAt", "actorId", "actorKind", "traceId",
                "operationId", "audit", "payload");
        required.forEach(field -> assertTrue(node.has(field), "缺少信封字段：" + field));
        assertFalse(node.propertyNames().stream().anyMatch(name -> !required.contains(name)),
                "信封不应出现契约未定义的字段");

        assertEquals("ClaimInvalidated", node.path("eventType").asString());
        assertEquals(node.path("eventId").asString(), node.path("audit").path("id").asString(),
                "audit.id 必须等于 eventId，否则审计无法与事件对齐");
        assertEquals("WHOLE", node.path("aggregate").path("type").asString());
        assertEquals("3", node.path("aggregateVersion").asString());
        assertEquals("WHOLE", node.path("audit").path("source").path("type").asString());
        assertEquals("ACTIVE", node.path("audit").path("before").get(0).path("value").asString());
        assertEquals("INVALIDATED", node.path("audit").path("after").get(0).path("value").asString());
    }

    @Test
    void claimInvalidatedPayloadPointsAtApplicationAndClaim() {
        var built = factory.claimInvalidated(repair(), wholeClaim(), 3L);
        var payload = json.readTree(built.payload()).path("payload");

        assertEquals(WHOLE_SOURCE.toString(), payload.path("applicationId").asString(),
                "G2 需要按申请 ID 收敛，不能给台账 ID");
        assertEquals("77777777-7777-4777-8777-777777777777", payload.path("claimId").asString());
        assertEquals("REPAIR", payload.path("maintenanceSource").path("type").asString());
        assertEquals("3", payload.path("ledgerVersion").asString(), "版本必须序列化为字符串");
        assertEquals("5", payload.path("sourceVersion").asString());
    }

    @Test
    void maintenanceImpactCountsAreNumbersAndRequired() {
        var built = factory.maintenanceImpactApplied(repair(), 2, 0);
        var node = json.readTree(built.payload());
        var payload = node.path("payload");

        assertTrue(payload.path("affectedWholeCount").isNumber());
        assertEquals(2, payload.path("affectedWholeCount").asInt());
        assertEquals(0, payload.path("affectedPersonalCount").asInt());
        assertEquals("REPAIR", payload.path("source").path("type").asString());
        assertEquals(node.path("eventId").asString(), node.path("audit").path("id").asString());
    }

    @Test
    void systemActorIsMarkedAsSystem() {
        SourceClaimCommand.Create systemCommand = new SourceClaimCommand.Create(
                SourceType.REPAIR, REPAIR_SOURCE, ROOM, OPERATION, "a".repeat(64), 3, null, NOW,
                NOW, null, "系统巡检封锁");
        var node = json.readTree(factory.claimInvalidated(systemCommand, wholeClaim(), 3L).payload());

        assertEquals("SYSTEM", node.path("actorKind").asString());
        assertTrue(node.path("actorId").isNull());
    }
}
