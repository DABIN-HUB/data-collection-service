package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.config.model.ConfigUpdateType;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 处理配置变更后的设备 debounce 重启。
 */
@Slf4j
@Component
public class ConfigRestartCoordinator {

    private static final long CONFIG_RESTART_DEBOUNCE_MS = 1000L;

    private final DeviceLifecycleCoordinator deviceLifecycleCoordinator;
    private final ConfigManager configManager;
    private final ConfigSyncService configSyncService;
    private final TimeSliceConfigCoordinator timeSliceConfigCoordinator;
    private final ScheduledExecutorService timeSliceScheduler;
    private final Map<String, ScheduledFuture<?>> pendingConfigRestartTasks = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> pendingConfigStopTasks = new ConcurrentHashMap<>();
    private final Map<String, ConfigUpdateEvent> pendingConfigRestartEvents = new ConcurrentHashMap<>();
    private final Map<String, ConfigUpdateEvent> pendingConfigStopEvents = new ConcurrentHashMap<>();
    private final Map<String, Runnable> pendingDeletionReleases = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ConfigRestartCoordinator(DeviceLifecycleCoordinator deviceLifecycleCoordinator,
                                    TimeSliceConfigCoordinator timeSliceConfigCoordinator,
                                    @Qualifier("timeSliceScheduler") ScheduledExecutorService timeSliceScheduler) {
        this(deviceLifecycleCoordinator, timeSliceConfigCoordinator, timeSliceScheduler, null, null);
    }

    public ConfigRestartCoordinator(DeviceLifecycleCoordinator deviceLifecycleCoordinator,
                                    TimeSliceConfigCoordinator timeSliceConfigCoordinator,
                                    @Qualifier("timeSliceScheduler") ScheduledExecutorService timeSliceScheduler,
                                    ConfigManager configManager) {
        this(deviceLifecycleCoordinator, timeSliceConfigCoordinator, timeSliceScheduler, configManager, null);
    }

    @Autowired
    public ConfigRestartCoordinator(DeviceLifecycleCoordinator deviceLifecycleCoordinator,
                                    TimeSliceConfigCoordinator timeSliceConfigCoordinator,
                                    @Qualifier("timeSliceScheduler") ScheduledExecutorService timeSliceScheduler,
                                    ConfigManager configManager,
                                    ConfigSyncService configSyncService) {
        this.configManager = configManager;
        this.configSyncService = configSyncService;
        this.deviceLifecycleCoordinator = deviceLifecycleCoordinator;
        this.timeSliceConfigCoordinator = timeSliceConfigCoordinator;
        this.timeSliceScheduler = timeSliceScheduler;
        deviceLifecycleCoordinator.setConfigTaskCancellation(this::cancelPendingDevice);
        deviceLifecycleCoordinator.setConfigRestartPending(this::hasPendingRestart);
    }

