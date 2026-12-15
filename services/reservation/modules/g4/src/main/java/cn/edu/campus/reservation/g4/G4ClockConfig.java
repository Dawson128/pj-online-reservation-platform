package cn.edu.campus.reservation.g4;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Clock;

/**
 * G4 的时钟来源。
 *
 * <p>为什么需要一个 bean，而不是在服务里直接 {@code Instant.now()}：
 * 影响预览要把"受理时刻"写进凭证并参与违约判定，测试必须能固定它；
 * 而注入时钟又不能在服务里加第二个构造器（Spring 会把 private 构造器也算进候选，
 * 见 {@code ImpactPreviewService} 的注释）。用 bean 是唯一既可控又只有一个构造器的做法。
 *
 * <p><b>范围</b>：只在 {@code !shell} 档位注册。若其他模块也要时钟，应协商成一个共享
 * bean，而不是各自定义同名类型——两个 {@code Clock} bean 会让按类型注入直接歧义。
 */
@Configuration
@Profile("!shell")
public class G4ClockConfig {

    @Bean
    public Clock g4Clock() {
        return Clock.systemUTC();
    }
}
