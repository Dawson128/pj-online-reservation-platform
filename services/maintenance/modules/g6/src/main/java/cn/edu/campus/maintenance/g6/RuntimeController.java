package cn.edu.campus.maintenance.g6;

import cn.edu.campus.security.*;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static cn.edu.campus.maintenance.g6.G6Error.*;

@Configuration(proxyBeanMethods=false) @Profile("!shell")
class RuntimeRules {
    @Bean ApiAccessRule g6Runtime(){
        return new ApiAccessRule("G6","GET","/api/m3/admin/runtime","runtime:read");
    }
}

@RestController @Profile("!shell")
class RuntimeController {
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ServiceCalls calls;
    private final Environment env;
    private final JdbcTemplate db;

    RuntimeController(ServiceCalls calls,Environment env,JdbcTemplate db){
        this.calls=calls;
        this.env=env;
        this.db=db;
    }

    private void authorize(HttpServletRequest request){
        var actor=(CampusPrincipal)request.getAttribute("campus.principal");
        if(actor==null)throw forbidden();
        var rooms=new LinkedHashSet<UUID>();
        boolean system=false;
        for(var grant:actor.grants()){
            if(!grant.action().equals("runtime:read"))continue;
            var scope=grant.scope();
            if("SYSTEM".equals(scope.get("kind")))system=true;
            if("ROOM".equals(scope.get("kind")))rooms.add(UUID.fromString(scope.get("roomId").toString()));
        }
        // A SYSTEM grant is independent of room availability. Check it on its own.
        if(system&&!ScopeChecks.allowed(calls,Instant::now,request,"runtime:read",Collections.singleton(null)).isEmpty())return;
        var ids=new ArrayList<>(rooms);
        for(int start=0;start<ids.size();start+=100){
            var batch=new HashSet<>(ids.subList(start,Math.min(start+100,ids.size())));
            if(!ScopeChecks.allowed(calls,Instant::now,request,"runtime:read",batch).isEmpty())return;
        }
        throw forbidden();
    }

    record Component(String name,boolean available,String commit,String tag,String imageDigest,
                     String startedAt,List<String> migrationVersions,Object error){}

    private Component component(String name,UUID trace,Supplier<Component> read){
        try{return read.get();}
        catch(RuntimeException ex){
            return new Component(name,false,null,null,null,null,null,
                    G6Error.body("DEPENDENCY_UNAVAILABLE","无法核验该组件的运行版本或依赖状态",trace,null));
        }
    }

    @GetMapping("/api/m3/admin/runtime")
    Object runtime(HttpServletRequest request){
        check(request.getParameterMap().isEmpty());
        authorize(request);
        UUID trace=AuthErrors.trace(request);
        // No credentials or session are forwarded from the browser to the deployment probes.
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var web=CompletableFuture.supplyAsync(()->component("web",trace,this::web),executor);
            var m1=CompletableFuture.supplyAsync(()->component("reservation",trace,
                    ()->ready("reservation","G1","G6_RESERVATION_READY_TOKEN","AUTH")),executor);
            var m2=CompletableFuture.supplyAsync(()->component("approval",trace,
                    ()->ready("approval","G5_AUTH","G6_APPROVAL_READY_TOKEN","RESOURCE")),executor);
            var local=CompletableFuture.supplyAsync(()->component("maintenance",trace,this::local),executor);
            var reservation=m1.join();
            var approval=m2.join();
            var maintenance=component("maintenance",trace,()->{
                if(!reservation.available()||!approval.available())throw unavailable();
                return local.join();
            });
            return Map.of("traceId",trace,"data",Map.of("asOf",TIME.format(Instant.now()),
                    "components",List.of(web.join(),reservation,approval,maintenance)));
        }
    }

    private JsonNode fetch(URI url,String token,String prefix){
        if(url.getHost()==null||url.getUserInfo()!=null||url.getFragment()!=null||url.getQuery()!=null||
                !("https".equals(url.getScheme())||"http".equals(url.getScheme())&&
                (Set.of("localhost","127.0.0.1").contains(url.getHost())||
                        env.getProperty(prefix+"_ALLOW_HTTP",Boolean.class,false))))throw unavailable();
        var request=HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(5)).header("Accept","application/json")
                .header("Cache-Control","no-cache");
        if(token!=null)request.header("Authorization","Bearer "+token);
        try{
            var response=http.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()!=200||response.body().length>131072)throw unavailable();
            return calls.json.readTree(response.body());
        }catch(InterruptedException ex){Thread.currentThread().interrupt();throw unavailable();}
        catch(Exception ex){throw unavailable();}
    }

    private Component web(){
        var manifest=fetch(URI.create(env.getRequiredProperty("WEB_MANIFEST_URL")),null,"WEB_MANIFEST");
        return project("web",manifest);
    }

    private Component ready(String name,String prefix,String tokenKey,String dependency){
        String token=env.getRequiredProperty(tokenKey);
        if(token.length()<32||token.length()>256||token.isBlank())throw unavailable();
        URI base=URI.create(env.getRequiredProperty(prefix+"_BASE_URL"));
        var data=fetch(base.resolve("/internal/health/ready"),token,prefix).path("data");
        var checks=data.path("checks");
        if(!checks.isArray()||checks.size()>10)throw unavailable();
        var passed=new HashSet<String>();
        for(var item:checks){
            var status=item.path("ready");
            if(!status.isBoolean()||!status.asBoolean()||!passed.add(item.get("name").asString()))throw unavailable();
            Instant.parse(item.get("checkedAt").asString());
        }
        if(!passed.containsAll(Set.of("DATABASE","MIGRATIONS",dependency)))throw unavailable();
        return project(name,data.path("component"));
    }

    private Component project(String name,JsonNode item){
        if(!name.equals(item.path("name").asString())||!item.path("available").isBoolean()||
                !item.path("available").asBoolean()||!item.path("error").isNull())throw unavailable();
        List<String> versions=null;
        if(!item.path("migrationVersions").isNull()){
            if(!item.path("migrationVersions").isArray())throw unavailable();
            versions=new ArrayList<>();
            for(var version:item.path("migrationVersions"))versions.add(version.asString());
        }
        return version(name,item.get("commit").asString(),item.get("tag").asString(),
                item.get("imageDigest").asString(),Instant.parse(item.get("startedAt").asString()),versions);
    }

    private Component local(){
        String commit=env.getRequiredProperty("MAINTENANCE_COMMIT");
        String tag=env.getRequiredProperty("MAINTENANCE_TAG");
        String digest=env.getRequiredProperty("MAINTENANCE_IMAGE_DIGEST");
        db.queryForObject("select exists(select from g6_inbox)",Boolean.class);
        var versions=db.queryForList("""
                select version from flyway_schema_history where success and version is not null
                order by installed_rank limit 501
                """,String.class);
        return version("maintenance",commit,tag,digest,
                Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()),versions);
    }

    // Project only the public DTO. Never pass probe messages, arbitrary JSON, hosts or tokens through.
    private static Component version(String name,String commit,String tag,String digest,Instant started,List<String> versions){
        if(!commit.matches("[a-fA-F0-9]{7,40}")||!tag.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}")||
                !digest.matches("sha256:[0-9a-f]{64}"))throw unavailable();
        if(!"web".equals(name)&&(versions==null||versions.isEmpty()))throw unavailable();
        if(versions!=null&&(versions.size()>500||versions.stream().anyMatch(v->!v.matches("[0-9][0-9._]{0,99}"))))
            throw unavailable();
        return new Component(name,true,commit,tag,digest,TIME.format(started),versions,null);
    }
}
