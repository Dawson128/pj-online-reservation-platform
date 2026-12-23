package cn.edu.campus.maintenance.g6;

import cn.edu.campus.maintenance.g6.api.OutboxReadPort;
import cn.edu.campus.security.ApiAccessRule;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

class G6OutboxBeanTest {
    @Test void outboxPortDoesNotCollideWithAccessRuleBean() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(OverviewRules.class, G6Outbox.class);
            context.refresh();
            assertInstanceOf(ApiAccessRule.class, context.getBean("g6Outbox"));
            assertInstanceOf(G6Outbox.class, context.getBean("g6OutboxPort"));
            assertSame(context.getBean("g6OutboxPort"), context.getBean(OutboxReadPort.class));
        }
    }
}
