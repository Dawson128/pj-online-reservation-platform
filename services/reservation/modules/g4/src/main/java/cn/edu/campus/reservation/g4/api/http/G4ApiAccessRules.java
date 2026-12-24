package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.security.ApiAccessRule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * G4 的接口鉴权规则。
 *
 * <p>由本模块自己声明、由服务装配层用 {@code ObjectProvider<ApiAccessRule>} 收集——
 * 这样新增 G4 接口不需要修改 G6 的 {@code BootstrapSecurity}，所有权边界保持清晰。
 *
 * <p>动作粒度只做"粗门禁"：{@code room:manage} 决定能不能进这个接口；
 * 能操作哪个房间仍由控制器按当前主体的范围独立校验（技术 §4.2）。
 */
@Configuration
@Profile("!shell")
public class G4ApiAccessRules {
    @Bean public ApiAccessRule g4BusinessCatalog(){return ApiAccessRule.anyOf("G4","GET","/api/m1/rooms/catalog","room:apply","workorder:report");}
    @Bean public ApiAccessRule g4ReportableSeats(){return new ApiAccessRule("G4","GET","/api/m1/rooms/{id}/reportable-seats","workorder:report");}

    private static final String MODULE = "G4";
    private static final String MANAGE = "room:manage";
    private static final String TRACE = "resource:trace";

    @Bean
    public ApiAccessRule g4ListRooms() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/rooms", MANAGE);
    }

    @Bean
    public ApiAccessRule g4CreateRoom() {
        return new ApiAccessRule(MODULE, "POST", "/api/m1/admin/rooms", MANAGE);
    }

    @Bean
    public ApiAccessRule g4CreateSeat() {
        // P09：在房间下新增座位；具体能建哪间房由控制器按 room:manage 范围校验
        return new ApiAccessRule(MODULE, "POST", "/api/m1/admin/rooms/{id}/seats", MANAGE);
    }

    @Bean
    public ApiAccessRule g4RoomDetail() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/rooms/{id}", MANAGE);
    }

    @Bean
    public ApiAccessRule g4ListSeats() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/seats", MANAGE);
    }

    @Bean
    public ApiAccessRule g4SeatDetail() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/seats/{id}", MANAGE);
    }

    /** P06 虽是 POST，语义为只读；仍要求 {@code room:manage}，因为它会暴露影响范围。 */
    @Bean
    public ApiAccessRule g4ImpactPreview() {
        return new ApiAccessRule(MODULE, "POST", "/api/m1/admin/rooms/{id}/impact-preview", MANAGE);
    }

    @Bean
    public ApiAccessRule g4ImpactItems() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/impact-previews/{id}/items", MANAGE);
    }

    @Bean
    public ApiAccessRule g4ReleaseRestriction() {
        return new ApiAccessRule(MODULE, "POST", "/api/m1/admin/restrictions/{id}/release", MANAGE);
    }

    /**
     * 追溯读：契约允许 {@code resource:trace} <b>或</b> {@code audit:read}。
     *
     * <p>只登记一个 OR 门禁；应用层仍须逐对象检查相应动作的真实范围。
     * 不把 audit:read 推导成 resource:trace，也不重复登记同一方法和路径。
     */
    @Bean
    public ApiAccessRule g4RoomClaims() {
        return ApiAccessRule.anyOf(MODULE, "GET", "/api/m1/admin/rooms/{id}/claims", TRACE, "audit:read");
    }

    @Bean
    public ApiAccessRule g4ClaimHistory() {
        return ApiAccessRule.anyOf(MODULE, "GET", "/api/m1/admin/claims/{id}/history", TRACE, "audit:read");
    }

    @Bean public ApiAccessRule g4UpdateRoom() {
        return new ApiAccessRule(MODULE, "PATCH", "/api/m1/admin/rooms/{id}", MANAGE);
    }
    @Bean public ApiAccessRule g4UpdateSeat() {
        return new ApiAccessRule(MODULE, "PATCH", "/api/m1/admin/seats/{id}", MANAGE);
    }
    @Bean public ApiAccessRule g4Opening() {
        return new ApiAccessRule(MODULE, "PUT", "/api/m1/admin/rooms/{id}/opening-rules", MANAGE);
    }
    @Bean public ApiAccessRule g4Restrict() {
        return new ApiAccessRule(MODULE, "POST", "/api/m1/admin/rooms/{id}/restrictions", MANAGE);
    }
}
