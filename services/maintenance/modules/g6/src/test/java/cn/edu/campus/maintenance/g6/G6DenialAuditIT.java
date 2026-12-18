package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import static cn.edu.campus.maintenance.g6.NotificationTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class G6DenialAuditIT {
    @Test void failuresSurviveRollbackRespectScopesAndExcludeSensitiveRequestData()throws Exception{
        String url=Objects.requireNonNull(System.getenv("G6_IT_DATABASE_URL"));
        assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g6_notify_it_[a-z0-9_]+"));
        String user=System.getenv("G6_IT_USERNAME"),password=System.getenv("G6_IT_PASSWORD");
        var admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        String schema="g6_denial_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("create schema "+schema);
        var ds=new DriverManagerDataSource(url+"?currentSchema="+schema,user,password);
        var db=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);var tx=new TransactionTemplate(tm);
        try{
            org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            db.execute("create table fixture_business(id int)");
            var audit=new G6DenialAudit(db,tm,JSON);
            var request=NotificationPostgresIT.request();request.setRequestURI("/api/m3/admin/notifications");request.setMethod("GET");
            request.addHeader("Cookie","PJ_SESSION=private-session-never-audit");
            request.setContent("private-body-never-audit".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            tx.executeWithoutResult(t->{db.update("insert into fixture_business values (1)");audit.denied("G6",request,(CampusPrincipal)request.getAttribute("campus.principal"));t.setRollbackOnly();});
            assertEquals(0,db.queryForObject("select count(*) from fixture_business",Integer.class));
            audit.denied("G6",request,(CampusPrincipal)request.getAttribute("campus.principal"));
            assertEquals(1,db.queryForObject("select count(*) from g6_audit_event",Integer.class));
            var first=JSON.readTree(db.queryForObject("select audit::text from g6_audit_event",String.class));
            assertEquals("SYSTEM",first.get("scopeKind").asString());assertEquals("FAILURE",first.get("result").asString());
            assertFalse(first.toString().contains("private-"));assertEquals("G6-P02",first.get("action").asString());
            var external=new ServiceCalls(new MockEnvironment(),JSON){
                @Override Config config(){return new Config(1,0,10);}
                @Override tools.jackson.databind.JsonNode fetch(String path,Object body,String session){
                    var data=JSON.valueToTree(body);var result=JSON.createObjectNode();var now=java.time.Instant.now();
                    result.put("actorId",USER).put("accountVersion","1").put("permissionVersion","1")
                        .put("checkedAt",now.toString()).put("validUntil",now.plusSeconds(5).toString());
                    var items=result.putArray("items");for(var q:data.path("checks"))items.add(((tools.jackson.databind.node.ObjectNode)q).deepCopy().put("allowed",false));
                    return result;
                }
            };
            new EventIntake(db,tx,external).accept("G1",NOTICE);
            UUID notification=UUID.randomUUID();
            db.update("insert into g6_notification(id,event_id,recipient_id,masked_email) values (?,?,?,?)",notification,UUID.fromString(EVENT),UUID.fromString(USER),"u***@example.edu");
            var mvc=MockMvcBuilders.standaloneSetup(new NotificationController(db,tx,external)).setControllerAdvice(new EventErrors(audit)).build();
            var context=NotificationPostgresIT.request();
            var response=mvc.perform(get("/api/m3/admin/notifications/"+notification+"/attempts")
                .cookie(context.getCookies()).requestAttr("campus.principal",context.getAttribute("campus.principal"))).andReturn().getResponse();
            assertEquals(404,response.getStatus());
            var denied=JSON.readTree(db.queryForObject("select audit::text from g6_audit_event where audit->>'action'='G6-P03'",String.class));
            assertEquals("FAILURE",denied.get("result").asString());assertEquals(ROOM,denied.get("roomId").asString());
            assertEquals(notification.toString(),denied.path("source").path("id").asString());
            assertEquals(0,db.queryForObject("select attempt_count from g6_notification where id=?",Integer.class,notification));
        }finally{admin.execute("drop schema "+schema+" cascade");}
    }
}
