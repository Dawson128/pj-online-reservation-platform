package cn.edu.campus.approval.g2.persistence;

import cn.edu.campus.approval.g2.api.*;
import cn.edu.campus.approval.g2.application.*;
import cn.edu.campus.approval.g2.domain.*;
import cn.edu.campus.approval.g5.api.*;
import com.sun.net.httpserver.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static cn.edu.campus.approval.g2.api.ApprovalWire.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real G2 application/DB/worker. Controlled provider HTTP tests uncertainty; it is not the full G4/G5 acceptance. */
class ApprovalServiceFlowIT {
    private static ApprovalStore baseStore;private ApprovalStore store;private static G2Codecs json;private static ApprovalEvents events;
    private HttpServer provider;private ExecutorService executor;private ApprovalWork work;private ApprovalService service;private ApprovalWorker worker;private ApprovalAccess access;
    private final Map<UUID,JsonNode> adjudications=new ConcurrentHashMap<>();private final Map<UUID,JsonNode> facts=new ConcurrentHashMap<>();
    private final AtomicInteger activeRequests=new AtomicInteger(),metadataRequests=new AtomicInteger();private final AtomicBoolean loseActiveReply=new AtomicBoolean();
    private final AtomicBoolean ownerCanTerminate=new AtomicBoolean();
    private final UUID room=UUID.randomUUID(),owner=UUID.randomUUID(),level1=UUID.randomUUID(),level2=UUID.randomUUID();
    @BeforeAll static void database()throws Exception{ApprovalPersistenceIT.initialize();baseStore=ApprovalPersistenceIT.store;json=ApprovalPersistenceIT.codecs;events=new ApprovalEvents();}
    @BeforeEach void start()throws Exception{
        provider=HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(),0),0);executor=Executors.newVirtualThreadPerTaskExecutor();provider.setExecutor(executor);provider.createContext("/",this::resource);provider.start();
        configure(baseStore);
    }
    private void configure(ApprovalStore chosen){
        store=chosen;
        var env=new MockEnvironment().withProperty("G2_G4_BASE_URL","http://127.0.0.1:"+provider.getAddress().getPort()).withProperty("G4_SERVICE_G2_TOKEN","test-g2-to-g4-credential-never-a-real-token").withProperty("G2_ALLOW_INTERNAL_HTTP","true");
        var resources=new ApprovalResources(json,env);work=new ApprovalWork(ApprovalPersistenceIT.jdbc,json,events);
        AuthorizationPort authorization=(session,request,trace)->{
            UUID actor=UUID.fromString((String)request.get("actorUserId"));var checks=(List<Map<String,Object>>)request.get("checks");var now=store.now();
            var decisions=checks.stream().map(c->{String action=(String)c.get("action");var target=(Map<String,Object>)c.get("target");
                boolean allowed=room.toString().equals(target.get("roomId"))&&(actor.equals(owner)&&(Set.of("room:apply","approval:level1","approval:level2").contains(action)||ownerCanTerminate.get()&&action.equals("application:terminate"))||actor.equals(level1)&&action.equals("approval:level1")||actor.equals(level2)&&Set.of("approval:level1","approval:level2","application:terminate","operation:read","operation:recover").contains(action));
                return new BusinessFacts.Decision(UUID.fromString((String)c.get("checkId")),action,target,allowed,"1",allowed?null:"DENIED");}).toList();
            return new BusinessFacts.AuthorizationBatch(actor,"1","1",time(now),time(now.plusSeconds(5)),decisions);
        };
        access=new ApprovalAccess(authorization,store);service=new ApprovalService(store,work,json,access,resources,()->new BusinessConfiguration("1",time(store.now()),Map.of("applicationAdvanceDays",14)));
        worker=new ApprovalWorker(store,work,service,resources,json);
    }
    @AfterEach void stop(){worker.destroy();provider.stop(0);executor.shutdownNow();}
    private ApprovalAccess.Context actor(UUID id){var grants=List.of("room:apply","application:read-own","application:withdraw","approval:level1","approval:level2","application:terminate","operation:read","operation:recover").stream().map(a->new Principal.Grant(a,Map.of("kind","ROOM","roomId",room.toString()))).toList();return new ApprovalAccess.Context(new Principal(id,"合成用户",UUID.randomUUID(),"1","1",grants,false,time(store.now().plusSeconds(3600))),"synthetic-session-token-for-test-only-123",UUID.randomUUID());}
    private Map<String,Object> input(){Instant start=store.now().plusSeconds(2*86400).truncatedTo(ChronoUnit.HOURS);return map("roomId",room.toString(),"start",time(start),"end",time(start.plusSeconds(3600)),"purpose","真实G2测试", "attendeeCount",2,"contact",map("name","合成联系人","value","fixture@example.invalid"));}
    private UUID created(){var response=service.create(actor(owner),UUID.randomUUID(),input());assertEquals(201,response.status());return UUID.fromString(json.tree(response.body()).path("data").path("id").asString());}
    private UUID approve(UUID id){assertEquals(200,service.mutate(actor(level1),id,UUID.randomUUID(),"decisions",Map.of("expectedVersion","1","level",1,"decision","APPROVE","reason","一级同意")).status());var accepted=service.mutate(actor(level2),id,UUID.randomUUID(),"decisions",Map.of("expectedVersion","2","level",2,"decision","APPROVE","reason","二级同意"));assertEquals(202,accepted.status());return store.find(id).orElseThrow().currentOperationId();}
    @Test void acceptedCreationHasNoClaimAndLongIntentDoesNotNeedNewMetadata(){
        var actor=actor(owner);UUID key=UUID.randomUUID();var input=input();var first=service.create(actor,key,input);UUID id=UUID.fromString(json.tree(first.body()).path("data").path("id").asString());
        assertEquals(0,activeRequests.get());assertEquals(1,metadataRequests.get());assertEquals(ApprovalApplication.Status.PENDING_L1,store.find(id).orElseThrow().status());
        var repeated=service.create(actor,key,input);assertTrue(repeated.replayed());assertEquals(json.tree(first.body()),json.tree(repeated.body()));
        assertEquals(1,metadataRequests.get());
        ApprovalPersistenceIT.jdbc.update("delete from m2.g2_idempotency_response where actor_id=?",owner);
        var longReplay=service.create(actor,key,input);assertEquals(200,longReplay.status());assertTrue(longReplay.replayed());assertEquals(id.toString(),json.tree(longReplay.body()).path("data").path("id").asString());assertEquals(1,metadataRequests.get());
        var changed=new HashMap<>(input);changed.put("purpose","换正文");assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(ApprovalFailure.class,()->service.create(actor,key,changed)).code());
        assertEquals(2,ApprovalPersistenceIT.jdbc.queryForObject("select count(*) from m2.g2_outbox o join m2.g2_event e using(event_id) where e.source_id=?",Integer.class,id));
    }
    @Test void committedApprovalWithLostReplyRecoversWithoutSecondActiveCommand(){
        UUID id=created(),operation=approve(id);loseActiveReply.set(true);worker.run(operation);
        assertEquals("RETRY_WAIT",work.find(operation).orElseThrow().status());assertEquals(ApprovalApplication.Status.ACQUIRING,store.find(id).orElseThrow().status());assertEquals(1,activeRequests.get());
        ApprovalPersistenceIT.jdbc.update("update m2.g2_operation set next_retry_at=clock_timestamp()-interval '1 second' where id=?",operation);worker.run(operation);
        assertEquals("SUCCEEDED",work.find(operation).orElseThrow().status());assertEquals(ApprovalApplication.Status.APPROVED,store.find(id).orElseThrow().status());assertEquals(1,activeRequests.get());
        var detail=service.detail(actor(owner),id);assertEquals(true,((Map<?,?>)detail.get("claim")).get("verified"));assertEquals("APPROVED",detail.get("status"));
        for(String envelope:ApprovalPersistenceIT.jdbc.queryForList("select envelope::text from m2.g2_event where source_id=?",String.class,id))events.outgoing(envelope);
    }
    @Test void selfReviewAndSamePersonDualReviewAreRefusedWithoutAResourceRequest(){
        UUID id=created();assertEquals("SELF_REVIEW_FORBIDDEN",assertThrows(ApprovalFailure.class,()->service.mutate(actor(owner),id,UUID.randomUUID(),"decisions",Map.of("expectedVersion","1","level",1,"decision","APPROVE","reason","自审"))).code());
        service.mutate(actor(level2),id,UUID.randomUUID(),"decisions",Map.of("expectedVersion","1","level",1,"decision","APPROVE","reason","同意"));
        assertEquals("SELF_REVIEW_FORBIDDEN",assertThrows(ApprovalFailure.class,()->service.mutate(actor(level2),id,UUID.randomUUID(),"decisions",Map.of("expectedVersion","2","level",2,"decision","APPROVE","reason","二审"))).code());assertEquals(0,activeRequests.get());
    }
    @Test void acceptedWithdrawalSupersedesAnUnconfirmedApprovalAndOnlyOriginalSourceIsReleased(){
        UUID id=created(),acquire=approve(id);var accepted=service.mutate(actor(owner),id,UUID.randomUUID(),"withdraw",Map.of("expectedVersion","3","reason","本人撤销"));assertEquals(202,accepted.status());UUID release=store.find(id).orElseThrow().currentOperationId();
        worker.run(release);assertEquals(ApprovalApplication.Status.WITHDRAWN,store.find(id).orElseThrow().status());
        // Late ACTIVE response is a historical outcome; it cannot bring the terminal application back.
        worker.run(acquire);assertEquals(ApprovalApplication.Status.WITHDRAWN,store.find(id).orElseThrow().status());
        assertEquals(0,ApprovalPersistenceIT.jdbc.queryForObject("select count(*) from m2.g2_event where source_id=? and event_type='ApprovalStatusChanged' and envelope->'payload'->>'status'='APPROVED'",Integer.class,id));
    }
    @Test void ownReadDoesNotHideAnIndependentlyAuthorizedManagementTermination(){
        UUID id=created(),op=approve(id);worker.run(op);
        assertFalse(((List<?>)service.detail(actor(owner),id).get("allowedActions")).contains("application:terminate"));
        ownerCanTerminate.set(true);
        assertTrue(((List<?>)service.detail(actor(owner),id).get("allowedActions")).contains("application:terminate"));
        var app=store.find(id).orElseThrow();assertEquals(202,service.mutate(actor(owner),id,UUID.randomUUID(),"terminate",Map.of("expectedVersion",Long.toString(app.version()),"reason","本人同时拥有当前管理终止权限")).status());
        worker.run(store.find(id).orElseThrow().currentOperationId());assertEquals(ApprovalApplication.Status.TERMINATED,store.find(id).orElseThrow().status());
        ownerCanTerminate.set(false);
        assertEquals("TERMINATED",service.detail(actor(owner),id).get("status"));
    }
    @Test void sqlPagesCountOnlyOwnedOrAuthorizedNonSelfPendingApplications(){
        UUID own=created();
        var ownPage=service.list(actor(owner),Map.of("view","OWN"),1,1);
        assertEquals(1L,ownPage.get("total"));assertEquals(1,((List<?>)ownPage.get("items")).size());
        assertEquals(0L,service.list(actor(owner),Map.of("view","TASKS"),1,1).get("total"));
        assertEquals(1L,service.list(actor(level1),Map.of("view","TASKS"),1,1).get("total"));
        assertEquals(0L,service.list(actor(level1),Map.of("view","TASKS","level","2"),1,1).get("total"));
        service.mutate(actor(level2),own,UUID.randomUUID(),"decisions",Map.of("expectedVersion","1","level",1,"decision","APPROVE","reason","一级同意"));
        assertEquals(0L,service.list(actor(level2),Map.of("view","TASKS"),1,1).get("total"));
        assertEquals("FORBIDDEN",assertThrows(ApprovalFailure.class,()->service.list(actor(level1),Map.of("view","TASKS","roomId",UUID.randomUUID().toString()),1,20)).code());
        assertEquals(1L,service.list(actor(owner),Map.of("view","OWN"),2,1).get("total"));
        assertTrue(((List<?>)service.list(actor(owner),Map.of("view","OWN"),2,1).get("items")).isEmpty());
    }
    @Test void abandonedLeaseCanBeClaimedByANewWorkerAndOldWorkerCannotOverwriteIt(){
        UUID id=created(),op=approve(id);
        var first=store.atomic(()->work.claim(op,store.now())).orElseThrow();
        ApprovalPersistenceIT.jdbc.update("update m2.g2_operation set lease_until=clock_timestamp()-interval '1 second' where id=?",op);
        var second=store.atomic(()->work.claim(op,store.now())).orElseThrow();
        assertNotEquals(first.worker(),second.worker());assertEquals(2,second.attempts());
        store.atomic(()->{work.failed(first,"DEPENDENCY_UNAVAILABLE",true,store.now());return null;});
        assertThrows(IllegalStateException.class,()->store.atomic(()->{work.completed(first,Map.of(),store.now());return null;}));
        var current=work.find(op).orElseThrow();assertEquals("RUNNING",current.status());assertEquals(second.worker(),current.worker());assertNull(current.error());
    }
    @Test void historicalActiveDecisionCannotReviveACurrentlyInvalidatedClaim(){
        UUID id=created(),operation=approve(id);loseActiveReply.set(true);worker.run(operation);
        assertEquals("RETRY_WAIT",work.find(operation).orElseThrow().status());
        var original=facts.get(id);var invalidated=json.read(json.json(original),Map.class);
        invalidated.put("state","INVALIDATED");invalidated.put("reason","真实G2受控边界：维护失效");invalidated.put("effectiveAt",time(store.now()));facts.put(id,json.tree(invalidated));
        ApprovalPersistenceIT.jdbc.update("update m2.g2_operation set next_retry_at=clock_timestamp()-interval '1 second' where id=?",operation);worker.run(operation);
        assertEquals(ApprovalApplication.Status.CANCELLED_SYSTEM,store.find(id).orElseThrow().status());assertEquals("SUCCEEDED",work.find(operation).orElseThrow().status());
        assertEquals(0,ApprovalPersistenceIT.jdbc.queryForObject("select count(*) from m2.g2_event where source_id=? and event_type='ApprovalStatusChanged' and envelope->'payload'->>'status'='APPROVED'",Integer.class,id));
    }
    @Test void withdrawAndDecisionRecheckDatabaseTimeAfterActuallyWaitingForTheApplicationLock()throws Exception{
        String url=System.getenv("G2_TEST_DB_URL");
        var migrationData=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,"migrate_m2",System.getenv("G2_TEST_MIGRATION_PASSWORD"));
        var clock=new org.springframework.jdbc.core.JdbcTemplate(migrationData);
        // A test-only clock in this explicitly isolated DB. Only connections with explicit pg_catalog last opt in.
        clock.execute("create table if not exists m2.g2_clock_fixture (singleton boolean primary key check(singleton),tick timestamptz not null,running_from timestamptz)");
        clock.execute("grant select on m2.g2_clock_fixture to app_m2");
        clock.execute("create or replace function m2.clock_timestamp() returns timestamptz language sql as $$ select tick+coalesce(pg_catalog.clock_timestamp()-running_from,interval '0') from m2.g2_clock_fixture where singleton $$");
        String clockUrl=url.replace("?currentSchema=m2","")+"?currentSchema=m2,pg_catalog";
        var data=new org.springframework.jdbc.datasource.DriverManagerDataSource(clockUrl,"app_m2",System.getenv("G2_TEST_DB_PASSWORD"));
        var clockStore=new ApprovalStore(new org.springframework.jdbc.core.JdbcTemplate(data),json,new org.springframework.jdbc.datasource.DataSourceTransactionManager(data));
        Instant start=baseStore.now().truncatedTo(ChronoUnit.HOURS);
        try{
            for(String action:List.of("withdraw","decisions")){
                clock.update("insert into m2.g2_clock_fixture(singleton,tick,running_from) values(true,?,null) on conflict(singleton) do update set tick=excluded.tick,running_from=null",ApprovalStore.time(start.minusSeconds(1)));
                configure(clockStore);
                var app=ApprovalApplication.create(UUID.randomUUID(),owner,room,"G2-QA","合成教室",start,start.plusSeconds(3600),"历史时刻锁边界夹具",1,new ApprovalApplication.Contact("合成联系人","qa@example.invalid"),"1",14,10,start.minusSeconds(7200));
                store.atomic(()->{store.insert(app);return null;});
                var context=actor(action.equals("withdraw")?owner:level1);UUID key=UUID.randomUUID();
                var body=action.equals("withdraw")?Map.<String,Object>of("expectedVersion","1","reason","锁等待边界"):
                    Map.<String,Object>of("expectedVersion","1","reason","锁等待边界","level",1,"decision","APPROVE");
                try(var holder=data.getConnection()){
                    holder.setAutoCommit(false);
                    try(var lock=holder.prepareStatement("select id from m2.g2_application where id=? for update")){lock.setObject(1,app.id());lock.executeQuery().close();}
                    Future<ApprovalService.Response> request=executor.submit(()->service.mutate(context,app.id(),key,action,body));
                    try{
                        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);boolean waiting=false;
                        while(System.nanoTime()<until){
                            waiting=Boolean.TRUE.equals(ApprovalPersistenceIT.jdbc.queryForObject("select exists(select 1 from pg_stat_activity where usename='app_m2' and wait_event_type='Lock' and query ilike '%g2_application%for update%')",Boolean.class));
                            if(waiting)break;Thread.sleep(30);
                        }
                        assertTrue(waiting,"The actual service must be blocked on the actual PostgreSQL row lock");
                        clock.update("update m2.g2_clock_fixture set tick=? where singleton",ApprovalStore.time(start));
                    }finally{holder.commit();}
                    var failure=assertThrows(ExecutionException.class,()->request.get(10,TimeUnit.SECONDS)).getCause();
                    assertInstanceOf(ApprovalFailure.class,failure);assertEquals(action.equals("withdraw")?"STATE_CONFLICT":"DEADLINE_PASSED",((ApprovalFailure)failure).code());
                }
                assertEquals(ApprovalApplication.Status.PENDING_L1,store.find(app.id()).orElseThrow().status());
                assertTrue(store.intent(context.principal().userId(),"POST","/api/m2/applications/"+app.id()+"/"+action,key).isEmpty());
                assertEquals(0,activeRequests.get());
            }
        }finally{
            clock.update("update m2.g2_clock_fixture set tick=pg_catalog.clock_timestamp(),running_from=pg_catalog.clock_timestamp() where singleton");configure(baseStore);
        }
    }
    @Test void deadlineAndEndJobsPersistOriginalCommandsAndConvergeToExpiredAndFinished(){
        Instant now=store.now(),start=now.plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);
        var expired=ApprovalApplication.create(UUID.randomUUID(),owner,room,"G2-QA","合成教室",start,start.plusSeconds(3600),"截止任务历史夹具",1,new ApprovalApplication.Contact("合成联系人","qa@example.invalid"),"1",14,10,now.minusSeconds(25*3600));
        Instant past=now.minusSeconds(7200).truncatedTo(ChronoUnit.HOURS),created=past.minusSeconds(7200);UUID acquire=UUID.randomUUID(),claim=UUID.randomUUID();
        var finished=ApprovalApplication.create(UUID.randomUUID(),owner,room,"G2-QA","合成教室",past,past.plusSeconds(3600),"结束任务历史夹具",1,new ApprovalApplication.Contact("合成联系人","qa@example.invalid"),"1",14,10,created)
            .decide(level1,1,"APPROVE","历史一级",null,created.plusSeconds(10)).decide(level2,2,"APPROVE","历史二级",acquire,created.plusSeconds(20))
            .confirm(acquire,2,new ApprovalApplication.ClaimCheck(ApprovalApplication.ClaimState.ACTIVE,claim,created.plusSeconds(30),created.plusSeconds(30),created.plusSeconds(31),true,null,"2"),ApprovalApplication.Status.APPROVED,"历史有效批准",created.plusSeconds(31));
        store.atomic(()->{store.insert(expired);store.insert(finished);return null;});
        worker.deadlines();
        var exp=store.find(expired.id()).orElseThrow();assertEquals(ApprovalApplication.Phase.VERIFYING,exp.processingPhase());assertEquals("EXPIRE",work.find(exp.currentOperationId()).orElseThrow().kind());
        var end=store.find(finished.id()).orElseThrow();assertEquals(ApprovalApplication.Status.FINISHING,end.status());assertEquals("RELEASE",work.find(end.currentOperationId()).orElseThrow().kind());
        worker.run(exp.currentOperationId());worker.run(end.currentOperationId());
        assertEquals(ApprovalApplication.Status.EXPIRED,store.find(exp.id()).orElseThrow().status());assertEquals(ApprovalApplication.Status.FINISHED,store.find(end.id()).orElseThrow().status());
        assertEquals(0,activeRequests.get());
    }
    @Test void unknownInboxIsDurableVisibleRecoverableAndCannotBeRetargeted(){
        UUID application=UUID.randomUUID(),event=UUID.randomUUID(),claim=UUID.randomUUID(),trace=UUID.randomUUID();String at=time(store.now());var source=map("type","WHOLE","id",application);
        var audit=map("id",event,"producer","G4","source",source,"roomId",room,"scopeKind","ROOM","actorId",null,"actorKind","SYSTEM","action","G4-I04","before",List.of(),"after",List.of(),"reason",null,"result","SUCCESS","errorCode",null,"effectiveAt",at,"processedAt",at,"traceId",trace,"operationId",null);
        var body=map("eventId",event,"eventType","ClaimInvalidated","schemaVersion",1,"producer","G4","aggregate",source,"aggregateVersion","1","roomId",room,"occurredAt",at,"actorId",null,"actorKind","SYSTEM","traceId",trace,"operationId",null,"audit",audit,"payload",map("applicationId",application,"claimId",claim,"maintenanceSource",map("type","REPAIR","id",UUID.randomUUID()),"effectiveAt",at,"reason","合成失效事实","ledgerVersion","1","sourceVersion","1"));
        var inbox=new ApprovalInbox(store,ApprovalPersistenceIT.jdbc,json,events,service);
        byte[] bytes=json.json(body).getBytes(StandardCharsets.UTF_8);assertEquals(false,inbox.accept(bytes).get("duplicate"));assertEquals(true,inbox.accept(bytes).get("duplicate"));
        var ops=new ApprovalOperations(store,work,access,ApprovalPersistenceIT.jdbc,json,null,null,null,new ApprovalOutboxProjection(ApprovalPersistenceIT.jdbc,json));
        var pending=ops.get(actor(level2),event);assertEquals("RETRY_WAIT",pending.status());assertEquals("OTHER",pending.category());assertEquals(List.of("operation:recover"),pending.allowedActions());
        assertEquals("NOT_FOUND",pending.error().code());assertNotNull(pending.nextRetryAt());
        String original=ApprovalPersistenceIT.jdbc.queryForObject("select envelope::text from m2.g2_inbox where event_id=?",String.class,event);
        var recovered=ops.retry(actor(level2),event,UUID.randomUUID(),Map.of("expectedVersion",pending.version(),"reason","核验并重排原收件"));assertEquals(200,recovered.status());
        assertEquals(original,ApprovalPersistenceIT.jdbc.queryForObject("select envelope::text from m2.g2_inbox where event_id=?",String.class,event));
        assertEquals("PENDING",ops.get(actor(level2),event).status());inbox.pending();assertEquals("RETRY_WAIT",ops.get(actor(level2),event).status());
        assertThrows(org.springframework.dao.DataAccessException.class,()->ApprovalPersistenceIT.jdbc.update("update m2.g2_inbox set application_id=? where event_id=?",UUID.randomUUID(),event));
        assertEquals("NOT_FOUND",assertThrows(ApprovalFailure.class,()->ops.get(actor(owner),event)).code());
    }
    private void resource(HttpExchange exchange)throws java.io.IOException{
        String path=exchange.getRequestURI().getPath();Object data;int status=200;
        if(path.startsWith("/internal/rooms/")){metadataRequests.incrementAndGet();data=map("room",map("id",room,"code","G2-QA","name","合成教室","capacity",10,"enabled",true),"intervalOpen",true,"checkedAt",time(store.now()));}
        else if(path.startsWith("/internal/operations/")){UUID id=UUID.fromString(path.substring(path.lastIndexOf('/')+1));data=adjudications.get(id);if(data==null){status=404;data=Map.of("code","NOT_FOUND");}}
        else if(path.equals("/internal/claims/query")){var input=json.read(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),JsonNode.class);var items=new ArrayList<Object>();for(var id:input.path("sourceIds"))items.add(map("sourceId",id.asString(),"result",facts.get(UUID.fromString(id.asString()))));data=map("items",items,"asOf",time(store.now()));}
        else if(path.startsWith("/internal/claims/M2/")){
            boolean expiry=path.endsWith("/expire-if-not-approved");UUID source=UUID.fromString(path.substring("/internal/claims/M2/".length()).split("/")[0]);var cmd=json.read(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),JsonNode.class);UUID op=UUID.fromString(cmd.path("operationId").asString());boolean active=cmd.path("desiredState").asString("").equals("ACTIVE");
            if(active)activeRequests.incrementAndGet();var existing=facts.get(source);Instant now=store.now();data=map("source",Map.of("type","WHOLE","id",source),"claimId",existing==null?UUID.randomUUID():existing.path("claimId").asString(),"state",active?"ACTIVE":expiry?"EXPIRED":"RELEASED","effectiveAt",time(now),"effectiveApprovedAt",active?time(now):null,"resultVersion",cmd.path("sourceVersion").asString(),"impactCount",0,"reason","合成资源结果","rejection",null);
            var result=json.tree(data);adjudications.put(op,json.tree(Map.of("kind","APPLIED","result",result)));facts.put(source,result);
            if(expiry)data=map("outcome","EXPIRED","result",result);
            if(active&&loseActiveReply.getAndSet(false)){status=503;data=Map.of("code","DEPENDENCY_UNAVAILABLE");}
        }else{status=404;data=Map.of("code","NOT_FOUND");}
        byte[] bytes=json.json(status==200?map("data",data,"traceId",UUID.randomUUID()):data).getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
    }
}
