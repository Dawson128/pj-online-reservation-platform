package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.application.ReservationDatabase;
import cn.edu.campus.reservation.g1.application.ReservationOperations;
import cn.edu.campus.reservation.g4.api.ResourceOperations;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

import static java.sql.Timestamp.from;
import static org.junit.jupiter.api.Assertions.*;

/** Real G1 cursors and snapshot. G4 and G5 are simulated only at their service boundaries. */
class OperationScanIT extends ReservationDatabase {
    private final CampusPrincipal reader=new CampusPrincipal(owner,"管理员",room,"1","1",
            List.of(new CampusPrincipal.Grant("operation:read",Map.of("kind","SCHOOL"))),false,"2030-01-01T00:00:00Z");
    private final Instant created=START.minusSeconds(7200);
    private final List<Integer> batches=new ArrayList<>();

    @BeforeEach void seed(){
        batches.clear();
        jdbc.update("""
            insert into g1_operation(id,source_type,source_id,room_id,scope_kind,category,operation_id,request_digest,
                                     status_url,created_at,accepted_at,needs_attention)
            select lpad(to_hex(2*i),32,'0')::uuid,'PERSONAL',gen_random_uuid(),lpad(to_hex(i),32,'0')::uuid,
                   'ROOM','OTHER',gen_random_uuid(),repeat('a',64),'/operation',?,?,i in (1,205)
            from generate_series(1,205) i
            """,from(created),from(created));
    }

    private Object query(String path){
        var env=new MockEnvironment();
        var owners=new HashSet<Integer>();
        var identity=new IdentityGateway(env,json){
            @Override Map<UUID,Permit> allowed(CampusPrincipal actor,String token,String action,Collection<UUID> rooms){
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                assertTrue(rooms.size()<=100);
                assertFalse(owners.isEmpty());
                for(int pid:owners)assertEquals(0,jdbc.queryForObject("""
                     select count(*) from pg_locks where pid=? and granted and mode='AccessShareLock'
                     and relation in ('g1_operation'::regclass,'g1_outbox'::regclass)
                     """,Integer.class,pid));
                if(batches.isEmpty())at(START); // A commit between discovery and the actual page snapshot.
                batches.add(rooms.size());
                var result=new HashMap<UUID,Permit>();
                for(var id:rooms)if(id!=null&&id.getLeastSignificantBits()>100)result.put(id,new Permit(id,Instant.MAX));
                return result;
            }
        };
        var g4=new ResourceOperations(jdbc,json){
            @Override public Stream<Map<String,Object>> scan(Instant start,Instant end,UUID selected){
                owners.add(jdbc.queryForObject("select pg_backend_pid()",Integer.class));
                assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                assertEquals("repeatable read",jdbc.queryForObject("show transaction_isolation",String.class));
                if(start==null)return Stream.empty();
                return Stream.of(201,203).map(i->Map.of("id",new UUID(0,i),"roomId",new UUID(0,101),
                        "createdAt",created,"ownerGroup","G4"));
            }
            @Override public Stream<Map<String,Object>> undelivered(UUID selected){return Stream.empty();}
        };
        var controller=new OperationController(new ReservationOperations(jdbc,json,events),g4,writes,identity,json,
                env,tx.getTransactionManager());
        var request=new MockHttpServletRequest("GET","/api/m1/admin/"+path);
        request.setCookies(new Cookie("PJ_SESSION","x".repeat(32)));
        if(path.equals("operations")){request.addParameter("page","2");request.addParameter("pageSize","2");}
        return ((Map<?,?>)controller.list(reader,request)).get("data");
    }

    @Test @DisplayName("TC-G4-P16b-merge-after-denied-batch")
    void deniedFirstBatchAndTiedOwnerTimes(){
        var page=(Map<?,?>)query("operations");
        assertEquals(List.of(100,100,5),batches);
        assertEquals(107L,page.get("total"));
        assertEquals(START,page.get("asOf"));
        var rows=(List<?>)page.get("items");
        assertEquals(List.of(new UUID(0,203),new UUID(0,204)),rows.stream().map(r->((Map<?,?>)r).get("id")).toList());
        assertEquals(START,store.now());
    }

    @Test @DisplayName("TC-G4-P16d-pending-and-undelivered")
    void metricsApplyVisibilityToCountsAndOldest(){
        jdbc.update("update g1_operation set status='SUCCEEDED' where room_id=?",new UUID(0,101));
        jdbc.update("""
            insert into g1_outbox(id,event_id,event_type,aggregate_id,aggregate_version,room_id,occurred_at,payload,operation_id)
            select id,gen_random_uuid(),'Fixture',source_id,1,room_id,?,'{}',operation_id from g1_operation
            """,from(created.minusSeconds(10)));
        var metrics=(OperationController.Metrics)query("metrics");
        var counts=metrics.operations();
        assertEquals(104,counts.get("pendingCount"));
        assertEquals(1,counts.get("attentionCount"));
        assertEquals(105,counts.get("outboxCount"));
        assertEquals(7210L,counts.get("oldestOutboxAgeSeconds"));
        assertEquals(7210L,counts.get("oldestPendingAgeSeconds"));
        var ref=(OperationController.Pending)counts.get("oldestPendingRef");
        assertEquals("OUTBOX",ref.kind());
        assertEquals(new UUID(0,202),ref.id());
    }
}
