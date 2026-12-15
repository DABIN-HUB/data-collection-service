package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.ProjectCatalogApplicationService;
import com.wangbin.collector.api.application.ProjectCatalogApplicationService.Detail;
import com.wangbin.collector.api.application.ProjectCatalogApplicationService.Disable;
import com.wangbin.collector.api.application.ProjectCatalogApplicationService.Extraction;
import com.wangbin.collector.api.application.ProjectCatalogApplicationService.Portable;
import com.wangbin.collector.api.application.ProjectCatalogApplicationService.Publication;
import com.wangbin.collector.api.error.ApiErrorResponseFactory;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.config.persistence.ConfigurationCommitUncertainException;
import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.ProjectCatalog;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 目录权限不随成员关系改变。所有读、预览及写入均要求配置管理权限。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/config/catalog")
public class ProjectCatalogController {
    private final ProjectCatalogApplicationService service;

    @GetMapping("/groups")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Directory> groups() {
        return ApiResult.success(service.directory());
    }

    @PostMapping("/groups/save")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Receipt> save(@RequestBody ProjectCatalog.GroupEdit edit) {
        return ApiResult.success(service.saveGroup(edit));
    }

    @PostMapping("/groups/assign")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Receipt> assign(@RequestBody ProjectCatalog.Assignment assignment) {
        return ApiResult.success(service.assign(assignment));
    }

    @PostMapping("/groups/preview")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Migration> preview(@RequestBody ProjectCatalog.Removal removal) {
        return ApiResult.success(service.preview(removal));
    }

    @PostMapping("/groups/remove")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Receipt> remove(@RequestBody ProjectCatalog.Migration confirmation) {
        return ApiResult.success(service.remove(confirmation));
    }

    @GetMapping("/templates")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Library> library() {
        return ApiResult.success(service.library());
    }

    @PostMapping("/templates/detail")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<Detail> detail(@RequestBody ProjectCatalog.Selection selection) {
        return ApiResult.success(service.detail(selection));
    }

    @PostMapping("/templates/extract")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<Portable> extract(@RequestBody Extraction request) {
        return ApiResult.success(service.extract(request));
    }

    public record Document(String document) { }

    @PostMapping("/templates/check-target")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalogApplicationService.TargetResult> checkTarget(
            @RequestBody ProjectCatalogApplicationService.TargetCheck request) {
        return ApiResult.success(service.checkTarget(request));
    }

    @PostMapping("/templates/inspect")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<Portable> inspect(@RequestBody Document request) {
        return ApiResult.success(service.inspect(request.document()));
    }

    @PostMapping("/templates/publish")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Receipt> publish(@RequestBody Publication request) {
        return ApiResult.success(service.publish(request));
    }

    @PostMapping("/templates/disable")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<ProjectCatalog.Receipt> disable(@RequestBody Disable request) {
        return ApiResult.success(service.disable(request));
    }

    @ExceptionHandler(ConfigurationConflictException.class)
    ResponseEntity<ApiResult<Object>> conflict(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.CONFLICT, "CONFIG_PERSISTENCE_CONFLICT",
                "清单或模板版本已变化，请保留草稿并重新核对。", null);
    }

    @ExceptionHandler(ConfigurationCommitUncertainException.class)
    ResponseEntity<ApiResult<Object>> unknown(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.SERVICE_UNAVAILABLE, "CONFIG_COMMIT_UNCONFIRMED",
                "提交结果待核对，请只回读目录，不要重复提交。", new Uncertain("UNKNOWN"));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiResult<Object>> invalid(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.BAD_REQUEST, "CATALOG_INPUT_INVALID",
                "请核对层级、同级重名、本地来源、点表和模板格式（仅支持格式 1）。", null);
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<ApiResult<Object>> unavailable(HttpServletRequest request) {
        return ApiErrorResponseFactory.response(request, HttpStatus.SERVICE_UNAVAILABLE, "CATALOG_UNAVAILABLE",
                "配置目录暂不可用，请核对存储和审计状态。", null);
    }

    public record Uncertain(String committed) { }
}
