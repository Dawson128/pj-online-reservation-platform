package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.domain.model.*;
import cn.edu.campus.reservation.g4.domain.service.ImpactCalculator;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
@Profile("!shell")
public class ChangePlanner {
    private final MaintenanceLink link;
    private final ResourceQueryRepository reads;
    private final G5DepartmentClient accounts;

    public ChangePlanner(MaintenanceLink link, ResourceQueryRepository reads, G5DepartmentClient accounts) {
        this.link = link;
        this.reads = reads;
        this.accounts = accounts;
    }

    public record Facts(Map<UUID,Long> versions, Map<UUID,String> accounts, Instant validUntil) {}

    RoomRow authorize(CampusPrincipal user, UUID room) {
        var scope = RoomReadScope.resolve(user, "room:manage");
        return reads.findRoom(room).filter(r -> scope.covers(room, r.schoolWide(), r.departmentId()))
                .orElseThrow(() -> new ReservationException(404, "NOT_FOUND"));
    }

    public Facts prepare(CampusPrincipal user, UUID room, ResourceChangeView change) {
        RoomRow r = authorize(user, room);
        if (!(change instanceof ResourceChangeView.RoomUpdate update) || !ownership(update)) return null;
        var values = update.values();
        boolean school = (boolean) values.getOrDefault("schoolWide", r.schoolWide());
        UUID dept = values.containsKey("deptId") ? update.requireDeptIdIfProvided() : r.departmentId();
        if (school != (dept == null) || (values.containsKey("schoolWide") && !values.containsKey("deptId"))) {
            throw new ReservationException(400, "VALIDATION_ERROR");
        }
        if (!RoomReadScope.resolve(user, "room:manage").covers(room, school, dept)) {
            throw new ReservationException(403, "FORBIDDEN");
        }
        if (dept != null) accounts.requireActive(dept);
        var targets = link.targets(room, change, ResourceCaller.manager(user, room, r.departmentId()));
        var ids = targets.stream().map(Reservation::ownerId).distinct().sorted(Comparator.comparing(UUID::toString)).toList();
        return accounts.qualifications(room, ids, versions(targets));
    }

    private static boolean ownership(ResourceChangeView.RoomUpdate update) {
        return update.values().containsKey("schoolWide") || update.values().containsKey("deptId");
    }

    private static Map<UUID,Long> versions(List<Reservation> records) {
        var versions = new HashMap<UUID,Long>();
        for (var item : records) versions.put(item.id(), item.version());
        return Map.copyOf(versions);
    }

    String digest(ResourceChangeView change, Facts facts) {
        if (facts == null) return ChangeDigest.of(change);
        return ChangeDigest.ofCanonical(change.canonical() + "|" + new TreeMap<>(facts.versions())
                + "|" + new TreeMap<>(facts.accounts()));
    }

    List<ImpactedClaim> plan(CampusPrincipal user, RoomRow room, ResourceChangeView change, Instant now, Facts facts) {
        var targets = link.targets(room.id(), change, ResourceCaller.manager(user, room.id(), room.departmentId()));
        if (facts != null && (!now.isBefore(facts.validUntil()) || !facts.versions().equals(versions(targets)))) {
            throw new ReservationException(409, "IMPACT_CHANGED");
        }
        var current = new HashMap<UUID,Reservation>();
        targets.forEach(r -> current.put(r.id(), r));
        var entries = ImpactPreviewService.toLedgerEntries(reads.findAllActiveClaims(room.id()));
        var subject = change.toSubject(now);
        if (subject instanceof ImpactSubject.OwnershipChanged && entries.stream().anyMatch(e -> e.sourceType()==SourceType.WHOLE)) {
            // 旧版 WHOLE 未保留 applicantId，缺当前资格事实时不得据历史院系猜测。
            throw new ReservationException(503, "DEPENDENCY_UNAVAILABLE");
        }
        var affected = new ArrayList<ImpactedClaim>();
        for (var item : new ImpactCalculator().evaluate(entries, subject, now)) {
            if (item.sourceType()==SourceType.WHOLE) {
                affected.add(new ImpactedClaim(item.sourceType(), item.sourceId(), item.claimId(), item.seatId(),
                        ImpactEffect.CANCEL_SYSTEM, item.reason(), now, item.sourceVersion()));
                continue;
            }
            var r = current.get(item.sourceId());
            if (r == null || !r.seatId().equals(item.seatId())) throw new ReservationException(409, "IMPACT_CHANGED");
            if (subject instanceof ImpactSubject.OwnershipChanged) {
                var update = (ResourceChangeView.RoomUpdate)change;
                String fact = facts.accounts().get(r.ownerId());
                boolean school = (boolean) update.values().getOrDefault("schoolWide", room.schoolWide());
                if (fact.startsWith("true/") && (school || fact.startsWith("true/" + update.requireDeptIdIfProvided() + "/"))) continue;
            }
            var effect = "CHECKED_IN".equals(r.status())
                    ? (now.isBefore(r.end()) ? ImpactEffect.CANCEL_SYSTEM : ImpactEffect.KEEP_COMPLETED)
                    : (now.isBefore(r.checkinDeadline()) ? ImpactEffect.CANCEL_SYSTEM : ImpactEffect.KEEP_NO_SHOW);
            affected.add(new ImpactedClaim(item.sourceType(), r.id(), item.claimId(), r.seatId(), effect, item.reason(), now, r.version()));
        }
        return List.copyOf(affected);
    }
}
