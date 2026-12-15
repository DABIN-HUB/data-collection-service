package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.core.collector.manager.CollectionManager;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimePhase;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeSnapshot;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.statistics.CollectionStatistics;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * 采集任务调度顶层编排器。
 *
 * 本类只负责调度生命周期、设备生命周期入口和运行快照查询，具体时间片、维护任务和配置重启由专门组件处理。
 */
@Service
public class CollectionScheduler {

    private final CollectionManager collectionManager;
    private final CollectionStatistics collectionStatistics;
    private final SchedulerRuntimeState runtimeState;
    private final PerformanceMonitor performanceMonitor;
    private final DeviceLifecycleCoordinator deviceLifecycleCoordinator;
    private final DeviceBatchExecutor deviceBatchExecutor;
    private final ReconnectCoordinator reconnectCoordinator;
    private final TimeSliceSchedulingCoordinator timeSliceSchedulingCoordinator;
    private final TimeSliceExecutionCoordinator timeSliceExecutionCoordinator;
    private final TimeSliceConfigCoordinator timeSliceConfigCoordinator;
    private final SchedulerMaintenanceCoordinator schedulerMaintenanceCoordinator;
    private final ConfigRestartCoordinator configRestartCoordinator;
    private final AcquisitionRuntimeTracker acquisitionRuntimeTracker;
    private ConfigManager configManager;

    @Autowired
    public CollectionScheduler(CollectionManager collectionManager,
                               CollectionStatistics collectionStatistics,
                               SchedulerRuntimeState runtimeState,
                               PerformanceMonitor performanceMonitor,
                               DeviceLifecycleCoordinator deviceLifecycleCoordinator,
                               DeviceBatchExecutor deviceBatchExecutor,
                               ReconnectCoordinator reconnectCoordinator,
                               TimeSliceSchedulingCoordinator timeSliceSchedulingCoordinator,
                               TimeSliceExecutionCoordinator timeSliceExecutionCoordinator,
                               TimeSliceConfigCoordinator timeSliceConfigCoordinator,
                               SchedulerMaintenanceCoordinator schedulerMaintenanceCoordinator,
                               ConfigRestartCoordinator configRestartCoordinator,
                               AcquisitionRuntimeTracker acquisitionRuntimeTracker) {
        this.collectionManager = collectionManager;
        this.collectionStatistics = collectionStatistics;
        this.runtimeState = runtimeState;
        this.performanceMonitor = performanceMonitor;
        this.deviceLifecycleCoordinator = deviceLifecycleCoordinator;
        this.deviceBatchExecutor = deviceBatchExecutor;
        this.reconnectCoordinator = reconnectCoordinator;
        this.timeSliceSchedulingCoordinator = timeSliceSchedulingCoordinator;
        this.timeSliceExecutionCoordinator = timeSliceExecutionCoordinator;
        this.timeSliceConfigCoordinator = timeSliceConfigCoordinator;
        this.schedulerMaintenanceCoordinator = schedulerMaintenanceCoordinator;
        this.configRestartCoordinator = configRestartCoordinator;
        this.acquisitionRuntimeTracker = acquisitionRuntimeTracker;
    }

    @Autowired(required = false)
    public void setConfigManager(ConfigManager configManager) {
        this.configManager = configManager;
    }
    @PostConstruct
    public void init() {
        timeSliceConfigCoordinator.initializeTimeSlices();
        timeSliceSchedulingCoordinator.startTimeSliceScheduling();
        schedulerMaintenanceCoordinator.start();
    }

    @PreDestroy
    public void destroy() {
        beginGracefulShutdown();
        schedulerMaintenanceCoordinator.cancel();
        timeSliceSchedulingCoordinator.cancelTimeSliceScheduling();
        stopAllDevices();
        runtimeState.clear();
    }

    /** 在上下文关闭监听器逐台停机之前，拒绝尚未执行的启动请求。 */
    public void beginGracefulShutdown() {
        deviceLifecycleCoordinator.beginShutdown();
        // 逐台停机可能耗时，关门后立即撤销尚未移交和排队中的重连。
        reconnectCoordinator.clearAll();
        configRestartCoordinator.cancelAll();
    }

