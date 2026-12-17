package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.application.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import static cn.edu.campus.reservation.g1.http.ReservationHttp.*;

@RestController @Profile("!shell")
class ReservationController {
    private final IdentityGateway identity;
    private final AvailabilityPort availability;
    private final ResourceTransactionCoordinator coordinator;
    private final ReservationWrites writes;
    private final RoomCodes codes;
    private final ReservationStore store;
    private final ReservationJobs jobs;
    private final DueSettlement settlement;

    ReservationController(IdentityGateway identity,AvailabilityPort availability,
            ResourceTransactionCoordinator coordinator,ReservationWrites writes,RoomCodes codes,
            ReservationStore store,ReservationJobs jobs,DueSettlement settlement){
        this.settlement=settlement;
        this.identity=identity;this.availability=availability;this.coordinator=coordinator;
        this.writes=writes;this.codes=codes;this.store=store;this.jobs=jobs;
    }

    @GetMapping("/api/m1/reservation-rules")
    Object rules(HttpServletRequest r){
        query(r);
        var config=identity.rules();
        return ok(r,Map.of("configVersion",config.configVersion(),"effectiveAt",config.effectiveAt(),
            "asOf",config.asOf(),"rules",config.rules()));
    }

    @GetMapping({"/api/m1/rooms","/api/m1/seats"})
    Object search(@AuthenticationPrincipal CampusPrincipal p,HttpServletRequest r){
        boolean seats=r.getRequestURI().endsWith("/seats");
        var q=seats?query(r,"start","end","page","pageSize","roomId","area","seatCode","socketTypes"):
                    query(r,"start","end","page","pageSize","roomId","area");
        Instant start=time(q.get("start")),end=time(q.get("end"));
        if(!start.isBefore(end)||end.isAfter(start.plusSeconds(28800)))throw new ReservationException(422,"TIME_RULE_VIOLATION","结束时间须晚于开始时间，查询区间最多 8 小时").field("end");
        var sockets=q.containsKey("socketTypes")?Arrays.stream(q.get("socketTypes").split(",",-1)).distinct().toList():List.<String>of();
        if(!Set.of("NONE","FIXED","RAIL").containsAll(sockets))
            throw new ReservationException(400,"VALIDATION_ERROR","插座类型仅支持 NONE、FIXED、RAIL").field("socketTypes");
        var input=AvailabilityQuery.fromStrings(page(q),start,end,room(q),
            q.containsKey("seatCode")?text(q.get("seatCode"),40):null,q.containsKey("area")?text(q.get("area"),100):null,sockets);
        return switch(availability.search(p,input,seats?AvailabilityPort.Kind.SEAT:AvailabilityPort.Kind.ROOM)){
            case AvailabilityPage.Rooms rows -> {
                var page=rows.page();
                var items=page.items().stream().map(v->Map.of("room",v.room(),"start",v.start(),"end",v.end(),
                    "availableSeatCount",v.availableSeatCount(),"reasons",v.reasons())).toList();
                yield ok(r,paged(new PageResult<>(items,page.page(),page.pageSize(),page.total()),Instant.now()));
            }
            case AvailabilityPage.Seats rows -> {
                var page=rows.page();
                var items=page.items().stream().map(v->Map.of("seat",v.seat(),"roomName",v.roomName(),"start",v.start(),
                    "end",v.end(),"available",v.available())).toList();
                yield ok(r,paged(new PageResult<>(items,page.page(),page.pageSize(),page.total()),Instant.now()));
            }
        };
    }

    @PostMapping("/api/m1/reservations")
    Object create(@AuthenticationPrincipal CampusPrincipal p,@RequestBody JsonNode body,HttpServletRequest r){
        query(r);fields(body,"start","end","seatId");
        var input=new CreateInput(id(field(body,"seatId",36)),time(field(body,"start",48)),time(field(body,"end",48)));
        UUID key=key(r),trace=trace(r);
        String digest=writes.digest(List.of(input.seatId(),input.start().toString(),input.end().toString()));
        return result(writes.run(p.userId(),"/api/m1/reservations",key,digest,trace,201,()->{
            var outcome=coordinator.create(p,input,null,null,key,digest,trace);
            if("NEEDS_CONFIG".equals(outcome.disposition())){
                var config=identity.rules();
                settlement.beforeBooking(p.userId(),input);
                try{
                    outcome=coordinator.create(p,input,config.rules(),Long.valueOf(config.configVersion()),key,digest,trace);
                }catch(ReservationException conflict){
                    // Deadline may have elapsed while waiting for the room lock. Rollback released both locks.
                    if(!Set.of("RESOURCE_CONFLICT","USER_TIME_CONFLICT").contains(conflict.code())
                       || !settlement.beforeBooking(p.userId(),input))throw conflict;
                    outcome=coordinator.create(p,input,config.rules(),Long.valueOf(config.configVersion()),key,digest,trace);
                }
            }
            if(outcome.reservation()==null || outcome.disposition()==null)throw unavailable();
            writes.creationDisposition(outcome.disposition());
            return outcome.reservation();
        }));
    }

    @GetMapping("/api/m1/reservations/{id}")
    Object get(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,HttpServletRequest r){
        query(r);
        var row=store.find(id(id));
        auditRoom(r,row.roomId());
        if(!row.ownerId().equals(p.userId())||!has(p,"reservation:read-own"))
            identity.require(p,r,"statistics:read",row.roomId(),true);
        return ok(r,store.withActions(row,p));
    }

    private static ReservationException invalidRoomCode(){
        return new ReservationException(400,"VALIDATION_ERROR","请输入 8 位教室签到码，不含控制字符").field("roomCode");
    }

    @PostMapping({"/api/m1/reservations/{id}/cancel","/api/m1/reservations/{id}/check-in"})
    Object change(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r){
        query(r);
        boolean cancel=r.getRequestURI().endsWith("/cancel");
        String name=cancel?"reason":"roomCode";
        fields(body,"expectedVersion",name);
        String value;
        if(cancel) value=field(body,name,1000);
        else {
            try { value=field(body,name,8); }
            catch (ReservationException invalidCode) { throw invalidRoomCode(); }
            if(value.codePointCount(0,value.length())!=8)throw invalidRoomCode();
        }
        UUID key=key(r),trace=trace(r),reservation=id(id);
        var original=store.find(reservation);
        auditRoom(r,original.roomId());
        if(!original.ownerId().equals(p.userId()))throw missing();
        long version=version(body);
        String digest=writes.digest(List.of(version,value));
        try {
            return result(writes.run(p.userId(),"/api/m1/reservations/"+id+(cancel?"/cancel":"/check-in"),key,digest,trace,200,
            ()->coordinator.apply(p,reservation,cancel?"CANCEL":"CHECKIN",version,cancel?value:null,cancel?null:value,key,trace)));
        } catch (ReservationException failure) {
            if ("CHECKIN_WINDOW_CLOSED".equals(failure.code())) settlement.recheck(reservation);
            throw failure;
        }
    }

    @GetMapping("/api/m1/rooms/{id}/display-code")
    Object display(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,HttpServletRequest r){
        query(r);
        if(!has(p,"room:display"))throw missing();
        var room=id(id);
        identity.require(p,r,"room:display",room,true);
        return ok(r,codes.display(room));
    }

    @GetMapping("/internal/reservations/{id}/notification-eligibility")
    Object eligibility(@PathVariable String id,HttpServletRequest r){
        var q=query(r,"eventId","eventType");
        return ok(r,jobs.eligibility(id(id),id(q.get("eventId")),
            one(text(q.get("eventType"),64),"ReservationReminderEarly","ReservationReminderLate")));
    }
}
