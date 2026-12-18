package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.ClaimOutcome;
import cn.edu.campus.reservation.g4.api.ResourceTransactionCoordinator;
import cn.edu.campus.reservation.g1.api.ReservationTypes.TxContext;
import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.application.PersonalLedger;
import cn.edu.campus.reservation.g4.application.SourceClaimCoordinator;
import cn.edu.campus.reservation.g4.application.TransactionJournal;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.*;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import static cn.edu.campus.reservation.g4.domain.model.SourceType.REPAIR;

@Configuration(proxyBeanMethods = false)
@Profile("!shell")
class RepairServiceSecurity {
    @Bean
    @Order(2)
    SecurityFilterChain g4RepairChain(HttpSecurity http, @Value("${G4_SERVICE_G3_TOKEN:}") String token) throws Exception {
        return http.securityMatcher(PathPatternRequestMatcher.pathPattern(HttpMethod.PUT, "/internal/claims/M3/{sourceId}"))
                .csrf(c -> c.disable()).sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().access((auth, context) ->
                        new AuthorizationDecision(authorized(context.getRequest(), token))))
                .exceptionHandling(e -> e.authenticationEntryPoint((req,res,x) -> cn.edu.campus.security.AuthErrors.write(req,res,new cn.edu.campus.security.AuthFailure(403,"FORBIDDEN","Service identity mismatch")))
                        .accessDeniedHandler((req,res,x) -> cn.edu.campus.security.AuthErrors.write(req,res,new cn.edu.campus.security.AuthFailure(403,"FORBIDDEN","Service identity mismatch"))))
                .build();
    }

    private static boolean authorized(HttpServletRequest request, String token) {
        var values = Collections.list(request.getHeaders("Authorization"));
        return token.length() >= 32 && token.length() <= 256 && !token.isBlank() && values.size() == 1
                && MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8),
                        values.getFirst().getBytes(StandardCharsets.UTF_8));
    }
}

@RestController
@Profile("!shell")
public class RepairClaimController {
    private final ResourceTransactionCoordinator transactions;
    private final PersonalLedger ledger;
    private final ResourceWriteRepository writes;
    private final SourceClaimCoordinator coordinator;
    private final TransactionJournal journal;
    private final cn.edu.campus.reservation.g4.application.G4EventFactory events;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public RepairClaimController(ResourceTransactionCoordinator transactions, PersonalLedger ledger, ResourceWriteRepository writes,
                                 SourceClaimCoordinator coordinator, TransactionJournal journal,
                                 JdbcTemplate jdbc, ObjectMapper mapper, cn.edu.campus.reservation.g4.application.G4EventFactory events) {
        this.events=events;
        this.transactions = transactions;
        this.ledger = ledger;
        this.writes = writes;
        this.coordinator = coordinator;
        this.journal = journal;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public record Command(UUID operationId, String sourceVersion, String action, String desiredState, UUID roomId,
                          UUID actorUserId, String reason, UUID traceId, Object application) {}
    public record Result(HttpViews.RefView source, UUID claimId, String state, Instant effectiveAt,
                         Instant effectiveApprovedAt, String resultVersion, int impactCount, String reason, Object rejection) {}

    private static boolean validVersion(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) return false;
        try { return Long.parseLong(value) > 0; }
        catch (NumberFormatException overflow) { return false; }
    }

    @PutMapping("/internal/claims/M3/{sourceId}")
    @Transactional
    public HttpViews.OkResponse<Result> update(@PathVariable UUID sourceId, @RequestBody Command cmd, HttpServletRequest request) {
        if(!request.getParameterMap().isEmpty()) throw new ReservationException(400,"VALIDATION_ERROR");
        if (cmd.operationId() == null || cmd.traceId() == null || cmd.roomId() == null || cmd.application() != null
                || cmd.reason() == null || cmd.reason().isBlank() || cmd.reason().codePoints().anyMatch(Character::isISOControl)
                || !"SET_STATE".equals(cmd.action()) || !validVersion(cmd.sourceVersion())
                || !("ACTIVE".equals(cmd.desiredState()) || "RELEASED".equals(cmd.desiredState()))) {
            throw new ReservationException(400, "VALIDATION_ERROR");
        }
        String reason = cmd.reason().strip();
        if (reason.codePointCount(0,reason.length()) > 1000)
            throw new ReservationException(400,"VALIDATION_ERROR");
        var normalized = new Command(cmd.operationId(),cmd.sourceVersion(),cmd.action(),cmd.desiredState(),
                cmd.roomId(),cmd.actorUserId(),reason,cmd.traceId(),null);
        return transactions.withLockedRoom(cmd.roomId(),cmd.actorUserId(),cmd.traceId(),
                ctx -> updateLocked(sourceId,normalized,ctx));
    }

