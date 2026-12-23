package cn.edu.campus.approval.g2.domain;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** G2 owns this state; an approval decision alone never establishes a resource claim. */
public record ApprovalApplication(
        UUID id, long version, Instant createdAt, Instant updatedAt,
        UUID applicantId, UUID roomId, String roomCode, String roomName,
        Instant start, Instant end, String purpose, int attendeeCount, Contact contact,
        Instant deadline, String configVersion, Status status, Phase processingPhase,
        long sourceVersion, List<Decision> decisions, ClaimCheck claim, String reason,
        UUID currentOperationId) {
    public enum Status {
        PENDING_L1,PENDING_L2,ACQUIRING,APPROVED,REJECTED,RESOURCE_CONFLICT,
        WITHDRAWING,WITHDRAWN,TERMINATING,TERMINATED,EXPIRED,CANCELLED_SYSTEM,FINISHING,FINISHED;
        public boolean terminal() {
            return Set.of(REJECTED,RESOURCE_CONFLICT,WITHDRAWN,TERMINATED,EXPIRED,CANCELLED_SYSTEM,FINISHED).contains(this);
        }
    }
    public enum Phase { NONE, ACQUIRING, VERIFYING, RELEASING }
    public enum ClaimState { ACTIVE, RELEASED, INVALIDATED, REJECTED, EXPIRED, ABSENT }
    public record Contact(String name, String value) {
        public Contact { name=text(name,"contact.name",100); value=text(value,"contact.value",254); }
    }
    public record Decision(int level, String decision, UUID actorId, String reason, Instant decidedAt) { }
    public record ClaimCheck(ClaimState state, UUID claimId, Instant effectiveApprovedAt,
                             Instant effectiveAt, Instant checkedAt, boolean verified,
                             String reason, String sourceVersion) {
        public static ClaimCheck absent() { return new ClaimCheck(ClaimState.ABSENT,null,null,null,null,false,null,null); }
    }
    public ApprovalApplication {
        Objects.requireNonNull(id); Objects.requireNonNull(applicantId); Objects.requireNonNull(roomId);
        Objects.requireNonNull(status); Objects.requireNonNull(processingPhase); Objects.requireNonNull(claim);
        decisions=List.copyOf(decisions);
        if(version<1||sourceVersion<1) throw new IllegalArgumentException("Positive versions required");
    }
    public static ApprovalApplication create(UUID id, UUID applicant, UUID room, String roomCode, String roomName,
            Instant start, Instant end, String purpose, int count, Contact contact, String configVersion,
            int advanceDays, int capacity, Instant now) {
        Objects.requireNonNull(start); Objects.requireNonNull(end); Objects.requireNonNull(contact);
        validateWindow(start,end,advanceDays,now);
        if(count<1||count>10000) throw ApprovalFailure.invalid("attendeeCount","人数须为1—10000的整数");
        if(count>capacity) throw new ApprovalFailure(422,"TIME_RULE_VIOLATION","申请人数超过房间容量","attendeeCount");
        Instant deadline=now.plus(Duration.ofHours(24));
        if(start.isBefore(deadline)) deadline=start;
        return new ApprovalApplication(id,1,now,now,applicant,room,roomCode,roomName,start,end,
                text(purpose,"purpose",500),count,contact,deadline,configVersion,
                Status.PENDING_L1,Phase.NONE,1,List.of(),ClaimCheck.absent(),null,null);
    }
    public static void validateWindow(Instant start,Instant end,int advanceDays,Instant now){
        var localStart=start.atOffset(ZoneOffset.ofHours(8));
        var localEnd=end.atOffset(ZoneOffset.ofHours(8));
        long seconds=Duration.between(start,end).getSeconds();
        if(localStart.getMinute()!=0||localStart.getSecond()!=0||localStart.getNano()!=0
                ||localEnd.getMinute()!=0||localEnd.getSecond()!=0||localEnd.getNano()!=0
                ||seconds<3600||seconds>8*3600||seconds%3600!=0
                ||start.isBefore(now.plusSeconds(3600))||start.isAfter(now.plus(Duration.ofDays(advanceDays)))) {
            throw new ApprovalFailure(422,"TIME_RULE_VIOLATION","须整点申请1—8小时，并满足提前窗口","start");
        }
    }
    public ApprovalApplication decide(UUID actor, int level, String decision, String reason, UUID operation, Instant now) {
        if(level!=1&&level!=2) throw ApprovalFailure.invalid("level","审批级次须为1或2");
        if(!Set.of("APPROVE","REJECT").contains(Objects.toString(decision,"")))
            throw ApprovalFailure.invalid("decision","审批决定须为APPROVE或REJECT");
        reason=text(reason,"reason",500);
        if(applicantId.equals(actor)||decisions.stream().anyMatch(d->d.actorId().equals(actor)))
            throw new ApprovalFailure(403,"SELF_REVIEW_FORBIDDEN","不得自审或由同一人完成两级审批");
        idle();
        if(!now.isBefore(deadline)) throw new ApprovalFailure(422,"DEADLINE_PASSED","总审批截止时刻已到达");
        if(status!=(level==1?Status.PENDING_L1:Status.PENDING_L2)) throw ApprovalFailure.conflict("当前不处于该级待审批状态");
        var next=new ArrayList<>(decisions); next.add(new Decision(level,decision,actor,reason,now));
        if(decision.equals("REJECT")) return change(status,Phase.RELEASING,sourceVersion+1,next,claim,reason,required(operation),now);
        if(level==1) return change(Status.PENDING_L2,Phase.NONE,sourceVersion,next,claim,null,null,now);
        return change(Status.ACQUIRING,Phase.ACQUIRING,sourceVersion+1,next,claim,reason,required(operation),now);
    }
    public ApprovalApplication withdraw(UUID actor, String reason, UUID operation, Instant now) {
        if(!applicantId.equals(actor)) throw new ApprovalFailure(403,"FORBIDDEN","只能撤销本人的申请");
        if(!now.isBefore(start)) throw ApprovalFailure.conflict("预约开始时刻及之后不得受理新的撤销");
        if(processingPhase!=Phase.NONE && !(status==Status.ACQUIRING&&processingPhase==Phase.ACQUIRING)) busy();
        if(!Set.of(Status.PENDING_L1,Status.PENDING_L2,Status.ACQUIRING,Status.APPROVED).contains(status))
            throw ApprovalFailure.conflict("当前状态不可撤销");
        return change(Status.WITHDRAWING,Phase.RELEASING,sourceVersion+1,decisions,claim,text(reason,"reason",1000),required(operation),now);
    }
    public ApprovalApplication terminate(String reason, UUID operation, Instant now) {
        idle();
        if(status!=Status.APPROVED||!now.isBefore(end)) throw ApprovalFailure.conflict("只能终止尚未结束的已批准申请");
        return change(Status.TERMINATING,Phase.RELEASING,sourceVersion+1,decisions,claim,text(reason,"reason",1000),required(operation),now);
    }
    public ApprovalApplication expire(UUID operation, Instant now) {
        if(now.isBefore(deadline)) throw ApprovalFailure.conflict("审批截止时刻尚未到达");
        if(!Set.of(Status.PENDING_L1,Status.PENDING_L2,Status.ACQUIRING).contains(status)) throw ApprovalFailure.conflict("当前申请无需截止裁决");
        if(processingPhase!=Phase.NONE&&processingPhase!=Phase.ACQUIRING) busy();
        return change(status,Phase.VERIFYING,sourceVersion+1,decisions,claim,"审批总截止已到，正在核验资源裁决",required(operation),now);
    }
    public ApprovalApplication finish(UUID operation, Instant now) {
        idle();
        if(status!=Status.APPROVED||now.isBefore(end)) throw ApprovalFailure.conflict("申请尚未到达结束条件");
        return change(Status.FINISHING,Phase.RELEASING,sourceVersion+1,decisions,claim,"预约时段结束",required(operation),now);
    }
    public ApprovalApplication confirm(UUID operation, long expectedSourceVersion, ClaimCheck confirmed,
                                       Status target, String reason, Instant now) {
        if(status.terminal()||!Objects.equals(currentOperationId,operation)||sourceVersion!=expectedSourceVersion) return this;
        Objects.requireNonNull(confirmed);
        if(!confirmed.verified()) throw new IllegalArgumentException("An unverified transport result cannot settle an operation");
        if(target==Status.APPROVED) {
            if(confirmed.state()!=ClaimState.ACTIVE||confirmed.effectiveApprovedAt()==null
                    ||!confirmed.effectiveApprovedAt().isBefore(deadline))
                throw new IllegalArgumentException("Approval requires a proven pre-deadline ACTIVE adjudication");
        } else if(!target.terminal()||confirmed.state()==ClaimState.ACTIVE||confirmed.state()==ClaimState.ABSENT) {
            throw new IllegalArgumentException("Terminal settlement requires a proven terminal resource result");
        }
        return change(target,Phase.NONE,sourceVersion,decisions,confirmed,reason,null,now);
    }
    public ApprovalApplication invalidate(ClaimCheck confirmed, String reason, Instant now) {
        if(status.terminal()) return this;
        if(!confirmed.verified()||confirmed.state()!=ClaimState.INVALIDATED)
            throw new IllegalArgumentException("Invalidation must be a proven G4 fact");
        return change(Status.CANCELLED_SYSTEM,Phase.NONE,sourceVersion,decisions,confirmed,text(reason,"reason",1000),null,now);
    }
    private ApprovalApplication change(Status status, Phase phase, long sourceVersion, List<Decision> decisions,
                                       ClaimCheck claim, String reason, UUID operation, Instant now) {
        return new ApprovalApplication(id,Math.addExact(version,1),createdAt,now,applicantId,roomId,roomCode,roomName,
                start,end,purpose,attendeeCount,contact,deadline,configVersion,status,phase,sourceVersion,decisions,claim,reason,operation);
    }
    private void idle() { if(processingPhase!=Phase.NONE) busy(); }
    private static void busy() { throw new ApprovalFailure(409,"OPERATION_IN_PROGRESS","原操作仍在处理中，请先核实原操作"); }
    private static UUID required(UUID id) { return Objects.requireNonNull(id,"A durable operation id is required"); }
    public static String text(String value, String field, int max) {
        if(value==null) throw ApprovalFailure.invalid(field,"此字段不能为空");
        String trimmed=value.strip();
        int length=trimmed.codePointCount(0,trimmed.length());
        if(length<1||length>max||trimmed.codePoints().anyMatch(Character::isISOControl))
            throw ApprovalFailure.invalid(field,"此字段长度或字符不符合要求");
        return trimmed;
    }
}
