package cn.edu.campus.reservation.g4;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G4 组件的构造器形状检查。
 *
 * <p>为什么需要这条测试：{@code ImpactPreviewService} 曾经同时有 public 三参构造器与
 * 包级四参构造器，单测全部通过（测试直接 {@code new}），但 {@code docker compose up}
 * 启动时 Spring 报 {@code No default constructor found}，整个服务起不来。
 * 这是典型的"单测绿、容器炸"——本机没有 Docker，等到 CI 的 compose 段才发现，
 * 代价是一整轮流水线。
 *
 * <p>规则只有一条：<b>每个 Spring 组件的构造器恰好一个（含 private）</b>。
 * 有了唯一候选，Spring 不需要 {@code @Autowired} 也不需要推断，永远不会选错。
 * 需要注入测试用的可变量（如时钟）请改成可注入的 bean，而不是第二个构造器或 setter。
 */
class G4ComponentShapeTest {

    @Test
    @DisplayName("每个 Spring 组件只允许一个构造器（含非 public）")
    void everyComponentHasExactlyOneDeclaredConstructor() throws ClassNotFoundException {
        List<Class<?>> components = loadComponents();
        // 空跑比失败更危险：路径写错时这条测试会"永远通过"
        assertTrue(components.size() > 10,
                "扫描到的组件过少（" + components.size() + "），说明扫描路径不对，这条测试会变成空跑");

        List<String> offenders = new ArrayList<>();
        for (Class<?> type : components) {
            // Spring 判定候选构造器用的是 getDeclaredConstructors()：private 的也算。
            // 只查 public 会漏掉"public 三参 + private 四参"这种最典型的坑。
            int declared = type.getDeclaredConstructors().length;
            if (declared != 1) {
                offenders.add(type.getSimpleName() + " 有 " + declared + " 个构造器");
            }
        }
        assertEquals(List.of(), offenders,
                "Spring 组件必须只有一个 public 构造器，否则容器可能找不到可用的那个");
    }

    // ------------------------------------------------------------------

    private static List<Class<?>> loadComponents() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Service.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Repository.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        Set<BeanDefinition> candidates = scanner.findCandidateComponents("cn.edu.campus.reservation.g4");
        List<Class<?>> types = new ArrayList<>(candidates.size());
        for (BeanDefinition candidate : candidates) {
            types.add(Class.forName(candidate.getBeanClassName()));
        }
        types.sort(Comparator.comparing(Class::getName));
        return types;
    }
}