    /** 只读遍历实际运行任务；停采、代次或应用版本变化期间不混用两个窗口。 */
    public AcquisitionDiagnostics getAcquisitionDiagnostics() {
        List<AcquisitionDiagnostics.Device> observations = new java.util.ArrayList<>();
        if (acquisitionRuntimeTracker.monitoringEnabled() && configManager != null) {
            for (String id : getRunningDevices()) {
                DeviceScheduleInfo current = runtimeState.getScheduleInfo(id);
                if (current == null || !current.isRunning()) continue;
                long applied = getAppliedConfigVersion(id);
                if (applied != configManager.getDeviceConfigVersion(id)) continue;
                AcquisitionDiagnostics.Device metrics = acquisitionRuntimeTracker.diagnostics(
                        id, current.getGeneration(), applied);
                if (metrics != null && current == runtimeState.getScheduleInfo(id) && current.isRunning()
                        && applied == getAppliedConfigVersion(id) && applied == configManager.getDeviceConfigVersion(id)) {
                    observations.add(metrics);
                }
            }
        }
        return acquisitionRuntimeTracker.diagnostics(observations);
    }

    public record DevicePressure(String deviceId, long generation, boolean busy, long elapsedMs, int waiting,
                                 long yields, long timeouts, long lastDurationMs, long lastLimitAt, String reason,
                                 long lastValidAt, ReconnectCoordinator.Progress reconnect,
                                 AcquisitionRuntimeTracker.Recovery recovery) { }

    /** 仅读取当前调度窗口，不触发建连、配置加载或协议探测。 */
    public List<DevicePressure> getDevicePressure() {
        List<DevicePressure> rows = new java.util.ArrayList<>();
        for (DeviceScheduleInfo owner : runtimeState.getRunningScheduleSnapshot()) {
            String id = owner.getDeviceId();
            long generation = owner.getGeneration();
            long applied = getAppliedConfigVersion(id);
            var window = owner.dispatch.snapshot();
            var reconnect = reconnectCoordinator.progress(id, generation);
            var commits = acquisitionRuntimeTracker.commitSummary(id, generation);
            if (runtimeState.isClosed() || runtimeState.getScheduleInfo(id) != owner || !owner.isRunning()
                    || runtimeState.getDesiredState(id) != SchedulerRuntimeState.DesiredState.RUNNING
                    || applied != getAppliedConfigVersion(id) || configManager == null
                    || applied != configManager.getDeviceConfigVersion(id)) continue;
            rows.add(new DevicePressure(id, generation, window.busy(), window.elapsedMs(), window.waiting(),
                    window.yields(), window.timeouts(), window.lastDurationMs(), window.lastLimitAt(), window.reason(),
                    commits.lastValidAt(), reconnect, commits.recovery()));
        }
        return List.copyOf(rows);
    }

    public PerformanceStatsSnapshot getPerformanceSnapshot() {
        return PerformanceStatsSnapshot.builder()
                .timeSliceCount(runtimeState.getTimeSliceCount())
                .timeSliceIntervalMs(runtimeState.getTimeSliceInterval())
                .timeSliceExecutionTimes(performanceMonitor.getTimeSliceExecutionTimesSnapshot())
                .overloadedSlices(performanceMonitor.getOverloadedSlicesSnapshot())
                .slowestDevices(performanceMonitor.getSlowestDevicesSnapshot())
                .deviceStats(performanceMonitor.getAllDevicePerformance())
                .processCpuLoad(resolveProcessCpuLoad())
                .batchDispatchRejectedCount(deviceBatchExecutor.getBatchDispatchRejectedCount())
                .collectRejectedCount(deviceBatchExecutor.getCollectRejectedCount())
                .processRejectedCount(deviceBatchExecutor.getProcessRejectedCount())
                .reconnectAttemptCount(reconnectCoordinator.getAttemptCount())
                .reconnectSuccessCount(reconnectCoordinator.getSuccessCount())
                .reconnectFailureCount(reconnectCoordinator.getFailureCount())
                .reconnectingDevices(reconnectCoordinator.getReconnectingDeviceCount())
                .build();
    }

    public PerformanceMonitor.PhaseWheelStatsSnapshot getPhaseWheelStatsSnapshot() {
        return performanceMonitor.getPhaseWheelStatsSnapshot();
    }

    public void resetPhaseWheelStats() {
        performanceMonitor.resetPhaseWheelStats();
    }

    void startTimeSliceScheduling() {
        timeSliceSchedulingCoordinator.startTimeSliceScheduling();
    }

    void cancelTimeSliceScheduling() {
        timeSliceSchedulingCoordinator.cancelTimeSliceScheduling();
    }

    void executeTimeSlice(int sliceIndex, long revision) {
        timeSliceExecutionCoordinator.executeTimeSlice(sliceIndex, revision);
    }

    void adjustTimeSlicesDynamically() {
        timeSliceConfigCoordinator.adjustTimeSlicesDynamically();
    }

