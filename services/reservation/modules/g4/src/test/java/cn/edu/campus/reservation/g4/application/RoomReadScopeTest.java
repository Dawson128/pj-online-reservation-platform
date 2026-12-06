package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 授权范围解析的行为测试。
 *
 * <p>这一层决定"能查多大范围"，写错的后果是越权可见，因此每个分支都单独验证。
 */
class RoomReadScopeTest {

    private static final UUID DEPT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID ROOM = UUID.fromString("22222222-2222-4222-8222-222222222222");

    private static CampusPrincipal withDept(UUID deptId, CampusPrincipal.Grant... grants) {
        return new CampusPrincipal(UUID.randomUUID(), "测试用户", deptId, "1", "1",
                List.of(grants), false, "2030-01-01T00:00:00Z");
    }

    private static CampusPrincipal.Grant grant(String action, Map<String, Object> scope) {
        return new CampusPrincipal.Grant(action, scope);
    }

    @Test
    void systemScopeSeesEveryRoom() {
        ResourceScope scope = RoomReadScope.resolve(withDept(DEPT,
                grant("room:read", Map.of("kind", "SYSTEM"))));

        assertTrue(scope.allRooms());
        assertNull(scope.departmentId());
        assertNull(scope.roomId());
    }

    @Test
    void schoolScopeIsLimitedToOwnDepartmentPlusSchoolWide() {
        ResourceScope scope = RoomReadScope.resolve(withDept(DEPT,
                grant("room:read", Map.of("kind", "SCHOOL"))));

        assertFalse(scope.allRooms(), "全校授权不等于看见所有院系专属房间");
        assertEquals(DEPT, scope.departmentId());
    }

    @Test
    void departmentScopeUsesThatDepartment() {
        UUID another = UUID.fromString("11111111-1111-4111-8111-111111111199");
        ResourceScope scope = RoomReadScope.resolve(withDept(DEPT,
                grant("room:read", Map.of("kind", "DEPARTMENT", "departmentId", another.toString()))));

        assertEquals(another, scope.departmentId());
    }

    @Test
    void roomScopeSeesOnlyThatRoom() {
        ResourceScope scope = RoomReadScope.resolve(withDept(DEPT,
                grant("room:read", Map.of("kind", "ROOM", "roomId", ROOM.toString()))));

        assertEquals(ROOM, scope.roomId());
        assertNull(scope.departmentId());
    }

    @Test
    void systemWinsOverNarrowerGrants() {
        ResourceScope scope = RoomReadScope.resolve(withDept(DEPT,
                grant("room:read", Map.of("kind", "ROOM", "roomId", ROOM.toString())),
                grant("room:read", Map.of("kind", "SYSTEM"))));

        assertTrue(scope.allRooms(), "多条授权取最宽的一条");
    }

    @Test
    void differentActionDoesNotGrantReadScope() {
        CampusPrincipal principal = withDept(DEPT,
                grant("room:apply", Map.of("kind", "SYSTEM")),
                grant("workorder:report", Map.of("kind", "SCHOOL")));

        assertThrows(AccessDeniedException.class, () -> RoomReadScope.resolve(principal));
    }

    @Test
    void schoolScopeWithoutDepartmentSeesOnlySchoolWideRooms() {
        ResourceScope scope = RoomReadScope.resolve(withDept(null,
                grant("room:read", Map.of("kind", "SCHOOL"))));

        assertFalse(scope.allRooms());
        assertNull(scope.departmentId(), "无院系时按 department(null) 表达：只余下全校开放房间");
    }
}
