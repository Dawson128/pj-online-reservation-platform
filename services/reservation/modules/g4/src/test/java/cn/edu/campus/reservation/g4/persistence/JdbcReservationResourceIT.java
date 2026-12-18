package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.application.*;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.security.CampusPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 在单连接可回滚的独立 schema 中验证真实 PostgreSQL 查询、时间切片与个人台账。 */
class JdbcReservationResourceIT {
    @Test
    void studentPaginationAndHistoricalSeatMinutes() throws Exception {
        String url=Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
        var db=new DriverManagerDataSource(url,System.getenv("G4_SCOPE_TEST_DB_USERNAME"),System.getenv("G4_SCOPE_TEST_DB_PASSWORD"));
        try(var connection=db.getConnection()) {
            connection.setAutoCommit(false);
            try(var statement=connection.createStatement()) {
                statement.execute("create schema g4_resource_history_it");
                statement.execute("set local search_path to g4_resource_history_it");
                try(var files=Files.list(Path.of("../../db/m1/g4"))) {
                    for(var file:files.filter(f -> f.toString().endsWith(".sql")).sorted().toList()) {
                        statement.execute(Files.readString(file));
                    }
                }
                JdbcTemplate jdbc=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
                verify(jdbc);
            } finally { connection.rollback(); }
        }
    }

    private void verify(JdbcTemplate jdbc) {
        var queries = new JdbcResourceQueryRepository(JdbcClient.create(jdbc));
        var writes = new JdbcResourceWriteRepository(JdbcClient.create(jdbc));
        var directory = new ResourceDirectory(queries,jdbc);
        var history = new ResourceHistoryService(jdbc,directory);
        var availability = new AvailabilityService(queries);
        var ledger = new PersonalLedger(jdbc,writes,queries,availability);
        var user = new CampusPrincipal(UUID.randomUUID(),"test",UUID.randomUUID(),"1","1",
                List.of("statistics:read","reservation:create","room:read").stream()
                        .map(action->new CampusPrincipal.Grant(action,Map.of("kind","SCHOOL"))).toList(),
                false,"2030-01-01T00:00:00Z");
        UUID room=UUID.randomUUID(), rule=UUID.randomUUID();
        UUID seat=UUID.fromString("90000000-0000-4000-8000-000000000001");
        jdbc.update("""
                insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled,created_at)
                values (?,1,'R','教室','东楼','东','CLASSROOM',10,true,true,'2025-01-01Z')
                """,room);
        jdbc.update("insert into opening_rule values (?,?,1,'2025-01-01Z')",rule,room);
        jdbc.update("insert into opening_weekly values (gen_random_uuid(),?,1,1,480,1080)",rule);
        jdbc.update("""
                insert into seat(id,version,room_id,code,socket_type,enabled,created_at)
                values (?,1,?,'X%01','FIXED',true,'2025-01-01Z'),(gen_random_uuid(),1,?,'X%02','FIXED',true,'2025-01-01Z'),
                       (gen_random_uuid(),1,?,'X%03','FIXED',true,'2025-01-01Z'),(gen_random_uuid(),1,?,'X004','NONE',false,'2025-01-01Z')
                """,seat,room,room,room,room);
        Instant start=Instant.parse("2026-12-14T01:00:00Z"), end=start.plusSeconds(3600);
        ledger.lockUser(user.userId());
        var ctx=ledger.lockSeatRoom(user,seat,UUID.randomUUID());
        var input=new CreateInput(seat,start,end);
        var resources=ledger.check(ctx,user,input);
        assertEquals("X%01",resources.seatCode());
        UUID id=UUID.randomUUID();
        var r=new Reservation(id,1,start.minusSeconds(1),start.minusSeconds(1),user.userId(),room,"R","教室",seat,
                "X%01",start,end,"RESERVED",start.plusSeconds(900),null,null,null,null,1,null,null,List.of());
        ledger.activate(ctx,r);
        // 房间授权与占用判定分离，协调器可在两步之间应用 G1 时段规则。
        assertDoesNotThrow(() -> ledger.authorize(ctx,user,input));
        assertEquals("TIME_RULE_VIOLATION", assertThrows(ReservationException.class,
                () -> ledger.authorize(ctx,user,new CreateInput(seat,end,start))).code());
        assertEquals("RESOURCE_CONFLICT", assertThrows(ReservationException.class,
                () -> ledger.check(ctx,user,input)).code());
        var query=AvailabilityQuery.fromStrings(new PageRequest(2,1),start,end,null,"%",null,List.of("FIXED"));
        var page=((AvailabilityPage.Seats)availability.search(user,query,AvailabilityPort.Kind.SEAT)).page();
        assertEquals(2,page.total());
        assertEquals("X%03",page.items().getFirst().seat().code());
        var ended=new Reservation(id,2,r.createdAt(),end,user.userId(),room,"R","教室",seat,"X%01",start,end,
                "CANCELLED_NO_SHOW",r.checkinDeadline(),null,r.checkinDeadline(),"未签到",null,1,null,null,List.of());
        ledger.synchronize(ctx,new ReservationTransition(ended,true,r.checkinDeadline()));
        assertEquals("未签到取消", writes.findClaim(SourceType.PERSONAL, id).orElseThrow().releaseReason());
        var slices=history.slices(user,room,start,end,null);
        assertEquals(3,slices.items().stream().filter(ResourceHistoryPort.ResourceSlice::open).count());
        var occupied=slices.items().stream().filter(ResourceHistoryPort.ResourceSlice::active).toList();
        assertEquals(1,occupied.size());
        assertEquals(start.plusSeconds(900),occupied.getFirst().to());
        var date=LocalDate.parse("2026-12-14");
        assertEquals(1,directory.list(user,date,date,null,new PageRequest(2,1)).total());
        assertEquals(0,directory.list(user,date.minusYears(3),date.minusYears(3),null,PageRequest.firstPage()).total());
        assertTrue(directory.hasClaimEvidence(user,"statistics:read",writes.findClaim(
                SourceType.PERSONAL,id).orElseThrow().id(),room,id));

        a1_03_crossRoomOrder(jdbc, availability, user, seat, start, end);
        a1_04_personalReasons(jdbc, ledger, writes, queries, user, room, seat, end);
    }

