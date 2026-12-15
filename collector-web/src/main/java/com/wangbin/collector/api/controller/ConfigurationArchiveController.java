package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.error.ApiErrorResponseFactory;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.config.persistence.ConfigurationArchives;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅提供本机备份管理与隔离演练，不提供敏感文件下载、任意路径或现役库替换。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/ops/config-archives")
@RequireScope(AuthScope.CONFIG_RESTORE)
public class ConfigurationArchiveController {
    private final ObjectProvider<SqliteConfigService> storage;

    @GetMapping
    public ApiResult<ConfigurationArchives.Overview> overview() {
        return ApiResult.success(store().archiveOverview());
    }

    @PostMapping
    public ApiResult<ConfigurationArchives.Entry> create(@RequestBody Backup request) {
        if (!request.pauseWrites()) throw new IllegalArgumentException();
        return ApiResult.success(store().createArchive(request.revision()));
    }

    @PostMapping("/inspect")
    public ApiResult<ConfigurationArchives.Inspection> inspect(@RequestBody Selection request) {
        return ApiResult.success(store().inspectArchive(request.id()));
    }

    @PostMapping("/rehearse")
    public ApiResult<ConfigurationArchives.Inspection> rehearse(@RequestBody Confirmation request) {
        if (!request.isolationOnly()) throw new IllegalArgumentException();
        return ApiResult.success(store().rehearseArchive(request.id(), request.sha256(), request.revision()));
    }

    private SqliteConfigService store() {
        SqliteConfigService service = storage.getIfAvailable();
        if (service == null) throw new IllegalStateException();
        return service;
    }

    @ExceptionHandler({IllegalStateException.class, IllegalArgumentException.class})
    ResponseEntity<ApiResult<Object>> unavailable(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.CONFLICT, "ARCHIVE_NOT_CONFIRMED",
                "操作无法确认。请核对 SQLite 是否启用、修订、版本、归属、空间和备份完整性，重新读取清单。", null);
    }

    public record Backup(String revision, boolean pauseWrites) { }
    public record Selection(String id) { }
    public record Confirmation(String id, String revision, String sha256, boolean isolationOnly) { }
}
