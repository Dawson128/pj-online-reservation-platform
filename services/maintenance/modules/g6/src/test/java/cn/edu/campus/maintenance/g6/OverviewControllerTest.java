package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

import static cn.edu.campus.maintenance.g6.NotificationTest.*;
import static org.junit.jupiter.api.Assertions.*;

class OverviewControllerTest {
    @Test void G6_P08_P11_sessionIsolationAndOwnerLookup() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var seen=new LinkedBlockingQueue<String>();
        server.createContext("/",exchange->{
            var headers=exchange.getRequestHeaders();
            String path=exchange.getRequestURI().toString();
            seen.add(path+" "+headers.getFirst("Cookie")+" "+headers.getFirst("Authorization")+" "+headers.getFirst("X-Actor-Session"));
            String body=path.startsWith("/internal/")?"""
                {"data":{"id":"%s","eventId":"%s","source":{"type":"PERSONAL","id":"%s"},"roomId":"%s","ownerGroup":"G1",
                "destination":"G6","occurredAt":"%s","acceptedAt":null,"attemptCount":1,"nextRetryAt":null,"error":null}}
                """.formatted(EVENT,RES,RES,ROOM,TIME):"""
                {"data":{"asOf":"%s","operations":{"pendingCount":3,"attentionCount":1,"outboxCount":0,
                "oldestOutboxAgeSeconds":null,"oldestPendingAgeSeconds":15,"oldestPendingRef":null},"notifications":null}}
                """.formatted(TIME);
            if(path.contains("ownerGroup=G2"))body=body.replace("\"ownerGroup\":\"G1\"","\"ownerGroup\":\"G2\"").replace("\"type\":\"PERSONAL\"","\"type\":\"WHOLE\"");
            if(path.contains("ownerGroup=G5"))body=body.replace("\"ownerGroup\":\"G1\"","\"ownerGroup\":\"G5\"").replace("\"type\":\"PERSONAL\"","\"type\":\"SYSTEM\"").replace("\"roomId\":\""+ROOM+"\"","\"roomId\":null");
            byte[] bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(path.startsWith("/api/m2")?503:200,bytes.length);
            exchange.getResponseBody().write(bytes);exchange.close();
        });
        server.start();
        try{
            String base="http://127.0.0.1:"+server.getAddress().getPort(),token="t".repeat(32),m2Token="u".repeat(32),session="s".repeat(32);
            var env=new MockEnvironment().withProperty("G1_BASE_URL",base).withProperty("G5_AUTH_BASE_URL",base)
                    .withProperty("G1_SERVICE_G6_TOKEN",token).withProperty("G5_SERVICE_G6_TOKEN",m2Token);
            var controller=new OverviewController(null,new ServiceCalls(env,JSON),env);
            var request=new MockHttpServletRequest();
            request.setCookies(new Cookie("PJ_SESSION",session));
            request.setAttribute("campus.principal",new CampusPrincipal(UUID.fromString(USER),"测试",UUID.fromString(ROOM),"1","1",
                    List.of(new CampusPrincipal.Grant("operation:read",Map.of("kind","SCHOOL"))),false,"2030-01-01T00:00:00Z"));
            request.setParameter("roomId",ROOM);
            var domains=JSON.valueToTree(controller.overview(request)).path("data").path("domains");
            assertEquals(3,domains.size());
            assertEquals(3,domains.get(0).path("metrics").path("operations").path("pendingCount").asInt());
            assertTrue(domains.get(1).path("metrics").isNull());
            assertEquals("DEPENDENCY_UNAVAILABLE",domains.get(1).path("error").path("code").asString());
            for(String module:List.of("m1","m2"))
                assertEquals("/api/"+module+"/admin/metrics?roomId="+ROOM+" PJ_SESSION="+session+" null null",seen.remove());
            assertEquals("/internal/authorization/check null Bearer "+m2Token+" "+session,seen.remove());
            request.removeParameter("roomId");request.setParameter("module","m1");request.setParameter("ownerGroup","G2");
            assertEquals(400,assertThrows(G6Error.class,()->controller.reference(request,EVENT)).status);
            request.setParameter("ownerGroup","G1");
            assertEquals(EVENT,JSON.valueToTree(controller.reference(request,EVENT)).path("data").path("id").asString());
            assertEquals("/internal/outbox-references/"+EVENT+"?ownerGroup=G1&actorUserId="+USER+" null Bearer "+token+" "+session,seen.remove());
            request.setParameter("module","m2");
            for(String owner:List.of("G2","G5")){
                request.setParameter("ownerGroup",owner);
                assertEquals(owner,JSON.valueToTree(controller.reference(request,EVENT)).path("data").path("ownerGroup").asString());
                assertEquals("/internal/outbox-references/"+EVENT+"?ownerGroup="+owner+"&actorUserId="+USER+" null Bearer "+m2Token+" "+session,seen.remove());
            }
        }finally{server.stop(0);}
    }

    @Test void G3_P14d_retryWaitUsesEventTimeAndTieBreaksByKind(){
        Instant now=Instant.parse(TIME),event=now.minusSeconds(7200);
        var totals=new OverviewController.Totals();
        assertNull(totals.values(false,now).get("oldestPendingAgeSeconds"));
        var route=new OverviewController.Item(UUID.fromString(EVENT),null,true,"RETRY_WAIT",now.minusSeconds(90),event,now.minusSeconds(300));
        totals.add(route,false,now);
        var values=totals.values(false,now);
        assertEquals(7200L,values.get("oldestPendingAgeSeconds"));
        assertEquals(0,values.get("routingBlockedCount"));
        assertEquals("/api/m3/operations/"+EVENT,((OverviewController.Pending)values.get("oldestPendingRef")).detailUrl());
        totals.add(new OverviewController.Item(UUID.fromString(RES),null,false,"FAILED",now,event,null),false,now);
        assertEquals(1,totals.values(false,now).get("failedCount"));
        assertEquals("NOTIFICATION",((OverviewController.Pending)totals.values(false,now).get("oldestPendingRef")).kind());
        var ops=new OverviewController.Totals();
        ops.add(route,true,now);
        assertEquals(90L,ops.values(true,now).get("oldestPendingAgeSeconds"));
        assertEquals(1,ops.values(true,now).get("attentionCount"));
    }
}
