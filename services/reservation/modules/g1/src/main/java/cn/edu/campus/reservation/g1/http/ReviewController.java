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

import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import static cn.edu.campus.reservation.g1.http.RecordQueries.*;

@RestController @Profile("!shell")
class ReviewController {
    private final RecordQueries records;
    private final ReservationWrites writes;
    private final ReservationStore store;
    private final IdentityGateway identity;
    private final JdbcTemplate jdbc;
    private final ResourceFactsPort facts;
    private final ReservationEvents events;
    private final ObjectMapper json;

    ReviewController(RecordQueries records,ReservationWrites writes,ReservationStore store,IdentityGateway identity,
        JdbcTemplate jdbc,ResourceFactsPort facts,ReservationEvents events,ObjectMapper json){
        this.records=records;this.writes=writes;this.store=store;this.identity=identity;
        this.jdbc=jdbc;this.facts=facts;this.events=events;this.json=json;
    }

    @GetMapping({"/api/m1/reservations","/api/m1/violations","/api/m1/admin/appeals"})
    Object list(@AuthenticationPrincipal CampusPrincipal p,HttpServletRequest r){
        var kind=r.getRequestURI().endsWith("/reservations")?Kind.RESERVATIONS:
            r.getRequestURI().endsWith("/violations")?Kind.VIOLATIONS:Kind.APPEALS;
        return identity.scan(p,r,actor -> ok(r,records.list(kind,actor,r)));
    }

    @GetMapping("/api/m1/appeals/{id}")
    Object detail(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,HttpServletRequest r){
        query(r);
        var v=records.violation(records.violationFor(id(id)));
        boolean own=p.userId().equals(v.ownerId())&&has(p,"violation:read-own");
        auditRoom(r,v.roomId());
        if(!own)identity.require(p,r,"violation:review",v.roomId(),true);
        return ok(r,records.detail(id(id),!own));
    }

    private Violation lock(UUID id){
        if(jdbc.queryForList("select id from violation where id=? for update",UUID.class,id).isEmpty())throw missing();
        return records.violation(id);
    }
    private ReservationException conflict(){return new ReservationException(409,"STATE_CONFLICT");}

    @PostMapping("/api/m1/violations/{id}/appeals")
    Object submit(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r){
        query(r);fields(body,"text");
        String content=field(body,"text",1000);
        UUID violation=id(id),trace=trace(r);
        var original=records.violation(violation);
        auditRoom(r,original.roomId());
        if(!original.ownerId().equals(p.userId()))throw missing();
        return result(writes.local(p.userId(),"/api/m1/violations/"+id+"/appeals",key(r),writes.digest(content),trace,201,()->{
            var v=lock(violation);
            if(!"ACTIVE".equals(v.status()))throw conflict();
            if(v.appealId()!=null)throw new ReservationException(409,"DUPLICATE_APPEAL");
            UUID appeal=UUID.randomUUID();
            jdbc.update("insert into violation_appeal(id,violation_id,text) values (?,?,?)",appeal,violation,content);
            events.review("AuditRecorded","APPEAL_CREATE",store.find(v.reservationId()),p.userId(),trace,null,"PENDING",Map.of());
            return records.appeal(appeal,false);
        },a->records.appeal(a,false)));
    }

    record Evidence(String kind,UUID id){}
    List<Evidence> evidence(JsonNode array,Violation v,CampusPrincipal p,String action){
        if(!array.isArray()||array.isEmpty()||array.size()>20)throw invalid();
        var reservation=store.find(v.reservationId());
        var result=new LinkedHashSet<Evidence>();
        for(var item:array){
            fields(item,"kind","id");
            var ref=new Evidence(field(item,"kind",16),id(field(item,"id",36)));
            boolean linked=switch(ref.kind()){
                case "RESERVATION" -> {
                    if(!ref.id().equals(v.reservationId()))throw invalid();
                    yield true;
                }
                case "CLAIM" -> (has(p,"resource:trace") && facts.hasClaimEvidence(p,"resource:trace",ref.id(),v.roomId(),v.reservationId()))
                    ||(has(p,"audit:read") && facts.hasClaimEvidence(p,"audit:read",ref.id(),v.roomId(),v.reservationId()));
                case "AUDIT" -> has(p,"audit:read")&&identityForAudit(p,v.roomId())&&Boolean.TRUE.equals(
                    jdbc.queryForObject("select exists(select from g1_outbox where event_id=? and aggregate_id=? and room_id=? and delivered_at is not null)",
                        Boolean.class,ref.id(),v.reservationId(),v.roomId()));
                case "WORK_ORDER" -> p!=null&&has(p,"workorder:read")
                    &&facts.maintenanceEvidence(p,v.roomId(),reservation.seatId(),ref.id(),true)!=null;
                default -> throw invalid();
            };
            if(!linked)throw denied();
            result.add(ref);
        }
        return List.copyOf(result);
    }
    private Ref correctionSource(CampusPrincipal p,Violation v,List<Evidence> refs){
        var reservation=store.find(v.reservationId());
        for(var ref:refs){
            if(!Set.of("WORK_ORDER","CLAIM").contains(ref.kind()))continue;
            var source=facts.maintenanceEvidence(p,v.roomId(),reservation.seatId(),ref.id(),ref.kind().equals("WORK_ORDER"));
            if(source!=null&&source.affected(reservation.createdAt(),reservation.start(),reservation.end(),v.occurredAt()))
                return new Ref(source.type(),source.sourceId());
        }
        return null;
    }
    private boolean identityForAudit(CampusPrincipal p,UUID room){
        return facts.roomIds(p,"audit:read",false).contains(room);
    }

