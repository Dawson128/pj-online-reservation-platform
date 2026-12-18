package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g1.api.ReservationTypes.TxContext;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 生成 G4 事件信封（E01 / E02）。
 *
 * <p>契约要求事件信封字段较多（含 17 个审计字段），手拼字符串几乎一定会漏字段或写错类型。
 * 这里用 Map + Jackson 生成，字段与 {@code contracts/events/g4/*.schema.json} 一一对应。
 *
 * <p>每条事件的 {@code audit.id} 必须等于 {@code eventId}——这是契约里的硬约束，
 * 生成时由同一变量赋值，不给"抄错"留机会。
 */
@Component
@Profile("!shell")
public class G4EventFactory {

    public static final String CLAIM_INVALIDATED = "ClaimInvalidated";
    public static final String MAINTENANCE_IMPACT_APPLIED = "MaintenanceImpactApplied";

    /** 生成结果：eventId 供发件箱行使用，payload 是完整信封；二者必须成对出现，不得分开构造。 */
    public record BuiltEvent(UUID eventId, String payload) {
        public BuiltEvent {
            Objects.requireNonNull(eventId, "eventId 不能为空");
            Objects.requireNonNull(payload, "payload 不能为空");
        }
    }

    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ObjectMapper json;

    public G4EventFactory(ObjectMapper json) {
        this.json = Objects.requireNonNull(json, "json 不能为空");
    }

    /**
     * E01：维护导致某条整室占用失效。
     *
     * @param command        造成失效的维修命令
     * @param invalidated    被失效的 WHOLE 台账记录（调用时仍是失效前的快照）
     * @param ledgerVersion  失效后的台账版本
     */
    public BuiltEvent claimInvalidated(SourceClaimCommand.Create command, ClaimRecord invalidated, long ledgerVersion) {
        UUID eventId = UUID.randomUUID();
        String occurredAt = time(command.now());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("applicationId", invalidated.sourceId().toString());
        payload.put("claimId", invalidated.id().toString());
        payload.put("maintenanceSource", ref("REPAIR", command.sourceId()));
        payload.put("effectiveAt", occurredAt);
        payload.put("reason", truncate(command.reason()));
        payload.put("ledgerVersion", Long.toString(ledgerVersion));
        payload.put("sourceVersion", Long.toString(invalidated.sourceVersion()));

        Map<String, Object> envelope = envelope(
                eventId, CLAIM_INVALIDATED, ref("WHOLE", invalidated.sourceId()),
                Long.toString(ledgerVersion), context(command), occurredAt);
        envelope.put("audit", audit(eventId, ref("WHOLE", invalidated.sourceId()), context(command), occurredAt,
                "G4-I04", "claim.state", "ACTIVE", "INVALIDATED", "SUCCESS", null));
        envelope.put("payload", payload);
        return new BuiltEvent(eventId, write(envelope));
    }

    /**
     * E02：维护影响整体生效，集中审计用。
     *
     * @param command              维修命令
     * @param affectedWholeCount   被失效的整室申请数
     * @param affectedPersonalCount 被系统取消的个人预约数
     */
    public BuiltEvent maintenanceImpactApplied(SourceClaimCommand.Create command,
                                               int affectedWholeCount,
                                               int affectedPersonalCount) {
        UUID eventId = UUID.randomUUID();
        String occurredAt = time(command.now());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", ref("REPAIR", command.sourceId()));
        payload.put("affectedPersonalCount", affectedPersonalCount);
        payload.put("affectedWholeCount", affectedWholeCount);
        payload.put("effectiveAt", occurredAt);
        payload.put("reason", truncate(command.reason()));

        Map<String, Object> envelope = envelope(
                eventId, MAINTENANCE_IMPACT_APPLIED, ref("REPAIR", command.sourceId()),
                "1", context(command), occurredAt);
        envelope.put("audit", audit(eventId, ref("REPAIR", command.sourceId()), context(command), occurredAt,
                "G4-I04", "maintenance.impact", null, null, "SUCCESS", null));
        envelope.put("payload", payload);
        return new BuiltEvent(eventId, write(envelope));
    }

    /** 事件 ID 需要暴露给发件箱记录，与信封内 eventId 必须一致。 */
    public static UUID newEventId() {
        return UUID.randomUUID();
    }

    private record EventContext(UUID roomId, UUID actorId, UUID operationId, UUID traceId, String reason) {}
    private static EventContext context(SourceClaimCommand.Create c) {
        return new EventContext(c.roomId(), c.actorId(), c.operationId(), c.traceId(), c.reason());
    }

    public BuiltEvent adminImpact(TxContext tx, UUID source, ClaimRecord whole, String reason, int personal, int count, String action) {
        UUID id = UUID.randomUUID();
        var ctx = new EventContext(tx.roomId(), tx.actorId(), tx.transactionId(), tx.traceId(), reason);
        var admin = ref("ADMIN", source);
        var aggregate = whole==null ? admin : ref("WHOLE", whole.sourceId());
        String at = time(tx.lockedAt());
        String version = whole==null ? "1" : Long.toString(whole.version()+1);
        var event = envelope(id, whole==null ? MAINTENANCE_IMPACT_APPLIED : CLAIM_INVALIDATED, aggregate, version, ctx, at);
        event.put("audit", audit(id, aggregate, ctx, at, action, whole==null ? null : "claim.state",
                "ACTIVE", "INVALIDATED", "SUCCESS", null));
        event.put("payload", whole==null
                ? Map.of("source", admin, "affectedPersonalCount",personal,"affectedWholeCount",count,"effectiveAt",at,"reason",reason)
                : Map.of("applicationId",whole.sourceId(),"claimId",whole.id(),"maintenanceSource",admin,"effectiveAt",at,
                         "reason",reason,"ledgerVersion",version,"sourceVersion",Long.toString(whole.sourceVersion())));
        return new BuiltEvent(id, write(event));
    }

    public BuiltEvent historyAudit(ClaimRecord claim,cn.edu.campus.reservation.g4.domain.model.ClaimState before,
            cn.edu.campus.reservation.g4.domain.model.ClaimState after,Instant effective,Instant processed,
            UUID operation,long sourceVersion,UUID actor,UUID trace,String action){
        UUID id=UUID.randomUUID();
        var source=ref(claim.sourceType().name(),claim.sourceId());
        var ctx=new EventContext(claim.roomId(),actor,operation,trace,"Resource claim state transition");
        var event=envelope(id,"AuditRecorded",source,Long.toString(sourceVersion),ctx,time(processed));
        var audit=audit(id,source,ctx,time(effective),action,"claim.state",before==null?null:before.name(),after.name(),"SUCCESS",null);
        audit.put("processedAt",time(processed));event.put("audit",audit);event.put("payload",Map.of());
        return new BuiltEvent(id,write(event));
    }

    private Map<String, Object> envelope(UUID eventId, String eventType, Map<String, Object> aggregate,
                                         String aggregateVersion, EventContext command,
                                         String occurredAt) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", eventId.toString());
        envelope.put("eventType", eventType);
        envelope.put("schemaVersion", 1);
        envelope.put("producer", "G4");
        envelope.put("aggregate", aggregate);
        envelope.put("aggregateVersion", aggregateVersion);
        envelope.put("roomId", command.roomId().toString());
        envelope.put("occurredAt", occurredAt);
        envelope.put("actorId", command.actorId() == null ? null : command.actorId().toString());
        envelope.put("actorKind", command.actorId() == null ? "SYSTEM" : "USER");
        envelope.put("traceId", command.traceId().toString());
        envelope.put("operationId", command.operationId().toString());
        return envelope;
    }

    private Map<String, Object> audit(UUID eventId, Map<String, Object> source, EventContext command,
                                      String occurredAt, String action, String field,
                                      String beforeValue, String afterValue,
                                      String result, String errorCode) {
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("id", eventId.toString());
        audit.put("producer", "G4");
        audit.put("source", source);
        audit.put("roomId", command.roomId().toString());
        audit.put("scopeKind", "ROOM");
        audit.put("actorId", command.actorId() == null ? null : command.actorId().toString());
        audit.put("actorKind", command.actorId() == null ? "SYSTEM" : "USER");
        audit.put("action", action);
        audit.put("before", field == null ? List.of() : List.of(fieldValue(field, beforeValue)));
        audit.put("after", field == null ? List.of() : List.of(fieldValue(field, afterValue)));
        audit.put("reason", truncate(command.reason()));
        audit.put("result", result);
        audit.put("errorCode", errorCode);
        audit.put("effectiveAt", occurredAt);
        audit.put("processedAt", occurredAt);
        audit.put("traceId", command.traceId().toString());
        audit.put("operationId", command.operationId().toString());
        return audit;
    }

    private static Map<String, Object> fieldValue(String name, String value) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("value", value);
        return field;
    }

    private static Map<String, Object> ref(String type, UUID id) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("type", type);
        ref.put("id", id.toString());
        return ref;
    }

    private static String time(Instant instant) {
        return TIMESTAMP.format(instant.atZone(ZONE));
    }

    private static String truncate(String reason) {
        return reason.codePointCount(0, reason.length()) > 1000
                ? reason.substring(0, reason.offsetByCodePoints(0, 1000)) : reason;
    }

    private String write(Map<String, Object> envelope) {
        return json.writeValueAsString(envelope);
    }
}
