package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.Cookie;
import java.util.*;
import java.io.*;
import java.net.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import static cn.edu.campus.maintenance.g6.NotificationTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** Run explicitly with -Dtest=NotificationPostgresIT against an empty, disposable localhost database. */
class NotificationPostgresIT {
    private static class External extends ServiceCalls {
        boolean offline,eligible=true,empty;
        int retries,refreshes,stale;
        Runnable duringCheck;
        @Override CampusPrincipal refresh(String session){
            refreshes++;
            return (CampusPrincipal)request().getAttribute("campus.principal");
        }
        External(){super(new MockEnvironment(),JSON);}
        @Override Config config(){if(offline)throw G6Error.unavailable();return new Config(4,retries,1);}
        @Override Resolution resolve(JsonNode event){
            if(offline)throw G6Error.unavailable();
            return new Resolution(empty?Map.of():Map.of(UUID.fromString(USER),"u***@example.edu"),"[]");
        }
        @Override Check check(JsonNode event,UUID user){return eligible?new Check("u@example.edu",TIME,TIME,1,2):null;}
        @Override JsonNode fetch(String path,Object body,String session){
            assertEquals("/internal/authorization/check",path);
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if(stale>0){stale--;throw new ScopeChecks.VersionChanged();}
            if(duringCheck!=null){var task=duringCheck;duringCheck=null;task.run();}
            var input=JSON.valueToTree(body);
            var result=JSON.createObjectNode();
            result.put("actorId",USER).put("accountVersion","1").put("permissionVersion","1");
            var now=java.time.Instant.now();
            result.put("checkedAt",now.toString()).put("validUntil",now.plusSeconds(5).toString());
            var items=result.putArray("items");
            for(var check:input.path("checks"))items.add(((tools.jackson.databind.node.ObjectNode)check).deepCopy().put("allowed",true));
            return result;
        }
    }
    private static class Transport extends MailDelivery {
        String outcome="UNKNOWN";
        boolean crash;
        int calls;
        Transport(){super(new MockEnvironment());}
        @Override String send(JsonNode e,UUID id,String address){calls++;if(crash)throw new IllegalStateException("Simulated process death");return outcome;}
    }
    static MockHttpServletRequest request(){
        var r=new MockHttpServletRequest();
        r.setCookies(new Cookie("PJ_SESSION","s".repeat(32)));
        var grants=List.of("notification:read","notification:retry","audit:read").stream()
                .map(action->new CampusPrincipal.Grant(action,Map.of("kind","SCHOOL"))).toList();
        r.setAttribute("campus.principal",new CampusPrincipal(UUID.fromString(USER),"用户",UUID.fromString(ROOM),
                "1","1",grants,false,"2030-01-01T00:00:00Z"));
        r.addHeader("Idempotency-Key",UUID.randomUUID().toString());
        return r;
    }
    @Test void G6_POSTGRES_concurrentReceiptBudgetCrashRecoveryAndManualRetry()throws Exception{
        String url=System.getenv("G6_IT_DATABASE_URL");
        assertTrue(url!=null&&url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g6_notify_it_[a-z0-9_]+"));
        var source=new DriverManagerDataSource(url,System.getenv().getOrDefault("G6_IT_USERNAME","postgres"),System.getenv("G6_IT_PASSWORD"));
        var db=new JdbcTemplate(source);
        assertEquals(17,db.queryForObject("select current_setting('server_version_num')::int/10000",Integer.class));
        assertEquals(0,db.queryForObject("select count(*) from information_schema.tables where table_schema='public'",Integer.class));
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        var external=new External();
        var transport=new Transport();
        var intake=new EventIntake(db,tx,external);
        var worker=new NotificationWorker(db,tx,external,transport);
        var controller=new NotificationController(db,tx,external);
        try(var executor=Executors.newFixedThreadPool(6)){
            var receipts=new ArrayList<Future<EventIntake.Receipt>>();
            for(int i=0;i<6;i++)receipts.add(executor.submit(()->intake.accept("G1",NOTICE)));
            int first=0;
            for(var receipt:receipts)if(!receipt.get().duplicate())first++;
            assertEquals(1,first);
        }
        for(String table:List.of("g6_inbox","g6_operation","g6_audit_event"))
            assertEquals(1,db.queryForObject("select count(*) from "+table,Integer.class));
        assertEquals(400,assertThrows(G6Error.class,()->intake.accept("G1",NOTICE.replace("A01","A02"))).status);
        external.offline=true;
        assertTrue(intake.accept("G1",NOTICE).duplicate());
        worker.process();
        assertEquals("RETRY_WAIT",db.queryForObject("select status from g6_operation",String.class));
        assertEquals(0,transport.calls);
        var routeId=db.queryForObject("select id from g6_operation",String.class);
        var routeVersion=db.queryForObject("select version from g6_operation",String.class);
        var routeBody=JSON.valueToTree(Map.of("expectedVersion",routeVersion,"reason","依赖恢复"));
        external.offline=false;
        controller.retryRoute(request(),routeId,routeBody);
        worker.process();
        var mine=JSON.valueToTree(controller.mine(request())).path("data");
        assertEquals(1,mine.path("total").asInt());
        var failure=mine.path("items").get(0);
        assertEquals("FAILED",failure.path("status").asString());
        assertEquals("UNKNOWN",failure.path("lastDeliveryOutcome").asString());
        assertTrue(failure.path("error").path("message").asString().contains("可能重复"));
        var id=failure.get("id").asString();
        var r=request();
        var body=JSON.valueToTree(Map.of("expectedVersion",failure.path("version").asString(),"reason","邮件服务器已恢复"));
        transport.outcome="ACCEPTED";
        // Expire the first authorization while the retry is waiting on a real row lock.
        JsonNode first;
        try(var pool=Executors.newVirtualThreadPerTaskExecutor();var lock=source.getConnection()){
            lock.setAutoCommit(false);
            try(var ps=lock.prepareStatement("select id from g6_operation where event_id=? for update")){
                ps.setObject(1,UUID.fromString(EVENT));
                try(var rows=ps.executeQuery()){assertTrue(rows.next());}
            }
            var pending=pool.submit(()->controller.retryMail(r,id,body));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(!db.queryForObject("select exists(select from pg_stat_activity where datname=current_database()"+
                    " and wait_event_type='Lock' and query like '%g6_operation%for update%')",Boolean.class)){
                assertTrue(System.nanoTime()<deadline);
                Thread.sleep(20);
            }
            Thread.sleep(5250);
            lock.rollback();
            first=JSON.valueToTree(pending.get(15,TimeUnit.SECONDS));
        }
        worker.process();
        assertEquals(first,JSON.valueToTree(controller.retryMail(r,id,body)));
        var details=JSON.valueToTree(controller.attempts(request(),id)).path("data");
        assertEquals(2,details.path("attempts").path("total").asInt());
        assertTrue(details.path("attempts").path("items").get(0).path("possibleDuplicate").asBoolean());
        var sent=details.path("notification");
        assertEquals("SENT",sent.path("status").asString());
        var again=JSON.valueToTree(Map.of("expectedVersion",sent.path("version").asString(),"reason","不应再次投递"));
        assertEquals("STATE_CONFLICT",assertThrows(G6Error.class,()->controller.retryMail(request(),id,again)).code);
        assertEquals(2,transport.calls);
        assertEquals(1,JSON.valueToTree(controller.notifications(request())).path("data").path("total").asInt());
        assertEquals(1,JSON.valueToTree(controller.routes(request())).path("data").path("total").asInt());
        var auditRequest=request();
        auditRequest.setParameter("from","2026-10-24T00:00:00+08:00");
        auditRequest.setParameter("to","2026-10-25T00:00:00+08:00");
        auditRequest.setParameter("sourceType","PERSONAL");
        auditRequest.setParameter("roomId",ROOM);
        assertEquals(EVENT,JSON.valueToTree(controller.audits(auditRequest)).path("data").path("items").get(0).path("id").asString());
        assertEquals(EVENT,JSON.valueToTree(controller.audit(request(),EVENT)).path("data").path("id").asString());

        external.eligible=false;
        intake.accept("G1",NOTICE.replace(EVENT,UUID.randomUUID().toString()));
        worker.process();
        assertEquals(1,db.queryForObject("select count(*) from g6_notification where status='SKIPPED_SCOPE'",Integer.class));
        external.empty=true;
        intake.accept("G1",NOTICE.replace(EVENT,UUID.randomUUID().toString()));
        worker.process();
        assertEquals(1,db.queryForObject("select count(*) from g6_operation where status='BLOCKED'",Integer.class));
        assertEquals(2,transport.calls);

        external.eligible=true;
        external.empty=false;
        transport.crash=true;
        UUID interrupted=UUID.randomUUID();
        intake.accept("G1",NOTICE.replace(EVENT,interrupted.toString()));
        assertThrows(IllegalStateException.class,worker::process);
        assertEquals("SENDING",db.queryForObject("select status from g6_notification where event_id=?",String.class,interrupted));
        db.update("update g6_operation set next_retry_at=now()-interval '1 second' where event_id=?",interrupted);
        var restarted=new NotificationWorker(db,tx,external,transport);
        transport.crash=false;
        restarted.process();
        assertEquals(3,transport.calls);
        var recovered=db.queryForMap("select * from g6_notification where event_id=?",interrupted);
        assertEquals("FAILED",recovered.get("status"));
        assertEquals("UNKNOWN",recovered.get("last_delivery_outcome"));
        assertEquals("UNKNOWN",db.queryForObject("select outcome from g6_delivery_attempt where notification_id=?",
                String.class,recovered.get("id")));
        // A2-02. A different successful delivery must not release an UNKNOWN retry.
        external.retries=1;
        UUID waiting=UUID.randomUUID();
        transport.outcome="UNKNOWN";
        intake.accept("G1",NOTICE.replace(EVENT,waiting.toString()));
        restarted.process();
        transport.outcome="ACCEPTED";
        intake.accept("G1",NOTICE.replace(EVENT,UUID.randomUUID().toString()));
        restarted.process();
        assertEquals(5,transport.calls);
        assertTrue(db.queryForObject("""
                select status='UNKNOWN' and attempt_count=1 and next_retry_at>now()
                from g6_notification where event_id=?
                """,Boolean.class,waiting));
        db.update("update g6_operation set next_retry_at=now() where event_id=?",waiting);
        db.update("update g6_notification set next_retry_at=now() where event_id=?",waiting);
        restarted.process();
        assertEquals(6,transport.calls);
        smtpRecoveryAfterTemporaryRefusal(db,tx,external,intake);
        RuntimeControllerTest.verifyRuntime(db);
        // Remove a candidate during the scope check. No stale row or offset gap may survive.
        assertEquals(0,db.queryForObject("select count(*) from g6_operation where status='PENDING'",Integer.class));
        for(int i=0;i<101;i++)intake.accept("G1",NOTICE.replace(EVENT,UUID.randomUUID().toString()));
        external.duringCheck=()->assertEquals(1,db.update("update g6_operation set status='RUNNING' where id="+
                "(select id from g6_operation where status='PENDING' order by created_at desc,id limit 1)"));
        var page=request();
        page.setParameter("status","PENDING");
        page.setParameter("pageSize","100");
        external.stale=1;
        var data=JSON.valueToTree(controller.routes(page)).path("data");
        assertEquals(1,external.refreshes);
        assertEquals(100,data.path("total").asInt());
        assertEquals(100,data.path("items").size());
        external.stale=2;
        assertEquals(503,assertThrows(G6Error.class,()->controller.routes(page)).status);
        assertEquals(2,external.refreshes);
    }

    // A2-02 / A2-09. Keep the socket accepting EHLO while the actual RCPT command returns 451.
    private void smtpRecoveryAfterTemporaryRefusal(JdbcTemplate db,TransactionTemplate tx,External external,
                                                   EventIntake intake)throws Exception {
        external.retries=5;
        var event=UUID.randomUUID();
        var refusing=new AtomicBoolean(true);
        var rejectData=new AtomicBoolean(false);
        var recipients=new AtomicInteger();
        var resets=new AtomicInteger();
        var delivered=new AtomicInteger();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor();
            var server=new ServerSocket(0,8,InetAddress.getByName("127.0.0.1"))){
            server.setSoTimeout(10000);
            var listener=pool.submit(()->{
                while(!server.isClosed()){
                    try(var socket=server.accept()){
                        socket.setSoTimeout(5000);
                        var lines=new BufferedReader(new InputStreamReader(socket.getInputStream()));
                        var writer=new PrintWriter(socket.getOutputStream(),true);
                        writer.println("220 localhost ready");
                        for(String line;(line=lines.readLine())!=null;){
                            if(line.equals("QUIT"))break;
                            if(line.startsWith("RCPT TO:")){
                                assertEquals("RCPT TO:<u@example.edu>",line);
                                recipients.incrementAndGet();
                                if(refusing.get()){
                                    writer.println("451 Try again later");
                                    continue;
                                }
                            }
                            if(line.equals("RSET"))resets.incrementAndGet();
                            if(line.equals("DATA")){
                                writer.println("354 send data");
                                while((line=lines.readLine())!=null&&!line.equals(".")){ }
                                if(line==null)throw new EOFException();
                                if(rejectData.get()){
                                    writer.println("451 DATA temporarily unavailable");
                                    continue;
                                }
                                delivered.incrementAndGet();
                            }
                            writer.println("250 OK");
                        }
                    }catch(SocketException ex){if(!server.isClosed())throw ex;}
                }
                return null;
            });
            var smtp=new MailDelivery(new MockEnvironment().withProperty("SMTP_PORT",""+server.getLocalPort()));
            var worker=new NotificationWorker(db,tx,external,smtp);
            try{
                intake.accept("G1",NOTICE.replace(EVENT,event.toString()));
                for(int delay:List.of(1,5,15)){
                    worker.process();
                    assertEquals(delay*60,db.queryForObject("""
                            select extract(epoch from (next_retry_at-updated_at))::int
                            from g6_notification where event_id=?
                            """,Integer.class,event));
                    if(delay!=15){
                        db.update("update g6_operation set next_retry_at=now() where event_id=?",event);
                        db.update("update g6_notification set next_retry_at=now() where event_id=?",event);
                    }
                }
                var attempts="""
                        select count(*) from g6_delivery_attempt a join g6_notification n on n.id=a.notification_id
                        where n.event_id=?
                        """;
                assertEquals(3,recipients.get());
                assertEquals(0,delivered.get());
                var restarted=new NotificationWorker(db,tx,external,smtp);
                try{restarted.scan();}finally{restarted.shutdown();}
                assertEquals(3,recipients.get(),"restart must preserve the retry deadline");
                // Advance the fixture by four minutes. Both retry deadlines remain in the future.
                for(String table:List.of("g6_notification","g6_operation"))
                    db.update("update "+table+" set updated_at=updated_at-interval '4 minutes',"+
                            " next_retry_at=next_retry_at-interval '4 minutes' where event_id=?",event);
                var deadline="select next_retry_at from g6_notification where event_id=?";
                var before=db.queryForObject(deadline,java.sql.Timestamp.class,event);
                int priorResets=resets.get();
                worker.scan();
                worker.process();
                assertEquals(4,recipients.get(),"one envelope probe despite repeated scans");
                assertEquals(priorResets+1,resets.get());
                assertEquals(0,delivered.get());
                assertEquals(3,db.queryForObject(attempts,Integer.class,event));
                assertEquals(before,db.queryForObject(deadline,java.sql.Timestamp.class,event));
                assertTrue(db.queryForObject("""
                        select status='QUEUED' and batch_count=3 and attempt_count=3
                        from g6_notification where event_id=?
                        """,Boolean.class,event));
                refusing.set(false);
                db.update("update g6_operation set updated_at=updated_at-interval '1 minute' where event_id=?",event);
                worker.process();
                assertEquals(priorResets+2,resets.get());
                assertEquals(6,recipients.get(),"one successful probe and one authorized send");
                assertEquals("SENT",db.queryForObject("select status from g6_notification where event_id=?",String.class,event));
                worker.process();
                assertEquals(4,db.queryForObject(attempts,Integer.class,event));
                assertEquals(1,delivered.get());

                // A2-02. RCPT stays healthy for a DATA rejection and an unknown result.
                rejectData.set(true);
                var unknown=new Transport();
                var uncertainWorker=new NotificationWorker(db,tx,external,unknown);
                try{
                    for(var subject:List.of(worker,uncertainWorker)){
                        UUID delayed=UUID.randomUUID();
                        intake.accept("G1",NOTICE.replace(EVENT,delayed.toString()));
                        for(int i=0;i<3;i++){
                            if(i>0){
                                db.update("update g6_operation set next_retry_at=now() where event_id=?",delayed);
                                db.update("update g6_notification set next_retry_at=now() where event_id=?",delayed);
                            }
                            subject.process();
                        }
                        assertEquals(subject==worker?"FAILED":"UNKNOWN",db.queryForObject(
                                "select last_delivery_outcome from g6_notification where event_id=?",String.class,delayed));
                        for(String table:List.of("g6_notification","g6_operation"))
                            db.update("update "+table+" set updated_at=updated_at-interval '4 minutes',"+
                                    " next_retry_at=next_retry_at-interval '4 minutes' where event_id=?",delayed);
                        int priorRecipients=recipients.get();
                        worker.process();
                        assertEquals(priorRecipients,recipients.get(),"RCPT cannot prove DATA recovery");
                        assertEquals(3,db.queryForObject(attempts,Integer.class,delayed));
                    }
                }finally{uncertainWorker.shutdown();}
                rejectData.set(false);
                // No subsequent acceptance signal. Six minutes after simulated recovery,
                // the route must be visible to an operator without losing its own timer.
                for(String table:List.of("g6_notification","g6_operation"))
                    db.update("update "+table+" set updated_at=updated_at-interval '6 minutes',"+
                            " next_retry_at=next_retry_at-interval '6 minutes' where event_id in "+
                            "(select event_id from g6_notification where attempt_count=3 and status in ('QUEUED','UNKNOWN'))");
                worker.process();
                var admin=new NotificationController(db,tx,external);
                var routes=request();
                routes.setParameter("status","BLOCKED");
                routes.setParameter("needsAttention","true");
                var visible=new HashSet<String>();
                for(var item:JSON.valueToTree(admin.routes(routes)).path("data").path("items")){
                    if(item.path("error").path("message").asString().contains("需人工核查")){
                        assertTrue(item.path("needsAttention").asBoolean());
                        visible.add(item.path("eventId").asString());
                    }
                }
                var blocked=db.queryForList("""
                        select n.event_id::text from g6_notification n join g6_operation o using(event_id)
                        where n.attempt_count=3 and n.status in ('QUEUED','UNKNOWN') and o.status='BLOCKED'
                          and o.next_retry_at=n.next_retry_at and n.next_retry_at>now()
                        """,String.class);
                assertEquals(2,blocked.size());
                assertEquals(Set.copyOf(blocked),visible);
                assertEquals(1,delivered.get());
                System.out.println("MAIL-15 verified 2 visible BLOCKED routes at +360s, deadlines retained");
                intake.accept("G1",NOTICE.replace(EVENT,UUID.randomUUID().toString()));
                worker.process();
                assertEquals(4,delivered.get(),"a subsequent acceptance for this account recovers both pending items");
                assertEquals(2,db.queryForObject("""
                        select count(*) from g6_notification where status='SENT' and attempt_count=4 and event_id<>?
                        """,Integer.class,event));
                for(String id:blocked)assertEquals("SUCCEEDED",db.queryForObject(
                        "select status from g6_operation where event_id=?",String.class,UUID.fromString(id)));
                System.out.println("PASS MAIL-15");
                // Without a recovery signal, preserve the original outcome and remaining backoff.
                // A 260-second pause is neither a new attempt nor proof of exhaustion.
                var isolated=new Transport();
                var noSignal=new NotificationWorker(db,tx,external,isolated);
                try {
                    for(String outcome:List.of("UNKNOWN","FAILED")){
                        isolated.outcome=outcome;
                        var id=UUID.randomUUID();
                        intake.accept("G1",NOTICE.replace(EVENT,id.toString()));
                        for(int attempt=1;attempt<=3;attempt++){
                            noSignal.process();
                            if(attempt<3){
                                db.update("update g6_operation set next_retry_at=now() where event_id=?",id);
                                db.update("update g6_notification set next_retry_at=now() where event_id=?",id);
                            }
                        }
                        for(String table:List.of("g6_notification","g6_operation"))
                            db.update("update "+table+" set updated_at=updated_at-interval '260 seconds',"+
                                    " next_retry_at=next_retry_at-interval '260 seconds' where event_id=?",id);
                        noSignal.process();
                        noSignal.process();
                        String scheduled=outcome.equals("UNKNOWN")?"UNKNOWN":"QUEUED";
                        assertTrue(db.queryForObject("""
                                select status=? and last_delivery_outcome=? and next_retry_at>now()
                                  and batch_count=3 and attempt_count=3
                                from g6_notification where event_id=?
                                """,Boolean.class,scheduled,outcome,id));
                        for(int attempt=4;attempt<=6;attempt++){
                            for(String table:List.of("g6_notification","g6_operation"))
                                db.update("update "+table+" set next_retry_at=now() where event_id=?",id);
                            noSignal.process();
                            assertTrue(db.queryForObject("""
                                    select status=? and last_delivery_outcome=? and attempt_count=? and batch_count=?
                                      and (case when attempt_count=6 then next_retry_at is null
                                                else next_retry_at=updated_at+interval '60 minutes' end)
                                    from g6_notification where event_id=?
                                    """,Boolean.class,attempt==6?"FAILED":scheduled,outcome,attempt,attempt,id));
                        }
                        noSignal.process();
                        assertEquals(6,db.queryForObject(attempts,Integer.class,id));
                    }
                    assertEquals(12,isolated.calls);
                }finally{noSignal.shutdown();}
            }finally{worker.shutdown();server.close();listener.get(6,TimeUnit.SECONDS);}
        }
    }
}
