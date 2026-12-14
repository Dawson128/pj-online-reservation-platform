package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ManagementScopeTest {
    private static final UUID D1=new UUID(0,1), D2=new UUID(0,2), R1=new UUID(0,11), R2=new UUID(0,12);
    private static CampusPrincipal user(CampusPrincipal.Grant... grants) {
        return new CampusPrincipal(UUID.randomUUID(),"synthetic manager",D1,"1","1",List.of(grants),false,"2030-01-01T00:00:00Z");
    }
    private static CampusPrincipal.Grant grant(String action,String kind,UUID id) {
        return new CampusPrincipal.Grant(action,kind.equals("ROOM")?Map.of("kind",kind,"roomId",id.toString())
                :kind.equals("DEPARTMENT")?Map.of("kind",kind,"departmentId",id.toString()):Map.of("kind",kind));
    }
    @Test void explicitRoomManagementCanCrossDepartmentsButDiscoveryCannot() {
        var principal=user(grant("room:manage","ROOM",R2),grant("room:read","ROOM",R2));
        assertTrue(RoomReadScope.covers(RoomReadScope.resolve(principal,"room:manage"),R2,false,D2));
        assertFalse(RoomReadScope.covers(RoomReadScope.resolve(principal),R2,false,D2));
        assertFalse(RoomReadScope.covers(RoomReadScope.resolve(principal,"room:manage"),R1,false,D1));
    }
    @Test void departmentManagementUnionsAllDepartmentsButDoesNotIncludeSchoolWide() {
        var scope=RoomReadScope.resolve(user(grant("room:manage","DEPARTMENT",D1),grant("room:manage","DEPARTMENT",D2)),"room:manage");
        assertTrue(scope.covers(R1,false,D1));assertTrue(scope.covers(R2,false,D2));
        assertFalse(scope.covers(R1,true,null));
    }
    @Test void traceAndAuditAreAlternativesPerObjectNotFirstActionWins() {
        var principal=user(grant("resource:trace","ROOM",R1),grant("audit:read","ROOM",R2));
        var scope=RoomReadScope.resolveAny(principal,"resource:trace","audit:read");
        assertTrue(scope.covers(R1,false,D1));assertTrue(scope.covers(R2,false,D2));
        assertFalse(scope.covers(new UUID(0,99),false,D1));
        assertEquals(scope,RoomReadScope.resolveAny(principal,"audit:read","resource:trace"));
    }
    @Test void systemAndUnrelatedActionsCannotSupplyRoomAuthority() {
        assertThrows(AccessDeniedException.class,()->RoomReadScope.resolve(user(grant("system:manage","SYSTEM",null)),"room:manage"));
        assertThrows(AccessDeniedException.class,()->RoomReadScope.resolveAny(user(grant("audit:read","SYSTEM",null)),"resource:trace","audit:read"));
    }
    @Test void schoolManagementIsNotLimitedByAccountDepartment() {
        var scope=RoomReadScope.resolve(user(grant("room:manage","SCHOOL",null)),"room:manage");
        assertTrue(scope.covers(R1,false,D1));assertTrue(scope.covers(R2,false,D2));assertTrue(scope.covers(R1,true,null));
    }
    @Test void differingAccessPoliciesCannotBeCollapsedIntoAnUnsafeUnion() {
        assertThrows(IllegalArgumentException.class,()->RoomReadScope.resolveAny(user(grant("room:read","SCHOOL",null)),"room:read","room:manage"));
    }
}
