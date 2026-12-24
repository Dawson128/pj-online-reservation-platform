package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.application.WholeClaimCoordinator;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

/** G4-I06 is available to the original G2 or G3 caller, independent of G2 HTTP writes. */
@RestController @Profile("!shell")
public class ClaimOperationController {
    private final ResourceWriteRepository writes;
    private final cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository reads;
    private final ObjectProvider<WholeClaimCoordinator> wholes;
    private final ObjectMapper json;
    public ClaimOperationController(ResourceWriteRepository writes,ObjectProvider<WholeClaimCoordinator> wholes,ObjectMapper json,
            cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository reads){
        this.writes=writes;this.wholes=wholes;this.json=json;this.reads=reads;
    }
    @GetMapping("/internal/operations/{id}") public Object operation(@PathVariable UUID id,HttpServletRequest request){
        ApplicationResourceController.only(request,Set.of());
        var recorded=writes.findOperationResult(id).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
        String caller=Objects.toString(request.getAttribute("g4.caller"),"");
        if("G2".equals(caller)&&recorded.sourceType()==SourceType.WHOLE){
            var coordinator=wholes.getIfAvailable();
            if(coordinator==null)throw new ReservationException(503,"DEPENDENCY_UNAVAILABLE");
            var result=coordinator.find(id).orElseThrow(()->new ReservationException(503,"DEPENDENCY_UNAVAILABLE"));
            Object data=result.kind().equals("APPLIED")?Map.of("kind","APPLIED","result",result.result())
                    :Map.of("kind","DECLINED","result",result.result(),"error",result.error(),"httpStatus",result.httpStatus());
            return new HttpViews.OkResponse<>(data,TraceIds.of(request));
        }
        if(!"G3".equals(caller)||recorded.sourceType()!=SourceType.REPAIR)throw new ReservationException(403,"FORBIDDEN");
        var claim=writes.findClaim(SourceType.REPAIR,recorded.sourceId()).orElseThrow(()->new ReservationException(503,"DEPENDENCY_UNAVAILABLE"));
        Object result=recordedResult(recorded,claim);
        if("APPLIED".equals(recorded.outcome()))
            return new HttpViews.OkResponse<>(Map.of("kind","APPLIED","result",result),TraceIds.of(request));
        if(!"DECLINED".equals(recorded.outcome())||recorded.httpStatus()==null)
            throw new ReservationException(503,"DEPENDENCY_UNAVAILABLE");
        Object error=error(recorded,request);
        return new HttpViews.OkResponse<>(Map.of("kind","DECLINED","result",result,"error",error,"httpStatus",recorded.httpStatus()),TraceIds.of(request));
    }
    private Object recordedResult(cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow recorded,
            cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord claim){
        var state=recorded.resultState()==null?claim.state():recorded.resultState();
        // I06 describes this recorded operation. A later claim revision must never rewrite its result.
        var history=reads.readRecentHistory(List.of(claim.id()),100).getOrDefault(claim.id(),List.of()).stream()
                .filter(row->recorded.operationId().equals(row.operationId()) && row.state()==state).findFirst()
                .orElseThrow(()->new ReservationException(503,"DEPENDENCY_UNAVAILABLE"));
        Instant effective=history.effectiveAt();
        var data=new LinkedHashMap<String,Object>();
        data.put("source",Map.of("type",recorded.sourceType().name(),"id",recorded.sourceId()));
        data.put("claimId",claim.id());data.put("state",state.name());
        data.put("effectiveAt",WholeClaimCoordinator.time(effective));
        data.put("effectiveApprovedAt",state.name().equals("ACTIVE")?WholeClaimCoordinator.time(effective):null);
        // claim_operation_result.result_version is a ledger revision; ClaimResult requires the original source version.
        data.put("resultVersion",Long.toString(history.sourceVersion()));
        data.put("impactCount",0);
        data.put("reason",history.reason());
        data.put("rejection",null);
        return data;
    }
    private static Map<String,Object> nullable(Object... entries) {
        var result=new LinkedHashMap<String,Object>();
        for(int i=0;i<entries.length;i+=2) result.put((String)entries[i],entries[i+1]);
        return result;
    }
    private Object error(cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow recorded,HttpServletRequest request){
        if(recorded.rejectionBody()!=null){
            try{
                var parsed=json.readTree(recorded.rejectionBody());
                if(parsed.isObject()&&parsed.path("code").isString()){
                    var body=new LinkedHashMap<String,Object>();
                    body.put("code",parsed.path("code").asString());
                    body.put("message","维修资源裁决未通过");
                    body.put("traceId",TraceIds.of(request));
                    body.put("details",nullable("fields",List.of(),"conflicts",List.of(),"currentVersion",null,
                            "operationId",recorded.operationId(),"retryAfterSeconds",null));
                    return body;
                }
            }catch(RuntimeException ignored){}
        }
        return Map.of("code",Objects.toString(recorded.rejectionCode(),"STATE_CONFLICT"),"message","维修资源裁决未通过",
                "traceId",TraceIds.of(request),"details",nullable("fields",List.of(),"conflicts",List.of(),"currentVersion",null,
                        "operationId",recorded.operationId(),"retryAfterSeconds",null));
    }
}