    int calculateOptimalSliceCount(int activeDevices, long totalTasks, double cpuLoad) {
        return timeSliceConfigCoordinator.calculateOptimalSliceCount(activeDevices, totalTasks, cpuLoad);
    }

    int calculateOptimalSliceCount(int activeDevices, long totalTasks, long estimatedPoints, double cpuLoad) {
        return timeSliceConfigCoordinator.calculateOptimalSliceCount(activeDevices, totalTasks, estimatedPoints, cpuLoad);
    }

    int capTimeSliceIntervalForCadence(int proposedIntervalMs, int sliceCount, long minimumCollectionIntervalMs) {
        return timeSliceConfigCoordinator.capTimeSliceIntervalForCadence(
                proposedIntervalMs,
                sliceCount,
                minimumCollectionIntervalMs);
    }

    int capSliceCountForCadence(int requestedSliceCount, long minimumCollectionIntervalMs) {
        return timeSliceConfigCoordinator.capSliceCountForCadence(requestedSliceCount, minimumCollectionIntervalMs);
    }

    int resolveDueScanIntervalMs() {
        return timeSliceSchedulingCoordinator.resolveDueScanIntervalMs();
    }

    int resolvePhaseWheelTickIntervalMs(int sliceCount) {
        return timeSliceSchedulingCoordinator.resolvePhaseWheelTickIntervalMs(sliceCount);
    }

    void applyTimeSliceConfigUpdate(int newSliceCount, int newSliceInterval) {
        timeSliceConfigCoordinator.applyTimeSliceConfigUpdate(newSliceCount, newSliceInterval);
    }

    void rebuildTimeSliceAssignments() {
        timeSliceConfigCoordinator.rebuildTimeSliceAssignments();
    }

    double getSystemCpuLoad() {
        return timeSliceConfigCoordinator.getSystemCpuLoad();
    }

    double resolveProcessCpuLoad() {
        return timeSliceConfigCoordinator.resolveProcessCpuLoad();
    }

    public Map<String, Object> getDeviceScheduleStatus(String deviceId) {
        Map<String, Object> status = new HashMap<>();
        status.put(CommonMapKeys.DEVICE_ID, deviceId);
        DeviceScheduleInfo info = runtimeState.getScheduleInfo(deviceId);
        status.put("isRunning", info != null && info.isRunning());
        status.put("isStarting", runtimeState.isStarting(deviceId));
        status.put(CommonMapKeys.CONNECTED, collectionManager.isDeviceConnected(deviceId));
        status.put("reconnecting", reconnectCoordinator.isReconnecting(deviceId));
        status.put("reconnectNextRetryAt", reconnectCoordinator.getNextRetryAt(deviceId));
        status.put("statistics", collectionStatistics.getDeviceStatistics(deviceId));
        status.put("performance", performanceMonitor.getDevicePerformance(deviceId));
        return status;
    }

    public List<DeviceRuntimeSnapshot> getDeviceRuntimeSnapshots() {
        Set<String> deviceIds = new HashSet<>(collectionManager.getAllDeviceIds());
        deviceIds.addAll(runtimeState.getKnownDeviceIds());
        deviceIds.addAll(reconnectCoordinator.getKnownDeviceIds());
        return deviceIds.stream()
                .sorted()
                .map(this::buildRuntimeSnapshot)
                .toList();
    }

