package cn.edu.campus.maintenance.g6.api;

import cn.edu.campus.security.CampusPrincipal;
import java.util.Map;
import java.util.UUID;

/** G6-L02. The m3 aggregator must not read G6 tables directly. */
public interface OperationReadPort {
    /** Prepare any network authorization before the caller opens its shared DB snapshot. */
    default java.util.function.Function<Map<String,String>,Map<String,Object>> prepareList(CampusPrincipal principal, Map<String,String> query) {
        return filters->list(principal,filters);
    }
    Map<String,Object> list(CampusPrincipal principal, Map<String,String> query);
    Map<String,Object> get(CampusPrincipal principal, UUID id);
    Map<String,Object> metrics(CampusPrincipal principal, UUID roomId);
}
