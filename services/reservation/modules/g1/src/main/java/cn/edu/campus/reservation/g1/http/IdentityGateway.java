package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.ReservationRules;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.*;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.*;
import static cn.edu.campus.reservation.g1.http.ReservationHttp.*;

@Component @Profile("!shell")
class IdentityGateway {
    record Rules(String configVersion,Instant effectiveAt,Instant asOf,ReservationRules rules,int scanIntervalSeconds){}
    record Permit(UUID room,Instant expires){
        void verify(UUID current,Instant now){
            if(!Objects.equals(room,current)||!now.isBefore(expires))throw new Expired();
        }
    }
    static class Expired extends RuntimeException {}
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Environment env;
    private final ObjectMapper json;

    IdentityGateway(Environment env,ObjectMapper json){this.env=env;this.json=json;}

    private JsonNode fetch(String path,String session,Object body){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Remote call inside transaction");
        try {
            var base=URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082"));
            var token=env.getProperty("G5_SERVICE_G1_TOKEN","");
            if(token.length()<32||base.getHost()==null||base.getUserInfo()!=null||
               !("https".equals(base.getScheme())||"http".equals(base.getScheme())&&
               (Set.of("localhost","127.0.0.1").contains(base.getHost())||env.getProperty("G5_AUTH_ALLOW_HTTP",Boolean.class,false))))throw unavailable();
            var b=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization","Bearer "+token).header("Accept","application/json");
            if(body!=null)b.header("X-Actor-Session",session).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            var response=client.send(b.build(),HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()==401&&body!=null)throw new ReservationException(401,"UNAUTHENTICATED");
            if(response.statusCode()==409&&body!=null)throw new Expired();
            if(response.statusCode()!=200)throw unavailable();
            return json.readTree(response.body()).path("data");
        } catch(InterruptedException e){Thread.currentThread().interrupt();throw unavailable();}
        catch(ReservationException|Expired e){throw e;}
        catch(Exception e){throw unavailable();}
    }

    Object scan(CampusPrincipal original,HttpServletRequest request,java.util.function.Function<CampusPrincipal,Object> read){
        try{return read.apply(original);}
        catch(Expired changed){
            var client=new cn.edu.campus.security.G5IntrospectionClient(
                URI.create(env.getProperty("G5_AUTH_BASE_URL","http://127.0.0.1:8082")),
                env.getProperty("G5_AUTH_ALLOW_HTTP",Boolean.class,false),group->env.getProperty("G5_SERVICE_"+group+"_TOKEN"));
            try{
                var fresh=client.authenticate("G1",session(request),"GET",null);
                if(!fresh.userId().equals(original.userId())||fresh.mustChangePassword())throw denied();
                return read.apply(fresh);
            }catch(cn.edu.campus.security.AuthFailure e){throw new ReservationException(e.status(),e.code());}
        }
    }

    Rules rules(){
        var data=fetch("/internal/config",null,null);
        try {
            var values=data.path("values");
            int hours=values.path("reservationMaxHours").asInt(0), days=values.path("reservationAdvanceDays").asInt(0);
            int scan=values.path("scanIntervalSeconds").asInt(0);
            String version=data.path("version").asString();
            if(hours<1||hours>8||days<1||days>7||Long.parseLong(version)<1||scan<1)throw unavailable();
            return new Rules(version,Instant.parse(data.path("effectiveAt").asString()),Instant.now(),new ReservationRules(hours,days,15,15),scan);
        }catch(RuntimeException e){throw unavailable();}
    }

    String session(HttpServletRequest r){
        if(r.getCookies()!=null)for(var c:r.getCookies())if(c.getName().equals("PJ_SESSION"))return c.getValue();
        throw new ReservationException(401,"UNAUTHENTICATED");
    }
    Permit require(CampusPrincipal p,HttpServletRequest r,String action,UUID room,boolean detail){
        var permit=allowed(p,session(r),action,List.of(room)).get(room);
        if(permit==null)throw detail?missing():denied();
        return permit;
    }

    Map<UUID,Permit> allowed(CampusPrincipal p,String session,String action,Collection<UUID> rooms){
        var pending=new HashMap<String,UUID>();
        var checks=new ArrayList<Map<String,Object>>();
        for(UUID room:new LinkedHashSet<>(rooms)){
            var checkId=UUID.randomUUID().toString();
            pending.put(checkId,room);
            checks.add(Map.of("checkId",checkId,"action",action,"target",room==null?Map.of("kind","SYSTEM"):Map.of("kind","ROOM","roomId",room)));
        }
        if(checks.isEmpty())return Map.of();
        if(checks.size()>100)throw unavailable();
        var data=fetch("/internal/authorization/check",session,Map.of("actorUserId",p.userId(),
            "accountVersion",p.accountVersion(),"permissionVersion",p.permissionVersion(),"checks",checks));
        try{
            if(!p.userId().toString().equals(data.path("actorId").asString())||
               !p.accountVersion().equals(data.path("accountVersion").asString())||
               !p.permissionVersion().equals(data.path("permissionVersion").asString()))throw new Expired();
            Instant until=Instant.parse(data.path("validUntil").asString());
            if(!until.isAfter(Instant.now())||until.isAfter(Instant.parse(data.path("checkedAt").asString()).plusSeconds(5)))throw new Expired();
            var result=new HashMap<UUID,Permit>();
            for(var item:data.path("items")){
                String key=item.path("checkId").asString();
                if(!pending.containsKey(key)||!action.equals(item.path("action").asString())||!item.path("allowed").isBoolean())throw unavailable();
                var room=pending.remove(key);
                var target=item.path("target");
                if(room==null?!"SYSTEM".equals(target.path("kind").asString()):
                    (!"ROOM".equals(target.path("kind").asString())||!room.toString().equals(target.path("roomId").asString())))throw unavailable();
                if(item.path("allowed").asBoolean())result.put(room,new Permit(room,until));
            }
            if(!pending.isEmpty())throw unavailable();
            return result;
        }catch(Expired e){throw e;}catch(RuntimeException e){throw unavailable();}
    }
}
