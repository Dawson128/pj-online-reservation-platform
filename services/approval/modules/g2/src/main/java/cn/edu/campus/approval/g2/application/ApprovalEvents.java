package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.G2Enabled;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import com.networknt.schema.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.stereotype.Component;
import java.util.*;

/** Validate the provider contracts and the equalities JSON Schema cannot express. */
@Component @G2Enabled
public class ApprovalEvents {
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JsonSchema invalidation,outgoing;
    public ApprovalEvents()throws java.io.IOException {
        var factory=JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);var config=SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        try(var incoming=getClass().getResourceAsStream("/g2/events/E01-claim-invalidated.schema.json");var all=getClass().getResourceAsStream("/g5/events/IncomingNotificationEvent.schema.json")){
            if(incoming==null||all==null)throw new IllegalStateException("G2 event provider schemas missing");invalidation=factory.getSchema(incoming,config);outgoing=factory.getSchema(all,config);
        }
    }
    public void outgoing(String raw){var event=validate(raw,outgoing);require("G2".equals(event.path("producer").asText())&&Set.of("AuditRecorded","ApprovalTaskOpened","ApprovalStatusChanged").contains(event.path("eventType").asText()));
        require("WHOLE".equals(event.path("aggregate").path("type").asText())||event.path("eventType").asText().equals("AuditRecorded")&&"SYSTEM".equals(event.path("aggregate").path("type").asText()));
        if(!event.path("eventType").asText().equals("AuditRecorded"))require(event.path("aggregate").path("id").equals(event.path("payload").path("applicationId")));
    }
    public void invalidation(String raw){
        var e=validate(raw,invalidation);require("G4".equals(e.path("producer").asText())&&"ClaimInvalidated".equals(e.path("eventType").asText()));
        require("WHOLE".equals(e.path("aggregate").path("type").asText())&&e.path("aggregate").path("id").equals(e.path("payload").path("applicationId")));
        require(e.path("aggregateVersion").equals(e.path("payload").path("ledgerVersion")));
        try{require(Long.parseLong(e.path("payload").path("sourceVersion").asText())>0&&Long.parseLong(e.path("payload").path("ledgerVersion").asText())>0);}
        catch(NumberFormatException invalid){throw new ApprovalFailure(400,"VALIDATION_ERROR","事件版本超过支持的十进制整数范围");}
    }
    private JsonNode validate(String raw,JsonSchema schema){
        try{var e=json.readTree(raw);require(schema.validate(e).isEmpty());var a=e.path("audit");require(e.path("eventId").equals(a.path("id"))&&e.path("aggregate").equals(a.path("source")));
            for(String key:List.of("producer","actorId","actorKind","roomId","traceId","operationId"))require(e.path(key).equals(a.path(key)));
            require(e.path("actorKind").asText().equals(e.path("actorId").isNull()?"SYSTEM":"USER"));require(a.path("scopeKind").asText().equals(e.path("roomId").isNull()?"SYSTEM":"ROOM"));return e;
        }catch(ApprovalFailure failure){throw failure;}catch(Exception bad){throw new ApprovalFailure(400,"VALIDATION_ERROR","事件信封或契约无效");}
    }
    private static void require(boolean condition){if(!condition)throw new ApprovalFailure(400,"VALIDATION_ERROR","事件信封或契约不匹配");}
}
