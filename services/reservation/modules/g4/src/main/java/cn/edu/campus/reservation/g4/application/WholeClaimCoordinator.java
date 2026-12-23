package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.TxContext;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.domain.model.*;
import cn.edu.campus.reservation.g4.persistence.*;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** G4's M2 adapter. Remote eligibility precedes this outer room transaction; refusals commit as values. */
@Service @Profile("!shell") @ConditionalOnProperty(name="G2_ENABLED",havingValue="true")
public class WholeClaimCoordinator {
    public record Adjudication(UUID operation,UUID source,UUID room,String digest,int httpStatus,String kind,JsonNode result,JsonNode error,String expiryOutcome){}
    private final JdbcTemplate db;private final ResourceTransactionCoordinator transactions;private final ResourceWriteRepository writes;
    private final ResourceQueryRepository queries;private final SourceClaimCoordinator sources;private final WholeEligibility eligibility;
    private final PersonalLedger ledger;private final TransactionJournal journal;private final G4EventFactory events;private final ObjectMapper json;private final TransactionTemplate tx;
    public WholeClaimCoordinator(JdbcTemplate db,ResourceTransactionCoordinator transactions,ResourceWriteRepository writes,ResourceQueryRepository queries,
        SourceClaimCoordinator sources,WholeEligibility eligibility,PersonalLedger ledger,TransactionJournal journal,G4EventFactory events,ObjectMapper json,PlatformTransactionManager manager){
        this.db=db;this.transactions=transactions;this.writes=writes;this.queries=queries;this.sources=sources;this.eligibility=eligibility;this.ledger=ledger;this.journal=journal;this.events=events;this.json=json;
        tx=new TransactionTemplate(manager);tx.setTimeout(15);
    }
    public Optional<Adjudication> find(UUID operation){return db.query("select * from g4_whole_adjudication where operation_id=?",(r,i)->new Adjudication(operation,r.getObject("source_id",UUID.class),r.getObject("room_id",UUID.class),r.getString("request_digest"),r.getInt("http_status"),r.getString("kind"),json.readTree(r.getString("result")),r.getString("error")==null?null:json.readTree(r.getString("error")),r.getString("expiry_outcome")),operation).stream().findFirst();}
    public Adjudication execute(UUID source,WholeClaimInput input){
        String digest=digest(source,input);var replay=find(input.operationId());if(replay.isPresent())return replay(replay.get(),source,input,digest);
        // A new approval is the only command requiring remote qualification. No transaction is held here.
        var facts=!input.expiry()&&"ACTIVE".equals(input.desiredState())&&writes.findClaim(SourceType.WHOLE,source).isEmpty()?eligibility.current(source,input):null;
        return tx.execute(ignored->transactions.withLockedRoom(input.roomId(),input.actorUserId(),input.traceId(),ctx->locked(source,input,digest,facts,ctx)));
    }
    private Adjudication locked(UUID source,WholeClaimInput c,String digest,WholeEligibility.Facts facts,TxContext ctx){
        var replay=find(c.operationId());if(replay.isPresent())return replay(replay.get(),source,c,digest);
        // Cross-room attempts with one source are serialized by this unique immutable snapshot row.
        db.update("insert into g4_whole_snapshot(source_id,room_id,application,created_at) values(?,?,?::jsonb,?) on conflict(source_id) do nothing",source,c.roomId(),json.writeValueAsString(c.application()),Timestamp.from(ctx.lockedAt()));
        var snapshots=db.query("select room_id,application::text from g4_whole_snapshot where source_id=?",(r,i)->Map.entry(r.getObject(1,UUID.class),json.readTree(r.getString(2))),source);
        if(snapshots.size()!=1||!snapshots.getFirst().getKey().equals(c.roomId())||!snapshots.getFirst().getValue().equals(json.valueToTree(c.application())))throw refuse(409,"SNAPSHOT_MISMATCH");
        var cursor=writes.findCursor(SourceType.WHOLE,source);
        if(cursor.isPresent()&&!cursor.get().roomId().equals(c.roomId()))throw refuse(409,"SNAPSHOT_MISMATCH");
        if(cursor.isPresent()&&cursor.get().maxVersion()>=c.sourceVersion())throw refuse(409,cursor.get().maxVersion()==c.sourceVersion()?"IDEMPOTENCY_CONFLICT":"STALE_SOURCE_VERSION");
        var existing=writes.findClaim(SourceType.WHOLE,source);Instant now=ledger.now();String code=null,expiryOutcome=null;
        if(c.expiry()){
            if(now.isBefore(c.application().deadline()))throw refuse(409,"DEADLINE_NOT_REACHED");
            if(existing.isPresent()&&existing.get().state().terminal()){
                expiryOutcome="TERMINAL";recordUnchanged(source,c,digest,existing.get(),now);
            }else if(existing.isPresent()&&existing.get().state()==ClaimState.ACTIVE&&existing.get().effectiveAt().isBefore(c.application().deadline())){
                expiryOutcome="ALREADY_APPROVED";recordUnchanged(source,c,digest,existing.get(),now);
            }else{
                expiryOutcome="EXPIRED";
                if(existing.isEmpty())tombstone(source,c,digest,ClaimState.EXPIRED,null,now);
                else{
                    var before=existing.get();int n=db.update("update resource_claim set state='EXPIRED',version=version+1,source_version=?,operation_id=?,updated_at=? where id=? and version=?",c.sourceVersion(),c.operationId(),Timestamp.from(now),before.id(),before.version());
                    if(n!=1)throw new IllegalStateException("Whole expiry version changed under room lock");
                    ClaimAudits.append(writes,journal,events,before,ClaimState.ACTIVE,ClaimState.EXPIRED,now,now,c.reason(),c.operationId(),c.sourceVersion(),c.actorUserId(),c.traceId(),"G4-I05");
                    recordUnchanged(source,c,digest,writes.findClaim(SourceType.WHOLE,source).orElseThrow(),now);
                }
            }
        }else if(c.desiredState().equals("RELEASED")){
            if(existing.isEmpty())tombstone(source,c,digest,ClaimState.RELEASED,null,now);
            else if(existing.get().state().terminal())recordUnchanged(source,c,digest,existing.get(),now);
            else{
                var outcome=sources.executeLocked(new SourceClaimCommand.Release(SourceType.WHOLE,source,c.roomId(),c.operationId(),digest,c.sourceVersion(),c.actorUserId(),now,c.reason(),c.traceId()),ctx);
                if(!(outcome instanceof ClaimOutcome.Applied))throw new IllegalStateException("A locked release must apply");
                db.update("update resource_claim set source_version=?,operation_id=? where source_type='WHOLE' and source_id=?",c.sourceVersion(),c.operationId(),source);
            }
        }else{
            if(existing.isPresent())throw refuse(409,existing.get().state().terminal()?"SOURCE_TERMINAL":"STATE_CONFLICT");
            if(!now.isBefore(c.application().deadline())){
                code="DEADLINE_PASSED";tombstone(source,c,digest,ClaimState.EXPIRED,code,now);
            }else{
                if(facts==null||!now.isBefore(facts.validUntil())||!Long.toString(ctx.roomVersion()).equals(facts.roomVersion()))throw refuse(503,"DEPENDENCY_UNAVAILABLE");
                var room=queries.findRoom(c.roomId()).orElseThrow();
                boolean open=queries.loadOpening(c.roomId(),c.application().start().atZone(OpeningCalendar.ZONE).toLocalDate(),c.application().end().atZone(OpeningCalendar.ZONE).toLocalDate())
                    .map(o->o.toCalendar().fullyOpen(new Interval(c.application().start(),c.application().end()))).orElse(false);
                if(!facts.eligible()){code="QUALIFICATION_REVOKED";tombstone(source,c,digest,ClaimState.REJECTED,code,now);}
                else if(!room.enabled()||c.application().attendeeCount()>room.capacity()||!open){code="RESOURCE_CONFLICT";tombstone(source,c,digest,ClaimState.REJECTED,code,now);}
                else{
                    // Re-read DB time immediately before final adjudication. It is never the HTTP arrival time.
                    now=ledger.now();if(!now.isBefore(facts.validUntil()))throw refuse(503,"DEPENDENCY_UNAVAILABLE");
                    if(!now.isBefore(c.application().deadline())){code="DEADLINE_PASSED";tombstone(source,c,digest,ClaimState.EXPIRED,code,now);}
                    else{
                        var outcome=sources.executeWholeLocked(new SourceClaimCommand.Create(SourceType.WHOLE,source,c.roomId(),c.operationId(),digest,c.sourceVersion(),c.actorUserId(),now,c.application().start(),c.application().end(),c.reason(),c.traceId()),ctx,c.application().deadline(),facts.validUntil());
                        if(outcome instanceof ClaimOutcome.Declined declined){if(!declined.code().recordsTombstone()&&declined.code()!=ClaimRejectionCode.DEADLINE_PASSED)throw refuse(declined.httpStatus(),declined.code().name());code=declined.code().name();}
                    }
                }
            }
        }
        var claim=writes.findClaim(SourceType.WHOLE,source).orElseThrow();
        var result=result(claim);Object error=code==null?null:error(code,c.traceId(),c.operationId());
        if(error!=null){result.put("rejection",error);
            db.update("update claim_operation_result set http_status=?,rejection_body=?::jsonb,result_version=? where operation_id=?",code.equals("RESOURCE_CONFLICT")?409:422,json.writeValueAsString(error),c.sourceVersion(),c.operationId());}
        int status=code==null?200:code.equals("RESOURCE_CONFLICT")?409:422;
        db.update("insert into g4_whole_adjudication(operation_id,source_id,room_id,source_version,request_digest,http_status,kind,result,error,expiry_outcome,created_at) values(?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?)",
            c.operationId(),source,c.roomId(),c.sourceVersion(),digest,status,code==null?"APPLIED":"DECLINED",json.writeValueAsString(result),error==null?null:json.writeValueAsString(error),expiryOutcome,Timestamp.from(now));
        ledger.advanceVersion(ctx);return find(c.operationId()).orElseThrow();
    }
    private void tombstone(UUID source,WholeClaimInput c,String digest,ClaimState state,String code,Instant now){
        UUID id=UUID.randomUUID();var claim=new ClaimRecord(id,1,c.roomId(),null,SourceType.WHOLE,source,c.application().start(),c.application().end(),state,now,state==ClaimState.RELEASED?now:null,c.reason(),state==ClaimState.RELEASED?c.reason():null,c.sourceVersion(),c.operationId());
        writes.insertClaim(claim);ClaimAudits.append(writes,journal,events,claim,null,state,now,now,c.reason(),c.operationId(),c.sourceVersion(),c.actorUserId(),c.traceId(),c.expiry()?"G4-I05":"G4-I04");
        writes.upsertCursor(SourceType.WHOLE,source,c.roomId(),c.sourceVersion());
        writes.insertOperationResult(new OperationResultRow(c.operationId(),SourceType.WHOLE,source,c.roomId(),digest,code==null?"APPLIED":"DECLINED",state,c.sourceVersion(),now,code==null?null:code.equals("RESOURCE_CONFLICT")?409:422,code,code==null?null:json.writeValueAsString(error(code,c.traceId(),c.operationId()))));
        journal.recordOperation(new TransactionJournal.OperationRecord(c.operationId(),SourceType.WHOLE,source,c.roomId(),c.actorUserId(),digest,now,"SUCCEEDED",code==null?(state==ClaimState.EXPIRED?"EXPIRED":"APPLIED"):"REJECTED",1L,state,code,id));
    }
    private void recordUnchanged(UUID source,WholeClaimInput c,String digest,ClaimRecord claim,Instant now){
        writes.upsertCursor(SourceType.WHOLE,source,c.roomId(),c.sourceVersion());
        writes.insertOperationResult(new OperationResultRow(c.operationId(),SourceType.WHOLE,source,c.roomId(),digest,"APPLIED",claim.state(),c.sourceVersion(),now,null,null,null));
        journal.recordOperation(new TransactionJournal.OperationRecord(c.operationId(),SourceType.WHOLE,source,c.roomId(),c.actorUserId(),digest,now,"SUCCEEDED",claim.state()==ClaimState.ACTIVE?"ALREADY_APPLIED":"TERMINAL",claim.version(),claim.state(),null,claim.id()));
    }
    public Map<String,Object> result(ClaimRecord claim){
        var times=db.query("select state,effective_at from claim_history where claim_id=? order by effective_at,event_id",(r,i)->Map.entry(r.getString(1),r.getTimestamp(2).toInstant()),claim.id());
        Instant approved=times.stream().filter(t->t.getKey().equals("ACTIVE")).map(Map.Entry::getValue).findFirst().orElse(null);
        Instant effective=times.stream().filter(t->t.getKey().equals(claim.state().name())).map(Map.Entry::getValue).reduce((first,last)->last).orElse(claim.effectiveAt());
        Object rejection=null;
        if(claim.state()==ClaimState.REJECTED||claim.state()==ClaimState.EXPIRED){
            var errors=db.query("select rejection_body::text from claim_operation_result where source_type=? and source_id=? and outcome='DECLINED' order by created_at,operation_id",(r,i)->json.readTree(r.getString(1)),claim.sourceType().name(),claim.sourceId());
            if(!errors.isEmpty())rejection=errors.getFirst();
        }
        long version=writes.findCursor(claim.sourceType(),claim.sourceId()).map(SourceCursorRow::maxVersion).orElse(claim.sourceVersion());
        return map("source",Map.of("type",claim.sourceType().name(),"id",claim.sourceId()),"claimId",claim.id(),"state",claim.state().name(),"effectiveAt",time(effective),"effectiveApprovedAt",time(approved),"resultVersion",Long.toString(version),"impactCount",0,"reason",claim.state()==ClaimState.RELEASED?claim.releaseReason():claim.reason(),"rejection",rejection);
    }
    private Adjudication replay(Adjudication prior,UUID source,WholeClaimInput c,String digest){if(!prior.source().equals(source)||!prior.room().equals(c.roomId())||!prior.digest().equals(digest))throw refuse(409,"IDEMPOTENCY_CONFLICT");return prior;}
    private String digest(UUID source,WholeClaimInput input){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(List.of(source,input))));}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
    private static ReservationException refuse(int status,String code){return new ReservationException(status,code);}
    public static String time(Instant instant){return instant==null?null:java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX").format(instant.atOffset(ZoneOffset.ofHours(8)));}
    private static Map<String,Object> map(Object... entries){var result=new LinkedHashMap<String,Object>();for(int i=0;i<entries.length;i+=2)result.put((String)entries[i],entries[i+1]);return result;}
    private static Map<String,Object> error(String code,UUID trace,UUID operation){return map("code",code,"message","整室申请资源裁决未通过","traceId",trace,"details",map("fields",List.of(),"conflicts",List.of(),"currentVersion",null,"operationId",operation,"retryAfterSeconds",null));}
}
