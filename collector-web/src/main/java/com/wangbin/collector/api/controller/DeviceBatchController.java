package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.DeviceBatchApplicationService;
import com.wangbin.collector.api.application.DeviceBatchApplicationService.Action;
import com.wangbin.collector.api.application.DeviceBatchApplicationService.Page;
import com.wangbin.collector.api.application.DeviceBatchApplicationService.Receipt;
import com.wangbin.collector.api.application.DeviceBatchApplicationService.Target;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.DeviceBatchAuthorization;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.api.validation.ApiValidationConstants;
import com.wangbin.collector.common.web.result.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 逐台请求保留认证、审计和独立回执，读取清单绝不触发采集。 */
@Validated
@RestController
@RequestMapping("/api/device")
@RequireScope(AuthScope.VIEW)
@RequiredArgsConstructor
public class DeviceBatchController {
    private final DeviceBatchApplicationService application;
    private final DeviceBatchAuthorization authorization;

    @GetMapping("/batch")
    @RequireScope(AuthScope.DEVICE_CONTROL)
    public ResponseEntity<ApiResult<Page>> page(@RequestParam(defaultValue = "") @Size(max = 256) String after,
                                                 HttpServletRequest request) {
        try {
            Page page = application.page(after, AuthFilter.currentPrincipal(request).getActorId(), authorization.forRequest(request));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResult.statusSuccess(null, page));
        } catch (RuntimeException unavailable) {
            return ResponseEntity.status(503).body(ApiResult.statusError("RECOVERY_UNAVAILABLE", "恢复清单暂不可用", null));
        }
    }

    @PostMapping("/{deviceId}/batch/{action}")
    @RequireScope(AuthScope.DEVICE_CONTROL)
    public ResponseEntity<ApiResult<Receipt>> execute(
            @PathVariable @Pattern(regexp = ApiValidationConstants.DEVICE_ID_PATTERN) String deviceId,
            @PathVariable Action action, @RequestBody Target expected, HttpServletRequest request) {
        Receipt result = application.execute(deviceId, action, expected, authorization.forRequest(request));
        int status = switch (result.status()) {
            case NOT_EXECUTED -> 429;
            case REJECTED, FAILED -> 409;
            case UNKNOWN -> 503;
            default -> 200;
        };
        ApiResult<Receipt> response = status == 200 ? ApiResult.statusSuccess(result.message(), result)
                : ApiResult.statusError("DEVICE_BATCH_" + result.status(), result.message(), result);
        return ResponseEntity.status(status).body(response.withDeviceId(deviceId));
    }
}
