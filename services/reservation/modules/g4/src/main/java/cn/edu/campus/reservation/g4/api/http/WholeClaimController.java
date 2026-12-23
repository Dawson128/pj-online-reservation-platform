package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.WholeClaimInput;
import cn.edu.campus.reservation.g4.application.WholeClaimCoordinator;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.*;
import java.time.Instant;
import java.util.*;

@RestController @Profile("!shell") @ConditionalOnProperty(name="G2_ENABLED",havingValue="true")
public class WholeClaimController {
    private final WholeClaimCoordinator coordinator;private final ResourceWriteRepository writes;private final ObjectMapper json;
    public WholeClaimController(WholeClaimCoordinator coordinator,ResourceWriteRepository writes,ObjectMapper json){this.coordinator=coordinator;this.writes=writes;this.json=json.rebuild().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();}
    @PutMapping("/internal/claims/M2/{sourceId}") public Object update(@PathVariable UUID sourceId,@RequestBody byte[] body,HttpServletRequest request){return execute(sourceId,body,false,request);}
    @PostMapping("/internal/claims/M2/{sourceId}/expire-if-not-approved") public Object expire(@PathVariable UUID sourceId,@RequestBody byte[] body,HttpServletRequest request){return execute(sourceId,body,true,request);}
    private Object execute(UUID source,byte[] body,boolean expiry,HttpServletRequest request){
        ApplicationResourceController.only(request,Set.of());var command=WholeClaimInput.parse(parse(body),expiry);var result=coordinator.execute(source,command);
        Object data=expiry?Map.of("outcome",result.expiryOutcome(),"result",result.result()):result.result();
        return ResponseEntity.status(result.httpStatus()).header("Operation-Recorded","true").body(result.httpStatus()==200?new HttpViews.OkResponse<>(data,command.traceId()):result.error());
    }
    @GetMapping("/internal/operations/{id}") public Object operation(@PathVariable UUID id,HttpServletRequest request){
        ApplicationResourceController.only(request,Set.of());
        var legacy=writes.findOperationResult(id).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
        if(!"G2".equals(request.getAttribute("g4.caller"))||legacy.sourceType()!=SourceType.WHOLE)throw new ReservationException(403,"FORBIDDEN");
        var result=coordinator.find(id).orElseThrow(()->new ReservationException(503,"DEPENDENCY_UNAVAILABLE"));
        Object data=result.kind().equals("APPLIED")?Map.of("kind","APPLIED","result",result.result()):Map.of("kind","DECLINED","result",result.result(),"error",result.error(),"httpStatus",result.httpStatus());
        return new HttpViews.OkResponse<>(data,TraceIds.of(request));
    }
    @PostMapping("/internal/claims/query") public Object query(@RequestBody byte[] body,HttpServletRequest request){
        ApplicationResourceController.only(request,Set.of());var input=parse(body);String type=input.path("sourceType").asString("");
        if(!input.propertyNames().equals(Set.of("sourceType","sourceIds"))||!input.path("sourceIds").isArray()||input.path("sourceIds").isEmpty()||input.path("sourceIds").size()>100)throw new ReservationException(400,"VALIDATION_ERROR");
        if(!Objects.equals(request.getAttribute("g4.caller"),type.equals("M2")?"G2":type.equals("M3")?"G3":null))throw new ReservationException(403,"FORBIDDEN");
        var ids=new LinkedHashSet<UUID>();for(var id:input.path("sourceIds")){if(!id.isString()||!id.asString().matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))throw new ReservationException(400,"VALIDATION_ERROR");ids.add(UUID.fromString(id.asString()));}
        var items=new ArrayList<Map<String,Object>>();for(UUID id:ids){var item=new LinkedHashMap<String,Object>();item.put("sourceId",id);item.put("result",writes.findClaim(type.equals("M2")?SourceType.WHOLE:SourceType.REPAIR,id).map(coordinator::result).orElse(null));items.add(item);}
        return new HttpViews.OkResponse<>(Map.of("items",items,"asOf",WholeClaimCoordinator.time(Instant.now())),TraceIds.of(request));
    }
    private JsonNode parse(byte[] body){try{if(body.length==0||body.length>65536)throw new IllegalArgumentException();return json.readTree(body);}catch(RuntimeException bad){throw new ReservationException(400,"VALIDATION_ERROR");}}
}
