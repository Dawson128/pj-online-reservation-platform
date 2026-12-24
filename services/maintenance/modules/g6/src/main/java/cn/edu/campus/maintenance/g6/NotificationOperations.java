package cn.edu.campus.maintenance.g6;

import cn.edu.campus.maintenance.g6.api.*;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.*;

/** G6 owner ports used by the m3 aggregator. HTTP stays on the aggregator. */
@Component @Profile("!shell")
class NotificationOperations implements OperationReadPort, OperationRecoveryPort {
    private final NotificationController routes;
    private final OverviewController overview;
    NotificationOperations(NotificationController routes, OverviewController overview) {
        this.routes=routes; this.overview=overview;
    }
    @Override public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
        return call(()->data(routes.routes(request(query))));
    }
    @Override public java.util.function.Function<Map<String,String>,Map<String,Object>> prepareList(CampusPrincipal principal,Map<String,String> query) {
        var original=request(query);
        var prepared=callPrepared(()->routes.prepareRoutes(original));
        return filters->call(()->data(routes.routes(new QueryRequest(original,filters,prepared))));
    }
    private static NotificationController.PreparedRoutes callPrepared(java.util.function.Supplier<NotificationController.PreparedRoutes> action) {
        try { return action.get(); }
        catch(G6Error failure) { throw new PortFailure(failure.status,failure.code,failure.getMessage()); }
    }
    @Override public Map<String,Object> get(CampusPrincipal principal, UUID id) {
        return call(()->data(routes.operation(request(Map.of()), id.toString())));
    }
    @Override public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) {
        var query=roomId==null?Map.<String,String>of():Map.of("roomId", roomId.toString());
        return call(()->{
            var metrics=overview.snapshot(request(query));
            var data=new LinkedHashMap<String,Object>();
            data.put("asOf", metrics.asOf()); data.put("operations", metrics.operations()); data.put("notifications", metrics.notifications());
            return data;
        });
    }
    @Override public Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key) {
        return call(()->data(routes.retryRoute(request(Map.of()), id.toString(), overviewJson(body))));
    }
    private static Map<String,Object> call(java.util.function.Supplier<Map<String,Object>> action) {
        try { return action.get(); }
        catch (G6Error failure) { throw new PortFailure(failure.status, failure.code, failure.getMessage()); }
    }
    private static HttpServletRequest request(Map<String,String> query) {
        var attributes=(ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if(attributes==null) throw new PortFailure(503, "DEPENDENCY_UNAVAILABLE", "服务暂不可用，请稍后重试");
        return new QueryRequest(attributes.getRequest(), query);
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> data(Object envelope) {
        try {
            if(envelope instanceof Map<?,?> map && map.get("data") instanceof Map<?,?> data)
                return (Map<String,Object>) data;
            throw new PortFailure(503, "DEPENDENCY_UNAVAILABLE", "服务暂不可用，请稍后重试");
        } catch (G6Error failure) {
            throw new PortFailure(failure.status, failure.code, failure.getMessage());
        }
    }
    private static tools.jackson.databind.JsonNode overviewJson(Map<String,Object> body) {
        return new tools.jackson.databind.ObjectMapper().valueToTree(body);
    }
    private static final class QueryRequest extends HttpServletRequestWrapper {
        private final Map<String,String[]> params;
        private final NotificationController.PreparedRoutes prepared;
        QueryRequest(HttpServletRequest request,Map<String,String> query) { this(request,query,null); }
        QueryRequest(HttpServletRequest request, Map<String,String> query,NotificationController.PreparedRoutes prepared) {
            super(request);this.prepared=prepared;
            params=new LinkedHashMap<>();
            query.forEach((key,value)->params.put(key, new String[]{value}));
        }
        @Override public Object getAttribute(String name) {
            return "g6.preparedRoutes".equals(name)?prepared:super.getAttribute(name);
        }
        @Override public String getParameter(String name) {
            var values=params.get(name); return values==null?null:values[0];
        }
        @Override public Map<String,String[]> getParameterMap() { return params; }
        @Override public String[] getParameterValues(String name) { return params.get(name); }
        @Override public Enumeration<String> getParameterNames() { return Collections.enumeration(params.keySet()); }
    }
}
