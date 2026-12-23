package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

/** Explicit boundary conversion: no domain longs or UTC timestamps escape into the API. */
public final class WorkWire {
    private WorkWire() {}
    private static final java.time.format.DateTimeFormatter TIME=
            java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX");
    public static String time(Instant value) { return value==null?null:TIME.format(value.atOffset(ZoneOffset.ofHours(8))); }
    public static Map<String,Object> map(Object... entries) {
        var map=new LinkedHashMap<String,Object>();
        for(int i=0;i<entries.length;i+=2) map.put((String)entries[i], entries[i+1]);
        return map;
    }
    public static Map<String,Object> workOrder(WorkOrder order, WorkOrder.ClaimCheck fact, List<String> actions) {
        return map("id",order.id(),"version",Long.toString(order.version()),"createdAt",time(order.createdAt()),
            "updatedAt",time(order.updatedAt()),"reporterId",order.reporterId(),"roomId",order.roomId(),
            "roomCode",order.roomCode(),"roomName",order.roomName(),"seatId",order.seatId(),"seatCode",order.seatCode(),
            "category",order.category(),"description",order.description(),
            "contact",map("name",order.contact().name(),"value",order.contact().value()),
            "status",order.status().name(),"processingPhase",order.processingPhase().name(),
            "assigneeId",order.assigneeId(),"firstRepairStartedAt",time(order.firstRepairStartedAt()),
            "acceptedAt",time(order.acceptedAt()),"sourceVersion",Long.toString(order.sourceVersion()),
            "claim",map("state",fact.state().name(),"claimId",fact.claimId(),
                "effectiveApprovedAt",time(fact.effectiveApprovedAt()),"effectiveAt",time(fact.effectiveAt()),
                "checkedAt",time(fact.checkedAt()),"verified",fact.verified(),"reason",fact.reason(),
                "sourceVersion",fact.sourceVersion()),
            "currentOperationId",order.currentOperationId(),
            "escalations",order.escalations().stream().map(item->map("type",item.type(),"dueAt",time(item.dueAt()),
                    "recordedAt",time(item.recordedAt()),"eventId",item.eventId())).toList(),
            "evaluation",order.evaluation()==null?null:map("score",order.evaluation().score(),"comment",order.evaluation().comment(),
                    "evaluatedAt",time(order.evaluation().evaluatedAt()),"reporterId",order.evaluation().reporterId()),
            "allowedActions",actions);
    }
    public static void fields(Map<String,Object> body, String... required) {
        if(!body.keySet().equals(Set.of(required))) throw WorkFailure.invalid("body","请求字段缺失或包含未知字段");
    }
    public static void fields(Map<String,Object> body, Set<String> required, Set<String> optional) {
        if(!body.keySet().containsAll(required) || body.keySet().stream().anyMatch(key->!required.contains(key)&&!optional.contains(key)))
            throw WorkFailure.invalid("body","请求字段缺失或包含未知字段");
    }
    public static String text(Map<String,Object> body, String field, int max) {
        if(!(body.get(field) instanceof String value)) throw WorkFailure.invalid(field,"此字段须为文本");
        return WorkOrder.text(value, field, max);
    }
    public static UUID uuid(Object value, String field) {
        try {
            if(!(value instanceof String s)||!s.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw new IllegalArgumentException();
            return UUID.fromString(s);
        } catch(RuntimeException bad) { throw WorkFailure.invalid(field,"须为规范UUID"); }
    }
    public static long version(Object value) {
        try {
            if(!(value instanceof String s)||!s.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            return Long.parseLong(s);
        } catch(RuntimeException bad) { throw WorkFailure.invalid("expectedVersion","版本须为正整数字符串"); }
    }
    public static int integer(Object value, String field, int min, int max) {
        if(!(value instanceof Integer number) || number<min || number>max) throw WorkFailure.invalid(field,"整数超出范围");
        return number;
    }
    public static boolean bool(Object value, String field) {
        if(!(value instanceof Boolean flag)) throw WorkFailure.invalid(field,"须为布尔值");
        return flag;
    }
}