    DeviceRuntimeSnapshot buildRuntimeSnapshot(String deviceId) {
        DeviceScheduleInfo scheduleInfo = runtimeState.getScheduleInfo(deviceId);
        boolean running = scheduleInfo != null && scheduleInfo.isRunning();
        boolean starting = runtimeState.isStarting(deviceId);
        boolean connected = collectionManager.isDeviceConnected(deviceId);
        boolean reconnecting = reconnectCoordinator.isReconnecting(deviceId);
        DevicePerformance performance = performanceMonitor.devicePerformance.get(deviceId);
        boolean matchingRuntimeWindow = performance != null && scheduleInfo != null
                && performance.runtimeGeneration == scheduleInfo.getGeneration();
        int consecutiveFailures = matchingRuntimeWindow ? performance.consecutiveFailureCount : 0;
        long generation = scheduleInfo != null ? scheduleInfo.getGeneration()
                : starting ? runtimeState.getStartingGeneration(deviceId) : runtimeState.lastGeneration(deviceId);
        AcquisitionRuntimeTracker.WindowSnapshot facts = acquisitionRuntimeTracker.snapshot(deviceId, generation);
        long firstSampleAt = facts.firstValueAt();
        long lastSuccessfulCollectionAt = facts.points().values().stream()
                .mapToLong(AcquisitionRuntimeTracker.PointFactSnapshot::lastObservedAt).max().orElse(0L);
        long backoffUntil = runtimeState.getDeviceBackoffUntil(deviceId);
        DeviceRuntimePhase phase;
        String degradedReason = null;
        if (reconnecting) {
            phase = DeviceRuntimePhase.RECONNECTING;
        } else if (starting && !connected) {
            phase = DeviceRuntimePhase.CONNECTING;
        } else if (starting) {
            phase = DeviceRuntimePhase.CONNECTING;
        } else if (running && !connected) {
            phase = DeviceRuntimePhase.FAILED;
            degradedReason = "连接已断开";
        } else if (running && consecutiveFailures >= 5) {
            phase = DeviceRuntimePhase.FAILED;
            degradedReason = "连续采集失败";
        } else if (running && consecutiveFailures > 0) {
            phase = DeviceRuntimePhase.DEGRADED;
            degradedReason = "采集存在连续失败";
        } else if (running && connected && firstSampleAt <= 0) {
            phase = DeviceRuntimePhase.WAITING_FIRST_SAMPLE;
        } else if (running && connected) {
            phase = DeviceRuntimePhase.ONLINE;
        } else {
            phase = DeviceRuntimePhase.STOPPED;
        }
        boolean ready = phase == DeviceRuntimePhase.ONLINE && facts.protocolReadyAt() > 0L;
        int configuredPointCount = configManager != null && configManager.getDataPoints(deviceId) != null
                ? configManager.getDataPoints(deviceId).size() : 0;
        long configVersion = configManager != null ? configManager.getDeviceConfigVersion(deviceId) : 0L;
        return new DeviceRuntimeSnapshot(
                deviceId, phase, running, starting, connected, reconnecting,
                reconnectCoordinator.getNextRetryAt(deviceId), scheduleInfo != null ? scheduleInfo.getStartTime() : 0L,
                generation,
                lastSuccessfulCollectionAt,
                consecutiveFailures, backoffUntil, degradedReason, System.currentTimeMillis(), ready,
                firstSampleAt, configuredPointCount, degradedReason, configVersion);
    }

    public DeviceRuntimeSnapshot getDeviceRuntimeSnapshot(String deviceId) {
        return buildRuntimeSnapshot(deviceId);
    }
    public boolean startDevice(String deviceId) {
        return startDevice(deviceId, null);
    }

    public boolean startDevice(String deviceId, AcquisitionDiagnostics.StartOperation operation) {
        boolean started = operation == null ? deviceLifecycleCoordinator.startDevice(deviceId)
                : deviceLifecycleCoordinator.startDevice(deviceId, operation);
        if (started) {
            schedulerMaintenanceCoordinator.adjustTimeSlicesAfterWorkloadChange();
        }
        return started;
    }

    public boolean stopDevice(String deviceId) {
        return deviceLifecycleCoordinator.stopDevice(deviceId);
    }

    public void startAllDevices() {
        deviceLifecycleCoordinator.startAllDevices();
        schedulerMaintenanceCoordinator.adjustTimeSlicesAfterWorkloadChange();
    }

    public void stopAllDevices() {
        deviceLifecycleCoordinator.stopAllDevices();
    }

    public List<String> getRunningDevices() {
        return deviceLifecycleCoordinator.getRunningDevices();
    }

    public boolean isDeviceRunning(String deviceId) {
        return deviceLifecycleCoordinator.isDeviceRunning(deviceId);
    }

    public void reloadAllDevices() {
        if (runtimeState.isClosed()) return;
        if (configManager != null) {
            // 只刷新配置事实；设备启停交给版本差异与用户意图判定。
            for (String deviceId : configManager.getAllDeviceIds()) {
                configManager.refreshDeviceConfig(deviceId);
            }
        }
        configRestartCoordinator.reloadChangedDevices();
    }

    public SchedulerRuntimeState.DesiredState getDesiredState(String deviceId) {
        return runtimeState.getDesiredState(deviceId);
    }

    public long lastGeneration(String deviceId) {
        return runtimeState.lastGeneration(deviceId);
    }

    public long getAppliedConfigVersion(String deviceId) {
        return runtimeState.getAppliedConfigVersion(deviceId);
    }

    @EventListener
    public void handleConfigUpdate(ConfigUpdateEvent event) {
        configRestartCoordinator.handleConfigUpdate(event);
    }
}
