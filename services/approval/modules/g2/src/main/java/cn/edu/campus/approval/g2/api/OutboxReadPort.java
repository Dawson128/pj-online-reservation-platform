package cn.edu.campus.approval.g2.api;
import cn.edu.campus.approval.g5.api.Principal;
import cn.edu.campus.approval.g5.api.OperationFacts.OutboxReference;
import java.util.UUID;
/** G2-L03. The same-service adapter must first verify the current session and exact G5-L06 operation:read scope.
 * This owner port only projects G2 metadata; it never returns the private envelope or requeues business work. */
public interface OutboxReadPort { OutboxReference get(Principal principal,UUID id); }
