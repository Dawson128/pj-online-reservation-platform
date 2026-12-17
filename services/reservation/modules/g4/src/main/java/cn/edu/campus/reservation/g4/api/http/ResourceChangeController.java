package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.api.ResourceChangeView.*;
import cn.edu.campus.reservation.g4.application.*;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;

@RestController
@Profile("!shell")
@RequestMapping("/api/m1/admin")
public class ResourceChangeController {
    private final ResourceChanges changes;
    private final ChangePlanner planner;
    private final ResourceFactsPort facts;
    private final IdempotentWriteExecutor executor;

    public ResourceChangeController(ResourceChanges changes, ChangePlanner planner,
                                    ResourceFactsPort facts, IdempotentWriteExecutor executor) {
        this.changes=changes;
        this.planner=planner;
        this.facts=facts;
        this.executor=executor;
    }

    public record RoomBody(String expectedVersion, Map<String,Object> values, UUID impactToken) {}
    public record SeatBody(String expectedVersion, String roomVersion, Map<String,Object> values, UUID impactToken) {}
    public record OpeningBody(String expectedVersion, OpeningInput opening, UUID impactToken) {}
    public record RestrictionBody(String expectedVersion, UUID seatId, Instant start, Instant end,
                                  String reason, UUID impactToken) {}

    @PatchMapping("/rooms/{id}")
    public ResponseEntity<JsonNode> room(@AuthenticationPrincipal CampusPrincipal user, @PathVariable UUID id,
                                         @RequestBody RoomBody body, HttpServletRequest request) {
        return submit(user,id,version(body.expectedVersion()),null,new RoomUpdate(body.values()),body.impactToken(),request);
    }

    @PatchMapping("/seats/{id}")
    public ResponseEntity<JsonNode> seat(@AuthenticationPrincipal CampusPrincipal user, @PathVariable UUID id,
                                         @RequestBody SeatBody body, HttpServletRequest request) {
        return submit(user,changes.roomOf(id),version(body.roomVersion()),version(body.expectedVersion()),
                new SeatUpdate(id,body.values()),body.impactToken(),request);
    }

    @PutMapping("/rooms/{id}/opening-rules")
    public ResponseEntity<JsonNode> opening(@AuthenticationPrincipal CampusPrincipal user, @PathVariable UUID id,
                                            @RequestBody OpeningBody body, HttpServletRequest request) {
        return submit(user,id,version(body.expectedVersion()),null,new OpeningReplace(body.opening()),body.impactToken(),request);
    }

    @PostMapping("/rooms/{id}/restrictions")
    public ResponseEntity<JsonNode> restrict(@AuthenticationPrincipal CampusPrincipal user, @PathVariable UUID id,
                                             @RequestBody RestrictionBody body, HttpServletRequest request) {
        return submit(user,id,version(body.expectedVersion()),null,
                new Restrict(body.seatId(),body.start(),body.end(),body.reason()),body.impactToken(),request);
    }

    private static long version(String token) {
        if(token==null || !token.matches("[1-9][0-9]{0,17}")) throw new IllegalArgumentException("版本无效");
        return Long.parseLong(token);
    }

    private ResponseEntity<JsonNode> submit(CampusPrincipal user,UUID room,long version,Long seatVersion,
                                            ResourceChangeView change,UUID token,HttpServletRequest request) {
        if(token==null) throw new IllegalArgumentException("缺少影响预览令牌");
        UUID key=IdempotentResponses.key(request), trace=TraceIds.of(request);
        var input=List.of(version,Objects.toString(seatVersion,""),change.canonical(),token);
        // Authorize the current room first. An accepted PATCH must not depend on fresh G5 facts
        // or reinterpret a partial department change against a later room configuration.
        changes.authorize(user,room);
        boolean replay=change instanceof RoomUpdate
                && executor.hasAcceptedUpdate(user.userId(),request.getMethod(),request.getRequestURI(),key);
        var prepared=replay ? null : planner.prepare(user,room,change);
        boolean creates=change instanceof Restrict;
        return IdempotentResponses.of(executor.executeMethod(user.userId(),request.getMethod(),request.getRequestURI(),
                key,input,creates,() -> changes.authorize(user,room),ignored -> changes.authorize(user,room),() -> {
                    // If the row disappeared between the probe and lock, never write with missing facts.
                    if(replay) throw new cn.edu.campus.reservation.g1.api.ReservationException(409,"SNAPSHOT_MISMATCH");
                    var result=changes.commit(user,room,version,seatVersion,change,token,prepared,trace);
                    Object view=switch(change) {
                        case Restrict ignored -> ClaimViews.of(changes.trace(result.id()));
                        case SeatUpdate ignored -> facts.get(room,result.id()).seat();
                        case OpeningReplace ignored -> facts.get(room,null).room();
                        case RoomUpdate ignored -> Map.of("room",facts.get(room,null).room(),
                                "impactOperationIds",List.of(result.operation()),"affectedCount",result.affectedCount());
                    };
                    return new IdempotentWriteExecutor.Outcome(creates ? 201 : 200,result.id(),
                            new HttpViews.OkResponse<>(view,trace));
                },id -> new HttpViews.OkResponse<>(ClaimViews.of(changes.trace(id)),trace)));
    }
}
