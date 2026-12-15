package com.wangbin.collector.api.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.api.application.ControlCommandApplicationService;
import com.wangbin.collector.api.application.ControlCommandApplicationService.Caller;
import com.wangbin.collector.api.application.ControlCommandApplicationService.Stage;
import com.wangbin.collector.api.controller.dto.BatchPointWriteResponse;
import com.wangbin.collector.api.controller.dto.ControlPreview;
import com.wangbin.collector.api.controller.dto.DeviceCommandRequest;
import com.wangbin.collector.api.controller.dto.DeviceCommandResponse;
import com.wangbin.collector.api.controller.dto.PointWriteRequest;
import com.wangbin.collector.api.controller.dto.PointWriteResultResponse;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.common.web.result.ResultCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/** 每个操作独立核对当前认证主体；预检与执行使用相同的解析边界，不信任客户端的授权或修订声明。 */
@RestController
@RequestMapping(value = "/api/control/device/{deviceId}", consumes = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
public class ControlController {
    /** 仅供请求审计读取的安全操作标识，绝非一次性确认凭据。 */
    public static final String ATTR_OPERATION_ID = ControlController.class.getName() + ".operationId";
    /** 供请求审计读取的业务结果，不应把 HTTP 200 当作设备执行成功。 */
    public static final String ATTR_OUTCOME = ControlController.class.getName() + ".outcome";
    /** 批量最多十六个点位，限制分块请求与声明长度，避免无限制反序列化。 */
    private static final int MAX_BYTES = 16 * 1024;
    /** 仅控制接口使用严格解析，不修改全局对象映射器。 */
    private static final ObjectMapper CONTROL_JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final ControlCommandApplicationService controls;

    /** 单点预检，仅按稳定点位 ID 解析。 */
    @PostMapping("/point/{pointRef}/preview")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> previewPoint(@PathVariable String deviceId, @PathVariable String pointRef,
                                     HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, PointWriteRequest.class,
                (caller, body) -> controls.writePoint(caller, deviceId, pointRef, body, Stage.PREVIEW));
    }

    /** 保留原执行路径，缺失确认禁止执行。 */
    @PostMapping("/point/{pointRef}")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> writePoint(@PathVariable String deviceId, @PathVariable String pointRef,
                                   HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, PointWriteRequest.class,
                (caller, body) -> controls.writePoint(caller, deviceId, pointRef, body, Stage.EXECUTE));
    }

    /** 校验整批目标及拟写值，不触发写入。 */
    @PostMapping("/points/preview")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> previewPoints(@PathVariable String deviceId, HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, PointWriteRequest.class,
                (caller, body) -> controls.writePoints(caller, deviceId, body, Stage.PREVIEW));
    }

    /** 消费原批次确认，不自动拆出新的请求重试。 */
    @PostMapping("/points")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> writePoints(@PathVariable String deviceId, HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, PointWriteRequest.class,
                (caller, body) -> controls.writePoints(caller, deviceId, body, Stage.EXECUTE));
    }

    /** 固定协议命令预检。 */
    @PostMapping("/command/preview")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> previewCommand(@PathVariable String deviceId, HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, DeviceCommandRequest.class,
                (caller, body) -> controls.executeCommand(caller, deviceId, body, Stage.PREVIEW));
    }

    /** 仅执行与预检一致的既有命令。 */
    @PostMapping("/command")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> executeCommand(@PathVariable String deviceId, HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, DeviceCommandRequest.class,
                (caller, body) -> controls.executeCommand(caller, deviceId, body, Stage.EXECUTE));
    }

    /** 复核原确认是否仍有效，不触发控制。 */
    @PostMapping("/check")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> check(@PathVariable String deviceId, HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, Check.class, (caller, body) -> controls.check(caller, deviceId, body.confirmation()));
    }

    /** 弹窗关闭仅撤销同主体、同设备的未消费确认，不提供执行或重试语义。 */
    @PostMapping("/cancel")
    @RequireScope(AuthScope.DEVICE_WRITE)
    public ApiResult<?> cancel(@PathVariable String deviceId, HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, Check.class, (caller, body) -> controls.cancel(caller, deviceId, body.confirmation()));
    }

    private record Check(String confirmation) {
        @Override public String toString() { return "控制确认[已隐藏]"; }
    }

    private <T> ApiResult<?> handle(HttpServletRequest request, HttpServletResponse response, Class<T> type,
                                    BiFunction<Caller, T, ApiResult<?>> action) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        request.setAttribute(ATTR_OUTCOME, "CONTROL_REJECTED");
        var principal = AuthFilter.currentPrincipal(request);
        if (principal == null || principal.getScopes() == null || !principal.getScopes().contains(AuthScope.DEVICE_WRITE)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return ApiResult.error(HttpServletResponse.SC_FORBIDDEN, "当前身份不可执行设备控制");
        }
        Caller actor = new Caller(principal.getActorId(), principal.getScopes().stream()
                .map(AuthScope::name).collect(Collectors.toUnmodifiableSet()));
        T body;
        try {
            if (request.getContentLengthLong() > MAX_BYTES) return invalidBody();
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) return invalidBody();
            body = CONTROL_JSON.readValue(bytes, type);
            if (body == null || (body instanceof Check check && (check.confirmation() == null
                    || check.confirmation().length() != 36))) return invalidBody();
        } catch (IOException | IllegalArgumentException invalid) {
            return invalidBody();
        }
        request.setAttribute(ATTR_OUTCOME, "CONTROL_UNKNOWN");
        ApiResult<?> result = action.apply(actor, body);
        Object data = result.getData();
        if (data instanceof ControlPreview preview) request.setAttribute(ATTR_OPERATION_ID, preview.operationId());
        if (data instanceof PointWriteResultResponse single) request.setAttribute(ATTR_OPERATION_ID, single.getOperationId());
        if (data instanceof BatchPointWriteResponse batch) request.setAttribute(ATTR_OPERATION_ID, batch.getOperationId());
        if (data instanceof DeviceCommandResponse command) request.setAttribute(ATTR_OPERATION_ID, command.getOperationId());
        if (data instanceof ControlCommandApplicationService.Unconfirmed unknown) request.setAttribute(ATTR_OPERATION_ID, unknown.operationId());
        if (data instanceof String checked) request.setAttribute(ATTR_OPERATION_ID, checked);
        request.setAttribute(ATTR_OUTCOME, result.getMachineCode() != null ? result.getMachineCode()
                : data instanceof ControlPreview ? "CONTROL_PREVIEW" : "CONTROL_CHECK");
        return result;
    }

    private ApiResult<?> invalidBody() {
        ApiResult<?> result = ApiResult.error(ResultCode.PARAM_ERROR.getCode(), "控制请求过大、字段重复或格式不正确");
        result.setMachineCode("CONTROL_REJECTED");
        return result;
    }
}
