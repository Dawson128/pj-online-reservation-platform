package cn.edu.campus.maintenance.g3.api;

import org.springframework.context.annotation.Profile;
import java.lang.annotation.*;

@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Profile("!shell")
public @interface G3Enabled { }
