package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Persist minimum failure facts after business rollback, without request bodies or sessions. */
@Component @Profile("!shell")
class G6DenialAudit implements CampusHttpSecurity.DenialAudit {
    private final JdbcTemplate db;
    private final TransactionTemplate isolated;
    private final ObjectMapper json;
    G6DenialAudit(JdbcTemplate db,PlatformTransactionManager manager,ObjectMapper json){
        this.db=db;this.json=json;isolated=new TransactionTemplate(manager);
        isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    @Override public void denied(String module,HttpServletRequest request,CampusPrincipal principal){
        if("G6".equals(module))record(request,"FORBIDDEN");
    }
    void record(HttpServletRequest request,String code){
        if(!(request.getAttribute("campus.principal") instanceof CampusPrincipal actor)
                ||Boolean.TRUE.equals(request.getAttribute("g6.failureAudited")))return;
        String action=action(request);
        if(action==null)return;
        UUID trace=AuthErrors.trace(request),target=trace;
        for(String piece:request.getRequestURI().split("/")){
            try{UUID id=UUID.fromString(piece);if(id.toString().equals(piece)){target=id;break;}}
            catch(IllegalArgumentException ignored){}
        }
        UUID object=target;
        UUID room=(UUID)request.getAttribute("g6.auditRoom");
        isolated.executeWithoutResult(tx->{
            UUID id=UUID.randomUUID();
            var now=db.queryForObject("select clock_timestamp()",Timestamp.class).toInstant();
            String time=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX").format(now.atZone(ZoneId.of("Asia/Shanghai")));
            var audit=new LinkedHashMap<String,Object>();
            audit.put("id",id);audit.put("producer","G6");audit.put("source",Map.of("type","SYSTEM","id",object));
            audit.put("roomId",room);audit.put("scopeKind",room==null?"SYSTEM":"ROOM");
            audit.put("actorId",actor.userId());audit.put("actorKind","USER");audit.put("action",action);
            audit.put("before",List.of());audit.put("after",List.of());audit.put("reason","Request rejected");
            audit.put("result","FAILURE");audit.put("errorCode",code);audit.put("effectiveAt",time);
            audit.put("processedAt",time);audit.put("traceId",trace);audit.put("operationId",null);
            db.update("insert into g6_audit_event(id,room_id,processed_at,audit) values (?,?,?,?::jsonb)",
                    id,room,Timestamp.from(now),json.writeValueAsString(audit));
        });
        request.setAttribute("g6.failureAudited",true);
    }
    private static String action(HttpServletRequest r){
        String p=r.getRequestURI(),method=r.getMethod();
        if("GET".equals(method)){
            if(p.equals("/api/m3/notifications"))return "G6-P01";
            if(p.equals("/api/m3/admin/notifications"))return "G6-P02";
            if(p.matches("/api/m3/admin/notifications/[^/]+/attempts"))return "G6-P03";
            if(p.equals("/api/m3/audit-events"))return "G6-P05";
            if(p.matches("/api/m3/audit-events/[^/]+"))return "G6-P06";
            if(p.equals("/api/m3/admin/runtime"))return "G6-P07";
            if(p.equals("/api/m3/admin/overview"))return "G6-P08";
            if(p.matches("/api/m3/admin/outbox-references/[^/]+"))return "G6-P11";
            if(p.equals("/api/m3/admin/operations"))return "G3-P14b";
            if(p.matches("/api/m3/operations/[^/]+"))return "G3-P14a";
            if(p.equals("/api/m3/admin/metrics"))return "G3-P14d";
        }
        if("POST".equals(method)){
            if(p.matches("/api/m3/admin/notifications/[^/]+/retry"))return "G6-P04";
            if(p.matches("/api/m3/admin/operations/[^/]+/retry"))return "G3-P14c";
        }
        return null;
    }
}
