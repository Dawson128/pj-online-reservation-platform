package cn.edu.campus.security;

import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/** Explicit coarse action gate. Controllers still enforce current object scope/ownership. */
public record ApiAccessRule(String module, String method, String path, List<String> actions, boolean sessionOnly) {
    public ApiAccessRule(String module,String method,String path,List<String> actions){
        this(module,method,path,actions,false);
    }

    /** Explicit opt-in. The controller must enforce object scope when applicable. */
    public static ApiAccessRule sessionOnly(String module,String method,String path){
        return new ApiAccessRule(module,method,path,List.of(),true);
    }
    /** Existing single-action module registrations remain source-compatible. */
    public ApiAccessRule(String module, String method, String path, String action) {
        this(module, method, path, java.util.Collections.singletonList(action));
    }

    public ApiAccessRule {
        String prefix=switch(module) { case "G1","G4" -> "/api/m1/"; case "G3","G6" -> "/api/m3/"; default -> throw new IllegalArgumentException("Unsupported consumer module"); };
        if(path==null||!path.startsWith(prefix)||path.contains("..")||path.contains("\\")||path.contains("%"))throw new IllegalArgumentException("Invalid API access rule");
        if(!java.util.Set.of("GET","HEAD","POST","PUT","PATCH","DELETE").contains(method))throw new IllegalArgumentException("Unsupported API method");
        if(actions==null||actions.isEmpty()!=sessionOnly||actions.stream().anyMatch(action->action==null||action.isBlank()))throw new IllegalArgumentException("At least one nonblank action is required");
        if(sessionOnly&&!("G1".equals(module)&&"GET".equals(method)&&"/api/m1/operations/{id}".equals(path))&&!("G6".equals(module)&&"GET".equals(method)&&"/api/m3/notifications".equals(path))&&!("G1".equals(module)&&"GET".equals(method)&&java.util.Set.of(
                "/api/m1/reservation-rules","/api/m1/rooms/{id}/display-code").contains(path)))
            throw new IllegalArgumentException("Unsupported session-only path");
        actions=List.copyOf(new LinkedHashSet<>(actions));
    }

    /** OR gate only: every business handler must still authorize the actual object. */
    public static ApiAccessRule anyOf(String module, String method, String path, String... actions) {
        if(actions==null)throw new IllegalArgumentException("Actions are required");
        return new ApiAccessRule(module,method,path,Arrays.asList(actions));
    }

    /** Legacy accessor must never silently reduce an OR gate to its first action. */
    @Deprecated
    public String action() {
        if(actions.size()!=1)throw new IllegalStateException("Use actions() for a multi-action rule");
        return actions.getFirst();
    }
    public RequestMatcher matcher() { return PathPatternRequestMatcher.pathPattern(HttpMethod.valueOf(method),path); }
}
