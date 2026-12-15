package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.ConfigConsoleApplicationService;
import com.wangbin.collector.api.controller.dto.ConfigDeviceListResponse;
import com.wangbin.collector.api.controller.dto.ConfigDiffResponse;
import com.wangbin.collector.api.controller.dto.ConfigExportResponse;
import com.wangbin.collector.api.controller.dto.ConfigImportRequest;
import com.wangbin.collector.api.controller.dto.ConfigImportResult;
import com.wangbin.collector.api.controller.dto.ConfigSummaryResponse;
import com.wangbin.collector.api.controller.dto.ConfigSyncStatusResponse;
import com.wangbin.collector.api.controller.dto.DeviceConfigBundleRequest;
import com.wangbin.collector.api.controller.dto.DeviceConfigBundleResponse;
import com.wangbin.collector.api.controller.dto.DeviceConfigCommitResponse;
import com.wangbin.collector.api.controller.dto.DeviceConfigDetailResponse;
import com.wangbin.collector.api.controller.dto.DeviceConfigValidationResponse;
import com.wangbin.collector.api.controller.dto.DeviceConnectionConfigResponse;
import com.wangbin.collector.api.controller.dto.DeviceIdResponse;
import com.wangbin.collector.api.controller.dto.DevicePointConfigResponse;
import com.wangbin.collector.api.controller.dto.LocalDeviceConfigRequest;
import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.config.AuthScope;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.wangbin.collector.api.controller.dto.LocalDeviceConfigResponse;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.common.web.result.ApiResult;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 配置治理控制器。
 *
 * <p>只负责配置管理 HTTP 路由和参数绑定，具体配置编排由应用服务处理。</p>
 */
@RestController
@RequestMapping("/api/config")
@RequiredArgsConstructor
public class ConfigController {

    private final ConfigConsoleApplicationService configConsoleApplicationService;

    /**
     * 查询配置管理概览。
     *
     * @return 配置管理概览响应
     */
    @GetMapping("/summary")
    public ApiResult<ConfigSummaryResponse> getSummary() {
        return configConsoleApplicationService.getSummary();
    }

    /**
     * 查询全部设备配置。
     *
     * @return 设备配置列表响应
     */
    @GetMapping("/devices")
    public ApiResult<ConfigDeviceListResponse> getAllDevices() {
        return configConsoleApplicationService.getAllDevices();
    }

    /**
     * 创建本地临时设备。
     *
     * @param request 本地临时设备配置
     * @return 保存结果
     */
    @PostMapping("/local/devices")
    public ApiResult<LocalDeviceConfigResponse> createLocalDevice(
            @Valid @RequestBody LocalDeviceConfigRequest request) {
        if (!canStartAfterSave(request)) return ApiResult.error(403, "保存并启动需要独立的采集启停权限，未保存配置");
        return configConsoleApplicationService.createLocalDevice(request);
    }

    /**
     * 更新本地临时设备。
     *
     * @param deviceId 本地设备唯一标识
     * @param request 本地临时设备配置
     * @return 保存结果
     */
    @PutMapping("/local/device/{deviceId}")
    public ApiResult<LocalDeviceConfigResponse> updateLocalDevice(@PathVariable String deviceId,
                                                                    @Valid @RequestBody LocalDeviceConfigRequest request) {
        if (!canStartAfterSave(request)) return ApiResult.error(403, "保存并启动需要独立的采集启停权限，未保存配置");
        return configConsoleApplicationService.updateLocalDevice(deviceId, request);
    }

    /** 开始写入前拦截组合操作，防止仅有配置权限的旧客户端借保存请求启动设备。 */
    private boolean canStartAfterSave(LocalDeviceConfigRequest request) {
        if (!request.isStartAfterSave()) return true;
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return false;
        var principal = AuthFilter.currentPrincipal(attributes.getRequest());
        return principal != null && principal.getScopes().contains(AuthScope.DEVICE_CONTROL);
    }

    /**
     * 查询本地临时设备配置。
     *
     * @param deviceId 本地设备唯一标识
     * @return 本地临时设备配置响应
     */
    @GetMapping("/local/device/{deviceId}")
    public ApiResult<LocalDeviceConfigResponse> getLocalDevice(@PathVariable String deviceId) {
        return configConsoleApplicationService.getLocalDevice(deviceId);
    }

    /**
     * 删除本地临时设备。
     *
     * @param deviceId 本地设备唯一标识
     * @return 删除结果
     */
    @DeleteMapping("/local/device/{deviceId}")
    public ApiResult<DeviceIdResponse> deleteLocalDevice(@PathVariable String deviceId,
            @RequestParam(value = "baseRevision", required = false) Long baseRevision) {
        return configConsoleApplicationService.deleteLocalDevice(deviceId, baseRevision);
    }

    /**
     * 查询单设备本地和远端配置。
     *
     * @param deviceId 本地设备唯一标识
     * @return 设备配置详情响应
     */
    @GetMapping("/device/{deviceId}")
    public ApiResult<DeviceConfigDetailResponse> getDevice(@PathVariable String deviceId) {
        return configConsoleApplicationService.getDevice(deviceId);
    }

    @GetMapping("/device/{deviceId}/bundle")
    public ApiResult<DeviceConfigBundleResponse> getDeviceBundle(@PathVariable String deviceId) {
        return configConsoleApplicationService.getDeviceBundle(deviceId);
    }

