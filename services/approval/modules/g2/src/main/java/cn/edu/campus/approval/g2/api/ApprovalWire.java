package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g2.domain.*;
import java.time.*;
import java.util.*;

/** Explicit boundary conversion: no domain longs or UTC timestamps escape into the API. */
public final class ApprovalWire {
    private ApprovalWire() {}
    private static final java.time.format.DateTimeFormatter TIME=java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX");
    public static String time(Instant value) { return value==null?null:TIME.format(value.atOffset(ZoneOffset.ofHours(8))); }
    public static Map<String,Object> map(Object... entries) {
        var map=new LinkedHashMap<String,Object>();
        for(int i=0;i<entries.length;i+=2) map.put((String)entries[i],entries[i+1]);
        return map;
    }
    public static Map<String,Object> application(ApprovalApplication a,ApprovalApplication.ClaimCheck fact,List<String> actions) {
        return map("id",a.id(),"version",Long.toString(a.version()),"createdAt",time(a.createdAt()),"updatedAt",time(a.updatedAt()),
            "applicantId",a.applicantId(),"roomId",a.roomId(),"roomCode",a.roomCode(),"roomName",a.roomName(),
            "start",time(a.start()),"end",time(a.end()),"purpose",a.purpose(),"attendeeCount",a.attendeeCount(),"contact",a.contact(),
            "deadline",time(a.deadline()),"configVersion",a.configVersion(),"status",a.status().name(),
            "processingPhase",a.status()==ApprovalApplication.Status.APPROVED&&(!fact.verified()||fact.state()!=ApprovalApplication.ClaimState.ACTIVE||fact.effectiveApprovedAt()==null
                ||!fact.effectiveApprovedAt().isBefore(a.deadline())||!Long.toString(a.sourceVersion()).equals(fact.sourceVersion()))?"VERIFYING":a.processingPhase().name(),
            "sourceVersion",Long.toString(a.sourceVersion()),"decisions",a.decisions().stream().map(d->map("level",d.level(),
                "decision",d.decision(),"actorId",d.actorId(),"reason",d.reason(),"decidedAt",time(d.decidedAt()))).toList(),
            "claim",map("state",fact.state().name(),"claimId",fact.claimId(),"effectiveApprovedAt",time(fact.effectiveApprovedAt()),
                "effectiveAt",time(fact.effectiveAt()),"checkedAt",time(fact.checkedAt()),"verified",fact.verified(),
                "reason",fact.reason(),"sourceVersion",fact.sourceVersion()),
            "reason",a.reason(),"currentOperationId",a.currentOperationId(),"allowedActions",actions);
    }
    public static void fields(Map<String,Object> body,String... required) {
        if(!body.keySet().equals(Set.of(required))) throw ApprovalFailure.invalid("body","请求字段缺失或包含未知字段");
    }
    public static String text(Map<String,Object> body,String field,int max) {
        if(!(body.get(field) instanceof String value)) throw ApprovalFailure.invalid(field,"此字段须为文本");
        return ApprovalApplication.text(value,field,max);
    }
    public static UUID uuid(Object value,String field) {
        try { if(!(value instanceof String s)||!s.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw new IllegalArgumentException(); return UUID.fromString(s); }
        catch(RuntimeException bad) { throw ApprovalFailure.invalid(field,"须为规范UUID"); }
    }
    public static long version(Object value) {
        try { if(!(value instanceof String s)||!s.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException(); return Long.parseLong(s); }
        catch(RuntimeException bad) { throw ApprovalFailure.invalid("expectedVersion","须为正整数版本字符串"); }
    }
    public static int integer(Object value,String field,int min,int max) {
        if(!(value instanceof Integer n)||n<min||n>max) throw ApprovalFailure.invalid(field,"须为范围内整数"); return n;
    }
    public static Instant instant(Object value,String field) {
        try { if(!(value instanceof String s)||!s.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})")) throw new IllegalArgumentException();return OffsetDateTime.parse(s).toInstant(); }
        catch(RuntimeException bad) { throw ApprovalFailure.invalid(field,"须为含偏移和秒数的RFC3339时间戳"); }
    }
}