    void handleConfigUpdate(ConfigUpdateEvent event) {
        if (!isApplicationCurrent(event)) return;
        if (closed.get()) {
            log.debug("配置重启协调器已关闭，忽略配置变更事件, 设备={}", event.getDeviceId());
            recordApplicationResult(event, "CANCELLED", 0L, 0L, "应用正在关闭");
            return;
        }
        String deviceId = event.getDeviceId();
        if (deviceId == null) {
            reloadChangedDevices();
            return;
        }
        boolean running = deviceLifecycleCoordinator.isDeviceRunning(deviceId);
        boolean starting = deviceLifecycleCoordinator.isDeviceStarting(deviceId);
        if (ConfigUpdateType.LOCAL_DELETE.getValue().equals(event.getConfigType())) {
            if (configManager != null) {
                long version = event.getConfigVersion() == null ? configManager.getDeviceConfigVersion(deviceId) : event.getConfigVersion();
                Runnable release = configManager.retainDeletedConfigurationVersion(deviceId, version);
                if (release == null) {
                    recordApplicationResult(event, "CANCELLED", 0L, deviceLifecycleCoordinator.getIntentRevision(deviceId), "删除事件已被更新配置替代");
                    return;
                }
                Long originalStop = event.getExpectedApplicationIntent();
                long revision = 0L;
                try {
                    // 补偿不改写生命周期意图；停止任务在设备锁内校验原 STOP。
                    revision = originalStop != null ? originalStop : event.getSourceRevision() == null
                            ? deviceLifecycleCoordinator.invalidateDeviceForDeletion(deviceId, version, configManager)
                            : deviceLifecycleCoordinator.invalidateDeviceForDeletion(deviceId, version, configManager,
                                    () -> configManager.isCommittedRemoteRemovalCurrent(event));
                    if (revision < 0L) {
                        release.run();
                        recordApplicationResult(event, "CANCELLED", 0L, deviceLifecycleCoordinator.getIntentRevision(deviceId), "删除事件已失效");
                        return;
                    }
                    if (configSyncService != null) {
                        configSyncService.bindApplicationIntent(event, deviceLifecycleCoordinator.lastGeneration(deviceId), revision);
                    }
                    scheduleStopDevice(event, deviceId, running, starting, revision, version, release);
                } catch (RuntimeException exception) {
                    release.run();
                    recordApplicationResult(event, "FAILED", 0L, revision, "删除后的运行资源停止失败");
                    throw exception;
                }
            } else {
                cancelPendingDevice(deviceId);
                long revision = deviceLifecycleCoordinator.invalidateDeviceForDeletion(deviceId);
                scheduleStopDevice(event, deviceId, running, starting, revision, 0L, () -> {});
            }
            return;
        }
        long revision = deviceLifecycleCoordinator.getIntentRevision(deviceId);
        Long expectedIntent = event.getExpectedApplicationIntent();
        if (expectedIntent != null && (expectedIntent != revision
                || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision))) {
            recordApplicationResult(event, "CANCELLED", 0L, expectedIntent, "原运行意图已失效");
            return;
        }
        if (!deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
            recordApplicationResult(event, "NOT_REQUIRED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "设备当前没有运行意图，无需安装配置");
            return;
        }
        if (configSyncService != null) {
            configSyncService.bindApplicationIntent(event, deviceLifecycleCoordinator.lastGeneration(deviceId), revision);
        }
        if ((running || starting || event.getSourceRevision() == null)
                && !deviceLifecycleCoordinator.isDeviceConfigurationChanged(deviceId)) {
            recordApplicationResult(event, running ? "APPLIED" : "NOT_REQUIRED",
                    deviceLifecycleCoordinator.lastGeneration(deviceId), revision, "设备运行配置未变化");
            return;
        }
        if ((running || starting) && !deviceLifecycleCoordinator.invalidateDeviceForConfigChange(deviceId, revision)) {
            recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "配置重启前运行意图已失效");
            return;
        }
        scheduleRestart(event, deviceId, running, starting, revision);
    }

    /** 全量配置变更只处理配置版本有差异且用户期望运行的设备。 */
    void reloadChangedDevices() {
        if (closed.get()) return;
        for (String deviceId : deviceLifecycleCoordinator.getChangedConfigDeviceIds()) {
            ConfigUpdateEvent event = new ConfigUpdateEvent();
            event.setDeviceId(deviceId);
            event.setConfigType(deviceLifecycleCoordinator.hasDeviceConfiguration(deviceId) ? "all" : "local-delete");
            handleConfigUpdate(event);
        }
    }

    private void scheduleStopDevice(ConfigUpdateEvent event, String deviceId, boolean wasRunning,
                                    boolean wasStarting, long revision, long configVersion, Runnable release) {
        if (closed.get()) {
            log.debug("配置重启协调器已关闭，拒绝调度删除停止任务, 设备={}", deviceId);
            release.run();
            recordApplicationResult(event, "CANCELLED", 0L, revision, "应用正在关闭");
            return;
        }
        synchronized (lifecycleLock) {
            pendingConfigStopTasks.compute(deviceId, (key, oldTask) -> {
                if (closed.get()) {
                    cancelIfPending(oldTask);
                    releasePendingDeletion(deviceId);
                    release.run();
                    return null;
                }
                cancelIfPending(oldTask);
                releasePendingDeletion(deviceId);
                pendingDeletionReleases.put(deviceId, release);
                pendingConfigStopEvents.put(deviceId, event);
                AtomicReference<ScheduledFuture<?>> selfReference = new AtomicReference<>();
                try {
                    ScheduledFuture<?> stopTask = timeSliceScheduler.schedule(
                            () -> stopDeviceAfterConfigDelete(event, deviceId, wasRunning, wasStarting, revision, configVersion, selfReference, release),
                            0L,
                            TimeUnit.MILLISECONDS);
                    selfReference.set(stopTask);
                    return stopTask.isDone() ? null : stopTask;
                } catch (Exception e) {
                    log.error("配置删除后调度停止设备失败, 设备={}", deviceId, e);
                    pendingDeletionReleases.remove(deviceId, release);
                    pendingConfigStopEvents.remove(deviceId, event);
                    release.run();
                    recordApplicationResult(event, "FAILED", 0L, revision, "配置删除后的停止任务提交失败");
                    return null;
                }
            });
        }
    }

    private void stopDeviceAfterConfigDelete(ConfigUpdateEvent event, String deviceId,
                                             boolean wasRunning,
                                             boolean wasStarting,
                                             long revision,
                                             long configVersion,
                                             AtomicReference<ScheduledFuture<?>> selfReference,
                                             Runnable release) {
        try {
            if (pendingConfigStopEvents.get(deviceId) != event) {
                recordApplicationResult(event, "CANCELLED", 0L, revision, "配置撤下任务已被更新或取消");
                return;
            }
            if (!closed.get()) {
                if (configManager == null || event.getSourceRevision() == null) {
                    boolean stopped = configManager == null
                            ? deviceLifecycleCoordinator.stopDeletedDevice(deviceId, revision, wasRunning, wasStarting)
                            : deviceLifecycleCoordinator.stopDeletedDevice(deviceId, revision, wasRunning, wasStarting, configVersion, configManager);
                    recordApplicationResult(event, stopped ? "REMOVED" : "FAILED", 0L, revision,
                            stopped ? "运行配置已撤下" : "运行配置撤下失败");
                    return;
                }
                var outcome = deviceLifecycleCoordinator.stopDeletedDevice(deviceId, revision, wasRunning, wasStarting,
                        configVersion, configManager, () -> !closed.get() && pendingConfigStopEvents.get(deviceId) == event
                                && configManager.isCommittedRemoteRemovalCurrent(event));
                recordApplicationResult(event, outcome.name(), deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                        switch (outcome) {
                            case REMOVED -> "运行配置已撤下";
                            case FAILED -> "运行配置撤下失败";
                            case CANCELLED -> "撤下任务的原意图或配置已失效";
                        });
            } else {
                recordApplicationResult(event, "CANCELLED", 0L, revision, "应用正在关闭");
            }
        } catch (Exception e) {
            log.error("配置删除后停止设备失败, 设备={}", deviceId, e);
            recordApplicationResult(event, "FAILED", 0L, revision, "配置删除后的停止执行失败");
        } finally {
            pendingDeletionReleases.remove(deviceId, release);
            release.run();
            pendingConfigStopEvents.remove(deviceId, event);
            ScheduledFuture<?> self = selfReference.get();
            if (self != null) {
                pendingConfigStopTasks.remove(deviceId, self);
            }
        }
    }

    private void scheduleRestart(ConfigUpdateEvent event, String deviceId,
                                 boolean wasRunningBeforeInvalidation,
                                 boolean wasStartingBeforeInvalidation,
                                 long revision) {
        if (closed.get() || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
            log.debug("配置重启协调器已关闭，拒绝调度重启任务, 设备={}", deviceId);
            recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "运行意图已取消或应用正在关闭");
            return;
        }
        synchronized (lifecycleLock) {
            pendingConfigRestartTasks.compute(deviceId, (key, oldTask) -> {
                if (closed.get() || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
                    cancelIfPending(oldTask);
                    recordApplicationResult(event, "CANCELLED", 0L, revision, "运行意图已取消或应用正在关闭");
                    return null;
                }
                cancelIfPending(oldTask);
                pendingConfigRestartEvents.put(deviceId, event);
                AtomicReference<ScheduledFuture<?>> selfReference = new AtomicReference<>();
                ScheduledFuture<?> restartTask;
                try {
                    restartTask = timeSliceScheduler.schedule(
                        () -> restartDevice(
                                event,
                                deviceId,
                                selfReference,
                                wasRunningBeforeInvalidation,
                                wasStartingBeforeInvalidation,
                                revision),
                        CONFIG_RESTART_DEBOUNCE_MS,
                        TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    pendingConfigRestartEvents.remove(deviceId, event);
                    recordApplicationResult(event, "FAILED", 0L, revision, "配置重启任务提交失败");
                    return null;
                }
                selfReference.set(restartTask);
                return restartTask.isDone() ? null : restartTask;
            });
        }
    }

    private void restartDevice(ConfigUpdateEvent event, String deviceId,
                               AtomicReference<ScheduledFuture<?>> selfReference,
                               boolean wasRunningBeforeInvalidation,
                               boolean wasStartingBeforeInvalidation,
                               long revision) {
        try {
            if (!isRestartCurrent(deviceId, selfReference)) {
                recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                        "旧配置重启任务已被新任务替代");
                return;
            }
            startDeviceIfOpen(event, deviceId, revision, wasRunningBeforeInvalidation, wasStartingBeforeInvalidation, selfReference);
        } catch (Exception e) {
            log.error("配置变更后重启设备失败, 设备={}", deviceId, e);
            recordApplicationResult(event, "FAILED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "配置重启执行失败");
        } finally {
            ScheduledFuture<?> self = selfReference.get();
            if (self != null) {
                pendingConfigRestartTasks.remove(deviceId, self);
            }
            pendingConfigRestartEvents.remove(deviceId, event);
        }
    }

    private void cancelPendingRestart(String deviceId) {
        synchronized (lifecycleLock) {
            pendingConfigRestartTasks.computeIfPresent(deviceId, (key, future) -> {
                cancelIfPending(future);
                return null;
            });
            ConfigUpdateEvent event = pendingConfigRestartEvents.remove(deviceId);
            if (event != null) {
                recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId),
                        deviceLifecycleCoordinator.getIntentRevision(deviceId), "设备停止取消了待执行的配置重启");
            }
        }
    }

    private void startDeviceIfOpen(ConfigUpdateEvent event, String deviceId, long revision,
                                   boolean wasRunning, boolean wasStarting,
                                   AtomicReference<ScheduledFuture<?>> selfReference) throws Exception {
        if (!isRestartCurrent(deviceId, selfReference)
                || !isApplicationCurrent(event) || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
            recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "配置重启任务执行前运行意图已取消");
            return;
        }
        // 全局协调器锁不包围设备停止、网络连接或设备生命周期锁。
        DeviceLifecycleCoordinator.StartReservation reservation = deviceLifecycleCoordinator.reserveStartForConfigRestart(
                deviceId, revision, wasRunning, wasStarting,
                () -> isRestartCurrent(deviceId, selfReference) && isApplicationCurrent(event));
        if (reservation == null) {
            boolean stillCurrent = isRestartCurrent(deviceId, selfReference)
                    && deviceLifecycleCoordinator.isRunningIntent(deviceId, revision);
            recordApplicationResult(event, stillCurrent ? "FAILED" : "CANCELLED", 0L, revision,
                    "配置重启预留已失效");
            return;
        }
        boolean handedOff = false;
        try {
            beforeReservedStartContinuationForTest(deviceId, reservation);
            if (!isRestartCurrent(deviceId, selfReference)
                    || !isApplicationCurrent(event) || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
                recordApplicationResult(event, "CANCELLED", reservation.generation(), revision,
                        "配置重启预留后运行意图已取消");
                return;
            }
            handedOff = true;
            boolean applied = deviceLifecycleCoordinator.continueReservedStart(reservation);
            boolean current = isRestartCurrent(deviceId, selfReference)
                    && deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)
                    && deviceLifecycleCoordinator.lastGeneration(deviceId) == reservation.generation();
            recordApplicationResult(event, current ? (applied ? "APPLIED" : "FAILED") : "CANCELLED",
                    reservation.generation(), revision,
                    applied && current ? "配置已安装并完成设备重启" : "配置重启未完成");
            if (applied && !closed.get()) {
                timeSliceConfigCoordinator.adjustTimeSlicesAfterWorkloadChange();
            }
        } finally {
            if (!handedOff) deviceLifecycleCoordinator.discardReservedStart(reservation);
        }
    }

    private boolean isRestartCurrent(String deviceId, AtomicReference<ScheduledFuture<?>> selfReference) {
        ScheduledFuture<?> self = selfReference.get();
        return !closed.get() && self != null && !self.isCancelled() && pendingConfigRestartTasks.get(deviceId) == self;
    }

    private void recordApplicationResult(ConfigUpdateEvent event, String status, long generation,
                                         long intentRevision, String message) {
        if (configSyncService != null) {
            configSyncService.recordApplicationResult(event, status, generation, intentRevision, message);
        }
    }

    private boolean isApplicationCurrent(ConfigUpdateEvent event) {
        return event.getSourceRevision() == null || configSyncService == null
                || configSyncService.isCurrentApplicationAttempt(event);
    }

    void cancelPendingDevice(String deviceId) {
        cancelPendingRestart(deviceId);
        synchronized (lifecycleLock) {
            pendingConfigStopTasks.computeIfPresent(deviceId, (key, future) -> {
                cancelIfPending(future);
                return null;
            });
            ConfigUpdateEvent event = pendingConfigStopEvents.remove(deviceId);
            if (event != null) {
                recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId),
                        deviceLifecycleCoordinator.getIntentRevision(deviceId), "设备停止取消了待执行的配置撤下");
            }
            releasePendingDeletion(deviceId);
        }
    }

    private void releasePendingDeletion(String deviceId) {
        Runnable release = pendingDeletionReleases.remove(deviceId);
        if (release != null) release.run();
    }

    /**
     * 测试专用钩子，用于稳定复现启动预留成功后、继续启动前的并发窗口。
     */
    void beforeReservedStartContinuationForTest(String deviceId, DeviceLifecycleCoordinator.StartReservation reservation) {
    }

    private void cancelIfPending(ScheduledFuture<?> future) {
        if (future != null && !future.isDone()) {
            future.cancel(false);
        }
    }

    void cancelAll() {
        deviceLifecycleCoordinator.beginShutdown();
        synchronized (lifecycleLock) {
            closed.set(true);
            pendingConfigRestartTasks.values().forEach(this::cancelIfPending);
            pendingConfigRestartTasks.clear();
            pendingConfigRestartEvents.forEach((deviceId, event) -> recordApplicationResult(event, "CANCELLED",
                    deviceLifecycleCoordinator.lastGeneration(deviceId), deviceLifecycleCoordinator.getIntentRevision(deviceId),
                    "应用正在关闭"));
            pendingConfigRestartEvents.clear();
            pendingConfigStopTasks.values().forEach(this::cancelIfPending);
            pendingConfigStopTasks.clear();
            pendingConfigStopEvents.forEach((deviceId, event) -> recordApplicationResult(event, "CANCELLED",
                    deviceLifecycleCoordinator.lastGeneration(deviceId), deviceLifecycleCoordinator.getIntentRevision(deviceId),
                    "应用正在关闭"));
            pendingConfigStopEvents.clear();
            pendingDeletionReleases.values().forEach(Runnable::run);
            pendingDeletionReleases.clear();
        }
    }

    int pendingTaskCountForTest() {
        return pendingConfigRestartTasks.size();
    }

    private boolean hasPendingRestart(String deviceId) {
        ScheduledFuture<?> pending = pendingConfigRestartTasks.get(deviceId);
        return !closed.get() && pending != null && !pending.isCancelled() && !pending.isDone();
    }

    int pendingStopTaskCountForTest() {
        return pendingConfigStopTasks.size();
    }

}
