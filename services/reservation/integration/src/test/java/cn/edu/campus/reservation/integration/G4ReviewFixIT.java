package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g4.api.SourceClaimCommand;
import cn.edu.campus.reservation.g4.api.http.RepairClaimController;
import cn.edu.campus.reservation.g4.application.*;
import cn.edu.campus.reservation.g4.persistence.JdbcTransactionJournal;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class G4ReviewFixIT extends ReservationScenario {
    private HttpResponse<String> repairHttp(UUID source,Object body,String query,boolean authorized)throws Exception{
        String base="http://127.0.0.1:"+app.getEnvironment().getProperty("local.server.port");
        var req=HttpRequest.newBuilder(URI.create(base+"/internal/claims/M3/"+source+query))
            .header("Content-Type","application/json").PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if(authorized)req.header("Authorization","Bearer "+app.getEnvironment().getProperty("G4_SERVICE_G3_TOKEN"));
        return client.send(req.build(),HttpResponse.BodyHandlers.ofString());
    }
    private Map<String,Integer> writes(){
        var result=new HashMap<String,Integer>();
        for(String table:List.of("resource_claim","claim_history","claim_operation_result","source_cursor","g4_operation","g4_outbox","reservation","reservation_history"))result.put(table,count(table));
        return result;
    }
    private void linked(){
        assertEquals(0,count("claim_history where audit_event_id is null"));
        assertEquals(0,count("claim_history h left join g4_outbox o on o.event_id=h.audit_event_id and o.destination='G6' where o.id is null"));
    }
    @Test void strictRepairQueriesAndSecurityErrorsHaveNoBusinessEffects()throws Exception{
        var before=writes();var source=UUID.randomUUID();
        var cmd=new RepairClaimController.Command(UUID.randomUUID(),"1","SET_STATE","ACTIVE",room,manager.userId(),"test repair",UUID.randomUUID(),null);
        for(String query:List.of("?unexpected=1","?unexpected=1&unexpected=2")){
            var response=repairHttp(source,cmd,query,true);
            assertEquals(400,response.statusCode());assertEquals(before,writes());
            var details=json.readTree(response.body()).path("details");
            assertEquals(Set.of("fields","conflicts","currentVersion","operationId","retryAfterSeconds"),details.propertyNames());
        }
        var denied=repairHttp(source,cmd,"",false);
        assertEquals(403,denied.statusCode());assertEquals("FORBIDDEN",json.readTree(denied.body()).path("code").asString());
        assertEquals(before,writes());
        var ok=repairHttp(source,cmd,"",true);assertEquals(200,ok.statusCode());linked();
        var accepted=writes();assertEquals(200,repairHttp(source,cmd,"",true).statusCode());assertEquals(accepted,writes());
    }
    @Test void everyAdminRepairAndWholeHistoryLinksToAnActualAudit()throws Exception{
        var admin=commit(restriction(null,START),0);
        String id=admin.path("id").asString();
        var released=request(manager,"POST","/api/m1/admin/restrictions/"+id+"/release",UUID.randomUUID(),
            Map.of("expectedVersion",admin.path("version").asString(),"reason","test release")).expect(200).data();
        for(var h:released.path("history"))assertTrue(h.hasNonNull("auditEventId"));
        var source=UUID.randomUUID();var trace=UUID.randomUUID();
        var first=new RepairClaimController.Command(UUID.randomUUID(),"7","SET_STATE","RELEASED",room,manager.userId(),"first release",trace,null);
        assertEquals(200,repairHttp(source,first,"",true).statusCode());
        var repair=repair();release(repair);
        sources.execute(new SourceClaimCommand.Create(SourceType.WHOLE,UUID.randomUUID(),room,UUID.randomUUID(),DIGEST,1,
            manager.userId(),clock,START,END,"whole"));
        repair();linked();
        assertTrue(count("g4_outbox where event_type='AuditRecorded'")>=6);
        assertEquals(1,count("g4_outbox where event_type='AuditRecorded' and trace_id=?",trace));
    }
    @Test void destinationAcksSurviveOfflineConsumerLostResponseAndRestart()throws Exception{
        sources.execute(new SourceClaimCommand.Create(SourceType.WHOLE,UUID.randomUUID(),room,UUID.randomUUID(),DIGEST,1,
            manager.userId(),clock,START,END,"whole"));
        commit(restriction(null,START),1);
        assertEquals(2,count("g4_outbox where event_type='ClaimInvalidated'"));
        assertEquals(1,count("(select event_id from g4_outbox where event_type='ClaimInvalidated' group by event_id having count(distinct destination)=2) a"));
        var event=db.queryForObject("select event_id from g4_outbox where event_type='ClaimInvalidated' limit 1",UUID.class);
        db.execute("create table fixture_g2_inbox(event_id uuid primary key)");
        var received=new AtomicInteger();var lost=new AtomicBoolean();var offline=new AtomicBoolean(true);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try(exchange){
                var envelope=json.readTree(exchange.getRequestBody());
                UUID id=UUID.fromString(envelope.path("eventId").asString());
                boolean g2=exchange.getRequestURI().getPath().equals("/internal/integration-events");
                assertEquals("Bearer "+(g2?"2":"6").repeat(32),exchange.getRequestHeaders().getFirst("Authorization"));
                if(g2&&offline.get()){exchange.sendResponseHeaders(403,-1);return;}
                boolean duplicate=false;
                if(g2){
                    received.incrementAndGet();duplicate=db.update("insert into fixture_g2_inbox values (?) on conflict do nothing",id)==0;
                    if(!lost.getAndSet(true))return;
                }
                byte[] bytes=json.writeValueAsBytes(Map.of("data",Map.of("eventId",id,"accepted",true,"duplicate",duplicate)));
                exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
            }
        });server.start();
        String base="http://127.0.0.1:"+server.getAddress().getPort();
        var env=new MockEnvironment().withProperty("G2_BASE_URL",base).withProperty("G6_BASE_URL",base)
            .withProperty("G2_SERVICE_G4_TOKEN","2".repeat(32)).withProperty("G6_SERVICE_G4_TOKEN","6".repeat(32));
        var queue=app.getBean(JdbcTransactionJournal.class);var tm=app.getBean(PlatformTransactionManager.class);
        var first=new G4OutboxDispatcher(queue,env,json,tm);
        try{
            first.start();
            await().atMost(java.time.Duration.ofSeconds(10)).until(()->count("g4_outbox where event_id=? and destination='G6' and delivered_at is not null",event)==1);
            assertEquals(1,count("g4_outbox where event_id=? and destination='G2' and delivered_at is null",event));
            await().atMost(java.time.Duration.ofSeconds(10)).until(()->count("g4_outbox where event_id=? and destination='G2' and attempt_count>0 and next_retry_at>now()+interval '4 minutes'",event)==1);
            first.stop();offline.set(false);
            db.update("update g4_outbox set next_retry_at=now() where event_id=? and destination='G2'",event);
            var restarted=new G4OutboxDispatcher(queue,env,json,tm);
            try{
                restarted.start();
                await().atMost(java.time.Duration.ofSeconds(12)).until(()->count("g4_outbox where event_id=? and destination='G2' and delivered_at is not null",event)==1);
                assertEquals(1,count("fixture_g2_inbox"));assertTrue(received.get()>=2);
                assertEquals(2,count("g4_outbox where event_id=? and delivered_at is not null",event));
            }finally{restarted.stop();}
        }finally{first.stop();server.stop(0);}
    }
}