    @PostMapping("/device/{deviceId}/bundle/validate")
    public ApiResult<DeviceConfigValidationResponse> validateDeviceBundle(
            @PathVariable String deviceId, @Valid @RequestBody DeviceConfigBundleRequest request) {
        return configConsoleApplicationService.validateDeviceBundle(deviceId, request);
    }

    @PutMapping("/device/{deviceId}/bundle")
    public ApiResult<DeviceConfigCommitResponse> commitDeviceBundle(
            @PathVariable String deviceId, @Valid @RequestBody DeviceConfigBundleRequest request) {
        return configConsoleApplicationService.commitDeviceBundle(deviceId, request);
    }
    @GetMapping("/device/{deviceId}/points")
    public ApiResult<DevicePointConfigResponse> getDevicePoints(@PathVariable String deviceId,
                                                                  @RequestParam(value = "includeAdaptive", defaultValue = "false")
                                                                  boolean includeAdaptive) {
        return configConsoleApplicationService.getDevicePoints(deviceId, includeAdaptive);
    }

    /**
     * 查询设备连接配置。
     *
     * @param deviceId 本地设备唯一标识
     * @return 已脱敏的连接配置响应
     */
    @GetMapping("/device/{deviceId}/connection")
    public ApiResult<DeviceConnectionConfigResponse> getDeviceConnection(@PathVariable String deviceId) {
        return configConsoleApplicationService.getDeviceConnection(deviceId);
    }

    /**
     * 查询本地和远端配置差异。
     *
     * @param deviceId 本地设备唯一标识
     * @return 配置差异响应
     */
    @GetMapping("/device/{deviceId}/diff")
    public ApiResult<ConfigDiffResponse> diff(@PathVariable String deviceId) {
        return configConsoleApplicationService.diff(deviceId);
    }

    /**
     * 更新设备基础配置。
     *
     * @param deviceId 本地设备唯一标识
     * @param device 设备基础配置
     * @return 更新结果
     */
    @PutMapping("/device/{deviceId}")
    public ApiResult<DeviceIdResponse> updateDevice(@PathVariable String deviceId,
                                                      @RequestBody DeviceInfo device,
                                                      @RequestParam(value = "baseRevision", required = false) Long baseRevision) {
        return configConsoleApplicationService.updateDevice(deviceId, device, baseRevision);
    }

    /**
     * 更新设备点位配置。
     *
     * @param deviceId 本地设备唯一标识
     * @param points 点位配置列表
     * @return 更新结果
     */
    @PutMapping("/device/{deviceId}/points")
    public ApiResult<DeviceIdResponse> updatePoints(@PathVariable String deviceId,
                                                      @RequestBody List<DataPoint> points,
                                                      @RequestParam(value = "baseRevision", required = false) Long baseRevision) {
        return configConsoleApplicationService.updatePoints(deviceId, points, baseRevision);
    }

    /**
     * 更新设备连接配置。
     *
     * @param deviceId 本地设备唯一标识
     * @param connection 连接配置
     * @return 更新结果
     */
    @PutMapping("/device/{deviceId}/connection")
    public ApiResult<DeviceIdResponse> updateConnection(@PathVariable String deviceId,
                                                          @RequestBody DeviceConnection connection,
                                                          @RequestParam(value = "baseRevision", required = false) Long baseRevision) {
        return configConsoleApplicationService.updateConnection(deviceId, connection, baseRevision);
    }

    /**
     * 刷新指定设备配置缓存。
     *
     * @param deviceId 本地设备唯一标识
     * @return 刷新结果
     */
    @PostMapping("/device/{deviceId}/refresh")
    public ApiResult<DeviceIdResponse> refreshDevice(@PathVariable String deviceId) {
        return configConsoleApplicationService.refreshDevice(deviceId);
    }

    /**
     * 清空指定设备配置缓存。
     *
     * @param deviceId 本地设备唯一标识
     * @return 清理结果
     */
    @PostMapping("/device/{deviceId}/clear")
    public ApiResult<DeviceIdResponse> clearDevice(@PathVariable String deviceId) {
        return configConsoleApplicationService.clearDevice(deviceId);
    }

    /**
     * 触发全量配置同步。
     *
     * @return 同步触发结果
     */
    @PostMapping("/sync")
    public ApiResult<Object> triggerFullSync() {
        return configConsoleApplicationService.triggerFullSync();
    }

    /**
     * 触发指定类型配置同步。
     *
     * @param type 同步类型
     * @param deviceId 可选设备标识
     * @return 同步触发结果
     */
    @PostMapping("/sync/{type}")
    public ApiResult<DeviceIdResponse> triggerPartialSync(@PathVariable String type,
                                                            @RequestParam(value = "deviceId", required = false)
                                                            String deviceId) {
        return configConsoleApplicationService.triggerPartialSync(type, deviceId);
    }

    /**
     * 查询配置同步状态。
     *
     * @return 配置同步状态响应
     */
    @GetMapping("/sync/status")
    public ApiResult<ConfigSyncStatusResponse> getSyncStatus() {
        return configConsoleApplicationService.getSyncStatus();
    }

    /**
     * 导出当前设备配置。
     *
     * @return 配置导出响应
     */
    @GetMapping("/export")
    public ApiResult<ConfigExportResponse> exportConfigs() {
        return configConsoleApplicationService.exportConfigs();
    }

    /**
     * 导入设备配置。
     *
     * @param request 配置导入请求
     * @return 配置导入结果
     */
    @PostMapping("/import")
    public ApiResult<ConfigImportResult> importConfigs(@Valid @RequestBody ConfigImportRequest request) {
        return configConsoleApplicationService.importConfigs(request);
    }
}
