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
}
