package com.wangbin.collector.api.filter;

import com.wangbin.collector.api.application.DeviceBatchApplicationService.Action;
import com.wangbin.collector.api.application.DeviceBatchApplicationService.Access;
import com.wangbin.collector.api.filter.config.AuthProperties;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.api.validation.ApiValidationConstants;
import com.wangbin.collector.core.config.manager.ConfigManager;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 批量入口不能绕过已有单台设备路径的附加授权。每个请求都使用当前认证主体。 */
@Component
@RequiredArgsConstructor
public class DeviceBatchAuthorization {
    private final AuthProperties properties;

    public Access forRequest(HttpServletRequest request) {
        return (id, source, action) -> {
            var principal = AuthFilter.currentPrincipal(request);
            if (principal == null || !id.matches(ApiValidationConstants.DEVICE_ID_PATTERN)) return false;
            var scopes = principal.getScopes();
            String base = "/api/device/" + id;
            String path = switch (action) {
                case START, RECOVER -> base + (ConfigManager.CONFIG_SOURCE_LOCAL.equals(source) ? "/start-local" : "/start");
                case STOP -> base + "/stop";
                case REFRESH -> "/api/config/device/" + id + "/refresh";
            };
            return scopes.contains(AuthScope.VIEW) && scopes.contains(AuthScope.DEVICE_CONTROL)
                    // 批量刷新实际执行的是单台配置刷新，路径附加权限不能替代内置最低授权。
                    && (action != Action.REFRESH || scopes.contains(AuthScope.CONFIG_MANAGE))
                    && scopes.containsAll(AuthPathPolicy.required(properties, "GET", base + "/runtime"))
                    && scopes.containsAll(AuthPathPolicy.required(properties, "POST", path))
                    && scopes.containsAll(AuthPathPolicy.required(properties, "POST", base + "/batch/" + action.name()));
        };
    }
}
