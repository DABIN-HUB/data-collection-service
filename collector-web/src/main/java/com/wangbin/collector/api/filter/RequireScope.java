package com.wangbin.collector.api.filter;

import com.wangbin.collector.api.filter.config.AuthScope;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** MVC 操作最低权限。类、方法及部署路径要求同时生效，不能互相覆盖。 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RequireScope {
    AuthScope value();
}
