package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.config.model.ConfigUpdateType;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final Map<String, PendingTask> pendingConfigRestartTasks = new ConcurrentHashMap<>();
    private final Map<String, PendingTask> pendingConfigStopTasks = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** 每次调度独占一个身份，不能用可变事件的值相等性判定任务或墓碑租约归属。 */
    private static final class PendingTask {
        final ConfigUpdateEvent event;
        final long revision;
        final long version;
        final Runnable release;
        volatile ScheduledFuture<?> future;

        PendingTask(ConfigUpdateEvent event, long revision, long version, Runnable release) {
            this.event = event;
            this.revision = revision;
            this.version = version;
            this.release = release;
        }
    }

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
        deviceLifecycleCoordinator.setConfigTaskCancellation(this::captureCancellation);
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
        long observedRevision = deviceLifecycleCoordinator.getIntentRevision(deviceId);
        boolean running = deviceLifecycleCoordinator.isDeviceRunning(deviceId);
        boolean starting = deviceLifecycleCoordinator.isDeviceStarting(deviceId);
        if (ConfigUpdateType.LOCAL_DELETE.getValue().equals(event.getConfigType())) {
            if (configManager != null) {
                // 迟到的无版本事件不能借用同 ID 后一次删除的墓碑。
                long version = event.getConfigVersion() == null ? 0L : event.getConfigVersion();
                Runnable release = configManager.retainDeletedConfigurationVersion(deviceId, version);
                if (release == null) {
                    recordApplicationResult(event, "CANCELLED", 0L, deviceLifecycleCoordinator.getIntentRevision(deviceId), "删除事件已被更新配置替代");
                    return;
                }
                Long originalStop = event.getExpectedApplicationIntent();
                long revision = 0L;
                try {
                    if (originalStop == null && !isRemovalCurrent(event)) {
                        release.run();
                        recordApplicationResult(event, "CANCELLED", 0L, 0L, "持久配置已替代删除事件");
                        return;
                    }
                    // 补偿不改写生命周期意图；停止任务在设备锁内校验原 STOP。
                    revision = originalStop != null ? originalStop
                            : deviceLifecycleCoordinator.invalidateDeviceForDeletion(deviceId, version, configManager,
                                    () -> !closed.get() && isRemovalAttemptCurrent(event));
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
                long revision = deviceLifecycleCoordinator.invalidateDeviceForDeletion(deviceId);
                scheduleStopDevice(event, deviceId, running, starting, revision, 0L, () -> {});
            }
            return;
        }
        long revision = observedRevision;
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
        if ((running || starting) && !invalidateIfCurrent(event, deviceId, revision)) {
            recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "配置重启前事件或运行意图已失效");
            return;
        }
        scheduleRestart(event, deviceId, running, starting, revision);
    }

    private boolean invalidateIfCurrent(ConfigUpdateEvent event, String deviceId, long revision) {
        if (configManager == null || event.getConfigVersion() == null) {
            return deviceLifecycleCoordinator.invalidateDeviceForConfigChange(deviceId, revision);
        }
        // 必须在使代次失效之前查版本；之后旧 START 的清理可能已释放运行投影。
        long version = event.getConfigVersion();
        return deviceLifecycleCoordinator.invalidateDeviceForConfigChange(deviceId, revision,
                () -> !closed.get() && isApplicationCurrent(event) && configManager.getDeviceConfigVersion(deviceId) == version);
    }

    /** 全量配置变更只处理配置版本有差异且用户期望运行的设备。 */
    void reloadChangedDevices() {
        if (closed.get()) return;
        for (String deviceId : deviceLifecycleCoordinator.getChangedConfigDeviceIds()) {
            ConfigUpdateEvent event = new ConfigUpdateEvent();
            event.setDeviceId(deviceId);
            event.setConfigType(deviceLifecycleCoordinator.hasDeviceConfiguration(deviceId) ? "all" : "local-delete");
            if (configManager != null && ConfigUpdateType.LOCAL_DELETE.getValue().equals(event.getConfigType())) {
                event.setConfigVersion(configManager.getDeviceConfigVersion(deviceId));
            }
            handleConfigUpdate(event);
        }
    }

    private void scheduleStopDevice(ConfigUpdateEvent event, String deviceId, boolean wasRunning,
                                    boolean wasStarting, long revision, long configVersion, Runnable release) {
        PendingTask task = new PendingTask(event, revision, configVersion, release);
        // 配置锁和协调器锁不嵌套。检查后若发生第二次删除，锁内还须比较事件版本。
        boolean current = configManager == null || (configManager.getDeviceConfigVersion(deviceId) == configVersion
                && isApplicationCurrent(event));
        PendingTask oldStop = null;
        PendingTask restart = null;
        synchronized (lifecycleLock) {
            PendingTask pending = pendingConfigStopTasks.get(deviceId);
            current = current && !closed.get()
                    && (pending == null || (pending.revision <= revision && pending.version <= configVersion))
                    && (configManager == null || (deviceLifecycleCoordinator.getIntentRevision(deviceId) == revision
                    && deviceLifecycleCoordinator.getDesiredState(deviceId) == SchedulerRuntimeState.DesiredState.STOPPED));
            if (current) {
                oldStop = pendingConfigStopTasks.put(deviceId, task);
                restart = removeRestartThrough(deviceId, revision);
            }
        }
        if (!current) {
            cancelTask(task, "删除任务已失效或应用正在关闭");
            return;
        }
        cancelTask(oldStop, "配置撤下任务已被更新");
        cancelTask(restart, "配置已删除，取消待执行的重启");
        submit(pendingConfigStopTasks, deviceId, task, 0L,
                () -> stopDeviceAfterConfigDelete(deviceId, task, wasRunning, wasStarting));
    }

    private boolean isRemovalCurrent(ConfigUpdateEvent event) {
        return event.getSourceRevision() == null || configManager.isCommittedRemoteRemovalCurrent(event);
    }

    private boolean isRemovalAttemptCurrent(ConfigUpdateEvent event) {
        return event.getSourceRevision() == null || configManager.isRemoteRemovalAttemptCurrent(event);
    }

    private void stopDeviceAfterConfigDelete(String deviceId, PendingTask task, boolean wasRunning, boolean wasStarting) {
        ConfigUpdateEvent event = task.event;
        long revision = task.revision;
        try {
            if (!owns(pendingConfigStopTasks, deviceId, task)) return;
            if (configManager == null) {
                deviceLifecycleCoordinator.stopDeletedDevice(deviceId, revision, wasRunning, wasStarting);
                return;
            }
            var outcome = isRemovalCurrent(event)
                    ? deviceLifecycleCoordinator.stopDeletedDevice(deviceId, revision, wasRunning, wasStarting,
                            task.version, configManager, () -> isRemovalAttemptCurrent(event)
                                    && owns(pendingConfigStopTasks, deviceId, task))
                    : DeviceLifecycleCoordinator.DeletionOutcome.CANCELLED;
            if (owns(pendingConfigStopTasks, deviceId, task)) {
                recordApplicationResult(event, outcome.name(), deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                        switch (outcome) {
                            case REMOVED -> "运行配置已撤下";
                            case FAILED -> "运行配置撤下失败";
                            case CANCELLED -> "撤下任务的原意图或配置已失效";
                        });
            }
        } catch (Exception e) {
            log.error("配置删除后停止设备失败, 设备={}", deviceId, e);
            if (owns(pendingConfigStopTasks, deviceId, task)) {
                recordApplicationResult(event, "FAILED", 0L, revision, "配置删除后的停止执行失败");
            }
        } finally {
            if (pendingConfigStopTasks.remove(deviceId, task)) task.release.run();
        }
    }

    private void scheduleRestart(ConfigUpdateEvent event, String deviceId,
                                 boolean wasRunningBeforeInvalidation,
                                 boolean wasStartingBeforeInvalidation,
                                 long revision) {
        long version = event.getConfigVersion() == null ? 0L : event.getConfigVersion();
        PendingTask task = new PendingTask(event, revision, version, () -> { });
        PendingTask oldTask = null;
        boolean current = isApplicationCurrent(event);
        synchronized (lifecycleLock) {
            PendingTask pending = pendingConfigRestartTasks.get(deviceId);
            current = current && !closed.get() && deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)
                    && (pending == null || pending.revision < revision || (pending.revision == revision
                    && (version == 0L || pending.version <= version)));
            // 失效事件绝不能移除已经登记的新任务。
            if (current) oldTask = pendingConfigRestartTasks.put(deviceId, task);
        }
        if (!current) {
            recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "配置重启已过期或应用正在关闭");
            return;
        }
        cancelTask(oldTask, "旧配置重启任务已被新任务替代");
        submit(pendingConfigRestartTasks, deviceId, task, CONFIG_RESTART_DEBOUNCE_MS,
                () -> restartDevice(deviceId, task, wasRunningBeforeInvalidation, wasStartingBeforeInvalidation));
    }

    private void restartDevice(String deviceId, PendingTask task, boolean wasRunning, boolean wasStarting) {
        try {
            if (!owns(pendingConfigRestartTasks, deviceId, task)) return;
            startDeviceIfOpen(deviceId, task, wasRunning, wasStarting);
        } catch (Exception e) {
            log.error("配置变更后重启设备失败, 设备={}", deviceId, e);
            if (owns(pendingConfigRestartTasks, deviceId, task)) {
                recordApplicationResult(task.event, "FAILED", deviceLifecycleCoordinator.lastGeneration(deviceId),
                        task.revision, "配置重启执行失败");
            }
        } finally {
            pendingConfigRestartTasks.remove(deviceId, task);
        }
    }

    private void startDeviceIfOpen(String deviceId, PendingTask task, boolean wasRunning, boolean wasStarting) throws Exception {
        ConfigUpdateEvent event = task.event;
        long revision = task.revision;
        if (!owns(pendingConfigRestartTasks, deviceId, task)
                || !isApplicationCurrent(event) || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
            recordApplicationResult(event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(deviceId), revision,
                    "配置重启任务执行前运行意图已取消");
            return;
        }
        // 全局协调器锁不包围设备停止、网络连接或设备生命周期锁。
        DeviceLifecycleCoordinator.StartReservation reservation = deviceLifecycleCoordinator.reserveStartForConfigRestart(
                deviceId, revision, wasRunning, wasStarting,
                () -> owns(pendingConfigRestartTasks, deviceId, task) && isApplicationCurrent(event));
        if (reservation == null) {
            boolean stillCurrent = owns(pendingConfigRestartTasks, deviceId, task)
                    && deviceLifecycleCoordinator.isRunningIntent(deviceId, revision);
            recordApplicationResult(event, stillCurrent ? "FAILED" : "CANCELLED", 0L, revision,
                    "配置重启预留已失效");
            return;
        }
        boolean handedOff = false;
        try {
            beforeReservedStartContinuationForTest(deviceId, reservation);
            if (!owns(pendingConfigRestartTasks, deviceId, task)
                    || !isApplicationCurrent(event) || !deviceLifecycleCoordinator.isRunningIntent(deviceId, revision)) {
                recordApplicationResult(event, "CANCELLED", reservation.generation(), revision,
                        "配置重启预留后运行意图已取消");
                return;
            }
            handedOff = true;
            boolean applied = deviceLifecycleCoordinator.continueReservedStart(reservation);
            boolean current = owns(pendingConfigRestartTasks, deviceId, task) && isApplicationCurrent(event)
                    && deviceLifecycleCoordinator.isRunningIntent(deviceId, revision);
            boolean appliedToGeneration = current
                    && deviceLifecycleCoordinator.lastGeneration(deviceId) == reservation.generation();
            recordApplicationResult(event, appliedToGeneration ? (applied ? "APPLIED" : "FAILED") : "CANCELLED",
                    reservation.generation(), revision,
                    applied && appliedToGeneration ? "配置已安装并完成设备重启" : "配置重启未完成");
            if (applied && current && !closed.get()) {
                timeSliceConfigCoordinator.adjustTimeSlicesAfterWorkloadChange();
            }
        } finally {
            if (!handedOff) deviceLifecycleCoordinator.discardReservedStart(reservation);
        }
    }

    private boolean owns(Map<String, PendingTask> tasks, String deviceId, PendingTask task) {
        ScheduledFuture<?> future = task.future;
        return !closed.get() && tasks.get(deviceId) == task && (future == null || !future.isCancelled());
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

    /** 先登记身份再提交，零延时任务可先于 schedule 返回；取消与提交交错时补取消迟到的句柄。 */
    private void submit(Map<String, PendingTask> tasks, String deviceId, PendingTask task, long delay, Runnable action) {
        if (!owns(tasks, deviceId, task)) return;
        ScheduledFuture<?> future;
        try {
            future = timeSliceScheduler.schedule(action, delay, TimeUnit.MILLISECONDS);
        } catch (RuntimeException failure) {
            log.error("配置变更任务提交失败, 设备={}", deviceId, failure);
            if (tasks.remove(deviceId, task)) {
                task.release.run();
                recordApplicationResult(task.event, "FAILED", 0L, task.revision, "配置变更任务提交失败");
            }
            return;
        }
        if (future.isDone()) {
            // 正常完成由任务自身移除；执行器直接返回已取消句柄时没有执行侧 finally。
            if (tasks.remove(deviceId, task)) cancelTask(task, "配置变更任务提交后已终止");
            return;
        }
        synchronized (lifecycleLock) {
            if (!closed.get() && tasks.get(deviceId) == task) {
                task.future = future;
                return;
            }
        }
        cancelIfPending(future);
    }

    /** 重复 STOP 可复用修订，因此撤下任务必须捕获具体实例；设备锁内不取协调器锁。 */
    private Runnable captureCancellation(String deviceId, long stopRevision) {
        PendingTask capturedStop = pendingConfigStopTasks.get(deviceId);
        return () -> {
            PendingTask restart;
            boolean removedStop;
            synchronized (lifecycleLock) {
                restart = removeRestartThrough(deviceId, stopRevision);
                removedStop = capturedStop != null && capturedStop.revision <= stopRevision
                        && pendingConfigStopTasks.remove(deviceId, capturedStop);
            }
            cancelTask(restart, "设备停止取消了待执行的配置重启");
            if (removedStop) cancelTask(capturedStop, "设备停止取消了待执行的配置撤下");
        };
    }

    /** 调用方持有协调器锁，仅取走不晚于该 STOP 的重启，不能取消后续 START 的任务。 */
    private PendingTask removeRestartThrough(String deviceId, long stopRevision) {
        PendingTask task = pendingConfigRestartTasks.get(deviceId);
        return task != null && task.revision <= stopRevision && pendingConfigRestartTasks.remove(deviceId, task)
                ? task : null;
    }

    void cancelPendingDevice(String deviceId) {
        captureCancellation(deviceId, deviceLifecycleCoordinator.getIntentRevision(deviceId)).run();
    }

    private void cancelTask(PendingTask task, String message) {
        if (task == null) return;
        try {
            cancelIfPending(task.future);
        } finally {
            task.release.run();
        }
        recordApplicationResult(task.event, "CANCELLED", deviceLifecycleCoordinator.lastGeneration(task.event.getDeviceId()),
                task.revision, message);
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
        List<PendingTask> cancelled = new ArrayList<>();
        synchronized (lifecycleLock) {
            closed.set(true);
            for (Map<String, PendingTask> tasks : List.of(pendingConfigRestartTasks, pendingConfigStopTasks)) {
                tasks.forEach((id, task) -> {
                    if (tasks.remove(id, task)) cancelled.add(task);
                });
            }
        }
        // 墓碑释放要取配置写锁，不能放在协调器锁或配置读锁中。
        cancelled.forEach(task -> cancelTask(task, "应用正在关闭"));
    }

    int pendingTaskCountForTest() {
        return pendingConfigRestartTasks.size();
    }

    private boolean hasPendingRestart(String deviceId) {
        PendingTask task = pendingConfigRestartTasks.get(deviceId);
        return task != null && task.future != null && !task.future.isDone()
                && deviceLifecycleCoordinator.isRunningIntent(deviceId, task.revision)
                && owns(pendingConfigRestartTasks, deviceId, task);
    }

    int pendingStopTaskCountForTest() {
        return pendingConfigStopTasks.size();
    }

}