    private void a1_03_crossRoomOrder(JdbcTemplate jdbc, AvailabilityService availability,
                                      CampusPrincipal user, UUID seat, Instant start, Instant end) {
        UUID other = UUID.randomUUID(), rule = UUID.randomUUID(), first = UUID.randomUUID();
        UUID second = UUID.fromString("10000000-0000-4000-8000-000000000001");
        jdbc.update("""
                insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled,created_at)
                values (?,1,'Z','另一教室','东楼','东','CLASSROOM',10,true,true,'2025-01-01Z')
                """, other);
        jdbc.update("insert into opening_rule values (?,?,1,'2025-01-01Z')", rule, other);
        jdbc.update("insert into opening_weekly values (gen_random_uuid(),?,1,1,480,1080)", rule);
        jdbc.update("""
                insert into seat(id,version,room_id,code,socket_type,enabled,created_at)
                values (?,1,?,'X%00','FIXED',true,'2025-01-01Z'),(?,1,?,'X%005','FIXED',true,'2025-01-01Z')
                """, first, other, second, other);

        var query = AvailabilityQuery.fromStrings(new PageRequest(1,2), start,end,null,"%",null,List.of());
        var one = ((AvailabilityPage.Seats) availability.search(user,query,AvailabilityPort.Kind.SEAT)).page();
        assertEquals(5, one.total());
        assertEquals(List.of(first, second), one.items().stream().map(SeatAvailabilityView::seatId).toList());
        query = AvailabilityQuery.fromStrings(new PageRequest(2,2), start,end,null,"%",null,List.of());
        var two = ((AvailabilityPage.Seats) availability.search(user,query,AvailabilityPort.Kind.SEAT)).page();
        assertEquals(seat, two.items().getFirst().seatId());
        assertEquals("X%02", two.items().getLast().seatCode());
        var diagnostic = new AvailabilityQuery(PageRequest.firstPage(), start,end,null,"%",null,List.of());
        var all = ((AvailabilityPage.Seats) availability.search(user,diagnostic,AvailabilityPort.Kind.SEAT)).page();
        assertEquals(seat, all.items().getFirst().seatId(), "诊断查询仍按房间分组");
    }

    private void a1_04_personalReasons(JdbcTemplate jdbc, PersonalLedger ledger, ResourceWriteRepository writes,
                                      ResourceQueryRepository queries, CampusPrincipal user, UUID room,
                                      UUID seat, Instant start) {
        var ctx = ledger.lockSeatRoom(user, seat, UUID.randomUUID());
        UUID id = UUID.randomUUID();
        Instant created = start.minusSeconds(120), cancelled = start.minusSeconds(60), end = start.plusSeconds(3600);
        String reason = "合成测试取消说明";
        ledger.activate(ctx, new Reservation(id,1,created,created,user.userId(),room,"R","教室",seat,"X%01",
                start,end,"RESERVED",start.plusSeconds(900),null,null,null,null,1,null,null,List.of()));
        var row = new Reservation(id,2,created,cancelled,user.userId(),room,"R","教室",seat,"X%01",
                start,end,"CANCELLED_USER",start.plusSeconds(900),null,cancelled,reason,null,1,null,null,List.of());
        ledger.synchronize(ctx, new ReservationTransition(row,true,cancelled));
        var claim = writes.findClaim(SourceType.PERSONAL, id).orElseThrow();
        assertEquals("本人取消", claim.releaseReason());
        assertEquals("本人取消", jdbc.queryForObject(
                "select reason from claim_history where claim_id=? and state='RELEASED'", String.class, claim.id()));

        assertTrue(queries.readHistory(claim.id(), PageRequest.firstPage()).rows().stream()
                .anyMatch(h -> h.state() == ClaimState.RELEASED && "本人取消".equals(h.reason())));

        // 旧版台账可能已经写入自由文本。独立建立历史夹具，不重写已有历史。
        for (var type : List.of(SourceType.PERSONAL, SourceType.ADMIN)) {
            UUID legacy = UUID.randomUUID(), operation = UUID.randomUUID();
            writes.insertClaim(new ResourceRows.ClaimRecord(legacy,2,room,seat,type,UUID.randomUUID(),start,end,
                    ClaimState.RELEASED,created,cancelled,"测试占用",reason,2,operation));
            writes.insertHistory(legacy,UUID.randomUUID(),ClaimState.ACTIVE,created,created,"测试占用",operation,1);
            writes.insertHistory(legacy,UUID.randomUUID(),ClaimState.RELEASED,cancelled,cancelled,reason,operation,2);
            var page = queries.readHistory(legacy, new PageRequest(2,1));
            assertEquals(2, page.total());
            assertEquals(type == SourceType.PERSONAL ? "个人预约已释放" : reason, page.rows().getFirst().reason());
        }
    }
}
