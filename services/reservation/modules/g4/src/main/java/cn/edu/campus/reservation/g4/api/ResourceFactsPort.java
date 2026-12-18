package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.api.http.HttpViews.RoomView;
import cn.edu.campus.security.CampusPrincipal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface ResourceFactsPort {
    record Seat(UUID id, String version, Instant createdAt, Instant updatedAt, String code,
                UUID roomId, String roomVersion, String socketType, boolean enabled,
                List<String> reasons, List<String> allowedActions) {}
    record Facts(RoomView room, Seat seat) {}

    /** G4-L04 仅限已鉴权的内部调用方。 */
    Facts get(UUID roomId, UUID seatId);
    /** 仅每日换码任务可用 (null, null, true)。 */
    List<UUID> roomIds(CampusPrincipal principal, String action, boolean enabledOnly);
    record MaintenanceEvidence(String type, UUID sourceId, Instant effectiveAt, Instant releasedAt,
                               Instant start, Instant end){
        public boolean affected(Instant created,Instant from,Instant to,Instant deadline){
            // Confirmation cancels existing, overlapping reservations immediately. Later release cannot undo it.
            if(effectiveAt.isBefore(created)||!effectiveAt.isBefore(deadline))return false;
            return start.isBefore(to)&&(end==null||end.isAfter(from));
        }
    }
    MaintenanceEvidence maintenanceEvidence(CampusPrincipal actor,UUID roomId,UUID seatId,UUID id,boolean workOrder);
    boolean hasClaimEvidence(CampusPrincipal principal, String action, UUID claimId, UUID roomId, UUID reservationId);
}
