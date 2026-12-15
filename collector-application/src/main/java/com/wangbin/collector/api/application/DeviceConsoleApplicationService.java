package com.wangbin.collector.api.application;

import com.wangbin.collector.api.controller.dto.DeviceStatisticsResponse;
import com.wangbin.collector.api.controller.dto.DeviceOperationResponse;
import com.wangbin.collector.api.controller.dto.DeviceStatusResponse;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.collector.CollectionService;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeSnapshot;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.StartOperation;
import com.wangbin.collector.core.config.persistence.DeviceRecovery.Intent;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 设备控制台应用服务。
 *
 * <p>负责承接设备启停、重载和运行状态查询等控制台编排逻辑，控制器只保留路由和参数校验。</p>
 */
@Slf4j
@Service
public class DeviceConsoleApplicationService {

    private final CollectionService collectionService;
    private final DeviceIntentRecorder intentRecorder;

    @Autowired
    public DeviceConsoleApplicationService(CollectionService collectionService, DeviceIntentRecorder intentRecorder) {
        this.collectionService = collectionService;
        this.intentRecorder = intentRecorder;
    }

    /** 保留同包非容器调用；生产构造器必须接入显式意图记录。 */
    DeviceConsoleApplicationService(CollectionService collectionService) {
        this(collectionService, null);
    }

    /**
     * 启动指定设备采集。
     *
     * @param deviceId 本地设备唯一标识
     * @return 设备启动结果
     */
    public ApiResult<DeviceOperationResponse> startDevice(String deviceId) {
        return operate(deviceId, "START", request -> collectionService.startDevice(deviceId, request), "启动操作已完成，等待有效采集数据", "启动未完成，请检查设备配置、连接及运行资源");
    }

    /**
     * 启动本地临时设备采集。
     *
     * @param deviceId 本地设备唯一标识
     * @return 设备启动结果
     */
    public ApiResult<DeviceOperationResponse> startLocalDevice(String deviceId) {
        return operate(deviceId, "START_LOCAL", request -> collectionService.startLocalDevice(deviceId, request), "本地设备启动操作已完成，等待有效采集数据", "设备不是本地临时设备，或启动失败");
    }

    /**
     * 停止指定设备采集。
     *
     * @param deviceId 本地设备唯一标识
     * @return 设备停止结果
     */
    public ApiResult<DeviceOperationResponse> stopDevice(String deviceId) {
        return operate(deviceId, "STOP", ignored -> collectionService.stopDevice(deviceId), "设备已停止", "设备停止失败或已经停止");
    }

    private ApiResult<DeviceOperationResponse> operate(String deviceId, String action, Predicate<StartOperation> operation,
                                                        String successMessage, String failureMessage) {
        StartOperation request = StartOperation.create(deviceId);
        long acceptedAt = request.acceptedAt();
        String operationId = request.operationId();
        log.info("设备操作开始 operationId={} deviceId={} action={} source=USER", operationId, deviceId, action);
        try {
            Intent intent = "STOP".equals(action) ? Intent.STOP : Intent.START;
            var receipt = intentRecorder == null
                    ? new DeviceIntentRecorder.Result(operation.test(request), safeRuntimeSnapshot(deviceId), true)
                    : intentRecorder.execute(deviceId, intent, null, 0, request, () -> operation.test(request));
            boolean accepted = receipt.accepted();
            DeviceRuntimeSnapshot runtime = receipt.runtime();
            if (!receipt.recorded()) {
                successMessage = "操作已受理，但意图或回执未确认。请核对运行状态，不要自动重试或恢复。";
            }
            log.info("设备操作完成 operationId={} deviceId={} action={} source=USER accepted={} generation={} desiredState={} actualState={} configVersion={} deviceHealth={}",
                    operationId, deviceId, action, accepted, runtime == null ? null : runtime.generation(),
                    runtime == null ? null : runtime.desiredState(), runtime == null ? null : runtime.phase(),
                    runtime == null ? null : runtime.configVersion(), runtime == null ? null : runtime.deviceHealth());
            DeviceOperationResponse response = DeviceOperationResponse.builder().operationId(operationId)
                    .deviceId(deviceId).action(action).accepted(accepted).acceptedAt(acceptedAt)
                    .completedAt(System.currentTimeMillis()).runtime(runtime).build();
            ApiResult<DeviceOperationResponse> result = accepted
                    ? ApiResult.statusSuccess(successMessage, response)
                    : ApiResult.statusError(failureMessage, response);
            return result.withDeviceId(deviceId);
        } catch (Exception exception) {
            log.error("设备操作失败 operationId={} deviceId={} action={} source=USER", operationId, deviceId, action, exception);
            DeviceOperationResponse response = DeviceOperationResponse.builder().operationId(operationId)
                    .deviceId(deviceId).action(action).accepted(false).acceptedAt(acceptedAt)
                    .completedAt(System.currentTimeMillis()).runtime(safeRuntimeSnapshot(deviceId)).build();
            String message = "STOP".equals(action) ? "停止异常，请核对运行状态" : "启动异常，请核对运行状态";
            return ApiResult.statusError("DEVICE_OPERATION_UNKNOWN", message, response)
                    .withDeviceId(deviceId);
        }
    }
    private DeviceRuntimeSnapshot safeRuntimeSnapshot(String deviceId) {
        try {
            return collectionService.getDeviceRuntimeSnapshot(deviceId);
        } catch (Exception exception) {
            log.warn("获取设备运行快照失败，继续返回操作结果，设备={}", deviceId, exception);
            return null;
        }
    }


