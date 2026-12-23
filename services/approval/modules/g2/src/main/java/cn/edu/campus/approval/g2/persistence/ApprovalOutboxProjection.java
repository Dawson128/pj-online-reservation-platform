package cn.edu.campus.approval.g2.persistence;
import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.application.*;
import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import cn.edu.campus.approval.g5.api.Principal;
import cn.edu.campus.approval.g5.api.AuthResponses;
import cn.edu.campus.approval.g5.api.OperationFacts.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.UUID;
@Repository @G2Enabled
public class ApprovalOutboxProjection implements cn.edu.campus.approval.g2.api.OutboxReadPort {
    private final JdbcTemplate db;private final G2Codecs json;
    public ApprovalOutboxProjection(JdbcTemplate db,G2Codecs json){this.db=db;this.json=json;}
    @Override public OutboxReference get(Principal actor,UUID id){
        ApprovalAccess.requireAction(actor,"operation:read");
        return db.query("select o.*,e.source_id,e.room_id,e.occurred_at,e.envelope->'aggregate'->>'type' as source_type from m2.g2_outbox o join m2.g2_event e using(event_id) where o.id=?",(r,i)->
            new OutboxReference(id,r.getObject("event_id",UUID.class),new Ref(r.getString("source_type"),r.getObject("source_id",UUID.class)),r.getObject("room_id",UUID.class),"G2","G6",ApprovalWire.time(r.getTimestamp("occurred_at").toInstant()),
                r.getTimestamp("accepted_at")==null?null:ApprovalWire.time(r.getTimestamp("accepted_at").toInstant()),r.getInt("attempt_count"),r.getTimestamp("next_retry_at")==null?null:ApprovalWire.time(r.getTimestamp("next_retry_at").toInstant()),r.getString("error")==null?null:json.read(r.getString("error"),AuthResponses.Error.class)),id)
            .stream().findFirst().orElseThrow(()->new ApprovalFailure(404,"NOT_FOUND","发件引用不存在或不可见"));
    }
}
