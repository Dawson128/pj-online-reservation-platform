package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.domain.*;
import cn.edu.campus.approval.g2.persistence.*;
import cn.edu.campus.approval.g5.api.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.regex.Pattern;

/** Records requested ids and confirmed scope only; no request body, contact, session or free-form reason. */
@Component @G2Enabled
public class ApprovalRejectionAudit {
    private final ApprovalStore store;private final ApprovalWork work;private final JdbcTemplate db;
    private static final Pattern APPLICATION=Pattern.compile("^/api/m2/applications/([0-9a-f-]{36})(?:/.*)?$");
    private static final Pattern OPERATION=Pattern.compile("^/api/m2/(?:admin/)?operations/([0-9a-f-]{36})(?:/.*)?$");
    public ApprovalRejectionAudit(ApprovalStore store,ApprovalWork work,JdbcTemplate db){this.store=store;this.work=work;this.db=db;}
    public void record(HttpServletRequest request,ApprovalFailure failure){
        var trace=AuthFilter.trace(request);var actor=(Principal)request.getAttribute(AuthFilter.PRINCIPAL);String path=request.getServletPath();
        store.atomic(()->{
            UUID source=trace,room=null,operation=null;long version=1;String type="SYSTEM";
            var application=APPLICATION.matcher(path);var op=OPERATION.matcher(path);
            if(application.matches()){
                UUID id=valid(application.group(1));if(id!=null){source=id;var app=store.find(id);if(app.isPresent()){room=app.get().roomId();version=app.get().version();type="WHOLE";}}
            }else if(op.matches()){
                UUID id=valid(op.group(1));if(id!=null){operation=id;var resource=work.find(id);
                    if(resource.isPresent()){source=resource.get().applicationId();room=resource.get().roomId();type="WHOLE";version=store.find(source).map(ApprovalApplication::version).orElse(1L);}
                    else{var refs=db.query("select e.source_id,e.room_id,e.source_version,e.envelope->'aggregate'->>'type' as source_type from m2.g2_outbox o join m2.g2_event e using(event_id) where o.id=? union all select application_id,room_id,1::bigint,'WHOLE' from m2.g2_inbox where event_id=?",
                        (r,i)->new Scope(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getLong(3),r.getString(4)),id,id);
                        if(!refs.isEmpty()){var ref=refs.getFirst();source=ref.source();room=ref.room();version=ref.version();type=ref.type();}}
                }
            }
            work.operationalAudit(type,source,version,room,actor==null?null:actor.userId(),trace,operation,action(path,request.getMethod()),"FAILURE",failure.code(),null,null,store.now());return null;
        });
    }
    private record Scope(UUID source,UUID room,long version,String type){}
    private static UUID valid(String value){try{return ApprovalWire.uuid(value,"id");}catch(ApprovalFailure invalid){return null;}}
    private static String action(String path,String method){
        if(path.equals("/internal/integration-events"))return "G2-I01";
        if(path.startsWith("/internal/outbox-references/"))return "G6-I03b";
        if(path.equals("/api/m2/application-rules"))return "G2-P09";
        if(path.equals("/api/m2/admin/operations"))return "G2-P08b";
        if(path.equals("/api/m2/admin/metrics"))return "G2-P08d";
        if(path.contains("/operations/"))return method.equals("POST")?"G2-P08c":"G2-P08a";
        if(path.endsWith("/decisions"))return "G2-P05";if(path.endsWith("/withdraw"))return "G2-P06";if(path.endsWith("/terminate"))return "G2-P07";
        if(path.endsWith("/history"))return "G2-P04";
        return method.equals("POST")?"G2-P01":path.equals("/api/m2/applications")?"G2-P02":"G2-P03";
    }
}
