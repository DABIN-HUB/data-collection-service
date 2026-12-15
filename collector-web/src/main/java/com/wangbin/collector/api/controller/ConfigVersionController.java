package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.ConfigVersionApplicationService;

import com.wangbin.collector.api.controller.dto.ConfigChange.*;
import com.wangbin.collector.api.controller.dto.LocalDeviceConfigResponse;
import com.wangbin.collector.api.exception.ConfigApiException;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

import org.springframework.web.bind.annotation.*;

/** 受控配置变更。主体只从既有认证链取得；回退与启动另验独立授权。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/config/device/{deviceId}")
public class ConfigVersionController {
    private final ConfigVersionApplicationService changes;

    @GetMapping("/versions")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<History> versions(@PathVariable String deviceId) {
        return ApiResult.statusSuccess("本地配置版本", changes.history(deviceId));
    }

    @GetMapping("/versions/{revision}/diff")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<Impact> diff(@PathVariable String deviceId, @PathVariable long revision,
                                  @RequestParam long baseRevision, @RequestParam(required = false) Long fromRevision) {
        return ApiResult.statusSuccess("配置差异", changes.diff(deviceId, baseRevision, fromRevision, revision));
    }

    @GetMapping("/versions/semantics")
    @RequireScope(AuthScope.VIEW)
    public ApiResult<Semantics> semantics(@PathVariable String deviceId, @RequestParam String pointId) {
        return ApiResult.statusSuccess("点位语义证据", changes.semantics(deviceId, pointId));
    }

    @PostMapping("/changes/preview")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<Preview> preview(@PathVariable String deviceId, @RequestBody Request change,
                                      HttpServletRequest request) {
        return ApiResult.statusSuccess("变更预览，尚未保存", changes.preview(deviceId, change, actor(request, change)));
    }

    @PostMapping("/changes/commit")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ApiResult<LocalDeviceConfigResponse> commit(@PathVariable String deviceId, @RequestBody Request change,
                                                       HttpServletRequest request) {
        return changes.commit(deviceId, change, actor(request, change));
    }

    private String actor(HttpServletRequest request, Request change) {
        var principal = AuthFilter.currentPrincipal(request);
        if (principal == null || !principal.getScopes().contains(AuthScope.CONFIG_MANAGE)
                || change.kind() == Kind.RESTORE && !principal.getScopes().contains(AuthScope.CONFIG_RESTORE)
                || change.startAfterSave() && !principal.getScopes().contains(AuthScope.DEVICE_CONTROL)) {
            throw new ConfigApiException(HttpStatus.FORBIDDEN, "当前主体没有本次配置操作权限", null);
        }
        return principal.getActorId();
    }

}
