package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g6.api.PortFailure;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import static cn.edu.campus.maintenance.g3.api.WorkWire.*;

/** G3-P14 m3 aggregator. Owner ports stay inside their modules. */
@Service
@G3Enabled
public class WorkAggregation {
    private final cn.edu.campus.maintenance.g3.api.OperationReadPort g3;
    private final cn.edu.campus.maintenance.g3.api.OperationRecoveryPort recoverG3;
    private final cn.edu.campus.maintenance.g6.api.OperationReadPort g6;
    private final cn.edu.campus.maintenance.g6.api.OperationRecoveryPort recoverG6;
    private final cn.edu.campus.maintenance.g3.persistence.WorkStore store;
    @org.springframework.beans.factory.annotation.Autowired
    public WorkAggregation(cn.edu.campus.maintenance.g3.api.OperationReadPort g3,
            cn.edu.campus.maintenance.g3.api.OperationRecoveryPort recoverG3,
            cn.edu.campus.maintenance.g6.api.OperationReadPort g6,
            cn.edu.campus.maintenance.g6.api.OperationRecoveryPort recoverG6,
            cn.edu.campus.maintenance.g3.persistence.WorkStore store) {
        this.store=store;this.g3=g3; this.recoverG3=recoverG3; this.g6=g6; this.recoverG6=recoverG6;
    }
    WorkAggregation(cn.edu.campus.maintenance.g3.api.OperationReadPort g3,cn.edu.campus.maintenance.g3.api.OperationRecoveryPort recoverG3,
            cn.edu.campus.maintenance.g6.api.OperationReadPort g6,cn.edu.campus.maintenance.g6.api.OperationRecoveryPort recoverG6) {
        this(g3,recoverG3,g6,recoverG6,null);
    }
    public Map<String,Object> get(CampusPrincipal principal, UUID id) {
        try { return g3.get(principal, id); }
        catch (WorkFailure missing) {
            if (missing.status()!=404 && missing.status()!=403) throw missing;
            try { return g6(()->g6.get(principal, id)); }
            catch (WorkFailure absent) { if (missing.status()==403 && absent.status()==404) throw missing; throw absent; }
        }
    }
    public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
        int page=query.containsKey("page")?WorkService.queryInteger(query.get("page"),"page",1,1_000_000):1;
        int size=query.containsKey("pageSize")?WorkService.queryInteger(query.get("pageSize"),"pageSize",1,100):20;
        if(query.containsKey("needsAttention") && !Set.of("true","false").contains(query.get("needsAttention")))
            throw WorkFailure.invalid("needsAttention","须为true或false");
        if(query.containsKey("status") && !Set.of("PENDING","RUNNING","RETRY_WAIT","BLOCKED","SUCCEEDED").contains(query.get("status")))
            throw WorkFailure.invalid("status","操作状态无效");
        if(query.containsKey("category") && !Set.of("RESOURCE","NOTIFICATION_ROUTE","OTHER").contains(query.get("category")))
            throw WorkFailure.invalid("category","操作类别无效");
        if(query.containsKey("sourceId")) uuid(query.get("sourceId"),"sourceId");
        if(query.containsKey("roomId")) uuid(query.get("roomId"),"roomId");
        String owner=query.get("ownerGroup");
        if (owner!=null && !Set.of("G3","G6").contains(owner)) throw WorkFailure.invalid("ownerGroup","ownerGroup不在本服务内");
        Instant from=Instant.now().minusSeconds(7*86400), to=Instant.now();
        boolean custom=query.containsKey("createdFrom") || query.containsKey("createdTo");
        if (custom) {
            from=instant(query.get("createdFrom"),"createdFrom"); to=instant(query.get("createdTo"),"createdTo");
            if (!from.isBefore(to) || Duration.between(from,to).compareTo(Duration.ofDays(31))>0)
                throw WorkFailure.invalid("createdFrom","时间范围须为1—31天内半开区间");
        }
        java.util.function.Function<Map<String,String>,Map<String,Object>> preparedG6=null,preparedG3=null;
        if(!"G3".equals(owner)) {
            try { preparedG6=g6(()->g6.prepareList(principal,query)); }
            catch(WorkFailure failure) { if(failure.status()!=403) throw failure; }
        }
        if(!"G6".equals(owner) && WorkAccess.has(principal,"operation:read")) preparedG3=g3.prepareList(principal,query);
        var own=preparedG3;var other=preparedG6;
        Instant begin=from,end=to;
        java.util.function.Supplier<Map<String,Object>> aggregate=()->{
            var all=new ArrayList<Map<String,Object>>();
            if(own!=null) all.addAll(scanPrepared(own,query,"G3"));
            if(other!=null) all.addAll(scanPrepared(filters->g6(()->other.apply(filters)),query,"G6"));
            return page(all,query,page,size,begin,end,custom);
        };
        return store==null?aggregate.get():store.snapshot(aggregate);
    }
    private Map<String,Object> page(ArrayList<Map<String,Object>> all,Map<String,String> query,int page,int size,Instant from,Instant to,boolean custom) {
        Instant clock=store==null?Instant.now():store.snapshotTime();
        if (!custom) to=clock;
        Instant begin=from, end=to;
        all.removeIf(item -> {
            Instant created=instant(String.valueOf(item.get("createdAt")),"createdAt");
            return created.isBefore(begin) || !created.isBefore(end)
                    || query.containsKey("status") && !query.get("status").equals(String.valueOf(item.get("status")))
                    || query.containsKey("category") && !query.get("category").equals(String.valueOf(item.get("category")))
                    || query.containsKey("sourceType") && !query.get("sourceType").equals(sourceType(item))
                    || query.containsKey("sourceId") && !query.get("sourceId").equals(sourceId(item))
                    || query.containsKey("roomId") && !query.get("roomId").equals(String.valueOf(item.get("roomId")))
                    || query.containsKey("needsAttention") && Boolean.parseBoolean(query.get("needsAttention"))!=Boolean.TRUE.equals(item.get("needsAttention"));
        });
        all.sort(Comparator.comparing((Map<String,Object> item)->instant(String.valueOf(item.get("createdAt")),"createdAt")).reversed()
                .thenComparing(item->String.valueOf(item.get("id"))));
        int fromIndex=(int)Math.min(all.size(), (long)(page-1)*size);
        return map("items", all.subList(fromIndex, Math.min(all.size(), fromIndex+size)), "page", page, "pageSize", size,
                "total", all.size(), "asOf", time(clock));
    }
    public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) {
        var g6Metrics=g6(()->g6.metrics(principal, roomId));
        if (!WorkAccess.has(principal,"operation:read")) return g6Metrics;
        var g3Metrics=g3.metrics(principal, roomId);
        return merge(g6Metrics, g3Metrics);
    }
    public Map<String,Object> retry(CampusPrincipal principal, UUID id, Map<String,Object> body, UUID key) {
        try { return recoverG3.retry(principal, id, body, key); }
        catch (WorkFailure missing) {
            if (missing.status()!=404 && missing.status()!=403) throw missing;
            try { return g6(()->recoverG6.retry(principal, id, body, key)); }
            catch (WorkFailure absent) { if (missing.status()==403 && absent.status()==404) throw missing; throw absent; }
        }
    }
    private List<Map<String,Object>> scanPrepared(java.util.function.Function<Map<String,String>,Map<String,Object>> plan,Map<String,String> query,String owner) {
        var items=new ArrayList<Map<String,Object>>();
        var pageQuery=new HashMap<>(query);pageQuery.put("ownerGroup",owner);pageQuery.put("pageSize","100");
        for(int page=1;;page++) {
            pageQuery.put("page",Integer.toString(page));
            var part=plan.apply(pageQuery);
            items.addAll(items(part));
            if((long)page*100>=total(part)) break;
        }
        return items;
    }
    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> items(Map<String,Object> page) {
        return page.get("items") instanceof List<?> list ? (List<Map<String,Object>>) list : List.of();
    }
    private static long total(Map<String,Object> page) {
        return page.get("total") instanceof Number n ? n.longValue() : 0;
    }
    @SuppressWarnings("unchecked")
    private static String sourceType(Map<String,Object> item) {
        return item.get("source") instanceof Map<?,?> source ? String.valueOf(source.get("type")) : "";
    }
    @SuppressWarnings("unchecked")
    private static String sourceId(Map<String,Object> item) {
        return item.get("source") instanceof Map<?,?> source ? String.valueOf(source.get("id")) : "";
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> merge(Map<String,Object> g6, Map<String,Object> g3) {
        var result=new LinkedHashMap<>(g6);
        if (!(g6.get("operations") instanceof Map<?,?> left) || !(g3.get("operations") instanceof Map<?,?> right)) return result;
        var operations=new LinkedHashMap<String,Object>();
        operations.put("pendingCount", number(left.get("pendingCount"))+number(right.get("pendingCount")));
        operations.put("attentionCount", number(left.get("attentionCount"))+number(right.get("attentionCount")));
        operations.put("outboxCount", number(left.get("outboxCount"))+number(right.get("outboxCount")));
        operations.put("oldestOutboxAgeSeconds", older(left.get("oldestOutboxAgeSeconds"), right.get("oldestOutboxAgeSeconds")));
        operations.put("oldestPendingAgeSeconds", older(left.get("oldestPendingAgeSeconds"), right.get("oldestPendingAgeSeconds")));
        Object leftAge=left.get("oldestPendingAgeSeconds"),rightAge=right.get("oldestPendingAgeSeconds");
        boolean useLeft=rightAge==null || leftAge instanceof Number l && rightAge instanceof Number r && l.longValue()>=r.longValue();
        operations.put("oldestPendingRef",useLeft?left.get("oldestPendingRef"):right.get("oldestPendingRef"));
        result.put("operations", operations);
        return result;
    }
    private static int number(Object value) { return value instanceof Number n?n.intValue():0; }
    private static Object older(Object left, Object right) {
        if (left==null) return right; if (right==null) return left;
        return ((Number)left).intValue()>=((Number)right).intValue()?left:right;
    }
    private static Instant instant(String value, String field) {
        try { return Instant.parse(value); }
        catch (RuntimeException bad) {
            try { return OffsetDateTime.parse(value).toInstant(); }
            catch (RuntimeException again) { throw WorkFailure.invalid(field,"时间格式无效"); }
        }
    }
    private static <T> T g6(java.util.function.Supplier<T> action) {
        try { return action.get(); }
        catch (PortFailure failure) { throw new WorkFailure(failure.status(), failure.code(), failure.getMessage()); }
    }
    private record G6List(cn.edu.campus.maintenance.g6.api.OperationReadPort port) implements cn.edu.campus.maintenance.g3.api.OperationReadPort {
        @Override public Map<String,Object> list(CampusPrincipal principal, Map<String,String> query) {
            try { return port.list(principal, query); }
            catch (PortFailure failure) { throw new WorkFailure(failure.status(), failure.code(), failure.getMessage()); }
        }
        @Override public Map<String,Object> get(CampusPrincipal principal, UUID id) { throw new UnsupportedOperationException(); }
        @Override public Map<String,Object> metrics(CampusPrincipal principal, UUID roomId) { throw new UnsupportedOperationException(); }
    }
}
