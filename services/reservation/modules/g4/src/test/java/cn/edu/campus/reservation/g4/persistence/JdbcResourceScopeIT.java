package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.application.AvailabilityService;
import cn.edu.campus.reservation.g4.application.RoomReadScope;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real PostgreSQL and production repository/service. Requires an empty dedicated test database. */
class JdbcResourceScopeIT {
    private static final UUID D1 = new UUID(0, 1), D2 = new UUID(0, 2);
    private static final UUID PUBLIC1 = new UUID(0, 11), PUBLIC2 = new UUID(0, 12);
    private static final UUID PRIVATE1 = new UUID(0, 13), PRIVATE2 = new UUID(0, 14), DISABLED = new UUID(0, 15);
    private static JdbcResourceQueryRepository repository;
    private static AvailabilityService service;

    @BeforeAll static void database() throws Exception {
        String url = Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"), "Dedicated database URL required");
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"),
                "Only a named local integration database is allowed");
        var dataSource = new DriverManagerDataSource(url,
                Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_USERNAME")),
                Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_PASSWORD")));
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA m1"); // Existing schema fails; never truncate caller data.
            statement.execute("SET search_path TO m1");
            try (var files = Files.list(Path.of("../../db/m1/g4"))) {
                for (Path file : files.filter(p -> p.toString().endsWith(".sql")).sorted().toList()) {
                    statement.execute(Files.readString(file));
                }
            }
        }
        dataSource.setUrl(url + "?currentSchema=m1");
        JdbcClient jdbc = JdbcClient.create(dataSource);
        for (int i = 0; i < 5; i++) {
            UUID id = List.of(PUBLIC1, PUBLIC2, PRIVATE1, PRIVATE2, DISABLED).get(i);
            UUID dept = i < 2 ? null : i == 3 ? D2 : D1;
            jdbc.sql("INSERT INTO room(id,version,code,name,location,area,room_type,capacity,school_wide,dept_id,enabled) "
                    + "VALUES (?,1,?,?,'L','east','CLASSROOM',10,?,?,?)")
                    .params(id, "R" + i, "Room" + i, i < 2, dept, i != 4).update();
            jdbc.sql("INSERT INTO seat(id,version,room_id,code,socket_type,enabled) VALUES (?,1,?,?,'FIXED',true)")
                    .params(new UUID(0, 100 + i), id, "S" + i).update();
        }
        repository = new JdbcResourceQueryRepository(jdbc);
        service = new AvailabilityService(repository);
    }

    private static CampusPrincipal.Grant grant(String kind, UUID id) {
        return new CampusPrincipal.Grant("room:read", switch (kind) {
            case "ROOM" -> Map.of("kind", kind, "roomId", id.toString());
            case "DEPARTMENT" -> Map.of("kind", kind, "departmentId", id.toString());
            default -> Map.of("kind", kind);
        });
    }

    private static CampusPrincipal user(UUID dept, CampusPrincipal.Grant... grants) {
        return new CampusPrincipal(new UUID(0, 999), "synthetic-scope", dept, "1", "1",
                List.of(grants), false, "2030-01-01T00:00:00Z");
    }

    private static AvailabilityQuery query(int page, int pageSize, UUID room) {
        return new AvailabilityQuery(new PageRequest(page, pageSize), Instant.parse("2030-01-01T01:00:00Z"),
                Instant.parse("2030-01-01T02:00:00Z"), room, null, null, List.of(SocketType.FIXED));
    }

    // Expected business examples are independent of the implementation's scope predicate.
    private static void visible(CampusPrincipal principal, UUID... expectedRooms) {
        Set<UUID> expected = Set.of(expectedRooms);
        var scope = RoomReadScope.resolve(principal);
        var rooms = repository.searchRooms(scope, query(1, 100, null));
        assertEquals(expected, rooms.rows().stream().map(ResourceRows.RoomRow::id).collect(java.util.stream.Collectors.toSet()));
        assertEquals(expected.size(), rooms.total());
        var seats = repository.searchSeats(scope, query(1, 100, null));
        assertEquals(expected, seats.rows().stream().map(ResourceRows.SeatRow::roomId).collect(java.util.stream.Collectors.toSet()));
        assertEquals(expected.size(), seats.total());
        var result = (AvailabilityPage.Rooms) service.search(principal, query(1, 100, null), AvailabilityPort.Kind.ROOM);
        assertEquals(expected.size(), result.page().total());
        assertEquals(expected, result.page().items().stream().map(RoomAvailabilityView::id).collect(java.util.stream.Collectors.toSet()));
    }

    @Test void schoolIsIntersectedWithCurrentAccountDepartment() {
        visible(user(D1, grant("SCHOOL", null)), PUBLIC1, PUBLIC2, PRIVATE1);
        visible(user(D2, grant("SCHOOL", null)), PUBLIC1, PUBLIC2, PRIVATE2);
        visible(user(null, grant("SCHOOL", null)), PUBLIC1, PUBLIC2);
    }

    @Test void departmentGrantDoesNotIncludePublicOrForeignPrivateRooms() {
        visible(user(D1, grant("DEPARTMENT", D1)), PRIVATE1);
        visible(user(D2, grant("DEPARTMENT", D1)));
        visible(user(null, grant("DEPARTMENT", D1)));
    }

    @Test void multipleDepartmentsKeepTheSecondAuthorizedDepartment() {
        visible(user(D2, grant("DEPARTMENT", D1), grant("DEPARTMENT", D2)), PRIVATE2);
    }

    @Test void multipleRoomsAndMixedScopesFormAUnionWithoutDuplicates() {
        visible(user(D1, grant("ROOM", PUBLIC1), grant("ROOM", PUBLIC2)), PUBLIC1, PUBLIC2);
        visible(user(D1, grant("DEPARTMENT", D1), grant("ROOM", PUBLIC2), grant("ROOM", PRIVATE1)), PUBLIC2, PRIVATE1);
    }

    @Test void roomGrantStillNeedsOrdinaryAccessAndEnabledRoom() {
        visible(user(D1, grant("ROOM", PRIVATE1)), PRIVATE1);
        visible(user(D2, grant("ROOM", PRIVATE1)));
        visible(user(D1, grant("ROOM", DISABLED)));
        visible(user(null, grant("ROOM", PUBLIC2)), PUBLIC2);
    }

    @Test void systemNeitherGrantsReadNorWidensAValidGrant() {
        var system = grant("SYSTEM", null);
        assertThrows(AccessDeniedException.class, () -> service.search(user(D1, system), query(1, 20, null), AvailabilityPort.Kind.ROOM));
        visible(user(D1, system, grant("ROOM", PUBLIC2)), PUBLIC2);
    }

    @Test void countAndPagesUseTheSameUnionForRoomsAndSeats() {
        var scope = RoomReadScope.resolve(user(D1, grant("DEPARTMENT", D1), grant("ROOM", PUBLIC1), grant("ROOM", PUBLIC2)));
        Set<UUID> roomIds = new HashSet<>(), seatRoomIds = new HashSet<>();
        for (int page = 1; page <= 4; page++) {
            var rooms = repository.searchRooms(scope, query(page, 1, null));
            var seats = repository.searchSeats(scope, query(page, 1, null));
            assertEquals(3, rooms.total()); assertEquals(3, seats.total());
            assertEquals(page <= 3 ? 1 : 0, rooms.rows().size());
            assertEquals(page <= 3 ? 1 : 0, seats.rows().size());
            rooms.rows().forEach(r -> assertTrue(roomIds.add(r.id())));
            seats.rows().forEach(s -> assertTrue(seatRoomIds.add(s.roomId())));
        }
        assertEquals(Set.of(PUBLIC1, PUBLIC2, PRIVATE1), roomIds);
        assertEquals(roomIds, seatRoomIds);
    }

    @Test void explicitForeignRoomFilterCannotBypassPermissionPredicate() {
        var scope = RoomReadScope.resolve(user(D1, grant("SCHOOL", null)));
        assertEquals(0, repository.searchRooms(scope, query(1, 20, PRIVATE2)).total());
        assertEquals(0, repository.searchSeats(scope, query(1, 20, PRIVATE2)).total());
    }

    private static CampusPrincipal.Grant managementGrant(String action,String kind,UUID id) {
        var original=grant(kind,id);
        return new CampusPrincipal.Grant(action,original.scope());
    }

    @Test void managementRoomGrantCrossesDepartmentWithoutOpeningOtherRooms() {
        var scope=RoomReadScope.resolve(user(D1,managementGrant("room:manage","ROOM",PRIVATE2)),"room:manage");
        var page=repository.searchAdminRooms(scope,null,true,null,null,new PageRequest(1,100));
        assertEquals(List.of(PRIVATE2),page.rows().stream().map(ResourceRows.RoomRow::id).toList());
        assertEquals(1,page.total());
        assertTrue(scope.covers(PRIVATE2,false,D2));assertFalse(scope.covers(PRIVATE1,false,D1));
    }

    @Test void managementDepartmentUnionHasConsistentPagesAndNoPublicLeak() {
        var scope=RoomReadScope.resolve(user(D1,managementGrant("room:manage","DEPARTMENT",D1),
                managementGrant("room:manage","DEPARTMENT",D2)),"room:manage");
        Set<UUID> found=new HashSet<>();
        for(int page=1;page<=3;page++) {
            var result=repository.searchAdminRooms(scope,null,true,null,null,new PageRequest(page,1));
            assertEquals(2,result.total());assertEquals(page<=2?1:0,result.rows().size());
            result.rows().forEach(room->assertTrue(found.add(room.id())));
        }
        assertEquals(Set.of(PRIVATE1,PRIVATE2),found);
    }

    @Test void traceOrAuditKeepsEachRoomScopeAndReturnsTheUnion() {
        var scope=RoomReadScope.resolveAny(user(D1,managementGrant("resource:trace","ROOM",PUBLIC1),
                managementGrant("audit:read","ROOM",PRIVATE2)),"resource:trace","audit:read");
        var result=repository.searchAdminRooms(scope,null,true,null,null,new PageRequest(1,100));
        assertEquals(Set.of(PUBLIC1,PRIVATE2),result.rows().stream().map(ResourceRows.RoomRow::id).collect(java.util.stream.Collectors.toSet()));
        assertEquals(2,result.total());
    }

    @Test void managementListRejectsAnOrdinarySearchScope() {
        var scope=RoomReadScope.resolve(user(D1,grant("SCHOOL",null)));
        assertThrows(IllegalArgumentException.class,()->repository.searchAdminRooms(scope,null,true,null,null,new PageRequest(1,20)));
    }
}
