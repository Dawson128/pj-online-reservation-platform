package cn.edu.campus.maintenance.g6;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class NotificationTest {
    static final String EVENT="00000000-0000-4000-8000-000000000001";
    static final String USER="00000000-0000-4000-8000-000000000002";
    static final String ROOM="00000000-0000-4000-8000-000000000003";
    static final String RES="00000000-0000-4000-8000-000000000004";
    static final String TIME="2026-10-24T09:10:00.000+08:00";
    static final String NOTICE="""
            {"eventId":"%1$s","eventType":"ReservationReminderLate","schemaVersion":1,"producer":"G1",
             "aggregate":{"type":"PERSONAL","id":"%4$s"},"aggregateVersion":"2","roomId":"%3$s",
             "occurredAt":"%5$s","actorId":null,"actorKind":"SYSTEM","traceId":"%1$s","operationId":null,
             "audit":{"id":"%1$s","producer":"G1","source":{"type":"PERSONAL","id":"%4$s"},
             "roomId":"%3$s","scopeKind":"ROOM","actorId":null,"actorKind":"SYSTEM","action":"ReservationReminderLate",
             "before":[],"after":[],"reason":null,"result":"SUCCESS","errorCode":null,"effectiveAt":"%5$s",
             "processedAt":"%5$s","traceId":"%1$s","operationId":null},
             "payload":{"reservationId":"%4$s","ownerId":"%2$s","roomName":"图书馆","seatCode":"A01",
             "start":"2026-10-24T09:00:00.000+08:00","end":"2026-10-24T10:00:00.000+08:00","deadline":"2026-10-24T09:15:00.000+08:00"}}
            """.formatted(EVENT,USER,ROOM,RES,TIME);
    static final JsonMapper JSON=new JsonMapper();

    @Test void G6_I01_rejectsMismatchedSenderEnvelopeIdentityAndExtraFields() throws Exception {
        var intake=new EventIntake(null,null,null);
        assertEquals(EVENT,intake.validate("G1",NOTICE).get("eventId").asText());
        assertThrows(G6Error.class,()->intake.validate("G2",NOTICE));
        for(String invalid:List.of(NOTICE.replaceFirst(RES,USER),NOTICE.replaceFirst(EVENT,USER),
                NOTICE.replaceFirst("SYSTEM","USER"),NOTICE.replace("ROOM","SYSTEM"),
                NOTICE.replace("\"A01\"","\"A01\",\"email\":\"leak@example.edu\""),
                NOTICE.replace("\"schemaVersion\":1","\"schemaVersion\":2"),
                NOTICE.replace("\"seatCode\"","\"seatCode\":\"B01\",\"seatCode\""))){
            assertEquals(400,assertThrows(G6Error.class,()->intake.validate("G1",invalid)).status);
        }
    }

    @Test void G6_E02_acceptsEmptyAuditPayloadOnlyFromOwner() throws Exception {
        var intake=new EventIntake(null,null,null);
        String audit=NOTICE.substring(0,NOTICE.indexOf("\"payload\"")).replace("ReservationReminderLate","AuditRecorded")+"\"payload\":{}}";
        assertEquals("AuditRecorded",intake.validate("G1",audit).path("eventType").asText());
        assertThrows(G6Error.class,()->intake.validate("G1",audit.replace("PERSONAL","ACCOUNT")));
        assertThrows(G6Error.class,()->intake.validate("G1",NOTICE.replace("ReservationReminderLate","AuditRecorded")));
    }

    @Test void ledgerAuditIsAcceptedOnlyForG4LedgerActions()throws Exception{
        var intake=new EventIntake(null,null,null);
        var original=JSON.readTree(NOTICE);
        var event=(tools.jackson.databind.node.ObjectNode)original;
        event.put("eventType","AuditRecorded").put("producer","G4");
        ((tools.jackson.databind.node.ObjectNode)event.get("aggregate")).put("type","WHOLE");
        var audit=(tools.jackson.databind.node.ObjectNode)event.get("audit");
        audit.put("producer","G4").put("action","G4-I04");
        ((tools.jackson.databind.node.ObjectNode)audit.get("source")).put("type","WHOLE");
        audit.putArray("after").addObject().put("name","claim.state").put("value","ACTIVE");
        event.putObject("payload");
        assertEquals("G4",intake.validate("G4",JSON.writeValueAsString(event)).path("producer").asText());
        audit.put("action","G2-P05");
        assertThrows(G6Error.class,()->intake.validate("G4",JSON.writeValueAsString(event)));
    }

    @Test void G6_SEND_failureAndUnknownUseConfiguredBatchBudget(){
        int[] minutes={1,5,15,60,60};
        for(int limit=0;limit<=5;limit++){
            for(int attempt=1;attempt<=limit;attempt++){
                var failure=NotificationWorker.outcome("FAILED",attempt,limit);
                assertEquals("QUEUED",failure.state());assertEquals(minutes[attempt-1],failure.minutes());
                assertEquals("UNKNOWN",NotificationWorker.outcome("UNKNOWN",attempt,limit).state());
            }
            var exhausted=NotificationWorker.outcome("UNKNOWN",limit+1,limit);
            assertEquals("FAILED",exhausted.state());assertNull(exhausted.minutes());assertTrue(exhausted.error().contains("可能重复"));
            assertEquals("FAILED",NotificationWorker.outcome("FAILED",limit+1,limit).state());
            assertEquals("SENT",NotificationWorker.outcome("ACCEPTED",limit+1,limit).state());
        }
    }

    @Test void G6_SEND_requiresCurrentG5AndG1Decisions()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var seen=new LinkedBlockingQueue<String>();
        server.createContext("/",exchange->{
            String path=exchange.getRequestURI().toString();
            seen.add(path);
            boolean g1=path.startsWith("/internal/reservations/");
            byte[] response=(g1?"{\"data\":{\"allowed\":false}}":
                    "{\"data\":{\"eligible\":true,\"recipient\":{\"email\":\"u@example.edu\",\"userId\":\""+USER+"\"}}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);exchange.close();
        });
        server.start();
        try {
            String base="http://127.0.0.1:"+server.getAddress().getPort();
            var env=new MockEnvironment().withProperty("G1_BASE_URL",base).withProperty("G5_AUTH_BASE_URL",base)
                    .withProperty("G1_SERVICE_G6_TOKEN","r".repeat(32)).withProperty("G5_SERVICE_G6_TOKEN","s".repeat(32));
            assertNull(new ServiceCalls(env,JSON).check(JSON.readTree(NOTICE),UUID.fromString(USER)));
            assertEquals("/internal/notification-recipients/validate",seen.remove());
            assertEquals("/internal/reservations/"+RES+"/notification-eligibility?eventId="+EVENT+"&eventType=ReservationReminderLate",seen.remove());
        }finally{server.stop(0);}
    }

    @Test void G6_SMTP_realTransportStableIdAndReminderContent()throws Exception{
        try(var server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
            var pool=Executors.newVirtualThreadPerTaskExecutor()){
            server.setSoTimeout(5000);
            var received=pool.submit(()->{
                try(var socket=server.accept()){
                    socket.setSoTimeout(5000);
                    var writer=new PrintWriter(socket.getOutputStream(),true,StandardCharsets.US_ASCII);
                    var reader=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
                    writer.print("220 localhost ready\r\n");writer.flush();
                    var data=new StringBuilder();
                    for(String line;(line=reader.readLine())!=null;){
                        if(line.equals("QUIT"))break;
                        if(line.equals("DATA")){
                            writer.print("354 start mail\r\n");writer.flush();
                            while(!(line=reader.readLine()).equals("."))data.append(line).append("\r\n");
                        }
                        writer.print("250 OK\r\n");writer.flush();
                    }
                    return data.toString();
                }
            });
            var mail=new MailDelivery(new MockEnvironment().withProperty("SMTP_PORT",""+server.getLocalPort()));
            assertEquals("ACCEPTED",mail.send(JSON.readTree(NOTICE),UUID.fromString(EVENT),"u@example.edu"));
            String raw=received.get(6,TimeUnit.SECONDS);
            assertTrue(raw.contains("Message-ID: <"+EVENT+"@campus.example>"));
            assertTrue(raw.contains("X-Event-ID: "+EVENT));
            var message=new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new Properties()),
                    new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)));
            String body=message.getContent().toString();
            for(String term:List.of("图书馆","A01","09:00:00","10:00:00","09:15:00","5 分钟",EVENT,RES+"/checkin"))
                assertTrue(body.contains(term));
        }
    }
}
