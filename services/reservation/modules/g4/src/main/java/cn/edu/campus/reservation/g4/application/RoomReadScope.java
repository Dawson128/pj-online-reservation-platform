package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.security.access.AccessDeniedException;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** G4-L01 discovery: union room:read grants, then intersect ordinary room access. */
public final class RoomReadScope {
    private RoomReadScope() { }

    public static ResourceScope resolve(CampusPrincipal principal) {
        Objects.requireNonNull(principal, "principal 不能为空");
        boolean school = false;
        Set<UUID> departments = new HashSet<>();
        Set<UUID> rooms = new HashSet<>();
        for (CampusPrincipal.Grant grant : principal.grants()) {
            if (!"room:read".equals(grant.action())) continue;
            switch (String.valueOf(grant.scope().get("kind"))) {
                case "SCHOOL" -> school = true;
                case "DEPARTMENT" -> departments.add(scopeId(grant, "departmentId"));
                case "ROOM" -> rooms.add(scopeId(grant, "roomId"));
                // SYSTEM and unrecognised scopes grant no room business access.
                default -> { }
            }
        }
        if (!school && departments.isEmpty() && rooms.isEmpty()) {
            throw new AccessDeniedException("缺少有效的 room:read 房间授权");
        }
        return new ResourceScope(school, departments, rooms, principal.deptId());
    }

    private static UUID scopeId(CampusPrincipal.Grant grant, String field) {
        try {
            return UUID.fromString(String.valueOf(grant.scope().get(field)));
        } catch (IllegalArgumentException invalid) {
            throw new AccessDeniedException("房间授权范围无效");
        }
    }
}
