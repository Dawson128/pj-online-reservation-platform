package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g4.api.WholeClaimInput;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;

@Component @Profile("!shell") @ConditionalOnProperty(name="G2_ENABLED",havingValue="true")
public class WholeEligibility {
    public record Facts(boolean eligible,String roomVersion,Instant checkedAt,Instant validUntil){}
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI endpoint;private final String token;private final ObjectMapper json;private final ResourceQueryRepository rooms;
    public WholeEligibility(Environment env,ObjectMapper json,ResourceQueryRepository rooms){
        this.json=json;this.rooms=rooms;var base=URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082"));
        if(base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||base.getHost()==null||!(base.getPath().isEmpty()||base.getPath().equals("/"))
            ||!(base.getScheme().equals("https")||base.getScheme().equals("http")&&(Set.of("127.0.0.1","localhost","[::1]").contains(base.getHost())||env.getProperty("G5_AUTH_ALLOW_HTTP",Boolean.class,false))))throw new IllegalStateException("Invalid G5 service endpoint");
        endpoint=base.resolve("/internal/authorization/eligibility");token=env.getRequiredProperty("G5_SERVICE_G4_TOKEN");if(token.length()<32||token.length()>256)throw new IllegalStateException("Invalid G4 credential");
    }
    public Facts current(UUID source,WholeClaimInput input){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Final eligibility must precede room locks");
        var room=rooms.findRoom(input.roomId()).orElseThrow(()->new ReservationException(404,"NOT_FOUND"));
        var body=Map.of("subjectId",input.application().applicantId(),"roomId",input.roomId(),"action","room:apply","source",Map.of("type","WHOLE","id",source),"operationId",input.operationId(),"purpose","FINAL_APPROVAL");
        try{
            var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()){
                byte[] bytes=stream.readNBytes(131073);if(bytes.length>131072)throw unavailable();var envelope=json.readTree(bytes);Instant now=Instant.now();
                if(response.statusCode()==404&&"NOT_FOUND".equals(envelope.path("code").asString("")))return new Facts(false,Long.toString(room.version()),now,now.plusSeconds(5));
                if(response.statusCode()!=200)throw unavailable();var data=envelope.path("data");
                if(!input.application().applicantId().toString().equals(data.path("subjectId").asString(""))||!data.path("eligible").isBoolean())throw unavailable();
                Instant checked=OffsetDateTime.parse(data.path("checkedAt").asString("")).toInstant(),until=OffsetDateTime.parse(data.path("validUntil").asString("")).toInstant();
                if(!checked.isBefore(until)||until.isAfter(checked.plusSeconds(5))||checked.isAfter(now.plusSeconds(1))||!now.isBefore(until))throw unavailable();
                String version=data.path("roomVersion").asString("");if(!version.matches("[1-9][0-9]{0,18}"))throw unavailable();return new Facts(data.path("eligible").asBoolean(),version,checked,until);
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw unavailable();}catch(java.io.IOException|IllegalArgumentException failure){throw unavailable();}
    }
    private static ReservationException unavailable(){return new ReservationException(503,"DEPENDENCY_UNAVAILABLE");}
}
