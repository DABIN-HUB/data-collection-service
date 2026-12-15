package com.wangbin.collector.api.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.api.error.ApiErrorWriter;
import com.wangbin.collector.api.filter.config.AuthProperties;
import com.wangbin.collector.api.filter.config.AuthScope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;

/** 以 MVC 解析出的实际操作为准；路径豁免、关闭通用认证或默认 VIEW 不能放开敏感操作。 */
@Component
public final class AuthScopeInterceptor implements HandlerInterceptor {
    private final AuthProperties properties;
    private final ApiErrorWriter errors;

    public AuthScopeInterceptor(AuthProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.errors = new ApiErrorWriter(mapper);
    }

    /** 在参数绑定和任何业务副作用之前，核验主体、操作下限和目标路径限制。 */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RequireScope type = AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), RequireScope.class);
        RequireScope action = method.getMethodAnnotation(RequireScope.class);
        String pattern = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        boolean managed = method.getBeanType().getPackageName().startsWith("com.wangbin.collector.")
                || pattern.startsWith("/api/") || pattern.startsWith("/monitor/");
        if (!managed && type == null && action == null) {
            return true;
        }
        Class<?> owner = method.getMethod().getDeclaringClass();
        String operation = owner.getPackageName().equals("com.wangbin.collector.api.controller")
                ? owner.getSimpleName() + "." + method.getMethod().getName() : "";
        String verb = "HEAD".equals(request.getMethod()) ? "GET" : request.getMethod();
        if (type == null && action == null && "GET".equals(verb) && "HealthController.health".equals(operation)) {
            return true;
        }
        AuthScope existing = existingScope(verb + " " + operation);
        AuthFilter.AuthPrincipal principal = AuthFilter.currentPrincipal(request);
        if (principal == null) {
            // 只保留既有只读页面的显式免认证行为，新端点即使声明 VIEW 也必须有主体。
            if (existing == AuthScope.VIEW && type == null && action == null && "GET".equals(verb)
                    && (!properties.isEnabled() || AuthPathPolicy.matches(AuthFilter.resolveApplicationPath(request),
                    properties.getPermitAllPaths()))) {
                return true;
            }
            errors.write(request, response, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_REQUIRED", "认证失败", null);
            return false;
        }
        EnumSet<AuthScope> required = EnumSet.noneOf(AuthScope.class);
        if (existing != null) {
            required.add(existing);
        }
        if (type != null) {
            required.add(type.value());
        }
        if (action != null) {
            required.add(action.value());
        }
        if (required.isEmpty() || (existing == null && action == null && required.contains(AuthScope.VIEW)
                && !"GET".equals(verb))) {
            errors.write(request, response, HttpServletResponse.SC_FORBIDDEN, "PERMISSION_DENIED", "操作未声明权限", null);
            return false;
        }
        String raw = AuthFilter.resolveApplicationPath(request);
        String path;
        try {
            path = UriUtils.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalidPath) {
            errors.write(request, response, HttpServletResponse.SC_BAD_REQUEST, "INVALID_PATH", "目标路径无效", null);
            return false;
        }
        if (path.contains(";") || path.contains("\\") || path.contains("//") || path.contains("/../")
                || path.contains("/./") || path.chars().anyMatch(Character::isISOControl)) {
            errors.write(request, response, HttpServletResponse.SC_BAD_REQUEST, "INVALID_PATH", "目标路径无效", null);
            return false;
        }
        required.addAll(AuthPathPolicy.required(properties, verb, path));
        for (AuthScope scope : required) {
            if (!principal.getScopes().contains(scope)) {
                errors.write(request, response, HttpServletResponse.SC_FORBIDDEN, "PERMISSION_DENIED", "权限不足",
                        new AuthPathPolicy.MissingScope(scope));
                return false;
            }
        }
        return true;
    }

    /** 冻结已有操作清单而非按路径前缀推断读写；新操作须显式声明权限。 */
    private static AuthScope existingScope(String operation) {
        return switch (operation) {
            case "POST ControlController.writePoint", "POST ControlController.writePoints",
                    "POST ControlController.executeCommand" -> AuthScope.DEVICE_WRITE;
            case "POST DeviceController.startDevice", "POST DeviceController.startLocalDevice",
                    "POST DeviceController.stopDevice", "POST DeviceController.reloadAllDevices",
                    "POST DataController.resetAdaptiveConfig", "POST ShadowController.updateDesired",
                    "DELETE ShadowController.clearDesired" -> AuthScope.DEVICE_CONTROL;
            case "POST ConfigController.createLocalDevice", "PUT ConfigController.updateLocalDevice",
                    "DELETE ConfigController.deleteLocalDevice", "POST ConfigController.validateDeviceBundle",
                    "PUT ConfigController.commitDeviceBundle", "PUT ConfigController.updateDevice",
                    "PUT ConfigController.updatePoints", "PUT ConfigController.updateConnection",
                    "POST ConfigController.refreshDevice", "POST ConfigController.clearDevice",
                    "POST ConfigController.triggerFullSync", "POST ConfigController.triggerPartialSync",
                    "GET ConfigController.exportConfigs", "POST ConfigController.importConfigs" -> AuthScope.CONFIG_MANAGE;
            case "POST OpsController.acknowledge" -> AuthScope.ALARM_ACK;
            case "POST OpsController.diagnose" -> AuthScope.SECURITY_MANAGE;
            case "POST EdgeTelemetryController.ingest" -> AuthScope.EDGE_INGEST;
            case "POST CloudOperationsController.replay", "POST CloudOperationsController.flush",
                    "POST CloudOperationsController.test" -> AuthScope.CLOUD_OPERATE;
            case "GET AlarmController.query", "GET BuildOriginController.origin", "GET CacheController.getStats",
                    "GET CacheController.getHealth", "GET CloudOperationsController.results",
                    "GET CloudOperationsController.list", "GET CloudOperationsController.detail",
                    "GET ConfigController.getSummary", "GET ConfigController.getAllDevices",
                    "GET ConfigController.getLocalDevice", "GET ConfigController.getDevice",
                    "GET ConfigController.getDeviceBundle", "GET ConfigController.getDevicePoints",
                    "GET ConfigController.getDeviceConnection", "GET ConfigController.diff",
                    "GET ConfigController.getSyncStatus", "GET DataController.getPointData",
                    "GET DataController.getDeviceData", "GET DataController.getCompactDeviceData",
                    "GET DataController.getCompactDeviceRealtimeDelta", "GET DataController.getAllRealtimeData",
                    "GET DataController.getCompactAllRealtimeData", "GET DataController.getCompactAllRealtimeDelta",
                    "GET DataController.getAllDevices", "GET DataController.getDevicePoints",
                    "GET DataController.getPointHistory", "GET DataController.getRecentAlarmHistory",
                    "GET DataController.getAlarmHistory", "GET DeviceController.getDeviceStatus",
                    "GET DeviceController.getAllStatistics", "GET DeviceController.getRunningDevices",
                    "GET DeviceController.getDeviceRuntimeSnapshots", "GET DeviceController.getDeviceRuntimeSnapshot",
                    "GET DeviceController.isDeviceRunning", "GET MonitorController.runtimeStatus",
                    "GET MonitorController.cacheMetrics", "GET MonitorController.deviceStatus",
                    "GET MonitorController.collectorPerformance", "GET MonitorController.systemResources",
                    "GET MonitorController.exceptionStats", "GET MonitorController.cloudReportMetrics",
                    "GET MonitorController.pipelineBackpressure", "GET MonitorController.storageMetrics",
                    "GET MonitorController.performanceDetail", "GET OpsController.logs",
                    "POST OpsController.acknowledgementStates", "GET ProtocolController.listProtocols",
                    "GET ProtocolController.getProtocol", "GET ProtocolController.getConnectionFields",
                    "GET ShadowController.getShadow", "GET ShadowController.getDelta",
                    "GET ShadowController.getHistory", "GET SystemController.getCapabilities" -> AuthScope.VIEW;
            default -> null;
        };
    }
}
