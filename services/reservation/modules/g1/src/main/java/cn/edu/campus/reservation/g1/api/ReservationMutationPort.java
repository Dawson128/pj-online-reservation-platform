package cn.edu.campus.reservation.g1.api;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.security.CampusPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface ReservationMutationPort {
    void validateCreation(TxContext ctx, CampusPrincipal principal, CreateInput input, ReservationRules rules,
                          long configVersion);

    Reservation create(TxContext ctx, CampusPrincipal principal, CreateInput input, ReservationRules rules,
                       long configVersion, Resources resources, CreationIntent creationIntent);

    /** Called only by the coordinator after the room lock. No user lock, network or nested transaction. */
    List<ReservationTransition> settleRoom(TxContext ctx);

    ReservationTransition apply(TxContext ctx, UUID id, String action, ReservationLocation location,
                                Long expectedVersion, String reason, String code);

    List<ReservationTransition> applyMaintenance(TxContext ctx, List<Impact> impact, Ref maintenanceSource,
                                                 Instant effectiveAt);
}
