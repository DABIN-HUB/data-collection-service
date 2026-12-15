package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.common.web.result.ResultCode;
import com.wangbin.collector.core.config.protocol.ProtocolAddressPlanning;
import com.wangbin.collector.core.config.protocol.ProtocolFieldConfig;
import com.wangbin.collector.core.config.protocol.ProtocolSchema;
import com.wangbin.collector.core.config.protocol.ProtocolSchemaService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 为可视化控制台提供协议元数据接口。
 */
@RestController
@RequestMapping("/api/protocols")
@RequiredArgsConstructor
public class ProtocolController {

    private final ProtocolSchemaService protocolSchemaService;

    /**
     * 查询并返回业务数据。
     */
    @GetMapping
    public ApiResult<List<ProtocolSchema>> listProtocols() {
        return ApiResult.success(protocolSchemaService.getAllSchemas());
    }

    @GetMapping("/{protocol}")
    public ApiResult<ProtocolSchema> getProtocol(@PathVariable String protocol) {
        return protocolSchemaService.getSchema(protocol)
                .map(ApiResult::success)
                .orElseGet(() -> ApiResult.error(ResultCode.DATA_NOT_FOUND.getCode(),
                        "不支持的协议: " + protocol));
    }

    /** 仅校验并返回预览，不读取设备、不写入配置、不启动采集。 */
    @RequireScope(AuthScope.CONFIG_MANAGE)
    @PostMapping("/{protocol}/address-plan")
    public ApiResult<ProtocolAddressPlanning.Result> planPointAddresses(
            @PathVariable String protocol, @RequestBody ProtocolAddressPlanning.Request input) {
        try {
            return ApiResult.success(protocolSchemaService.planPointAddresses(protocol, input));
        } catch (IllegalArgumentException failure) {
            return ApiResult.error(ResultCode.PARAM_ERROR.getCode(), failure.getMessage());
        }
    }

    @GetMapping("/{protocol}/fields")
    public ApiResult<List<ProtocolFieldConfig>> getConnectionFields(@PathVariable String protocol) {
        if (protocolSchemaService.getSchema(protocol).isEmpty()) {
            return ApiResult.error(ResultCode.DATA_NOT_FOUND.getCode(), "不支持的协议: " + protocol);
        }
        return ApiResult.success(protocolSchemaService.getConnectionFields(protocol));
    }
}
