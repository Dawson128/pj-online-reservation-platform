package cn.edu.campus.maintenance.g6;

import com.fasterxml.jackson.databind.*;
import com.networknt.schema.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import static cn.edu.campus.maintenance.g6.G6Error.check;

@Component @Profile("!shell")
class EventIntake {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ServiceCalls calls;
    private final JsonSchema schema;
    private final JsonNode registry;
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    EventIntake(JdbcTemplate db,TransactionTemplate tx,ServiceCalls calls) throws Exception {
        this.db=db;this.tx=tx;this.calls=calls;
        try(var input=getClass().getResourceAsStream("/g6/events/IncomingNotificationEvent.schema.json");
            var manifest=getClass().getResourceAsStream("/g6/events/notification-registry.json")){
            schema=JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(input,SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
            registry=json.readTree(manifest);
        }
    }

    JsonNode validate(String producer,String raw){
        try {
            var e=json.readTree(raw);
            check(e.path("schemaVersion").isIntegralNumber()&&schema.validate(e).isEmpty());
            var audit=e.get("audit");var source=e.get("aggregate");var payload=e.get("payload");
            String type=e.get("eventType").textValue();
            check(e.get("producer").asText().equals(producer));
            check(e.get("eventId").equals(audit.get("id"))&&source.equals(audit.get("source")));
            for(String field:List.of("producer","actorId","actorKind","roomId","operationId","traceId"))
                check(e.get(field).equals(audit.get(field)));
            check(audit.get("scopeKind").asText().equals(e.get("roomId").isNull()?"SYSTEM":"ROOM"));
            check(e.get("actorKind").asText().equals(e.get("actorId").isNull()?"SYSTEM":"USER"));
            check(Long.parseLong(e.get("aggregateVersion").textValue())>0);
            String key=registry.path(type).path("sourceKey").asText(null);
            if(key!=null)check(source.get("id").equals(payload.get(key)));
            if(type.equals("AuditRecorded")){
                String owner=switch(source.get("type").asText()){
                    case "PERSONAL" -> "G1";
                    case "WHOLE" -> "G2";
                    case "REPAIR" -> "G3";
                    case "ADMIN" -> "G4";
                    case "ACCOUNT","CONFIG" -> "G5";
                    default -> producer;
                };
                boolean ledger="G4".equals(producer)&&(Set.of("WHOLE","REPAIR","ADMIN").contains(source.get("type").asText())
                            ||"PERSONAL".equals(source.get("type").asText())&&"CLAIM_HISTORY_RECONCILE".equals(audit.get("action").asText()))
                        &&Set.of("G4-I04","G4-I05","G4-P08","G4-P10","G4-P11","G4-P12","G4-P13","CLAIM_HISTORY_RECONCILE")
                            .contains(audit.get("action").asText())
                        &&audit.get("after").size()==1
                        &&java.util.stream.Stream.concat(java.util.stream.StreamSupport.stream(audit.get("before").spliterator(),false),
                            java.util.stream.StreamSupport.stream(audit.get("after").spliterator(),false))
                            .allMatch(field->"claim.state".equals(field.path("name").asText()));
                check(producer.equals(owner)||ledger);
            } else check(audit.get("result").asText().equals("SUCCESS"));
            if(type.equals("ConfigChanged"))check(payload.get("configVersion").equals(e.get("aggregateVersion"))
                    &&payload.get("effectiveAt").equals(audit.get("effectiveAt")));
            if(type.equals("ApprovalTaskOpened")){
                Set<JsonNode> actors=new HashSet<>();
                payload.get("excludedActorIds").forEach(actors::add);
                check(actors.size()==payload.get("level").asInt()&&actors.contains(payload.get("applicantId")));
            }
            return e;
        }catch(Exception ex){throw G6Error.invalid();}
    }

    record Receipt(UUID eventId,boolean accepted,boolean duplicate){}

    Receipt accept(String producer,String raw){
        var event=validate(producer,raw);
        UUID id=UUID.fromString(event.get("eventId").asText());
        var existing=duplicate(id,raw);
        if(existing!=null)return existing;
        boolean mail=!Set.of("AuditRecorded","ClaimInvalidated","MaintenanceImpactApplied","ConfigChanged")
                .contains(event.get("eventType").asText());
        var config=mail?calls.config():null;
        UUID room=event.get("roomId").isNull()?null:UUID.fromString(event.get("roomId").asText());
        return tx.execute(t->{
            if(db.update("insert into g6_inbox(event_id,envelope) values (?,?::jsonb) on conflict do nothing",id,raw)==0)
                return duplicate(id,raw);
            var audit=event.get("audit");
            db.update("insert into g6_audit_event(id,room_id,processed_at,audit) values (?,?,?::timestamptz,?::jsonb)",
                    id,room,audit.get("processedAt").asText(),audit.toString());
            if(mail)db.update("insert into g6_operation(id,event_id,room_id,config_version,retry_limit) values (?,?,?,?,?)",
                    UUID.randomUUID(),id,room,config.version(),config.retries());
            return new Receipt(id,true,false);
        });
    }

    private Receipt duplicate(UUID id,String raw){
        var result=db.queryForList("select envelope=?::jsonb from g6_inbox where event_id=?",Boolean.class,raw,id);
        if(result.isEmpty())return null;
        check(result.getFirst());
        return new Receipt(id,true,true);
    }
}
