package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.security.access.AccessDeniedException;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Unions current G5 grants; discovery and management retain distinct access conditions. */
public final class RoomReadScope {
    private static final Set<String> DISCOVERY = Set.of("room:read", "reservation:create", "room:apply", "workorder:report");
    private RoomReadScope() { }

    public static ResourceScope resolve(CampusPrincipal principal) {
        return resolve(principal, "room:read");
    }

    public static ResourceScope resolve(CampusPrincipal principal, String action) {
        return collect(principal, Set.of(Objects.requireNonNull(action, "action")), DISCOVERY.contains(action));
    }

    /** Either trace or audit may authorize an object; neither action borrows another action's scope. */
    public static ResourceScope resolveAny(CampusPrincipal principal, String... actions) {
        Objects.requireNonNull(actions, "actions");
        if (actions.length == 0) throw new IllegalArgumentException("至少指定一个动作");
        Set<String> candidates = Set.copyOf(java.util.Arrays.asList(actions));
        if (candidates.stream().anyMatch(DISCOVERY::contains)
                && candidates.stream().anyMatch(action -> !DISCOVERY.contains(action))) {
            throw new IllegalArgumentException("普通发现与管理动作不能合成一个无条件范围");
        }
        return collect(principal, candidates, candidates.stream().allMatch(DISCOVERY::contains));
    }

    private static ResourceScope collect(CampusPrincipal principal, Set<String> actions, boolean ordinaryAccess) {
        Objects.requireNonNull(principal, "principal");
        boolean school = false;
        Set<UUID> departments = new HashSet<>();
        Set<UUID> rooms = new HashSet<>();
        for (CampusPrincipal.Grant grant : principal.grants()) {
            if (!actions.contains(grant.action())) continue;
            switch (String.valueOf(grant.scope().get("kind"))) {
                case "SCHOOL" -> school = true;
                case "DEPARTMENT" -> departments.add(scopeId(grant, "departmentId"));
                case "ROOM" -> rooms.add(scopeId(grant, "roomId"));
                // SYSTEM is for global operations, never a room business grant.
                default -> { }
            }
        }
        if (!school && departments.isEmpty() && rooms.isEmpty()) {
            throw new AccessDeniedException("缺少所需动作的有效房间授权");
        }
        return new ResourceScope(school, departments, rooms, principal.deptId(), ordinaryAccess);
    }

    public static boolean covers(ResourceScope scope, UUID roomId, boolean schoolWide, UUID roomDepartmentId) {
        return Objects.requireNonNull(scope, "scope").covers(Objects.requireNonNull(roomId, "roomId"), schoolWide, roomDepartmentId);
    }

    private static UUID scopeId(CampusPrincipal.Grant grant, String field) {
        try { return UUID.fromString(String.valueOf(grant.scope().get(field))); }
        catch (IllegalArgumentException invalid) { throw new AccessDeniedException("房间授权范围无效"); }
    }
}
