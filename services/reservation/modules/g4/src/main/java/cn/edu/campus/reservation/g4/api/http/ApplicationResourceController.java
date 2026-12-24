package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.application.RoomReadScope;
import cn.edu.campus.reservation.g4.domain.model.*;
import cn.edu.campus.reservation.g4.persistence.*;
import cn.edu.campus.security.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.time.*;
import java.util.*;

/** Discovery uses the intended business action, never room:read as an extra prerequisite. */
@RestController @Profile("!shell")
public class ApplicationResourceController {
    private final ResourceFactsPort directory;private final ResourceQueryRepository rooms;private final G5IntrospectionClient identities;
    public ApplicationResourceController(ResourceFactsPort directory,ResourceQueryRepository rooms,Environment env){
        this.directory=directory;this.rooms=rooms;identities=new G5IntrospectionClient(URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082")),env.getProperty("G5_AUTH_ALLOW_HTTP",Boolean.class,false),group->env.getProperty("G5_SERVICE_"+group+"_TOKEN"));
    }
    @GetMapping("/internal/rooms/{id}") public Object metadata(@PathVariable UUID id,HttpServletRequest request){
        only(request,Set.of("actorUserId","purpose","start","end"));String purpose=request.getParameter("purpose");String action=action(purpose);
        var sessions=Collections.list(request.getHeaders("X-Actor-Session"));if(sessions.size()!=1)throw new ReservationException(401,"UNAUTHENTICATED");
        CampusPrincipal actor;try{actor=identities.authenticate("G4",sessions.getFirst(),"GET",null);}catch(AuthFailure failure){throw new ReservationException(failure.status(),failure.code());}
        if(!actor.userId().equals(UUID.fromString(request.getParameter("actorUserId"))))throw new ReservationException(403,"FORBIDDEN");
        var room=directory.get(id,null).room();var scope=RoomReadScope.resolve(actor,action);
        if(!scope.covers(room.id(),room.schoolWide(),room.deptId()))throw new ReservationException(403,"FORBIDDEN");
        String start=request.getParameter("start"),end=request.getParameter("end");Boolean open=null;
        if((start==null)!=(end==null)||purpose.equals("APPLICATION")&&start==null)throw new ReservationException(400,"VALIDATION_ERROR");
        if(start!=null){Instant from=time(start),to=time(end);if(!from.isBefore(to)||Duration.between(from,to).compareTo(Duration.ofDays(31))>0)throw new ReservationException(400,"VALIDATION_ERROR");
            open=rooms.loadOpening(id,from.atZone(OpeningCalendar.ZONE).toLocalDate(),to.atZone(OpeningCalendar.ZONE).toLocalDate()).map(o->o.toCalendar().fullyOpen(new Interval(from,to))).orElse(false);}
        Instant now=Instant.now();var facts=new ScopeFactsController.Facts(id,room.schoolWide(),room.deptId(),room.enabled(),room.version(),now);
        var data=new LinkedHashMap<String,Object>();data.put("room",room);data.put("scopeFacts",facts);data.put("intervalOpen",open);data.put("checkedAt",now);
        return new HttpViews.OkResponse<>(data,TraceIds.of(request));
    }
    public record Summary(UUID id,String version,String code,String name,String location,String area,String type,int capacity,boolean schoolWide,UUID deptId,boolean enabled){}
    @GetMapping("/api/m1/rooms/catalog") public Object catalog(@AuthenticationPrincipal CampusPrincipal actor,@RequestParam Map<String,String> query,HttpServletRequest request){
        only(request,Set.of("page","pageSize","purpose","keyword","area"));String action=action(query.get("purpose"));
        var scope=RoomReadScope.resolve(actor,action);int page=number(query.getOrDefault("page","1"),1_000_000),size=number(query.getOrDefault("pageSize","20"),100);
        String keyword=query.get("keyword"),area=query.get("area");if(keyword!=null&&(keyword.isBlank()||keyword.length()>100)||area!=null&&(area.isBlank()||area.length()>100))throw new ReservationException(400,"VALIDATION_ERROR");
        // Current range is applied before total and pagination. Occupancy/opening do not filter this catalog.
        var all=new ArrayList<Summary>();
        for(UUID id:directory.roomIds(actor,action,true)){
            var r=rooms.findRoom(id).orElseThrow();if(!scope.covers(id,r.schoolWide(),r.departmentId())||!r.enabled())continue;
            if(keyword!=null&&!(r.code()+" "+r.name()+" "+r.location()).toLowerCase(Locale.ROOT).contains(keyword.strip().toLowerCase(Locale.ROOT))||area!=null&&!area.equals(r.area()))continue;
            all.add(new Summary(r.id(),Long.toString(r.version()),r.code(),r.name(),r.location(),r.area(),r.roomType(),r.capacity(),r.schoolWide(),r.departmentId(),true));
        }
        all.sort(Comparator.comparing(Summary::code).thenComparing(Summary::id));
        int from=(int)Math.min(all.size(),(long)(page-1)*size);return new HttpViews.OkResponse<>(new HttpViews.PageView<>(all.subList(from,Math.min(all.size(),from+size)),page,size,all.size(),Instant.now()),TraceIds.of(request));
    }
    @GetMapping("/api/m1/rooms/{id}/reportable-seats") public Object reportableSeats(@AuthenticationPrincipal CampusPrincipal actor,@PathVariable UUID id,@RequestParam Map<String,String> query,HttpServletRequest request){
        only(request,Set.of("page","pageSize","seatCode"));
        var scope=RoomReadScope.resolve(actor,"workorder:report");
        int page=number(query.getOrDefault("page","1"),1_000_000),size=number(query.getOrDefault("pageSize","20"),100);
        String seatCode=query.get("seatCode");
        if(seatCode!=null&&(seatCode.isBlank()||seatCode.length()>40))throw new ReservationException(400,"VALIDATION_ERROR");
        var room=rooms.findRoom(id).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
        if(!scope.covers(id,room.schoolWide(),room.departmentId()))throw new ReservationException(403,"FORBIDDEN");
        if(!room.enabled())throw new ReservationException(409,"STATE_CONFLICT");
        var all=new ArrayList<ResourceFactsPort.Seat>();
        for(var seat:rooms.findSeats(id)){
            if(!seat.enabled()||seatCode!=null&&!seatCode.equals(seat.code()))continue;
            var detail=rooms.findSeatDetail(seat.id()).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
            all.add(new ResourceFactsPort.Seat(detail.id(),Long.toString(detail.version()),detail.createdAt(),detail.updatedAt(),
                    detail.code(),detail.roomId(),Long.toString(detail.roomVersion()),detail.socketType().name(),true,List.of(),List.of()));
        }
        all.sort(Comparator.comparing(ResourceFactsPort.Seat::code).thenComparing(ResourceFactsPort.Seat::id));
        int from=(int)Math.min(all.size(),(long)(page-1)*size);
        return new HttpViews.OkResponse<>(new HttpViews.PageView<>(all.subList(from,Math.min(all.size(),from+size)),page,size,all.size(),Instant.now()),TraceIds.of(request));
    }
    @GetMapping("/internal/seats/{id}/reporting-metadata") public Object reportingMetadata(@PathVariable UUID id,HttpServletRequest request){
        only(request,Set.of("actorUserId","expectedRoomId","purpose"));
        if(!"REPORT".equals(request.getParameter("purpose")))throw new ReservationException(400,"VALIDATION_ERROR");
        var sessions=Collections.list(request.getHeaders("X-Actor-Session"));if(sessions.size()!=1)throw new ReservationException(401,"UNAUTHENTICATED");
        CampusPrincipal actor;try{actor=identities.authenticate("G4",sessions.getFirst(),"GET",null);}catch(AuthFailure failure){throw new ReservationException(failure.status(),failure.code());}
        UUID actorUserId,expectedRoomId;
        try{actorUserId=UUID.fromString(request.getParameter("actorUserId"));expectedRoomId=UUID.fromString(request.getParameter("expectedRoomId"));}
        catch(RuntimeException bad){throw new ReservationException(400,"VALIDATION_ERROR");}
        if(!actor.userId().equals(actorUserId))throw new ReservationException(403,"FORBIDDEN");
        var room=rooms.findRoom(expectedRoomId).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
        var scope=RoomReadScope.resolve(actor,"workorder:report");
        if(!scope.covers(room.id(),room.schoolWide(),room.departmentId()))throw new ReservationException(403,"FORBIDDEN");
        var seat=rooms.findSeatDetail(id).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
        if(!expectedRoomId.equals(seat.roomId()))throw new ReservationException(400,"SEAT_ROOM_MISMATCH");
        var data=new LinkedHashMap<String,Object>();
        data.put("seatId",seat.id());data.put("roomId",seat.roomId());data.put("enabled",seat.enabled());
        data.put("seatVersion",Long.toString(seat.version()));data.put("roomVersion",Long.toString(seat.roomVersion()));
        data.put("checkedAt",Instant.now());
        return new HttpViews.OkResponse<>(data,TraceIds.of(request));
    }
    private static String action(String purpose){return switch(Objects.toString(purpose,"")){case "APPLICATION"->"room:apply";case "REPORT"->"workorder:report";default->throw new ReservationException(400,"VALIDATION_ERROR");};}
    private static int number(String value,int max){try{if(!value.matches("[1-9][0-9]{0,8}"))throw new IllegalArgumentException();int n=Integer.parseInt(value);if(n>max)throw new IllegalArgumentException();return n;}catch(RuntimeException bad){throw new ReservationException(400,"VALIDATION_ERROR");}}
    private static Instant time(String value){return OffsetDateTime.parse(value).toInstant();}
    static void only(HttpServletRequest request,Set<String> allowed){if(!allowed.containsAll(request.getParameterMap().keySet())||request.getParameterMap().values().stream().anyMatch(v->v.length!=1))throw new ReservationException(400,"VALIDATION_ERROR");}
}
