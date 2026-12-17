package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.api.*;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.ResourceTransactionCoordinator;
import cn.edu.campus.reservation.g4.api.ResourceLedgerPort;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

@Service
@Profile("!shell")
@Transactional(propagation = Propagation.NEVER)
public class ReservationCoordinator implements ResourceTransactionCoordinator {
    private final ReservationCreationIntentPort intents;
    private final ReservationLocatorPort locator;
    private final ReservationMutationPort mutations;
    private final ResourceLedgerPort ledger;
    private final TransactionTemplate transaction;

    public ReservationCoordinator(ReservationCreationIntentPort intents, ReservationLocatorPort locator,
                                  ReservationMutationPort mutations, ResourceLedgerPort ledger,
                                  PlatformTransactionManager manager) {
        this.intents = intents;
        this.locator = locator;
        this.mutations = mutations;
        this.ledger = ledger;
        this.transaction = new TransactionTemplate(manager);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T withLockedRoom(UUID room, UUID actor, UUID trace, java.util.function.Function<TxContext,T> change) {
        return change.apply(ledger.lockRoom(room, null, actor, trace));
    }

    @Override
    public Outcome create(CampusPrincipal principal, CreateInput input, ReservationRules rules,
                          Long configVersion, UUID key, String requestDigest, UUID traceId) {
        ledger.requireCreateGrant(principal);
        return transaction.execute(tx -> {
            ledger.lockUser(principal.userId());
            IntentResult intent = intents.resolve(principal, key, requestDigest);
            if ("REPLAY".equals(intent.kind())) return new Outcome("REPLAYED", intent.reservation());
            if (!"ABSENT".equals(intent.kind())) throw new IllegalStateException("未知预约意图");
            if (rules == null || configVersion == null) return new Outcome("NEEDS_CONFIG", null);
            TxContext ctx = ledger.lockSeatRoom(principal, input.seatId(), traceId);
            ledger.authorize(ctx, principal, input);
            mutations.validateCreation(ctx, principal, input, rules, configVersion);
            Resources resources = ledger.check(ctx, principal, input);
            Reservation reservation = mutations.create(ctx, principal, input, rules, configVersion, resources,
                    new CreationIntent(key, requestDigest));
            ledger.activate(ctx, reservation);
            ledger.advanceVersion(ctx);
            return new Outcome("CREATED", reservation);
        });
    }

    @Override
    public Reservation apply(CampusPrincipal principal, UUID id, String action, Long expectedVersion,
                             String reason, String code, UUID key, UUID traceId) {
        ResourceCaller caller = switch (action) {
            case "CANCEL" -> ResourceCaller.user(principal, "reservation:cancel", null);
            case "CHECKIN" -> ResourceCaller.user(principal, "reservation:checkin", null);
            case "DUE" -> {
                if (principal != null || expectedVersion != null || reason != null || code != null) {
                    throw new ReservationException(403, "FORBIDDEN");
                }
                yield ResourceCaller.due();
            }
            default -> throw new ReservationException(400, "VALIDATION_ERROR");
        };
        ReservationLocation location = locator.locate(id, caller);
        var outcome = transaction.execute(tx -> {
            TxContext ctx = ledger.lockRoom(location.roomId(), null, principal == null ? null : principal.userId(), traceId);
            ReservationTransition transition = mutations.apply(ctx, id, action, location, expectedVersion, reason, code);
            if (transition.refusal() == null) {
                ledger.synchronize(ctx, transition);
                if (transition.releasePersonal()) ledger.advanceVersion(ctx);
            }
            return transition;
        });
        if (outcome.refusal()!=null) throw outcome.refusal();
        return outcome.reservation();
    }
}
