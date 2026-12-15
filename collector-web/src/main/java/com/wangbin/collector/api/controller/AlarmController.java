package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.AlarmLifecycleApplicationService;
import com.wangbin.collector.api.controller.dto.AlarmLifecycleResponse;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.api.error.ApiErrorResponseFactory;
import com.wangbin.collector.api.exception.AlarmQueryValidationException;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.core.alarm.AlarmNotificationPolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 告警生命周期查询接口；确认仍由运维接口处理。 */
@RestController
@RequestMapping("/api/alarms")
@RequireScope(AuthScope.VIEW)
@RequiredArgsConstructor
public class AlarmController {
    private final AlarmLifecycleApplicationService service;

    /** 查询触发告警并叠加恢复和确认状态。 */
    @GetMapping
    public ApiResult<AlarmLifecycleResponse> query(@RequestParam(required = false) String deviceId,
                                                   @RequestParam(required = false) String pointId,
                                                   @RequestParam(required = false) String pointCode,
                                                   @RequestParam(required = false) String ruleId,
                                                   @RequestParam(required = false) String level,
                                                   @RequestParam(required = false) String state,
                                                   @RequestParam(required = false) Long startTs,
                                                   @RequestParam(required = false) Long endTs,
                                                   @RequestParam(required = false) Integer limit) {
        return ApiResult.statusSuccess("告警查询成功", service.query(deviceId, pointId, pointCode, ruleId,
                level, state, startTs, endTs, limit));
    }

    /** 读取独立维护、风暴快照，不以历史关闭替代运行状态。 */
    @GetMapping("/notifications")
    public ApiResult<AlarmNotificationPolicy.Overview> notifications(@RequestParam(required = false) String deviceId) {
        return ApiResult.statusSuccess("通知状态读取成功", service.overview(deviceId));
    }

    /** 操作对象只能是现有活动告警，或按原租约标识撤销。 */
    public record Maintenance(@NotBlank @Size(max = 64) String revision, @Size(max = 64) String cancelId,
                              @Size(max = 128) String alarmId, @Size(max = 128) String deviceId,
                              @Size(max = 128) String pointId, @Size(max = 128) String ruleId,
                              @Size(max = 160) String reason, Integer minutes) { }

    @PostMapping("/maintenance")
    @RequireScope(AuthScope.CONFIG_MANAGE)
    public ResponseEntity<ApiResult<AlarmNotificationPolicy.Lease>> maintain(
            @Valid @RequestBody Maintenance input,
            @RequestAttribute(AuthFilter.ATTR_PRINCIPAL) AuthFilter.AuthPrincipal principal,
            HttpServletRequest request) {
        if (!principal.getScopes().contains(AuthScope.ALARM_ACK) || !principal.getScopes().contains(AuthScope.CONFIG_MANAGE)
                || !principal.getScopes().contains(AuthScope.VIEW) || principal.getActorId() == null
                || principal.getActorId().isBlank()) {
            return ApiErrorResponseFactory.response(request, HttpStatus.FORBIDDEN, "PERMISSION_DENIED",
                    "维护须同时具备查看、告警确认及配置管理权限", null);
        }
        String reason = input.reason() == null ? "" : input.reason().strip();
        int minutes = input.minutes() == null ? 0 : input.minutes();
        if (input.cancelId() == null) {
            if (blank(input.alarmId()) || blank(input.deviceId()) || blank(input.pointId()) || blank(input.ruleId())
                    || reason.isBlank() || reason.chars().anyMatch(Character::isISOControl) || minutes < 1 || minutes > 1440) {
                throw new AlarmQueryValidationException("请选择活动告警，填写单行维护原因和 1 至 1440 分钟的期限");
            }
        } else if (input.cancelId().isBlank() || input.alarmId() != null || input.deviceId() != null
                || input.pointId() != null || input.ruleId() != null || input.reason() != null || input.minutes() != null) {
            throw new AlarmQueryValidationException("撤销仅需原维护标识及所读版本");
        }
        try {
            var result = service.maintain(input.revision(), principal.getActorId(), "VIEW+ALARM_ACK+CONFIG_MANAGE",
                    input.cancelId(), input.alarmId(), input.deviceId(), input.pointId(), input.ruleId(), reason, minutes);
            return ResponseEntity.ok(ApiResult.statusSuccess("维护状态已更新", result));
        } catch (AlarmNotificationPolicy.Conflict conflict) {
            return ApiErrorResponseFactory.response(request, HttpStatus.CONFLICT, "ALARM_CONFLICT",
                    "维护记录或目标已变化、不可静默或容量已满，请重新核对", null);
        } catch (RuntimeException failure) {
            return ApiErrorResponseFactory.response(request, HttpStatus.SERVICE_UNAVAILABLE, "ALARM_MAINTENANCE_UNKNOWN",
                    "无法核实维护结果，请回读维护记录，不要重复提交", null);
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
