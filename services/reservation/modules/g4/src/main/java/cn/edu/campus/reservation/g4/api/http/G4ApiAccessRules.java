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
     * <p><b>已知偏差（如实记录）</b>：门禁只能声明一个动作——{@code ApiAccessRule} 的
     * {@code action} 是单个字符串，且同一 {@code method + path} 注册两条会被
     * {@code CampusHttpSecurity} 判定为重复并直接抛错。因此本接口当前只放行
     * {@code resource:trace}；只持 {@code audit:read} 的主体进不来。
     *
     * <p>这需要 G6 扩展门禁（支持多动作，或让 {@code audit:read} 在 G5 侧蕴含
     * {@code resource:trace}）。已在契约 §3.0.1 与 PR 中登记，不当作已完成。
     * 应用层仍按"任一动作"解析范围（{@code RoomReadScope.resolveAny}），
     * 门禁放开后无需再改业务代码。
     */
    @Bean
    public ApiAccessRule g4RoomClaims() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/rooms/{id}/claims", TRACE);
    }

    @Bean
    public ApiAccessRule g4ClaimHistory() {
        return new ApiAccessRule(MODULE, "GET", "/api/m1/admin/claims/{id}/history", TRACE);
    }
}
