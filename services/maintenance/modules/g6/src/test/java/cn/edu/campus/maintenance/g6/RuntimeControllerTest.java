package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.node.ObjectNode;

import static cn.edu.campus.maintenance.g6.NotificationTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeControllerTest {
    static final String SESSION="s".repeat(32),G1="r".repeat(32),G5="a".repeat(32),AUTH="u".repeat(32);
    static final String DIGEST="sha256:"+"d".repeat(64);

    private static MockHttpServletRequest request(String action,String kind){
        var r=new MockHttpServletRequest();
        r.setCookies(new Cookie("PJ_SESSION",SESSION));
        Map<String,Object> scope=kind.equals("ROOM")?Map.of("kind",kind,"roomId",ROOM):Map.of("kind",kind);
        r.setAttribute("campus.principal",new CampusPrincipal(UUID.fromString(USER),"测试",UUID.fromString(ROOM),"1","1",
                List.of(new CampusPrincipal.Grant(action,scope)),false,"2030-01-01T00:00:00Z"));
        return r;
    }

    @Test void G6_P07_requiresAuthorizedScopeAndEmptyQuery(){
        var controller=new RuntimeController(null,new MockEnvironment(),null);
        assertEquals("runtime:read",new RuntimeRules().g6Runtime().actions().getFirst());
        assertEquals(403,assertThrows(G6Error.class,()->controller.runtime(request("system:manage","SYSTEM"))).status);
        assertEquals(403,assertThrows(G6Error.class,()->controller.runtime(request("runtime:read","DEPARTMENT"))).status);
        var r=request("runtime:read","SYSTEM");
        r.addParameter("roomId",ROOM);
        assertEquals(400,assertThrows(G6Error.class,()->controller.runtime(r)).status);
    }

    @Test void G6_P07_checksVersionsScopesAndDoesNotExposeProbeSecrets()throws Exception{
        var db=mock(JdbcTemplate.class);
        when(db.queryForList(anyString(),eq(String.class))).thenReturn(List.of("20261216.085700.6.001"));
        verifyRuntime(db);
    }

    static void verifyRuntime(JdbcTemplate db)throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var leak=new AtomicBoolean();
        var denied=new AtomicBoolean();
        var failed=new AtomicBoolean();
        var requested=new ConcurrentLinkedQueue<String>();
        server.createContext("/",exchange->{
            String path=exchange.getRequestURI().getPath();
            var headers=exchange.getRequestHeaders();
            String auth=headers.getFirst("Authorization");
            var actor=headers.getFirst("X-Actor-Session");
            if(headers.containsKey("Cookie"))leak.set(true);
            int status=200;
            var response=JSON.createObjectNode();
            if(path.equals("/internal/authorization/check")){
                if(!("Bearer "+AUTH).equals(auth)||!SESSION.equals(actor))leak.set(true);
                var checks=JSON.readTree(exchange.getRequestBody()).get("checks");
                var now=Instant.now();
                var data=response.putObject("data");
                data.put("actorId",USER).put("accountVersion","1").put("permissionVersion","1")
                        .put("checkedAt",now.toString()).put("validUntil",now.plusSeconds(5).toString());
                var decisions=data.putArray("items");
                for(var check:checks){
                    requested.add(check.path("target").path("kind").asString());
                    decisions.add(((ObjectNode)check).deepCopy().put("allowed",!denied.get()));
                }
            }else{
                if(actor!=null)leak.set(true);
                var web=path.equals("/manifest.json");
                boolean reservation=("Bearer "+G1).equals(auth);
                if(web?auth!=null:(!reservation&&!("Bearer "+G5).equals(auth))||!path.equals("/internal/health/ready"))
                    leak.set(true);
                String name=web?"web":reservation?"reservation":"approval";
                if(!web&&!reservation&&failed.get())status=503;
                var component=web?response:response.putObject("data").putObject("component");
                component.put("name",name).put("available",true).put("tag","v1.0.1")
                        .put("commit",web?"1234567":reservation?"7654321":"abcdef0")
                        .put("imageDigest",DIGEST).put("startedAt",TIME).putNull("error");
                component.put("internalHost","private.example.invalid");
                if(web)component.putNull("migrationVersions");
                else{
                    component.putArray("migrationVersions").add("1.2");
                    var checks=((ObjectNode)response.get("data")).putArray("checks");
                    for(var key:List.of("DATABASE","MIGRATIONS",reservation?"AUTH":"RESOURCE"))
                        checks.addObject().put("name",key).put("checkedAt",TIME).put("ready",true).put("reason","private.example.invalid");
                }
            }
            var bytes=JSON.writeValueAsBytes(response);
            exchange.sendResponseHeaders(status,bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try{
            String base="http://127.0.0.1:"+server.getAddress().getPort();
            var env=new MockEnvironment().withProperty("G5_AUTH_BASE_URL",base).withProperty("G5_SERVICE_G6_TOKEN",AUTH);
            var controller=new RuntimeController(new ServiceCalls(env,JSON),env,db);
            var system=request("runtime:read","SYSTEM");
            var room=request("runtime:read","ROOM");
            var missing=JSON.valueToTree(controller.runtime(system)).path("data").path("components");
            assertEquals(4,missing.size());
            for(var item:missing){
                assertFalse(item.get("available").asBoolean());
                assertTrue(item.get("commit").isNull());
                assertEquals("DEPENDENCY_UNAVAILABLE",item.path("error").get("code").asString());
            }
            env.withProperty("G1_BASE_URL",base).withProperty("WEB_MANIFEST_URL",base+"/manifest.json")
                    .withProperty("G6_RESERVATION_READY_TOKEN",G1).withProperty("G6_APPROVAL_READY_TOKEN",G5)
                    .withProperty("MAINTENANCE_COMMIT","fedcba0").withProperty("MAINTENANCE_TAG","v1.0.2")
                    .withProperty("MAINTENANCE_IMAGE_DIGEST",DIGEST);
            var versions=JSON.valueToTree(controller.runtime(room)).path("data").path("components");
            assertEquals(List.of("SYSTEM","ROOM"),List.copyOf(requested));
            assertEquals("1234567",versions.get(0).get("commit").asString());
            assertEquals("7654321",versions.get(1).get("commit").asString());
            assertEquals("abcdef0",versions.get(2).get("commit").asString());
            assertEquals("fedcba0",versions.get(3).get("commit").asString());
            assertFalse(versions.toString().contains("private.example.invalid"));
            failed.set(true);
            var partial=JSON.valueToTree(controller.runtime(system)).path("data").path("components");
            assertTrue(partial.get(0).get("available").asBoolean());
            assertTrue(partial.get(1).get("available").asBoolean());
            assertFalse(partial.get(2).get("available").asBoolean());
            assertTrue(partial.get(2).get("commit").isNull());
            assertFalse(leak.get());
            denied.set(true);
            assertEquals(403,assertThrows(G6Error.class,()->controller.runtime(room)).status);
        }finally{server.stop(0);}
    }
}
