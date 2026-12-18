package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.*;

@Component @Profile("!shell")
class ServiceCalls {
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Environment env;
    final ObjectMapper json;

    ServiceCalls(Environment env,ObjectMapper json){this.env=env;this.json=json;}

    CampusPrincipal refresh(String session){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("HTTP inside transaction");
        try{
            var client=new G5IntrospectionClient(URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082")),
                    env.getProperty("G5_AUTH_ALLOW_HTTP",Boolean.class,false),group->env.getProperty("G5_SERVICE_"+group+"_TOKEN"));
            return client.authenticate("G6",session,"GET",null);
        }catch(AuthFailure e){throw new G6Error(e.status(),e.code(),e.getMessage());}
        catch(RuntimeException e){throw G6Error.unavailable();}
    }

    JsonNode fetch(String path,Object body,String session){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("HTTP inside transaction");
        try {
            boolean g1=path.startsWith("/internal/reservations/");
            var base=URI.create(env.getProperty(g1?"G1_BASE_URL":"G5_AUTH_BASE_URL",g1?"http://127.0.0.1:8081":"http://127.0.0.1:8082"));
            String token=env.getProperty(g1?"G1_SERVICE_G6_TOKEN":"G5_SERVICE_G6_TOKEN","");
            if(token.length()<32||token.isBlank()||base.getHost()==null||base.getUserInfo()!=null||
                    !("https".equals(base.getScheme())||"http".equals(base.getScheme())&&
                    (Set.of("localhost","127.0.0.1").contains(base.getHost())||
                    env.getProperty(g1?"G1_ALLOW_HTTP":"G5_AUTH_ALLOW_HTTP",Boolean.class,false))))throw G6Error.unavailable();
            var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5))
                    .header("Authorization","Bearer "+token).header("Accept","application/json");
            if(body!=null)request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            if(session!=null)request.header("X-Actor-Session",session);
            var response=http.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()==401&&session!=null)throw new G6Error(401,"UNAUTHENTICATED","登录已失效");
            if(response.statusCode()==409&&"/internal/authorization/check".equals(path))throw new ScopeChecks.VersionChanged();
            if(response.statusCode()==404)throw G6Error.missing();
            if(response.statusCode()==400)throw G6Error.invalid();
            if(response.statusCode()==403)throw G6Error.forbidden();
            if(response.statusCode()!=200)throw G6Error.unavailable();
            var data=json.readTree(response.body()).path("data");
            if(!data.isObject())throw G6Error.unavailable();
            return data;
        }catch(InterruptedException ex){Thread.currentThread().interrupt();throw G6Error.unavailable();}
        catch(G6Error ex){throw ex;}
        catch(Exception ex){throw G6Error.unavailable();}
    }

    record Config(long version,int retries,int scanSeconds){}
    Config config(){
        try {
            var data=fetch("/internal/config",null,null);
            long version=Long.parseLong(data.path("version").asString());
            var values=data.path("values");
            int retries=values.path("notificationRetryLimit").asInt(-1);
            int scan=values.path("scanIntervalSeconds").asInt(-1);
            if(version<1||retries<0||retries>5||scan<1||scan>30||!values.path("notificationRetryLimit").isInt())
                throw G6Error.unavailable();
            return new Config(version,retries,scan);
        }catch(RuntimeException ex){throw G6Error.unavailable();}
    }

    record Resolution(Map<UUID,String> recipients,String excluded){}
    Resolution resolve(JsonNode event){
        var data=fetch("/internal/notification-recipients/query",Map.of("purpose","NOTIFICATION_ROUTING","event",event),null);
        var recipients=new LinkedHashMap<UUID,String>();
        if(!data.path("recipients").isArray()||data.path("recipients").size()>1000||!data.path("excluded").isArray())
            throw G6Error.unavailable();
        for(var item:data.path("recipients")){
            var id=UUID.fromString(item.path("userId").asString());
            if("G1".equals(event.path("producer").asString())&&!id.toString().equals(event.path("payload").path("ownerId").asString()))
                throw G6Error.unavailable();
            recipients.put(id,mask(item.path("email").asString()));
        }
        if(!(recipients.isEmpty()?"NO_ELIGIBLE_RECIPIENTS":"RESOLVED").equals(data.path("outcome").asString()))
            throw G6Error.unavailable();
        return new Resolution(recipients,data.get("excluded").toString());
    }

    static String mask(String email){
        if(!email.matches("[^\\s@<>,;]+@[^\\s@<>,;]+\\.[^\\s@<>,;]+")||email.length()>254)throw G6Error.unavailable();
        return email.substring(0,1)+"***"+email.substring(email.indexOf('@'));
    }

    record Check(String email,String checkedAt,String reminderAt,long accountVersion,long permissionVersion){}
    Check check(JsonNode event,UUID user){
        var data=fetch("/internal/notification-recipients/validate",Map.of("event",event,"recipientId",user),null);
        if(!data.path("eligible").isBoolean())throw G6Error.unavailable();
        if(!data.get("eligible").asBoolean())return null;
        var recipient=data.path("recipient");
        if(!user.toString().equals(recipient.path("userId").asString()))throw G6Error.unavailable();
        String email=recipient.path("email").asString();
        mask(email);
        String type=event.get("eventType").asString(),reminder=null;
        if(type.startsWith("ReservationReminder")){
            var result=fetch("/internal/reservations/"+event.get("aggregate").get("id").asString()+
                    "/notification-eligibility?eventId="+event.get("eventId").asString()+"&eventType="+type,null,null);
            if(!result.path("allowed").isBoolean())throw G6Error.unavailable();
            if(!result.get("allowed").asBoolean())return null;
            if(!"RESERVED".equals(result.path("currentStatus").asString()))throw G6Error.unavailable();
            reminder=result.get("asOf").asString();
        }
        return new Check(email,data.get("checkedAt").asString(),reminder,
                Long.parseLong(recipient.get("accountVersion").asString()),Long.parseLong(recipient.get("permissionVersion").asString()));
    }
}
