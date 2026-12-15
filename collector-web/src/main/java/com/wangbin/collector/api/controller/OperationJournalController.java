package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.error.ApiErrorResponseFactory;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.ManagementAuditInterceptor;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 只返回有界、无载荷的审计页；未启用或查询失败不能折叠为空结果。 */
@RestController
@RequiredArgsConstructor
public class OperationJournalController {
    private final ObjectProvider<SqliteConfigService> storage;
    private final ManagementAuditInterceptor audit;

    /** 丢失计数只覆盖当前进程，不代表以前的事件均已落库。 */
    public record AuditPage(List<OperationJournal.Event> events, Long before, int retention,
                            boolean earlierRemoved, long missingEvents) { }

    @GetMapping("/api/ops/audit")
    @RequireScope(AuthScope.AUDIT_VIEW)
    public ResponseEntity<ApiResult<AuditPage>> query(HttpServletRequest request,
            @RequestParam(name = "actor", required = false) String actor,
            @RequestParam(name = "deviceId", required = false) String deviceId,
            @RequestParam(name = "source", required = false) String source,
            @RequestParam(name = "action", required = false) String action,
            @RequestParam(name = "result", required = false) OperationJournal.Result result,
            @RequestParam(name = "fromMs", required = false) Long fromMs,
            @RequestParam(name = "toMs", required = false) Long toMs,
            @RequestParam(name = "before", required = false) Long before) {
        try {
            var filter = new OperationJournal.Query(actor, deviceId, source, action, result, fromMs, toMs, before);
            var store = storage.getIfAvailable();
            if (store == null) throw new IllegalStateException();
            var page = store.operations(filter);
            return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                    .body(ApiResult.success(new AuditPage(page.events(), page.before(), page.retention(),
                            page.earlierRemoved(), audit.missingEvents())));
        } catch (IllegalArgumentException e) {
            return ApiErrorResponseFactory.response(request, HttpStatus.BAD_REQUEST, "AUDIT_FILTER_INVALID", "筛选条件无效", null);
        } catch (RuntimeException e) {
            return ApiErrorResponseFactory.response(request, HttpStatus.SERVICE_UNAVAILABLE, "AUDIT_UNAVAILABLE",
                    "审计存储未启用或无法读取，不能据此判断没有操作。", null);
        }
    }
}