    record Resolution(String appealStatus,boolean correct){}
    static Resolution resolve(String state,String appealState,String decision,boolean review){
        if(!"ACTIVE".equals(state)||review&&!"PENDING".equals(appealState))
            throw new ReservationException(409,"STATE_CONFLICT");
        if(!review&&!"CORRECT".equals(decision))throw invalid();
        boolean correct="CORRECT".equals(one(decision,"KEEP","CORRECT"));
        return new Resolution(correct?"CORRECTED":"KEPT",correct);
    }

    @PostMapping({"/api/m1/admin/appeals/{id}/decision","/api/m1/admin/violations/{id}/correct"})
    Object decide(@AuthenticationPrincipal CampusPrincipal p,@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r){
        query(r);
        boolean review=r.getRequestURI().endsWith("/decision");
        if(review)fields(body,"expectedVersion","reason","evidence","decision");
        else fields(body,"expectedVersion","reason","evidence");
        var decision=review?one(field(body,"decision",8),"KEEP","CORRECT"):"CORRECT";
        var reason=field(body,"reason",1000);
        long version=version(body);
        UUID target=id(id),vid=review?records.violationFor(target):target,key=key(r),trace=trace(r);
        String action=review?"violation:review":"violation:correct";
        var original=records.violation(vid);
        auditRoom(r,original.roomId());
        for(int attempt=0;attempt<2;attempt++){
            try{
                var room=original.roomId();
                var session=identity.session(r);
                var permit=identity.allowed(p,session,action,List.of(room)).get(room);
                if(permit==null){
                    boolean own=p.userId().equals(original.ownerId())&&has(p,"violation:read-own");
                    boolean visible=own||(!review&&has(p,"violation:read")
                        &&identity.allowed(p,session,"violation:read",List.of(room)).containsKey(room));
                    throw visible?denied():missing();
                }
                var refs=evidence(body.path("evidence"),original,p,action);
                // Persist each validated reference once, but retain order and multiplicity
                // in the request digest. Unique arrays keep the existing cache format.
                var submitted=new ArrayList<Evidence>();
                for(var item:body.path("evidence"))
                    submitted.add(new Evidence(field(item,"kind",16),id(field(item,"id",36))));
                String encoded=json.writeValueAsString(refs);
                return result(writes.local(p.userId(),r.getServletPath(),key,writes.digest(List.of(decision,reason,version,submitted)),trace,200,()->{
                    // The violation is the shared lock for appeal submission, review and direct correction.
                    var v=lock(vid);
                    permit.verify(v.roomId(),store.now());
                    var appeal=review?records.appeal(target,true):null;
                    var resolution=resolve(v.status(),appeal==null?null:appeal.status(),decision,review);
                    String current=review?appeal.version():v.version();
                    if(Long.parseLong(current)!=version)throw ReservationException.stale(Long.parseLong(current));
                    if(v.appealId()!=null){
                        int changed=jdbc.update("""
                            update violation_appeal set status=?,decision_reason=?,reviewer_id=?,decided_at=clock_timestamp(),
                              evidence=?::jsonb,version=version+1,updated_at=clock_timestamp() where id=? and status='PENDING'
                            """,resolution.appealStatus(),reason,p.userId(),encoded,v.appealId());
                        if(review&&changed!=1)throw conflict();
                    }
                    if(resolution.correct()){
                        jdbc.update("update violation set status='CORRECTED',version=version+1,updated_at=clock_timestamp() where id=?",vid);
                        var source=correctionSource(p,v,refs);
                        jdbc.update("insert into violation_correction(id,violation_id,actor_id,reason,evidence,source_type,source_id) values (?,?,?,?,?::jsonb,?,?)",
                            UUID.randomUUID(),vid,p.userId(),reason,encoded,source==null?null:source.type(),source==null?null:source.id());
                    }
                    var payload=new LinkedHashMap<String,Object>();
                    payload.put("violationId",vid);payload.put("reservationId",v.reservationId());
                    payload.put("ownerId",v.ownerId());payload.put("reason",reason);
                    if(review){payload.put("appealId",target);payload.put("decision",decision);}
                    events.review(review?"AppealDecided":"ViolationCorrected",review?"APPEAL_DECIDE":"VIOLATION_CORRECT",
                        store.find(v.reservationId()),p.userId(),trace,review?"PENDING":"ACTIVE",resolution.appealStatus(),payload);
                    return review?records.appeal(target,true):records.violation(vid);
                },null));
            }catch(IdentityGateway.Expired expired){if(attempt==1)throw unavailable();}
        }
        throw unavailable();
    }
}
