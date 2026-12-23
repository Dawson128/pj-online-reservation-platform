package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g1.api.ReservationException;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;

/** Validated immutable M2 wire command. Never contains the initiating user's session. */
public record WholeClaimInput(UUID operationId,long sourceVersion,UUID roomId,UUID actorUserId,String reason,UUID traceId,Snapshot application,String desiredState,boolean expiry){
    public record Snapshot(UUID applicantId,Instant start,Instant end,Instant deadline,int attendeeCount,String purpose,String configVersion){}
    public static WholeClaimInput parse(JsonNode body,boolean expiry){
        var fields=new HashSet<>(Set.of("operationId","sourceVersion","action","roomId","application","actorUserId","reason","traceId"));if(!expiry)fields.add("desiredState");
        if(!body.isObject()||!body.propertyNames().equals(fields)||!(expiry?"EXPIRE_IF_NOT_APPROVED":"SET_STATE").equals(body.path("action").asString("")))throw invalid();
        var a=body.path("application");if(!a.isObject()||!a.propertyNames().equals(Set.of("applicantId","start","end","deadline","attendeeCount","purpose","configVersion")))throw invalid();
        int count=a.path("attendeeCount").isInt()?a.path("attendeeCount").asInt():-1;if(count<1||count>10000)throw invalid();
        Instant start=time(a.path("start")),end=time(a.path("end")),deadline=time(a.path("deadline"));
        if(!start.isBefore(end)||end.isAfter(start.plusSeconds(8*3600))||Duration.between(start,end).getSeconds()%3600!=0
            ||start.atOffset(ZoneOffset.ofHours(8)).getMinute()!=0||start.atOffset(ZoneOffset.ofHours(8)).getSecond()!=0||start.getNano()!=0||end.getNano()!=0
            ||deadline.isAfter(start))throw invalid();
        String desired=expiry?null:body.path("desiredState").asString("");if(!expiry&&!Set.of("ACTIVE","RELEASED").contains(desired))throw invalid();
        return new WholeClaimInput(uuid(body.path("operationId")),positive(body.path("sourceVersion")),uuid(body.path("roomId")),body.path("actorUserId").isNull()?null:uuid(body.path("actorUserId")),text(body.path("reason"),1000),uuid(body.path("traceId")),
            new Snapshot(uuid(a.path("applicantId")),start,end,deadline,count,text(a.path("purpose"),500),Long.toString(positive(a.path("configVersion")))),desired,expiry);
    }
    private static String text(JsonNode n,int max){if(!n.isString())throw invalid();String s=n.asString().strip();if(s.isEmpty()||s.codePointCount(0,s.length())>max||s.codePoints().anyMatch(Character::isISOControl))throw invalid();return s;}
    private static UUID uuid(JsonNode n){try{if(!n.isString()||!n.asString().matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))throw invalid();return UUID.fromString(n.asString());}catch(RuntimeException bad){throw invalid();}}
    private static long positive(JsonNode n){try{if(!n.isString()||!n.asString().matches("[1-9][0-9]{0,18}"))throw invalid();return Long.parseLong(n.asString());}catch(RuntimeException bad){throw invalid();}}
    private static Instant time(JsonNode n){try{if(!n.isString()||!n.asString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})"))throw invalid();return OffsetDateTime.parse(n.asString()).toInstant();}catch(RuntimeException bad){throw invalid();}}
    private static ReservationException invalid(){return new ReservationException(400,"VALIDATION_ERROR");}
}
