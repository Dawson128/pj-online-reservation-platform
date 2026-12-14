package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RoomReadScopeTest {
    private static final UUID D1 = new UUID(0, 1), D2 = new UUID(0, 2);
    private static final UUID R1 = new UUID(0, 11), R2 = new UUID(0, 12);
    private static CampusPrincipal user(UUID dept, CampusPrincipal.Grant... grants) {
        return new CampusPrincipal(new UUID(0, 100), "scope-test", dept, "1", "1",
                List.of(grants), false, "2030-01-01T00:00:00Z");
    }
    private static CampusPrincipal.Grant grant(String kind, String field, UUID id) {
        return new CampusPrincipal.Grant("room:read", field == null
                ? Map.of("kind", kind) : Map.of("kind", kind, field, id.toString()));
    }
    @Test void retainsAllDepartmentsAndRoomsWithoutReplacingAccountDepartment() {
        var scope = RoomReadScope.resolve(user(D2,
                grant("DEPARTMENT", "departmentId", D1), grant("DEPARTMENT", "departmentId", D2),
                grant("ROOM", "roomId", R1), grant("ROOM", "roomId", R2)));
        assertEquals(Set.of(D1, D2), scope.departmentIds());
        assertEquals(Set.of(R1, R2), scope.roomIds());
        assertEquals(D2, scope.accessDepartmentId());
        assertFalse(scope.allRooms());
    }
    @Test void schoolGrantPreservesOrdinaryAccessCondition() {
        var scope = RoomReadScope.resolve(user(D2, grant("SCHOOL", null, null)));
        assertTrue(scope.allRooms()); assertEquals(D2, scope.accessDepartmentId());
        assertTrue(scope.departmentIds().isEmpty());
    }
    @Test void systemCannotGrantRoomReadOrBorrowAnotherAction() {
        assertThrows(AccessDeniedException.class, () -> RoomReadScope.resolve(user(D2,
                grant("SYSTEM", null, null), new CampusPrincipal.Grant("room:manage", Map.of("kind", "SCHOOL")))));
    }
    @Test void systemDoesNotWidenAValidRoomGrant() {
        var scope = RoomReadScope.resolve(user(D2, grant("SYSTEM", null, null), grant("ROOM", "roomId", R2)));
        assertFalse(scope.allRooms()); assertEquals(Set.of(R2), scope.roomIds());
    }
    @Test void missingUnknownAndMalformedGrantsFailClosed() {
        assertThrows(AccessDeniedException.class, () -> RoomReadScope.resolve(user(D2)));
        assertThrows(AccessDeniedException.class, () -> RoomReadScope.resolve(user(D2, grant("UNKNOWN", null, null))));
        assertThrows(AccessDeniedException.class, () -> RoomReadScope.resolve(user(D2, grant("ROOM", null, null))));
    }
    @Test void duplicatesAndOrderDoNotChangeTheScope() {
        var a = grant("DEPARTMENT", "departmentId", D1); var b = grant("ROOM", "roomId", R1);
        assertEquals(RoomReadScope.resolve(user(D2,a,b)), RoomReadScope.resolve(user(D2,b,a,a)));
    }
    @Test void resolvedCollectionsAreImmutable() {
        var scope = RoomReadScope.resolve(user(D2,grant("ROOM", "roomId", R1)));
        assertThrows(UnsupportedOperationException.class, () -> scope.roomIds().clear());
    }
    @Test void noDepartmentIsNotInferredFromGrants() {
        assertNull(RoomReadScope.resolve(user(null,grant("DEPARTMENT", "departmentId", D1))).accessDepartmentId());
    }
}
