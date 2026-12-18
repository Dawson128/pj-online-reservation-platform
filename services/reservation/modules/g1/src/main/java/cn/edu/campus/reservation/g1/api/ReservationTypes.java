package cn.edu.campus.reservation.g1.api;

import cn.edu.campus.security.CampusPrincipal;
import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Local transactions only. The coordinator constructs callers from authenticated facts. */
public final class ReservationTypes {
    private ReservationTypes() {}
    public record TxContext(UUID transactionId, UUID roomId, UUID userId, long roomVersion,
                            Instant lockedAt, UUID actorId, UUID traceId) {}
    /** Shared by the G1 transition envelope and G4 claim history, including multi-room maintenance batches. */
    public static UUID transitionEvent(Reservation row) {
        return UUID.nameUUIDFromBytes(("G1:transition:"+row.id()+":"+row.version()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public record ReservationLocation(UUID reservationId, UUID roomId, UUID seatId, UUID ownerId, long version) {}
    public record CreateInput(UUID seatId, Instant start, Instant end) {}
    public record Resources(String roomCode, String roomName, String seatCode) {}
    public record CreationIntent(UUID key, String requestDigest) {}
    public record ReservationRules(int maxHours, int advanceDays, int earlyMinutes, int lateMinutes) {}
    public record Ref(String type, UUID id) {}
    public record Reservation(UUID id, @JsonFormat(shape=JsonFormat.Shape.STRING) long version,
                              Instant createdAt, Instant updatedAt, UUID ownerId, UUID roomId, String roomCode,
                              String roomName, UUID seatId, String seatCode, Instant start, Instant end,
                              String status, Instant checkinDeadline, Instant checkedInAt, Instant cancelledAt,
                              String cancelReason, Ref source,
                              @JsonFormat(shape=JsonFormat.Shape.STRING) long configVersion,
                              ReservationRules ruleSnapshot, UUID violationId, List<String> allowedActions) {}
    public record ReservationTransition(Reservation reservation, boolean releasePersonal, Instant releaseEffectiveAt,
                                        ReservationException refusal) {
        public ReservationTransition(Reservation reservation,boolean releasePersonal,Instant releaseEffectiveAt){
            this(reservation,releasePersonal,releaseEffectiveAt,null);
        }
    }
    public record IntentResult(String kind, Reservation reservation) {}
    public record Impact(UUID reservationId, long version, String reason) {}
    public record MaintenanceTarget(Reservation reservation, UUID departmentSnapshot) {}
    public record MaintenancePage(List<MaintenanceTarget> items, UUID nextCursor) {}
    public record ResourceCaller(String kind, CampusPrincipal principal, String action,
                                 UUID roomId, UUID sourceId, UUID operationId, UUID roomDepartmentId) {
        public ResourceCaller(String kind, CampusPrincipal principal, String action,
                              UUID roomId, UUID sourceId, UUID operationId) {
            this(kind,principal,action,roomId,sourceId,operationId,null);
        }
        public static ResourceCaller manager(CampusPrincipal principal, UUID roomId, UUID department) {
            return new ResourceCaller("USER",principal,"room:manage",roomId,null,null,department);
        }
        public static ResourceCaller user(CampusPrincipal principal, String action, UUID roomId) {
            return new ResourceCaller("USER", principal, action, roomId, null, null);
        }
        public static ResourceCaller due() {
            return new ResourceCaller("SYSTEM_DUE", null, "RESERVATION_DUE", null, null, null);
        }
        public static ResourceCaller repair(UUID roomId, UUID sourceId, UUID operationId) {
            return new ResourceCaller("SYSTEM_REPAIR", null, "maintenance", roomId, sourceId, operationId);
        }
    }
}