    private HttpViews.OkResponse<Result> updateLocked(UUID sourceId, Command cmd, TxContext context) {
        String digest = digest(sourceId, cmd);
        long version = Long.parseLong(cmd.sourceVersion());
        Instant now = context.lockedAt();
        var prior = writes.findOperationResult(cmd.operationId());
        if (prior.isPresent()) {
            if (!prior.get().requestDigest().equals(digest)) throw new ReservationException(409, "IDEMPOTENCY_CONFLICT");
            return response(sourceId, cmd, prior.get().effectiveAt());
        }
        var cursor = writes.findCursor(REPAIR, sourceId);
        if (cursor.isPresent()) {
            if (!cursor.get().roomId().equals(cmd.roomId())) throw new ReservationException(409, "SNAPSHOT_MISMATCH");
            if (cursor.get().maxVersion() >= version) throw new ReservationException(409,
                    cursor.get().maxVersion() == version ? "IDEMPOTENCY_CONFLICT" : "STALE_SOURCE_VERSION");
        }
        var existing = writes.findClaim(REPAIR, sourceId);
        boolean release = cmd.desiredState().equals("RELEASED");
        if (release && existing.isEmpty()) {
            UUID id = UUID.randomUUID();
            writes.insertClaim(new ClaimRecord(id, 1, cmd.roomId(), null, REPAIR, sourceId, now, null,
                    ClaimState.RELEASED, now, now, cmd.reason(), cmd.reason(), version, cmd.operationId()));
            cn.edu.campus.reservation.g4.application.ClaimAudits.append(writes,journal,events,
                    writes.findClaimById(id).orElseThrow(),null,ClaimState.RELEASED,now,now,cmd.reason(),
                    cmd.operationId(),version,cmd.actorUserId(),cmd.traceId(),"G4-I04");
            writes.upsertCursor(REPAIR, sourceId, cmd.roomId(), version);
            writes.insertOperationResult(new OperationResultRow(cmd.operationId(), REPAIR, sourceId, cmd.roomId(),
                    digest, "APPLIED", ClaimState.RELEASED, version, now, null, null, null));
            // The tombstone is the first ledger revision, regardless of the incoming source version.
            journal.recordOperation(new TransactionJournal.OperationRecord(
                    cmd.operationId(), REPAIR, sourceId, cmd.roomId(), cmd.actorUserId(), digest, now,
                    "SUCCEEDED", "APPLIED", 1L, ClaimState.RELEASED, null, id));
        } else {
            if (existing.isPresent() && (!release || !existing.get().state().active())) {
                throw new ReservationException(409, "SOURCE_TERMINAL");
            }
            var outcome = coordinator.executeLocked(release
                    ? new SourceClaimCommand.Release(REPAIR, sourceId, cmd.roomId(), cmd.operationId(), digest,
                            version, cmd.actorUserId(), now, cmd.reason(),cmd.traceId())
                    : new SourceClaimCommand.Create(REPAIR, sourceId, cmd.roomId(), cmd.operationId(), digest,
                            version, cmd.actorUserId(), now, now, null, cmd.reason()), context);
            if (outcome instanceof ClaimOutcome.Declined d) throw new ReservationException(d.httpStatus(), d.code().name());
            if (release) jdbc.update("update resource_claim set source_version=?,operation_id=? where source_type='REPAIR' and source_id=?",
                    version, cmd.operationId(), sourceId);
        }
        ledger.advanceVersion(context);
        return response(sourceId, cmd, now);
    }

    private HttpViews.OkResponse<Result> response(UUID source, Command cmd, Instant at) {
        var claim = writes.findClaim(REPAIR, source).orElseThrow();
        int count = jdbc.queryForObject("""
                select coalesce(sum((payload->'payload'->>'affectedPersonalCount')::int
                               +(payload->'payload'->>'affectedWholeCount')::int),0)
                  from g4_outbox where operation_id=? and event_type='MaintenanceImpactApplied'
                """, Integer.class, cmd.operationId());
        return new HttpViews.OkResponse<>(new Result(new HttpViews.RefView("REPAIR", source.toString()),
                claim.id(), cmd.desiredState(), at, null, cmd.sourceVersion(), count, cmd.reason(), null), cmd.traceId());
    }

    private String digest(UUID source, Command command) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsBytes(List.of(source, command))));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
