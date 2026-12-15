package com.wangbin.collector.api.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.api.error.ApiErrorWriter;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.OperationJournal.Identity;
import com.wangbin.collector.core.config.persistence.OperationJournal.Result;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** 管理面只记录已解析的方法、主体和本地设备标识。拒绝写入请求体、原始路径、响应或运维令牌。 */
@Component
public final class ManagementAuditInterceptor implements AsyncHandlerInterceptor {
    private static final System.Logger LOG = System.getLogger(ManagementAuditInterceptor.class.getName());
    private static final String TRACE = ManagementAuditInterceptor.class.getName() + ".trace";
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private final ObjectProvider<SqliteConfigService> storage;
    private final ApiErrorWriter errors;
    private final AtomicLong missing = new AtomicLong();

    public ManagementAuditInterceptor(ObjectProvider<SqliteConfigService> storage, ObjectMapper mapper) {
        this.storage = storage;
        this.errors = new ApiErrorWriter(mapper);
    }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod method) || READ_METHODS.contains(request.getMethod())) return true;
        Class<?> owner = method.getMethod().getDeclaringClass();
        if (!owner.getPackageName().equals("com.wangbin.collector.api.controller")
                || owner.getSimpleName().equals("EdgeTelemetryController")) return true;
        if (request.getAttribute(TRACE) instanceof Trace prior) {
            OperationJournal.Context.attach(prior.identity);
            return true;
        }
        AuthFilter.AuthPrincipal principal = AuthFilter.currentPrincipal(request);
        String action = owner.getSimpleName() + "." + method.getMethod().getName();
        Object vars = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String deviceId = vars instanceof Map<?, ?> map && map.get("deviceId") instanceof String id ? id : null;
        Identity identity = identity(principal);
        Trace trace = new Trace(identity, action, deviceId);
        request.setAttribute(TRACE, trace);
        response.setHeader("X-Operation-Id", identity.requestId());
        boolean persisted = record(trace, Result.ATTEMPT);
        // 审计不可用不得放行真实控制或备份，但不能阻止人工停采或把未授权请求伪装为成功。
        if (!persisted && principal != null && (owner.getSimpleName().equals("ControlController")
                || owner.getSimpleName().equals("ConfigurationArchiveController")
                || owner.getSimpleName().equals("DeviceDebugController"))) {
            errors.write(request, response, 503, "AUDIT_UNAVAILABLE", "审计不可用，本次操作未执行", null);
            return false;
        }
        if (!persisted) response.setHeader("X-Audit-Status", "UNAVAILABLE");
        OperationJournal.Context.attach(identity);
        return true;
    }

    @Override public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        OperationJournal.Context.detach();
    }

    @Override public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception failure) {
        try {
            if (!(request.getAttribute(TRACE) instanceof Trace trace)) return;
            request.removeAttribute(TRACE);
            int status = response.getStatus();
            Result result = trace.result;
            if (failure != null || status >= 500 || status == 408) result = Result.UNKNOWN;
            else if (status >= 400) result = Result.REJECTED;
            record(trace, result);
        } finally { OperationJournal.Context.detach(); }
    }

    /** 认证过滤器提前终止时尚未解析路由；不从任意 URL 推断设备和操作。 */
    public void denied(HttpServletRequest request) {
        if (READ_METHODS.contains(request.getMethod()) || "/api/edge/telemetry".equals(AuthFilter.resolveApplicationPath(request))) return;
        Trace trace = new Trace(identity(AuthFilter.currentPrincipal(request)), "AUTH.DENIED", null);
        record(trace, Result.REJECTED);
    }

    public long missingEvents() { return missing.get(); }

    private Identity identity(AuthFilter.AuthPrincipal principal) {
        return new Identity(UUID.randomUUID().toString(), principal == null ? "UNAUTHENTICATED" : principal.getActorId(),
                principal == null ? "UNKNOWN" : principal.getType());
    }

    private boolean record(Trace trace, Result result) {
        try {
            SqliteConfigService store = storage.getIfAvailable();
            if (store == null) throw new IllegalStateException();
            store.recordOperation(trace.identity, trace.deviceId, trace.action, result);
            return true;
        } catch (RuntimeException e) {
            long count = missing.incrementAndGet();
            if (count == 1 || count % 100 == 0) LOG.log(System.Logger.Level.WARNING, "管理操作审计不可用，本进程未确认事件数：{0}", count);
            return false;
        }
    }

    static void result(HttpServletRequest request, Result result) {
        if (request.getAttribute(TRACE) instanceof Trace trace) trace.result = result;
    }

    private static final class Trace {
        private final Identity identity;
        private final String action;
        private final String deviceId;
        private Result result = Result.UNKNOWN;
        private Trace(Identity identity, String action, String deviceId) {
            this.identity = identity;
            this.action = action;
            this.deviceId = deviceId;
        }
    }
}
