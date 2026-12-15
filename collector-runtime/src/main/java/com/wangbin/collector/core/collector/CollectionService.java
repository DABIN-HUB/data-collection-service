package com.wangbin.collector.core.collector;

import com.wangbin.collector.core.collector.scheduler.CollectionScheduler;
import com.wangbin.collector.core.collector.runtime.RuntimeStateCoordinator;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.StartOperation;
import com.wangbin.collector.core.collector.statistics.CollectionStatistics;
import com.wangbin.collector.core.config.manager.ConfigManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeSnapshot;

/**
 * 统一采集服务门面。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectionService {

    private final CollectionScheduler collectionScheduler;
    private final CollectionStatistics collectionStatistics;
    private final ConfigManager configManager;
    private final RuntimeStateCoordinator runtimeStateCoordinator;

    /**
     * 处理组件生命周期。
     */
    public boolean startDevice(String deviceId) {
        return startDevice(deviceId, null);
    }

    public boolean startDevice(String deviceId, StartOperation operation) {
        if (configManager.isPersistedConfigurationDevice(deviceId)) {
            return scheduleStart(deviceId, operation);
        }
        boolean prepared = configManager.refreshDeviceConfig(deviceId);
        if (!prepared) {
            log.warn("设备 {} 配置重载失败，跳过启动", deviceId);
            return false;
        }
        return scheduleStart(deviceId, operation);
    }

    private boolean scheduleStart(String deviceId, StartOperation operation) {
        return operation == null ? collectionScheduler.startDevice(deviceId) : collectionScheduler.startDevice(deviceId, operation);
    }

    /**
     * 启动本地临时设备；完整运行配置由统一启动准备阶段按 deviceId 从 SQLite 加载。
     * 该流程会避开远端刷新，避免删除仅存在于本地的配置。
     */
    public boolean startLocalDevice(String deviceId) {
        return startLocalDevice(deviceId, null);
    }

    public boolean startLocalDevice(String deviceId, StartOperation operation) {
        if (!configManager.isLocalTemporaryDevice(deviceId)) {
            log.warn("设备 {} 不是本地临时设备，跳过本地启动", deviceId);
            return false;
        }
        return scheduleStart(deviceId, operation);
    }

    /**
     * 处理组件生命周期。
     */
    public boolean stopDevice(String deviceId) {
        return collectionScheduler.stopDevice(deviceId);
    }

    /**
     * 更新或刷新业务状态。
     */
    public void reloadAllDevices() {
        collectionScheduler.reloadAllDevices();
    }

    public Map<String, Object> getDeviceStatus(String deviceId) {
        return collectionScheduler.getDeviceScheduleStatus(deviceId);
    }

    public Map<String, Map<String, Object>> getAllStatistics() {
        return collectionStatistics.getAllStatistics();
    }

    public List<String> getRunningDevices() {
        return collectionScheduler.getRunningDevices();
    }

    public boolean isDeviceRunning(String deviceId) {
        return collectionScheduler.isDeviceRunning(deviceId);
    }

    public DeviceRuntimeSnapshot getDeviceRuntimeSnapshot(String deviceId) {
        return runtimeStateCoordinator.runtimeSnapshot(deviceId);
    }
    public List<DeviceRuntimeSnapshot> getDeviceRuntimeSnapshots() {
        return runtimeStateCoordinator.runtimeSnapshots();
    }
}
