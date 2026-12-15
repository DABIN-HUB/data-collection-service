package com.wangbin.collector.api.filter;

import com.wangbin.collector.api.filter.config.AuthProperties;
import com.wangbin.collector.api.filter.config.AuthScope;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** 过滤器和 MVC 共用的站点策略。内置操作下限不能由配置降低。 */
final class AuthPathPolicy {
    /** 历史随包控制路由，仅迁移这两个完整旧模板，不重写站点专用规则。 */
    private static final String CONTROL = "/api/control/**";
    /** 历史随包告警确认路由，不包括只读的确认状态查询。 */
    private static final String ACK = "/api/ops/alarms/*/acknowledge";
    /** 站点配置采用既有的 Ant 路径语法，不含应用上下文。 */
    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    private AuthPathPolicy() {
    }

    /** 未满足的范围，对应既有错误响应 data.requiredScope。 */
    record MissingScope(AuthScope requiredScope) {
    }

    /** 保留原有首条匹配语义；具体站点的额外限制与最低范围取交集。 */
    static Set<AuthScope> required(AuthProperties properties, String method, String path) {
        EnumSet<AuthScope> scopes = EnumSet.noneOf(AuthScope.class);
        boolean post = "POST".equalsIgnoreCase(method);
        if (post && MATCHER.match(CONTROL, path)) {
            scopes.add(AuthScope.DEVICE_WRITE);
        } else if (post && MATCHER.match(ACK, path)) {
            scopes.add(AuthScope.ALARM_ACK);
        }
        for (AuthProperties.AccessRule rule : properties.getAccessRules()) {
            if ((!CollectionUtils.isEmpty(rule.getMethods())
                    && rule.getMethods().stream().noneMatch(method::equalsIgnoreCase))
                    || !matches(path, rule.getPaths())) {
                continue;
            }
            if (!isLegacyRule(rule, scopes)) {
                scopes.add(rule.getRequiredScope());
            }
            return scopes;
        }
        if (properties.getDefaultRequiredScope() != null) {
            scopes.add(properties.getDefaultRequiredScope());
        }
        return scopes;
    }

    private static boolean isLegacyRule(AuthProperties.AccessRule rule, Set<AuthScope> scopes) {
        if (rule.getRequiredScope() != AuthScope.DEVICE_CONTROL) {
            return false;
        }
        return (scopes.contains(AuthScope.DEVICE_WRITE) && List.of(CONTROL).equals(rule.getPaths())
                && List.of("POST", "PUT", "PATCH", "DELETE").equals(rule.getMethods()))
                || (scopes.contains(AuthScope.ALARM_ACK) && List.of(ACK).equals(rule.getPaths())
                && List.of("POST").equals(rule.getMethods()));
    }

    static boolean matches(String path, List<String> patterns) {
        return !CollectionUtils.isEmpty(patterns) && patterns.stream()
                .anyMatch(pattern -> StringUtils.hasText(pattern) && MATCHER.match(pattern, path));
    }
}
