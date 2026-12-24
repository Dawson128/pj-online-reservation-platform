package cn.edu.campus.maintenance.g3.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** G3 owns this state. Reporting never creates a room restriction. */
public record WorkOrder(
        UUID id, long version, Instant createdAt, Instant updatedAt,
        UUID reporterId, UUID roomId, String roomCode, String roomName,
        UUID seatId, String seatCode, String category, String description, Contact contact,
        Status status, Phase processingPhase, UUID assigneeId,
        Instant firstRepairStartedAt, Instant acceptedAt, long sourceVersion,
        ClaimCheck claim, UUID currentOperationId, List<Escalation> escalations,
        Evaluation evaluation, List<UUID> actualRepairerIds,
        Boolean acceptancePassed, String acceptanceReason, UUID acceptanceActorId) {
    public enum Status {
        SUBMITTED, ASSIGNED, STARTING, REPAIRING, PENDING_ACCEPTANCE, ACCEPTING, ACCEPTED, CANCELLED, CLOSED;
        public boolean terminal() { return this==CANCELLED || this==CLOSED || this==ACCEPTED; }
        public boolean frozen() { return this==STARTING || this==ACCEPTING; }
    }
    public enum Phase { NONE, STARTING, ACCEPTING, VERIFYING }
    public enum ClaimState { ACTIVE, RELEASED, INVALIDATED, REJECTED, EXPIRED, ABSENT }
    public record Contact(String name, String value) {
        public Contact { name=text(name,"contact.name",100); value=text(value,"contact.value",254); }
    }
    public record ClaimCheck(ClaimState state, UUID claimId, Instant effectiveApprovedAt,
                             Instant effectiveAt, Instant checkedAt, boolean verified,
                             String reason, String sourceVersion) {
        public static ClaimCheck absent() { return new ClaimCheck(ClaimState.ABSENT,null,null,null,null,false,null,null); }
    }
    public record Escalation(String type, Instant dueAt, Instant recordedAt, UUID eventId) { }
    public record Evaluation(int score, String comment, Instant evaluatedAt, UUID reporterId) { }

    public WorkOrder {
        Objects.requireNonNull(id); Objects.requireNonNull(reporterId); Objects.requireNonNull(roomId);
        Objects.requireNonNull(status); Objects.requireNonNull(processingPhase); Objects.requireNonNull(claim);
        Objects.requireNonNull(contact); Objects.requireNonNull(createdAt); Objects.requireNonNull(updatedAt);
        roomCode=text(roomCode,"roomCode",40); roomName=text(roomName,"roomName",100);
        category=category(category); description=text(description,"description",1000);
        if(seatId==null != (seatCode==null)) throw WorkFailure.invalid("seatId","座位编号与座位ID必须同时存在或同时为空");
        if(seatCode!=null) seatCode=text(seatCode,"seatCode",40);
        escalations=List.copyOf(escalations==null?List.of():escalations);
        actualRepairerIds=List.copyOf(actualRepairerIds==null?List.of():actualRepairerIds);
        if(escalations.size()>2) throw new IllegalArgumentException("At most two escalation records");
        if(actualRepairerIds.size()>100) throw WorkFailure.invalid("actualRepairerIds","实际维修人超过100人，须管理员处理");
        if((processingPhase==Phase.NONE)!=(currentOperationId==null))
            throw new IllegalArgumentException("A frozen phase requires the current operation");
        if(version<1||sourceVersion<1) throw new IllegalArgumentException("Versions start at 1");
    }

    public static WorkOrder create(UUID id, UUID reporter, UUID room, String roomCode, String roomName,
                                   UUID seatId, String seatCode, String category, String description,
                                   Contact contact, Instant now) {
        return new WorkOrder(id,1,now,now,reporter,room,roomCode,roomName,seatId,seatCode,category,description,contact,
                Status.SUBMITTED,Phase.NONE,null,null,null,1,ClaimCheck.absent(),null,List.of(),null,List.of(),null,null,null);
    }

    public WorkOrder assign(UUID assignee, Instant now) {
        idle();
        if(status!=Status.SUBMITTED && status!=Status.ASSIGNED) throw WorkFailure.conflict("当前状态不能派单或改派");
        Objects.requireNonNull(assignee);
        if(assignee.equals(assigneeId)) throw WorkFailure.conflict("不能重复派给同一维修人");
        return change(Status.ASSIGNED,Phase.NONE,sourceVersion,assignee,firstRepairStartedAt,acceptedAt,claim,null,
                escalations,evaluation,actualRepairerIds,null,null,null,now);
    }

    public WorkOrder start(UUID actor, UUID operation, Instant now) {
        idle();
        if(status!=Status.ASSIGNED) throw WorkFailure.conflict("只有已派单工单可以开始维修");
        if(!actor.equals(assigneeId)) throw WorkFailure.forbidden();
        return change(Status.STARTING,Phase.STARTING,sourceVersion+1,assigneeId,firstRepairStartedAt,acceptedAt,claim,
                required(operation),escalations,evaluation,actualRepairerIds,null,null,null,now);
    }

    public WorkOrder confirmStart(UUID operation, long expectedSourceVersion, ClaimCheck confirmed, Instant now) {
        if(status.terminal()||!Objects.equals(currentOperationId,operation)||sourceVersion!=expectedSourceVersion) return this;
        if(confirmed==null||!confirmed.verified()||confirmed.state()!=ClaimState.ACTIVE||confirmed.effectiveAt()==null)
            throw new IllegalArgumentException("Repair start requires a proven ACTIVE restriction");
        var repairers=addRepairer(actualRepairerIds,assigneeId);
        return change(Status.REPAIRING,Phase.NONE,sourceVersion,assigneeId,confirmed.effectiveAt(),acceptedAt,confirmed,
                null,escalations,evaluation,repairers,null,null,null,now);
    }

    public WorkOrder progress(UUID actor, Instant now) {
        idle();
        if(status!=Status.REPAIRING) throw WorkFailure.conflict("只有维修中工单可以填写进度");
        if(!actor.equals(assigneeId)) throw WorkFailure.forbidden();
        return change(status,Phase.NONE,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,null,
                escalations,evaluation,addRepairer(actualRepairerIds,actor),acceptancePassed,acceptanceReason,acceptanceActorId,now);
    }

    public WorkOrder complete(UUID actor, Instant now) {
        idle();
        if(status!=Status.REPAIRING) throw WorkFailure.conflict("只有维修中工单可以提交完工");
        if(!actor.equals(assigneeId)) throw WorkFailure.forbidden();
        return change(Status.PENDING_ACCEPTANCE,Phase.NONE,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,null,
                escalations,evaluation,addRepairer(actualRepairerIds,actor),null,null,null,now);
    }

    public WorkOrder rejectAcceptance(UUID actor, String reason, Instant now) {
        idle();
        if(status!=Status.PENDING_ACCEPTANCE) throw WorkFailure.conflict("只有待验收工单可以验收");
        if(actualRepairerIds.contains(actor)) throw new WorkFailure(403,"SELF_REVIEW_FORBIDDEN","实际维修人不能验收本工单");
        return change(Status.REPAIRING,Phase.NONE,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,null,
                escalations,evaluation,actualRepairerIds,false,text(reason,"reason",1000),actor,now);
    }

    public WorkOrder accept(UUID actor, String reason, UUID operation, Instant now) {
        idle();
        if(status!=Status.PENDING_ACCEPTANCE) throw WorkFailure.conflict("只有待验收工单可以验收");
        if(actualRepairerIds.contains(actor)) throw new WorkFailure(403,"SELF_REVIEW_FORBIDDEN","实际维修人不能验收本工单");
        return change(Status.ACCEPTING,Phase.ACCEPTING,sourceVersion+1,assigneeId,firstRepairStartedAt,acceptedAt,claim,
                required(operation),escalations,evaluation,actualRepairerIds,true,text(reason,"reason",1000),actor,now);
    }

    public WorkOrder confirmAccept(UUID operation, long expectedSourceVersion, ClaimCheck confirmed, Instant now) {
        if(status.terminal()||!Objects.equals(currentOperationId,operation)||sourceVersion!=expectedSourceVersion) return this;
        if(confirmed==null||!confirmed.verified()||confirmed.state()!=ClaimState.RELEASED)
            throw new IllegalArgumentException("Acceptance requires a proven RELEASED restriction");
        return change(Status.ACCEPTED,Phase.NONE,sourceVersion,assigneeId,firstRepairStartedAt,now,confirmed,
                null,escalations,evaluation,actualRepairerIds,true,acceptanceReason,acceptanceActorId,now);
    }

    public WorkOrder cancel(UUID actor, Instant now) {
        idle();
        if(!actor.equals(reporterId)) throw WorkFailure.missing();
        if(status!=Status.SUBMITTED) throw WorkFailure.conflict("派单后不能由上报人取消");
        return change(Status.CANCELLED,Phase.NONE,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,null,
                escalations,evaluation,actualRepairerIds,null,null,null,now);
    }

    public WorkOrder close(Instant now) {
        idle();
        if(status!=Status.SUBMITTED && status!=Status.ASSIGNED) throw WorkFailure.conflict("维修开始后不能直接关闭");
        return change(Status.CLOSED,Phase.NONE,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,null,
                escalations,evaluation,actualRepairerIds,null,null,null,now);
    }

    public WorkOrder evaluate(UUID actor, int score, String comment, Instant now) {
        if(!actor.equals(reporterId)) throw WorkFailure.forbidden();
        if(status!=Status.ACCEPTED) throw WorkFailure.conflict("只有已验收工单可以评价");
        if(evaluation!=null) throw new WorkFailure(409,"ALREADY_EVALUATED","该工单已经评价");
        if(acceptedAt==null||!now.isBefore(acceptedAt.plus(Duration.ofDays(7))))
            throw new WorkFailure(422,"EVALUATION_WINDOW_CLOSED","评价窗口已关闭");
        if(score<1||score>5) throw WorkFailure.invalid("score","评分须为1到5的整数");
        String note=comment==null?"":comment.strip();
        if(note.codePointCount(0,note.length())>500||note.codePoints().anyMatch(c->Character.isISOControl(c)&&c!='\n'))
            throw WorkFailure.invalid("comment","评价文字不符合要求");
        return change(status,processingPhase,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,currentOperationId,
                escalations,new Evaluation(score,note,now,actor),actualRepairerIds,acceptancePassed,acceptanceReason,acceptanceActorId,now);
    }

    public WorkOrder escalate(String type, Instant dueAt, UUID eventId, Instant now) {
        if(escalations.stream().anyMatch(item->item.type().equals(type))) return this;
        if("UNASSIGNED".equals(type)) {
            if(status!=Status.SUBMITTED||assigneeId!=null||now.isBefore(createdAt.plus(Duration.ofHours(4)))) return this;
        } else if("REPAIR_OVERDUE".equals(type)) {
            if(firstRepairStartedAt==null||status==Status.ACCEPTED||now.isBefore(firstRepairStartedAt.plus(Duration.ofHours(24)))) return this;
        } else throw WorkFailure.invalid("type","未知升级类型");
        var next=new ArrayList<>(escalations);
        next.add(new Escalation(type,dueAt,now,eventId));
        return change(status,processingPhase,sourceVersion,assigneeId,firstRepairStartedAt,acceptedAt,claim,currentOperationId,
                next,evaluation,actualRepairerIds,acceptancePassed,acceptanceReason,acceptanceActorId,now);
    }

    public WorkOrder withClaim(ClaimCheck fact) {
        return new WorkOrder(id,version,createdAt,updatedAt,reporterId,roomId,roomCode,roomName,seatId,seatCode,category,
                description,contact,status,processingPhase,assigneeId,firstRepairStartedAt,acceptedAt,sourceVersion,
                fact,currentOperationId,escalations,evaluation,actualRepairerIds,acceptancePassed,acceptanceReason,acceptanceActorId);
    }

    public boolean visibleTo(UUID actor, boolean assignedHistory) {
        if(actor.equals(reporterId)) return true;
        if(actor.equals(assigneeId)) return true;
        return assignedHistory && actualRepairerIds.contains(actor);
    }

    public boolean frozen() { return processingPhase!=Phase.NONE || status.frozen(); }

    private void idle() {
        if(frozen()) throw new WorkFailure(409,"OPERATION_IN_PROGRESS","原操作仍在处理中，请先核实原操作");
    }

    private WorkOrder change(Status status, Phase phase, long sourceVersion, UUID assignee, Instant started, Instant accepted,
                             ClaimCheck claim, UUID operation, List<Escalation> escalations, Evaluation evaluation,
                             List<UUID> repairers, Boolean passed, String reason, UUID acceptor, Instant now) {
        return new WorkOrder(id,Math.addExact(version,1),createdAt,now,reporterId,roomId,roomCode,roomName,seatId,seatCode,
                category,description,contact,status,phase,assignee,started,accepted,sourceVersion,claim,operation,
                escalations,evaluation,repairers,passed,reason,acceptor);
    }

    private static List<UUID> addRepairer(List<UUID> current, UUID actor) {
        var next=new LinkedHashSet<>(current); next.add(actor);
        if(next.size()>100) throw WorkFailure.invalid("actualRepairerIds","实际维修人超过100人，须管理员处理");
        return List.copyOf(next);
    }
    private static UUID required(UUID id) { return Objects.requireNonNull(id,"A durable operation id is required"); }
    private static String category(String value) {
        if(!Set.of("FACILITY","ELECTRICITY","ENVIRONMENT","OTHER").contains(value))
            throw WorkFailure.invalid("category","故障类别无效");
        return value;
    }
    public static String text(String value, String field, int max) {
        if(value==null) throw WorkFailure.invalid(field,"此字段不能为空");
        String trimmed=value.strip();
        int length=trimmed.codePointCount(0,trimmed.length());
        if(length<1||length>max||trimmed.codePoints().anyMatch(Character::isISOControl))
            throw WorkFailure.invalid(field,"此字段长度或字符不符合要求");
        return trimmed;
    }
}
