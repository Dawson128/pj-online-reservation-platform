package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.security.CampusPrincipal;

import java.util.UUID;

/** G4-L02 同一个本地事务。NEEDS_CONFIG 返回时用户锁已释放。 */
public interface ResourceTransactionCoordinator {
    record Outcome(String disposition, Reservation reservation) {}

    /** ADMIN / REPAIR join the caller's idempotency transaction. Lock before computing impact. */
    <T> T withLockedRoom(UUID room, UUID actor, UUID trace, java.util.function.Function<TxContext,T> change);

    Outcome create(CampusPrincipal principal, CreateInput input, ReservationRules rules,
                   Long configVersion, UUID key, String requestDigest, UUID traceId);

    Reservation apply(CampusPrincipal principal, UUID id, String action, Long expectedVersion,
                      String reason, String code, UUID key, UUID traceId);
}
