package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.domain.*;
import cn.edu.campus.approval.g2.persistence.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;

@Component @G2Enabled
public class ApprovalInbox {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ApprovalInbox.class);
    private final ApprovalStore store;private final JdbcTemplate db;private final G2Codecs json;private final ApprovalEvents events;private final ApprovalService service;
    public ApprovalInbox(ApprovalStore store,JdbcTemplate db,G2Codecs json,ApprovalEvents events,ApprovalService service){this.store=store;this.db=db;this.json=json;this.events=events;this.service=service;}
    public Map<String,Object> accept(byte[] bytes){
        json.body(bytes);String raw=new String(bytes,java.nio.charset.StandardCharsets.UTF_8);events.invalidation(raw);var event=json.read(raw,JsonNode.class);
        UUID id=UUID.fromString(event.path("eventId").asString()),application=UUID.fromString(event.path("payload").path("applicationId").asString()),room=UUID.fromString(event.path("roomId").asString());String digest=json.digest(json.read(raw,Object.class));
        return store.atomic(()->{
            var app=store.find(application);if(app.isPresent()&&!app.get().roomId().equals(room))throw new ApprovalFailure(403,"FORBIDDEN","事件来源与申请房间不匹配");
            int added=db.update("insert into m2.g2_inbox(event_id,application_id,room_id,request_digest,envelope,accepted_at) values(?,?,?,?,?::jsonb,clock_timestamp()) on conflict do nothing",id,application,room,digest,raw);
            if(added==0){String old=db.queryForObject("select request_digest from m2.g2_inbox where event_id=?",String.class,id);if(!json.sameDigest(old,digest))throw ApprovalFailure.invalid("eventId","同一事件ID的正文不同");}
            apply(id,application,room,event);return ApprovalWire.map("eventId",id,"accepted",true,"duplicate",added==0);
        });
    }
    private void apply(UUID eventId,UUID application,UUID room,JsonNode envelope){
        if(store.find(application).isEmpty()){
            var pending=db.queryForList("select attempt_count from m2.g2_inbox where event_id=? and applied_at is null for update",Integer.class,eventId);
            if(!pending.isEmpty())postpone(eventId,UUID.fromString(envelope.path("traceId").asString()),"NOT_FOUND",false,store.now());
            return;
        }
        var before=store.lock(application);
        var pending=db.queryForList("select applied_at is null from m2.g2_inbox where event_id=? for update",Boolean.class,eventId);if(pending.isEmpty()||!pending.getFirst())return;
        if(!before.roomId().equals(room))throw new ApprovalFailure(403,"FORBIDDEN","事件来源与申请房间不匹配");
        var payload=envelope.path("payload");long version=Long.parseLong(payload.path("sourceVersion").asString());
        if(version>before.sourceVersion())throw new ApprovalFailure(403,"FORBIDDEN","事件来源版本不属于本申请的已受理操作");
        if(before.claim().claimId()!=null&&!before.claim().claimId().toString().equals(payload.path("claimId").asString()))throw new ApprovalFailure(403,"FORBIDDEN","事件占用标识与本申请已确认来源不一致");
        Instant now=store.now();var confirmed=new ApprovalApplication.ClaimCheck(ApprovalApplication.ClaimState.INVALIDATED,UUID.fromString(payload.path("claimId").asString()),null,
            ApprovalResources.parse(payload.path("effectiveAt").asString()),now,true,payload.path("reason").asString(),Long.toString(version));
        var after=before.invalidate(confirmed,payload.path("reason").asString(),now);
        if(after!=before){store.save(before,after);service.changed(before,after,null,UUID.fromString(envelope.path("traceId").asString()),"G2-I01");}
        var result=ApprovalWire.map("outcome",after==before?"ALREADY_APPLIED":"APPLIED","record",Map.of("type","WHOLE","id",application),"resultVersion",Long.toString(after.version()),"effectiveAt",ApprovalWire.time(confirmed.effectiveAt()));
        db.update("update m2.g2_inbox set applied_at=?,status='SUCCEEDED',version=version+1,attempt_count=attempt_count+1,updated_at=?,next_retry_at=null,needs_attention=false,error=null,result=?::jsonb where event_id=?",ApprovalStore.time(now),ApprovalStore.time(now),json.json(result),eventId);
    }
    @Scheduled(fixedDelay=5000) public void pending(){
        var rows=db.query("select event_id,application_id,room_id,envelope::text from m2.g2_inbox where applied_at is null and (status='PENDING' or (status='RETRY_WAIT' and next_retry_at<=clock_timestamp())) order by accepted_at,event_id limit 40",(r,i)->new Object[]{r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getObject(3,UUID.class),r.getString(4)});
        for(var row:rows)try{store.atomic(()->{apply((UUID)row[0],(UUID)row[1],(UUID)row[2],json.read((String)row[3],JsonNode.class));return null;});}catch(RuntimeException failure){
            try{store.atomic(()->{postpone((UUID)row[0],UUID.fromString(json.read((String)row[3],JsonNode.class).path("traceId").asString()),failure instanceof ApprovalFailure f?f.code():"DEPENDENCY_UNAVAILABLE",failure instanceof ApprovalFailure f&&Set.of(400,403,409).contains(f.status()),store.now());return null;});}
            catch(RuntimeException unavailable){LOG.warn("G2 inbox recovery unavailable for event {}",row[0]);}
        }
    }
    private void postpone(UUID event,UUID trace,String code,boolean blocked,Instant now){
        var rows=db.queryForList("select attempt_count from m2.g2_inbox where event_id=? and applied_at is null for update",Integer.class,event);if(rows.isEmpty())return;
        int attempt=rows.getFirst()+1,seconds=attempt==1?5:attempt==2?15:attempt==3?30:60;
        var error=ApprovalWork.error(code,blocked?"事件来源与本地申请事实不一致，需核验原事件":"事件已持久收件，等待本地原申请可应用后继续",trace,event);
        db.update("update m2.g2_inbox set status=?,version=version+1,attempt_count=attempt_count+1,updated_at=?,next_retry_at=?,needs_attention=(? or accepted_at<=?::timestamptz-interval '5 minutes'),error=?::jsonb where event_id=? and applied_at is null",
            blocked?"BLOCKED":"RETRY_WAIT",ApprovalStore.time(now),blocked?null:ApprovalStore.time(now.plusSeconds(seconds)),blocked,ApprovalStore.time(now),json.json(error),event);
    }
}
