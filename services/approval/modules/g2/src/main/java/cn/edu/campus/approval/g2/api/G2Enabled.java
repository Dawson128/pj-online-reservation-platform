package cn.edu.campus.approval.g2.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import java.lang.annotation.*;

@Target({ElementType.TYPE,ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Profile("!shell")
@ConditionalOnProperty(name="G2_ENABLED",havingValue="true")
public @interface G2Enabled { }