    public ApiResult<Object> reloadAllDevices() {
        try {
            collectionService.reloadAllDevices();
            return ApiResult.statusSuccess("已触发设备重新加载", null);
        } catch (Exception exception) {
            log.error("重新加载所有设备失败", exception);
            return ApiResult.statusError("重新加载异常: " + exception.getMessage(), null);
        }
    }

    /**
     * 查询指定设备采集器状态。
     *
     * @param deviceId 本地设备唯一标识
     * @return 设备状态响应
     */
    public ApiResult<DeviceStatusResponse> getDeviceStatus(String deviceId) {
        try {
            Map<String, Object> status = collectionService.getDeviceStatus(deviceId);
            return ApiResult.deviceSuccessData(deviceId, DeviceStatusResponse.from(status));
        } catch (Exception exception) {
            log.error("获取设备状态失败，设备={}", deviceId, exception);
            return ApiResult.<DeviceStatusResponse>statusError("获取状态失败: " + exception.getMessage(), null)
                    .withDeviceId(deviceId);
        }
    }

    /**
     * 查询全部采集统计。
     *
     * @return 全部采集统计响应
     */
    public ApiResult<Map<String, DeviceStatisticsResponse>> getAllStatistics() {
        try {
            Map<String, Map<String, Object>> stats = collectionService.getAllStatistics();
            return ApiResult.statusSuccess(null, toStatisticsResponses(stats));
        } catch (Exception exception) {
            log.error("获取采集统计失败", exception);
            return ApiResult.statusError("获取统计异常: " + exception.getMessage(), null);
        }
    }

    /**
     * 查询正在运行的设备列表。
     *
     * @return 正在运行的设备列表响应
     */
    public ApiResult<List<String>> getRunningDevices() {
        try {
            List<String> devices = collectionService.getRunningDevices();
            return ApiResult.statusSuccess(null, devices).withCount(devices.size());
        } catch (Exception exception) {
            log.error("获取运行设备列表失败", exception);
            return ApiResult.statusError("获取设备列表异常: " + exception.getMessage(), null);
        }
    }

    public ApiResult<DeviceRuntimeSnapshot> getDeviceRuntimeSnapshot(String deviceId) {
        try {
            return ApiResult.statusSuccess(null, collectionService.getDeviceRuntimeSnapshot(deviceId));
        } catch (Exception exception) {
            log.error("获取设备运行快照失败，设备={}", deviceId, exception);
            return ApiResult.statusError("获取设备运行快照异常: " + exception.getMessage(), null);
        }
    }

    /** 查询全部设备运行快照。 */
    public ApiResult<List<DeviceRuntimeSnapshot>> getDeviceRuntimeSnapshots() {
        try {
            List<DeviceRuntimeSnapshot> snapshots = collectionService.getDeviceRuntimeSnapshots();
            return ApiResult.statusSuccess(null, snapshots).withCount(snapshots.size());
        } catch (Exception exception) {
            log.error("获取设备运行快照失败", exception);
            return ApiResult.statusError("获取设备运行快照异常: " + exception.getMessage(), null);
        }
    }

    /**
     * 查询指定设备是否正在运行。
     *
     * @param deviceId 本地设备唯一标识
     * @return 设备运行状态响应
     */
    public ApiResult<Object> isDeviceRunning(String deviceId) {
        try {
            boolean running = collectionService.isDeviceRunning(deviceId);
            return ApiResult.deviceSuccessData(deviceId, null).withRunning(running);
        } catch (Exception exception) {
            log.error("查询设备运行状态失败，设备={}", deviceId, exception);
            return ApiResult.deviceError(deviceId, "查询运行状态异常: " + exception.getMessage());
        }
    }

    private Map<String, DeviceStatisticsResponse> toStatisticsResponses(Map<String, Map<String, Object>> stats) {
        Map<String, DeviceStatisticsResponse> responses = new LinkedHashMap<>();
        if (stats == null || stats.isEmpty()) {
            return responses;
        }
        stats.forEach((deviceId, value) -> responses.put(deviceId, DeviceStatisticsResponse.from(value)));
        return responses;
    }
}
