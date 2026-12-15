package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.diagnostic.DiagnosticCapacity;
import com.wangbin.collector.api.application.diagnostic.DiagnosticPackages;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline;
import com.wangbin.collector.api.error.ApiErrorResponseFactory;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.ManagementAuditInterceptor;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 现有主体与路径授权逐请求裁决。包操作复用管理审计，审计入口不可用时拒绝。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/ops/diagnostics")
@RequireScope(AuthScope.VIEW)
public class DiagnosticController {
    private final DiagnosticCapacity capacity;
    private final DiagnosticTimeline timelines;
    private final DiagnosticPackages packages;
    private final ManagementAuditInterceptor audit;

    public record Selection(int hours, Long toMs) { }
    public record Confirmation(String handle, String sha256, boolean confirmed) { }

    @GetMapping("/capacity")
    public ApiResult<List<DiagnosticCapacity.Reading>> capacity(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ApiResult.success(capacity.snapshot());
    }

    @GetMapping("/{deviceId}/timeline")
    public ApiResult<DiagnosticTimeline.Timeline> timeline(@PathVariable("deviceId") String id,
            @RequestParam("hours") int hours, @RequestParam(name = "toMs", required = false) Long end,
            @RequestAttribute(AuthFilter.ATTR_PRINCIPAL) AuthFilter.AuthPrincipal principal, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ApiResult.success(timelines.query(id, hours, end, principal.getScopes().contains(AuthScope.AUDIT_VIEW),
                audit.missingEvents() > 0));
    }

    @PostMapping("/{deviceId}/preview")
    @RequireScope(AuthScope.SECURITY_MANAGE)
    public ApiResult<DiagnosticPackages.Preview> preview(@PathVariable("deviceId") String id, @RequestBody Selection selection,
            @RequestAttribute(AuthFilter.ATTR_PRINCIPAL) AuthFilter.AuthPrincipal principal, HttpServletResponse response) {
        var subject = verified(principal, response);
        return ApiResult.success(packages.preview(subject, id, selection.hours(), selection.toMs(), audit.missingEvents() > 0));
    }

    @PostMapping("/{deviceId}/download")
    @RequireScope(AuthScope.SECURITY_MANAGE)
    public ApiResult<DiagnosticPackages.Download> download(@PathVariable("deviceId") String id, @RequestBody Confirmation confirm,
            @RequestAttribute(AuthFilter.ATTR_PRINCIPAL) AuthFilter.AuthPrincipal principal, HttpServletResponse response) {
        var subject = verified(principal, response);
        return ApiResult.success(packages.release(subject, id, confirm.handle(), confirm.sha256(), confirm.confirmed()));
    }

    private DiagnosticPackages.Subject verified(AuthFilter.AuthPrincipal principal, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        var identity = OperationJournal.Context.current();
        if (!principal.getActorId().equals(identity.actor()) || !identity.requestId().equals(response.getHeader("X-Operation-Id"))
                || response.containsHeader("X-Audit-Status")) throw new IllegalStateException();
        return new DiagnosticPackages.Subject(principal.getActorId(), principal.getScopes().stream().map(Enum::name).sorted().toList(),
                principal.getScopes().contains(AuthScope.AUDIT_VIEW));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiResult<Object>> invalid(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.BAD_REQUEST, "DIAGNOSTIC_INVALID",
                "诊断条件或确认无效，请核对目标并重新预览。", null);
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<ApiResult<Object>> unavailable(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.SERVICE_UNAVAILABLE, "DIAGNOSTIC_UNAVAILABLE",
                "无法确认本地设备、修订、读取时限或审计状态，请核实后重新读取。", null);
    }
}
