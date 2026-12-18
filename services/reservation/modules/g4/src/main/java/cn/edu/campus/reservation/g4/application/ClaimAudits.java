package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import java.time.Instant;
import java.util.UUID;

/** The history pointer and its real, durable audit event share the caller's transaction. */
public final class ClaimAudits {
    private ClaimAudits(){}
    public static void append(ResourceWriteRepository writes,TransactionJournal journal,G4EventFactory events,
            ClaimRecord claim,ClaimState before,ClaimState after,Instant effective,Instant processed,
            String reason,UUID operation,long version,UUID actor,UUID trace,String action){
        var event=events.historyAudit(claim,before,after,effective,processed,operation,version,actor,trace,action);
        writes.insertAuditedHistory(claim.id(),event.eventId(),after,effective,processed,reason,operation,version,event.eventId());
        journal.enqueue(new TransactionJournal.OutboxDraft(event.eventId(),"AuditRecorded",claim.sourceType().name(),
                claim.sourceId(),version,claim.roomId(),processed,actor,actor==null?"SYSTEM":"USER",trace,operation,event.payload()));
    }
}
