package com.wangbin.collector.api.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wangbin.collector.api.application.debug.DeviceDebug;
import com.wangbin.collector.api.application.debug.DeviceDebugApplicationService;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** 诊断请求不接受任意连接对象；票据不放入地址，不使用客户端提交的操作者身份。 */
@RestController
@RequiredArgsConstructor
@RequestMapping(value = "/api/device-debug", consumes = MediaType.APPLICATION_JSON_VALUE)
public class DeviceDebugController {
    /** 请求体硬上限，包含选中点表与有限选项。 */
    private static final int BODY_LIMIT = 32768;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    private final DeviceDebugApplicationService service;

    @PostMapping("/submit")
    @RequireScope(AuthScope.DEVICE_DEBUG)
    public ApiResult<DeviceDebug.Snapshot> submit(HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, true, false);
    }

    @PostMapping("/progress")
    @RequireScope(AuthScope.DEVICE_DEBUG)
    public ApiResult<DeviceDebug.Snapshot> progress(HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, false, false);
    }

    @PostMapping("/cancel")
    @RequireScope(AuthScope.DEVICE_DEBUG)
    public ApiResult<DeviceDebug.Snapshot> cancel(HttpServletRequest request, HttpServletResponse response) {
        return handle(request, response, false, true);
    }

    private ApiResult<DeviceDebug.Snapshot> handle(HttpServletRequest request, HttpServletResponse response,
                                                   boolean submit, boolean cancel) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        var principal = AuthFilter.currentPrincipal(request);
        if (principal == null || !principal.getScopes().contains(AuthScope.DEVICE_DEBUG)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return ApiResult.error(403, "需要独立的设备调试授权。");
        }
        try {
            if (request.getQueryString() != null || request.getContentLengthLong() > BODY_LIMIT) {
                return ApiResult.error(400, "请移除查询参数并缩小请求。");
            }
            byte[] body = request.getInputStream().readNBytes(BODY_LIMIT + 1);
            if (body.length > BODY_LIMIT) return ApiResult.error(400, "调试请求过大，请缩小批次。");
            String actor = principal.getActorId();
            return ApiResult.success(submit ? service.submit(actor, JSON.readValue(body, DeviceDebug.Request.class))
                    : service.progress(actor, JSON.readValue(body, DeviceDebug.Ticket.class), cancel));
        } catch (DeviceDebug.Rejected denied) {
            return ApiResult.error(400, denied.getMessage());
        } catch (IOException | RuntimeException invalid) {
            return ApiResult.error(400, "调试请求无效或不可受理，请核对字段与任务状态。");
        }
    }
}
