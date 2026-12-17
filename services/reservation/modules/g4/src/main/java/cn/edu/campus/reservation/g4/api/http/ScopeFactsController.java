package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.ResourceFactsPort;
import cn.edu.campus.security.AuthErrors;
import jakarta.servlet.http.*;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

/** Only the G5 service chain can reach these endpoints. Never introspect the caller recursively. */
@RestController @Profile("!shell")
class ScopeFactsController {
    record Facts(UUID roomId,boolean schoolWide,UUID deptId,boolean enabled,String roomVersion,Instant asOf){}
    record Item(UUID roomId,Facts facts){}
    private final ResourceFactsPort rooms;
    ScopeFactsController(ResourceFactsPort rooms){this.rooms=rooms;}
    private UUID uuid(String raw){
        if(raw==null||raw.length()!=36||!UUID.fromString(raw).toString().equals(raw))throw new IllegalArgumentException("UUID 格式错误");
        return UUID.fromString(raw);
    }
    private Facts facts(UUID id,Instant now){
        var room=rooms.get(id,null).room();
        return new Facts(id,room.schoolWide(),room.deptId(),room.enabled(),room.version(),now);
    }
    @GetMapping("/internal/rooms/{id}/scope-facts")
    Object one(@PathVariable String id,HttpServletRequest r){
        String purpose=r.getParameter("purpose");
        var fields=new HashSet<>(Set.of("purpose","traceId"));
        if("NOTIFICATION_ROUTING".equals(purpose)){
            fields.addAll(Set.of("eventType","eventId"));
            uuid(r.getParameter("eventId"));
            if(r.getParameter("eventType")==null||!r.getParameter("eventType").matches("[A-Za-z]{1,80}"))
                throw new IllegalArgumentException("事件类型不合法");
        }else if(!"AUTHORIZATION".equals(purpose))throw new AccessDeniedException("用途不允许");
        if(!fields.equals(r.getParameterMap().keySet())||r.getParameterMap().values().stream().anyMatch(a->a.length!=1))
            throw new IllegalArgumentException("范围查询参数错误");
        return new HttpViews.OkResponse<>(facts(uuid(id),Instant.now()),uuid(r.getParameter("traceId")));
    }

    @PostMapping("/internal/rooms/scope-facts/query")
    Object batch(@RequestBody JsonNode body){
        if(!"AUTHORIZATION".equals(body.path("purpose").asString("")))throw new AccessDeniedException("用途不允许");
        var ids=body.path("roomIds");
        if(!body.propertyNames().equals(Set.of("purpose","roomIds","traceId"))||!ids.isArray()||ids.isEmpty()||ids.size()>100)
            throw new IllegalArgumentException("范围查询批次错误");
        var trace=uuid(body.path("traceId").asString(""));
        var unique=new LinkedHashSet<UUID>();
        for(var id:ids)unique.add(uuid(id.asString("")));
        var at=Instant.now();
        var items=new ArrayList<Item>();
        for(var id:unique){
            try{items.add(new Item(id,facts(id,at)));}
            catch(ReservationException e){if(e.status()!=404)throw e;items.add(new Item(id,null));}
        }
        return new HttpViews.OkResponse<>(Map.of("items",items,"asOf",at),trace);
    }

    @ExceptionHandler({ReservationException.class,org.springframework.dao.DataAccessException.class})
    ResponseEntity<?> failure(Exception e,HttpServletRequest r){
        boolean missing=e instanceof ReservationException re&&re.status()==404;
        var details=new HashMap<String,Object>();
        details.put("fields",List.of());details.put("conflicts",List.of());details.put("operationId",null);
        details.put("currentVersion",null);details.put("retryAfterSeconds",null);
        return ResponseEntity.status(missing?404:503).body(new HttpViews.ApiError(missing?"NOT_FOUND":"SCOPE_FACTS_UNAVAILABLE",
            missing?"房间不存在":"无法读取房间范围",AuthErrors.trace(r),details));
    }
}
