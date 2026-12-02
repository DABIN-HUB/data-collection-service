package com.wangbin.collector.core.config.manager;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.loader.ConfigLoader;
import com.wangbin.collector.core.config.loader.RemoteConfigLoader;
import com.wangbin.collector.core.config.model.ConfigDiff;
import com.wangbin.collector.core.config.model.ConfigLoadResult;
import com.wangbin.collector.core.config.model.ConfigLoadStatus;
import com.wangbin.collector.core.config.model.ConfigSnapshot;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.config.model.ConfigUpdateType;
import com.wangbin.collector.core.config.persistence.ConfigurationCommitUncertainException;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence.RemoteAuthority;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence.RemoteCurrent;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence.RemoteRead;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.ObjectProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 协调配置同步流程，并委托具体 ConfigLoader 执行配置加载。
 */
@Slf4j
@Service
public class ConfigSyncService {

    private final CollectorProperties.ConfigConfig configProperties;
    private final ConfigLoader configLoader;
    private final Executor syncExecutor;
    private final WangbinLocalConfigurationPersistence localConfigurationPersistence;
    private final Object syncLock = new Object();
    private SyncTurn syncTurn = SyncTurn.IDLE;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final Object cacheLock = new Object();

    private final List<Consumer<ConfigUpdateEvent>> configListeners = new CopyOnWriteArrayList<>();
    private final Map<String, DeviceInfo> deviceConfigs = new ConcurrentHashMap<>();
    private final Map<String, List<DataPoint>> pointConfigs = new ConcurrentHashMap<>();
    private final Map<String, DeviceConnection> connectionConfigs = new ConcurrentHashMap<>();

    private volatile long lastSyncTime;
    private volatile long lastFailureTime;
    private volatile String sourceVersion;
    private volatile long sourceRevision;
    /** 已接受并持久化的远端全量快照；后续增量事件不得再回到旧的分请求远端接口。 */
    private volatile boolean remoteSnapshotAvailable;
    /** SQLite 中是否存在当前服务来源的可信快照；该状态不等同于运行缓存已安装。 */
    private volatile boolean persistedSnapshotAvailable;
    private volatile PendingRemoteCommit pendingRemoteCommit;
    /** 当前服务已确认的持久修订凭据；由 cacheLock 保护，不保存设备配置。 */
    private RemoteAuthority remoteAuthority;
    /** 同步状态独立于 SQLite 事务结果和已有运行设备的状态。 */
    private volatile String syncState = "UNKNOWN";
    /** 当前已提交来源修订的逐设备运行应用状态；不保存配置内容。 */
    private final Map<String, ApplicationTargetStatus> applicationTargets = new LinkedHashMap<>();
    private final Map<String, String> applicationAttempts = new LinkedHashMap<>();
    /** 已提交删除但运行资源尚未确认撤下的设备墓碑；同 ID 新配置出现后立即失效。 */
    private final Set<String> removalTargets = new LinkedHashSet<>();
    private long applicationRevision;
    private String applicationSourceVersion;

    private enum SyncTurn { IDLE, PROBE, PROBE_WITH_EXPLICIT_REQUEST, EXPLICIT }


    /**
     * 创建当前组件实例。
     */
    public ConfigSyncService(ConfigLoader configLoader,
                             @Qualifier("ioIntensiveExecutor") Executor syncExecutor,
                             CollectorProperties collectorProperties) {
        this(configLoader, syncExecutor, collectorProperties, null);
    }

    /** Spring 装配入口；远端全量快照必须先持久化再进入运行投影。 */
    @org.springframework.beans.factory.annotation.Autowired
    public ConfigSyncService(ConfigLoader configLoader,
                             @Qualifier("ioIntensiveExecutor") Executor syncExecutor,
                             CollectorProperties collectorProperties,
                             ObjectProvider<WangbinLocalConfigurationPersistence> persistenceProvider) {
        this.configLoader = configLoader;
        this.syncExecutor = syncExecutor;
        this.configProperties = collectorProperties.getConfig();
        this.localConfigurationPersistence = persistenceProvider == null ? null : persistenceProvider.getIfAvailable();
    }

    /**
     * 处理组件生命周期。
     */
    @PostConstruct
    public void init() {
        log.info("配置同步服务初始化，服务={}，来源={}", configProperties.getServiceId(), configLoader.getClass().getSimpleName());
        initializePersistedSnapshotState();
    }

    /**
     * 启动时只读取远端来源的持久化存在性，不访问网络，也不把快照提交为新的运行配置。
     * SQLite 中的设备聚合由 ConfigManager 按需恢复；这里仅维护同步状态和查询计数所需的来源信息。
     */
    private void initializePersistedSnapshotState() {
        if (!(configLoader instanceof RemoteConfigLoader) || localConfigurationPersistence == null) {
            syncState = "UNKNOWN";
            return;
        }
        try {
            RemoteCurrent current = readRemoteCurrent();
            persistedSnapshotAvailable = current != null;
            if (current != null) {
                synchronized (cacheLock) {
                    remoteAuthority = current.authority();
                }
                sourceVersion = current.row().sourceVersion();
                sourceRevision = current.sourceRevision();
            }
            syncState = persistedSnapshotAvailable ? "OFFLINE_CONFIG" : "DEGRADED";
            if (persistedSnapshotAvailable) {
                log.info("已发现远端来源的 SQLite current，启动保持离线配置状态，来源={}", remoteSource());
            }
        } catch (RuntimeException exception) {
            persistedSnapshotAvailable = false;
            syncState = "UNAVAILABLE";
            log.warn("读取远端 SQLite current 状态失败，保持故障封闭，来源={}", remoteSource());
        }
    }

    /**
     * 处理组件生命周期。
     */
    public void startSyncTask() {
        Thread startupThread = Thread.currentThread();
        try {
            // 复用既有同步执行器；远端不可达不能阻塞已恢复的本地配置提供查询。
            syncExecutor.execute(() -> {
                // 共享执行器使用 CallerRunsPolicy；饱和时也不能在启动线程读取远端。
                if (Thread.currentThread() != startupThread) safeSyncAllConfig(false);
            });
        } catch (RejectedExecutionException exception) {
            // 不回退启动线程执行远端 IO，后续仍由既有 scheduledSync 重试。
            log.warn("首次配置同步提交失败，等待既有定时同步任务");
        }
        log.info("配置同步任务已启动，同步间隔毫秒={}", configProperties.getSyncInterval());
    }

    @Scheduled(fixedDelayString = "${collector.config.sync-interval:30000}",
            initialDelayString = "${collector.config.sync-initial-delay:30000}")
    /**
     * 处理当前业务流程。
     */
    public void scheduledSync() {
        syncAllConfig(false);
    }

    /**
     * 维护注册或订阅关系。
     */
    public void registerConfigListener(Consumer<ConfigUpdateEvent> listener) {
        if (listener != null) {
            configListeners.add(listener);
            log.debug("注册配置监听器成功，当前监听器数量={}", configListeners.size());
        }
    }

    /**
     * 维护注册或订阅关系。
     */
    public void unregisterConfigListener(Consumer<ConfigUpdateEvent> listener) {
        if (listener != null) {
            configListeners.remove(listener);
            log.debug("注销配置监听器成功，当前监听器数量={}", configListeners.size());
        }
    }

    /**
     * 更新或刷新业务状态。
     */
    public void syncAllConfig() {
        syncAllConfig(true);
    }

    /**
     * 执行一次配置同步。
     *
     * @param apply 是否将远端候选提交为当前配置；定时探测只拉取并更新状态，显式同步才允许提交
     */
    private void syncAllConfig(boolean apply) {
        if (reserveSyncTurn(apply)) executeSync(apply);
    }

    private boolean reserveSyncTurn(boolean apply) {
        synchronized (syncLock) {
            if (syncTurn == SyncTurn.IDLE) {
                syncTurn = apply ? SyncTurn.EXPLICIT : SyncTurn.PROBE;
                return true;
            }
            if (apply && syncTurn == SyncTurn.PROBE) syncTurn = SyncTurn.PROBE_WITH_EXPLICIT_REQUEST;
            return false;
        }
    }

    private void executeSync(boolean apply) {
        try {
            log.debug("开始执行配置同步");
            if (pendingRemoteCommit != null) {
                reconcileRemoteCommit(pendingRemoteCommit);
                return;
            }

            ConfigSnapshot previousSnapshot = snapshotCurrentConfig();
            ConfigLoadResult loadResult = configLoader.loadSnapshotResult();
            if (loadResult == null || loadResult.status() == ConfigLoadStatus.FAILED) {
                recordSyncFailure(loadResult == null ? "配置加载结果为空" : loadResult.errorMessage());
                if (apply && loadResult != null) retryIncompleteApplications();
                return;
            }
            if (loadResult.status() == ConfigLoadStatus.REJECTED) {
                recordSyncFailure(loadResult.errorMessage());
                return;
            }
            if (loadResult.status() == ConfigLoadStatus.NOT_MODIFIED) {
                recordSyncSuccess();
                if (apply) retryIncompleteApplications();
                log.debug("配置同步完成，远端配置未发生变化");
                return;
            }
            ConfigSnapshot latestSnapshot = loadResult.snapshot();
            if (latestSnapshot == null) {
                recordSyncFailure("配置加载成功但快照为空");
                return;
            }
            validateRemoteSnapshotMetadata(loadResult);
            if (configLoader instanceof RemoteConfigLoader) {
                latestSnapshot = normalizeRemoteSnapshot(latestSnapshot);
            }
            if (!apply && shouldDeferAutomaticRemoteApply()) {
                persistedSnapshotAvailable = hasPersistedSnapshot();
                syncState = persistedSnapshotAvailable ? "SYNC_PENDING" : "DEGRADED";
                recordSyncSuccess();
                log.info("远端配置候选已取得，等待显式同步提交，sourceVersion={}, sourceRevision={}",
                        loadResult.sourceVersion(), loadResult.sourceRevision());
                return;
            }
            if (usesSqliteRemoteCurrent()) {
                RemoteCurrent previous = readRemoteCurrent();
                if (previous != null && loadResult.sourceRevision() <= previous.sourceRevision()) {
                    if (loadResult.sourceRevision() != previous.sourceRevision()
                            || !localConfigurationPersistence.matchesRemoteCandidate(previous, latestSnapshot,
                            loadResult.sourceVersion(), loadResult.sourceRevision())) {
                        throw new IllegalStateException("候选早于当前修订或同修订内容不一致");
                    }
                    synchronized (cacheLock) {
                        syncState = "ONLINE";
                        recordSyncSuccess();
                    }
                    // 同版补应用不进入 SQLite 写事务，也不重复已成功的运行目标。
                    if (apply) retryIncompleteApplications();
                    return;
                }
                if (!remoteSnapshotAvailable && previous != null) previousSnapshot = previous.snapshot();
                PendingRemoteCommit attempt = new PendingRemoteCommit(remoteSource(), previous, previousSnapshot,
                        latestSnapshot, loadResult.sourceVersion(), loadResult.sourceRevision());
                synchronized (cacheLock) {
                    pendingRemoteCommit = attempt;
                }
                RemoteCurrent committed;
                try {
                    committed = localConfigurationPersistence.persistRemoteSnapshot(latestSnapshot, attempt.source(),
                            attempt.version(), attempt.revision());
                } catch (ConfigurationCommitUncertainException uncertain) {
                    reconcileRemoteCommit(attempt);
                    return;
                } catch (RuntimeException notCommitted) {
                    synchronized (cacheLock) {
                        pendingRemoteCommit = null;
                    }
                    throw notCommitted;
                }
                finishCommittedRemote(attempt, committed);
                return;
            }
            persistRemoteSnapshotIfRequired(latestSnapshot, loadResult);
            publishAppliedSnapshot(previousSnapshot, latestSnapshot, loadResult.sourceVersion(), loadResult.sourceRevision(), null);
        } catch (Exception e) {
            recordSyncFailure("配置读取或安装未完成");
            log.error("配置同步失败，类型={}", e.getClass().getSimpleName());
        } finally {
            boolean runExplicit;
            synchronized (syncLock) {
                runExplicit = syncTurn == SyncTurn.PROBE_WITH_EXPLICIT_REQUEST;
                // 保留已交接的执行资格，直到显式任务结束，避免被下一轮探测抢占。
                syncTurn = runExplicit ? SyncTurn.EXPLICIT : SyncTurn.IDLE;
            }
            if (runExplicit) submitExplicitSync();
        }
    }

    private void publishAppliedSnapshot(ConfigSnapshot previousSnapshot, ConfigSnapshot latestSnapshot,
                                        String version, long revision, RemoteAuthority authority) {
        ConfigDiff diff = ConfigDiff.between(previousSnapshot, latestSnapshot);
        Set<String> changed = new LinkedHashSet<>(diff.deviceEventIds());
        changed.addAll(diff.changedConnections());
        changed.addAll(diff.changedPoints());
        synchronized (cacheLock) {
            applySnapshot(latestSnapshot);
            sourceVersion = version;
            sourceRevision = revision;
            remoteAuthority = authority;
            if (authority != null) persistedSnapshotAvailable = true;
            pendingRemoteCommit = null;
            syncState = "ONLINE";
            recordSyncSuccess();
            beginApplicationTracking(changed, latestSnapshot, version, revision);
        }
        if (changed.isEmpty()) {
            log.debug("配置同步完成，未检测到增量变更");
            return;
        }
        if (usesSqliteRemoteCurrent()) {
            boolean published = true;
            for (String deviceId : changed) {
                published &= dispatchApplication(deviceId, false);
            }
            if (!published) throw new IllegalStateException("已提交的远端配置未完整发布到运行设备");
        } else {
            publishIncrementalEvents(diff, previousSnapshot, latestSnapshot);
        }
        log.info("配置同步完成: added={}, removed={}, deviceChanged={}, pointChanged={}, connectionChanged={}",
                diff.addedDevices().size(), diff.removedDevices().size(), diff.changedDevices().size(),
                diff.changedPoints().size(), diff.changedConnections().size());
    }

    private void finishCommittedRemote(PendingRemoteCommit attempt, RemoteCurrent committed) {
        try {
            publishAppliedSnapshot(attempt.previousProjection(), committed.snapshot(), attempt.version(),
                    attempt.revision(), committed.authority());
        } catch (RuntimeException publicationFailure) {
            syncState = "COMMITTED_RUNTIME_FAILURE";
            log.error("SQLite 已提交远端来源修订，但运行投影未完整发布，来源={}，修订={}",
                    attempt.source(), attempt.revision());
        }
    }

    /** 不重新拉取或重写候选；只在原写事务结束后的独立只读事务里确认结果。 */
    private void reconcileRemoteCommit(PendingRemoteCommit attempt) {
        syncState = "COMMIT_PENDING";
        try {
            RemoteCurrent current = localConfigurationPersistence.readRemoteCurrent(attempt.source()).orElse(null);
            if (current != null && localConfigurationPersistence.matchesRemoteCandidate(current, attempt.candidate(),
                    attempt.version(), attempt.revision())) {
                finishCommittedRemote(attempt, current);
                return;
            }
            if (Objects.equals(current == null ? null : current.authority(),
                    attempt.previous() == null ? null : attempt.previous().authority())
                    && Objects.equals(current == null ? null : current.row(),
                    attempt.previous() == null ? null : attempt.previous().row())) {
                synchronized (cacheLock) {
                    remoteAuthority = current == null ? null : current.authority();
                    persistedSnapshotAvailable = current != null;
                    pendingRemoteCommit = null;
                }
                lastFailureTime = System.currentTimeMillis();
                consecutiveFailures.incrementAndGet();
                syncState = "COMMIT_NOT_APPLIED";
                log.warn("远端快照经只读对账确认未提交，保留上次可信配置，来源={}，修订={}",
                        attempt.source(), attempt.revision());
                return;
            }
        } catch (RuntimeException unreadable) {
            // 读取失败不能证明提交结果，继续保留上次可信投影。
        }
        log.warn("远端快照提交仍待确认，不重写且暂停来源切换，来源={}，修订={}", attempt.source(), attempt.revision());
    }

    private record PendingRemoteCommit(String source, RemoteCurrent previous, ConfigSnapshot previousProjection,
                                       ConfigSnapshot candidate, String version, long revision) { }

    /**
     * 查询并返回业务数据。
     */
    public List<DeviceInfo> loadAllDevices() {
        if (usesSqliteRemoteCurrent()) return List.copyOf(trustedRemoteProjection().devices().values());
        if (remoteSnapshotAvailable) {
            synchronized (cacheLock) {
                return List.copyOf(deviceConfigs.values());
            }
        }

        List<DeviceInfo> devices = sanitizeDevices(configLoader.loadAllDevices());
        synchronized (cacheLock) {
            deviceConfigs.clear();
            Set<String> activeDeviceIds = new LinkedHashSet<>();
            for (DeviceInfo device : devices) {
                deviceConfigs.put(device.getDeviceId(), device);
                activeDeviceIds.add(device.getDeviceId());
            }
            pruneStaleDeviceState(activeDeviceIds);
        }
        log.info("成功加载 {} 个设备配置", devices.size());
        return devices;
    }

    /**
     * 查询并返回业务数据。
     */
    public DeviceInfo loadDevice(String deviceId) {
        if (usesSqliteRemoteCurrent()) return trustedRemoteProjection().device(deviceId);
        if (remoteSnapshotAvailable) {
            synchronized (cacheLock) {
                return deviceConfigs.get(deviceId);
            }
        }

        DeviceInfo device = configLoader.loadDevice(deviceId);
        synchronized (cacheLock) {
            if (device != null) {
                deviceConfigs.put(deviceId, device);
                log.debug("成功加载设备配置: {}", deviceId);
            } else {
                removeDeviceState(deviceId);
            }
        }
        return device;
    }

    /**
     * 查询并返回业务数据。
     */
    public List<DataPoint> loadDataPoints(String deviceId) {
        if (usesSqliteRemoteCurrent()) return trustedRemoteProjection().points(deviceId);
        if (remoteSnapshotAvailable) {
            synchronized (cacheLock) {
                return pointConfigs.getOrDefault(deviceId, List.of());
            }
        }

        List<DataPoint> points = sanitizePoints(configLoader.loadDataPoints(deviceId));
        synchronized (cacheLock) {
            pointConfigs.put(deviceId, points);
        }
        log.debug("成功加载设备 {} 的数据点配置，共 {} 个点", deviceId, points.size());
        return points;
    }

    /**
     * 查询并返回业务数据。
     */
    public DeviceConnection loadConnectionConfig(String deviceId) {
        if (usesSqliteRemoteCurrent()) return trustedRemoteProjection().connection(deviceId);
        if (remoteSnapshotAvailable) {
            synchronized (cacheLock) {
                return connectionConfigs.get(deviceId);
            }
        }

        DeviceConnection connection = configLoader.loadConnectionConfig(deviceId);
        synchronized (cacheLock) {
            if (connection != null) {
                connectionConfigs.put(deviceId, connection);
                log.debug("成功加载连接配置: {}", deviceId);
            } else {
                connectionConfigs.remove(deviceId);
            }
        }
        return connection;
    }

    /**
     * 执行当前业务逻辑。
     */
    public void notifyConfigUpdate(String configType, String deviceId) {
        log.info("开始同步配置类型 {}", configType);
        publishConfigEvent(createManualEvent(configType, deviceId));
        lastSyncTime = System.currentTimeMillis();
        log.info("配置类型 {} 同步完成", configType);
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean publishConfigEvent(ConfigUpdateEvent event) {
        if (configListeners.isEmpty()) return true;

        int successCount = 0;
        int failCount = 0;
        for (Consumer<ConfigUpdateEvent> listener : configListeners) {
            try {
                listener.accept(event);
                successCount++;
            } catch (Exception e) {
                log.error("配置监听器执行失败，类型={}", e.getClass().getSimpleName());
                failCount++;
            }
        }
        log.debug("配置变更通知完成，成功={}, 失败={}", successCount, failCount);
        return failCount == 0;
    }

    public Map<String, DeviceInfo> getDeviceConfigs() {
        return snapshotCurrentConfig().devices();
    }

    public Map<String, List<DataPoint>> getPointConfigs() {
        return snapshotCurrentConfig().points();
    }

    public Map<String, DeviceConnection> getConnectionConfigs() {
        return snapshotCurrentConfig().connections();
    }

    public long getLastSyncTime() {
        return lastSyncTime;
    }

    public long getLastFailureTime() {
        return lastFailureTime;
    }

    public String getSourceVersion() {
        return sourceVersion;
    }

    public long getSourceRevision() {
        return sourceRevision;
    }

    public String getSourceScope() {
        return remoteSource();
    }

    public String getSyncState() {
        return syncState;
    }

    /**
     * 返回最近一次来源修订的提交与运行应用状态。
     *
     * @return 不含配置正文的状态快照
     */
    public ApplicationStatusSnapshot getApplicationStatus() {
        synchronized (cacheLock) {
            return new ApplicationStatusSnapshot(getServiceId(), lastSyncTime, consecutiveFailures.get(),
                    getSyncInterval(), lastFailureTime, sourceVersion, sourceRevision, getSourceScope(), syncState,
                    remoteAuthority == null ? deviceConfigs.size() : remoteAuthority.deviceRevisions().size(),
                    commitStatusLocked(), aggregateApplicationStatus(applicationTargets.values()),
                    applicationRevision, List.copyOf(applicationTargets.values()));
        }
    }

    /**
     * 记录一个已提交来源修订的运行应用结果。旧修订或已被新修订替代的回执会被丢弃。
     *
     * @param event 配置变更事件
     * @param status 运行应用终态
     * @param generation 运行代次
     * @param intentRevision 用户运行意图修订
     * @param message 脱敏结果说明
     */
    public void recordApplicationResult(ConfigUpdateEvent event, String status, long generation,
                                        long intentRevision, String message) {
        synchronized (cacheLock) {
            if (!isCurrentApplicationAttemptLocked(event)) return;
            ApplicationTargetStatus previous = applicationTargets.get(event.getDeviceId());
            if (ConfigUpdateType.LOCAL_DELETE.getValue().equals(event.getConfigType())) {
                if ("FAILED".equals(status)) {
                    removalTargets.add(event.getDeviceId());
                } else if ("REMOVED".equals(status) || "CANCELLED".equals(status)) {
                    removalTargets.remove(event.getDeviceId());
                }
            }
            applicationTargets.put(event.getDeviceId(), new ApplicationTargetStatus(event.getDeviceId(),
                    event.getSourceRevision(), event.getSourceVersion(), status, generation,
                    intentRevision > 0L ? intentRevision : previous.intentRevision(), message, System.currentTimeMillis()));
            applicationAttempts.remove(event.getDeviceId());
        }
    }

    /** 绑定生命周期入口确认的原意图；事件派发失败不抹去已有绑定。 */
    public void bindApplicationIntent(ConfigUpdateEvent event, long generation, long intentRevision) {
        synchronized (cacheLock) {
            if (intentRevision <= 0L || !isCurrentApplicationAttemptLocked(event)) return;
            ApplicationTargetStatus target = applicationTargets.get(event.getDeviceId());
            if (target.intentRevision() != 0L) return;
            applicationTargets.put(event.getDeviceId(), new ApplicationTargetStatus(target.deviceId(),
                    target.sourceRevision(), target.sourceVersion(), target.status(), generation,
                    intentRevision, target.message(), target.updateTime()));
        }
    }

    /** 只核对运行应用的所有权，不在发布锁内访问 SQLite 或调度器。 */
    public boolean isCurrentApplicationAttempt(ConfigUpdateEvent event) {
        synchronized (cacheLock) {
            return isCurrentApplicationAttemptLocked(event);
        }
    }

    private boolean isCurrentApplicationAttemptLocked(ConfigUpdateEvent event) {
        return event != null && event.getSourceRevision() != null && event.getSourceRevision() > 0L
                && applicationRevision == event.getSourceRevision()
                && Objects.equals(applicationSourceVersion, event.getSourceVersion())
                && event.getDeviceId() != null && event.getEventId() != null
                && event.getEventId().equals(applicationAttempts.get(event.getDeviceId()));
    }

    /** 当前修订的提交/应用快照，供应用层映射为稳定 HTTP DTO。 */
    public record ApplicationStatusSnapshot(String serviceId, long lastSyncTime, int consecutiveFailures,
                                             long syncInterval, long lastFailureTime, String sourceVersion,
                                             long sourceRevision, String sourceScope, String syncState,
                                             int snapshotDeviceCount, String commitStatus, String applicationStatus,
                                             long applicationRevision,
                                             List<ApplicationTargetStatus> targets) {
        public ApplicationStatusSnapshot {
            targets = targets == null ? List.of() : List.copyOf(targets);
        }
    }

    /** 单个设备的配置应用终态，不携带设备配置或敏感信息。 */
    public record ApplicationTargetStatus(String deviceId, long sourceRevision, String sourceVersion,
                                          String status, long generation, long intentRevision,
                                          String message, long updateTime) { }

    public boolean isPersistedSnapshotAvailable() {
        return persistedSnapshotAvailable;
    }

    public int getSnapshotDeviceCount() {
        synchronized (cacheLock) {
            PendingRemoteCommit attempt = pendingRemoteCommit;
            if (attempt != null) return attempt.previousProjection().devices().size();
            if (remoteSnapshotAvailable) return deviceConfigs.size();
        }
        return persistedSnapshotAvailable ? persistedDeviceIds().size() : 0;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures.get();
    }

    public long getSyncInterval() {
        return configProperties.getSyncInterval();
    }

    public String getServiceId() {
        return configProperties.getServiceId();
    }

    public int getListenerCount() {
        return configListeners.size();
    }

    /**
     * 清理或删除业务数据。
     */
    public void clearCache() {
        synchronized (cacheLock) {
            deviceConfigs.clear();
            pointConfigs.clear();
            connectionConfigs.clear();
            remoteSnapshotAvailable = false;
        }
        log.info("配置缓存已清空");
    }

    /**
     * 更新或刷新业务状态。
     */
    public void triggerManualSync() {
        log.info("手动触发配置同步");
        if (reserveSyncTurn(true)) submitExplicitSync();
    }

    private void submitExplicitSync() {
        try {
            syncExecutor.execute(() -> executeSync(true));
        } catch (RejectedExecutionException e) {
            log.warn("手动配置同步任务提交失败，回退当前线程执行", e);
            executeSync(true);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private void safeSyncAllConfig(boolean apply) {
        try {
            syncAllConfig(apply);
        } catch (Exception e) {
            log.error("手动配置同步失败", e);
        }
    }

    /**
     * 记录或统计业务状态。
     */
    private void recordSyncSuccess() {
        synchronized (cacheLock) {
            lastSyncTime = System.currentTimeMillis();
            consecutiveFailures.set(0);
        }
    }

    /**
     * 记录或统计业务状态。
     */
    private void recordSyncFailure(String errorMessage) {
        lastFailureTime = System.currentTimeMillis();
        int failureCount = consecutiveFailures.incrementAndGet();
        syncState = persistedSnapshotAvailable ? "OFFLINE_CONFIG" : "DEGRADED";
        log.warn("配置同步失败，保留最后有效快照，连续失败次数={}，原因={}",
                failureCount, errorMessage);
    }

    /**
     * 执行当前业务逻辑。
     */
    private void publishIncrementalEvents(ConfigDiff diff,
                                          ConfigSnapshot previousSnapshot,
                                          ConfigSnapshot latestSnapshot) {
        for (String deviceId : diff.deviceEventIds()) {
            boolean connectionChanged = diff.changedConnections().contains(deviceId);
            publishConfigEvent(createDeviceEvent(deviceId, connectionChanged));
        }

        Set<String> connectionEvents = new LinkedHashSet<>(diff.changedConnections());
        connectionEvents.removeAll(diff.removedDevices());
        for (String deviceId : connectionEvents) {
            publishConfigEvent(createConnectionEvent(deviceId));
        }

        Set<String> pointEvents = new LinkedHashSet<>(diff.changedPoints());
        pointEvents.removeAll(diff.removedDevices());
        for (String deviceId : pointEvents) {
            int pointCountChange = latestSnapshot.points(deviceId).size() - previousSnapshot.points(deviceId).size();
            publishConfigEvent(createPointsEvent(deviceId, pointCountChange));
        }
    }

    private void beginApplicationTracking(Set<String> deviceIds, ConfigSnapshot latestSnapshot, String version, long revision) {
        if (applicationRevision == revision && Objects.equals(applicationSourceVersion, version)) return;
        List<ApplicationTargetStatus> incomplete = applicationTargets.values().stream()
                .filter(this::isIncompleteApplication).toList();
        Set<String> previousRemovalTargets = new LinkedHashSet<>(removalTargets);
        applicationTargets.clear();
        applicationAttempts.clear();
        removalTargets.clear();
        applicationRevision = revision;
        applicationSourceVersion = version;

        if (!usesSqliteRemoteCurrent() || revision < 1L) {
            return;
        }
        for (String deviceId : deviceIds) {
            applicationTargets.put(deviceId, new ApplicationTargetStatus(deviceId, revision, version,
                    "PENDING", 0L, 0L, null, System.currentTimeMillis()));
        }
        // 首次撤下由生命周期建立 STOP 意图；仅已绑定的旧撤下可随新版继续清理。
        for (ApplicationTargetStatus target : incomplete) {
            if (previousRemovalTargets.contains(target.deviceId())
                    && !latestSnapshot.devices().containsKey(target.deviceId())) {
                removalTargets.add(target.deviceId());
                boolean canContinue = target.intentRevision() > 0L;
                if (canContinue) deviceIds.add(target.deviceId());
                applicationTargets.put(target.deviceId(), new ApplicationTargetStatus(target.deviceId(), revision,
                        version, canContinue ? "PENDING" : "FAILED", target.generation(), target.intentRevision(), target.message(),
                        System.currentTimeMillis()));
            }
        }
        // 没有配置变化的目标只能沿用原意图，不把旧失败附着到后来显式 START。
        for (ApplicationTargetStatus target : incomplete) {
            if (!previousRemovalTargets.contains(target.deviceId()) && target.intentRevision() > 0L
                    && latestSnapshot.devices().containsKey(target.deviceId())
                    && deviceIds.add(target.deviceId())) {
                applicationTargets.put(target.deviceId(), new ApplicationTargetStatus(target.deviceId(), revision,
                        version, "PENDING", target.generation(), target.intentRevision(), null, System.currentTimeMillis()));
            }
        }
    }

    private boolean isIncompleteApplication(ApplicationTargetStatus target) {
        return "PENDING".equals(target.status()) || "FAILED".equals(target.status());
    }

    private boolean canRetryApplication(ApplicationTargetStatus target) {
        return "FAILED".equals(target.status()) && target.intentRevision() > 0L
                && (removalTargets.contains(target.deviceId())
                ? !deviceConfigs.containsKey(target.deviceId())
                : deviceConfigs.containsKey(target.deviceId()));
    }

    /** 无可用新版时，只补已确认修订中仍能绑定原运行意图的失败目标。 */
    private void retryIncompleteApplications() {
        List<String> failed;
        synchronized (cacheLock) {
            failed = applicationTargets.values().stream().filter(this::canRetryApplication)
                    .map(ApplicationTargetStatus::deviceId).toList();
        }
        failed.forEach(deviceId -> dispatchApplication(deviceId, true));
    }

    private boolean dispatchApplication(String deviceId, boolean retry) {
        ConfigUpdateEvent event;
        synchronized (cacheLock) {
            ApplicationTargetStatus target = applicationTargets.get(deviceId);
            if (target == null || !(retry ? canRetryApplication(target) : "PENDING".equals(target.status()))
                    || applicationAttempts.containsKey(deviceId)) return true;
            boolean removal = removalTargets.contains(deviceId) || !deviceConfigs.containsKey(deviceId);
            if (removal) removalTargets.add(deviceId);
            event = createDeviceEvent(deviceId, true, applicationSourceVersion, applicationRevision);
            if (removal) event.setConfigType(ConfigUpdateType.LOCAL_DELETE.getValue());
            if (target.intentRevision() > 0L) event.setExpectedApplicationIntent(target.intentRevision());
            applicationAttempts.put(deviceId, event.getEventId());
            applicationTargets.put(deviceId, new ApplicationTargetStatus(deviceId, applicationRevision,
                    applicationSourceVersion, "PENDING", target.generation(), target.intentRevision(), null,
                    System.currentTimeMillis()));
        }
        boolean published = !configListeners.isEmpty() && publishConfigEvent(event);
        if (!published) recordApplicationResult(event, "FAILED", 0L, 0L, "配置事件通知失败");
        return published;
    }

    private String commitStatusLocked() {
        if (pendingRemoteCommit != null || "COMMIT_PENDING".equals(syncState)) return "PENDING_CONFIRMATION";
        if ("COMMIT_NOT_APPLIED".equals(syncState)) return "NOT_APPLIED";
        if (remoteAuthority != null || "ONLINE".equals(syncState)
                || "COMMITTED_RUNTIME_FAILURE".equals(syncState)) return "COMMITTED";
        if ("UNKNOWN".equals(syncState)) return "UNKNOWN";
        return "UNAVAILABLE";
    }

    private String aggregateApplicationStatus(Iterable<ApplicationTargetStatus> statuses) {
        int total = 0;
        int pending = 0;
        int failed = 0;
        int cancelled = 0;
        int notRequired = 0;
        for (ApplicationTargetStatus status : statuses) {
            total++;
            switch (status.status()) {
                case "PENDING" -> pending++;
                case "FAILED" -> failed++;
                case "CANCELLED" -> cancelled++;
                case "NOT_REQUIRED" -> notRequired++;
                case "APPLIED", "REMOVED" -> { }
                default -> pending++;
            }
        }
        if (pending > 0) return "PENDING";
        if (failed > 0 && total - failed - cancelled - notRequired > 0) return "PARTIAL";
        if (failed > 0) return "FAILED";
        if (notRequired == total) return "NOT_REQUIRED";
        if (cancelled == total - notRequired) return "CANCELLED";
        return "COMPLETED";
    }

    /**
     * 查询并返回业务数据。
     */
    private ConfigSnapshot snapshotCurrentConfig() {
        synchronized (cacheLock) {
            return new ConfigSnapshot(deviceConfigs, pointConfigs, connectionConfigs);
        }
    }

    /**
     * 处理当前业务流程。
     */
    private void applySnapshot(ConfigSnapshot snapshot) {
        synchronized (cacheLock) {
            deviceConfigs.clear();
            deviceConfigs.putAll(snapshot.devices());
            pointConfigs.clear();
            pointConfigs.putAll(snapshot.points());
            connectionConfigs.clear();
            connectionConfigs.putAll(snapshot.connections());
            remoteSnapshotAvailable = true;
        }
    }

    /** 将远端快照中的设备来源标记为 remote，避免未经明确标记的运行对象进入 SQLite current。 */
    private ConfigSnapshot normalizeRemoteSnapshot(ConfigSnapshot snapshot) {
        Map<String, DeviceInfo> devices = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, DeviceInfo> entry : snapshot.devices().entrySet()) {
            DeviceInfo source = entry.getValue();
            DeviceInfo device = copyDeviceInfo(source);
            device.setConfigSource("remote");
            device.setSourceScope(remoteSource());
            device.setTemporaryConfig(false);
            devices.put(entry.getKey(), device);
        }
        return new ConfigSnapshot(devices, snapshot.points(), snapshot.connections());
    }

    private DeviceInfo copyDeviceInfo(DeviceInfo source) {
        if (source == null) throw new IllegalStateException("远端快照设备为空");
        DeviceInfo copy = new DeviceInfo();
        copy.setDeviceId(source.getDeviceId());
        copy.setId(source.getId());
        copy.setDeviceName(source.getDeviceName());
        copy.setDeviceAlias(source.getDeviceAlias());
        copy.setProductKey(source.getProductKey());
        copy.setProductName(source.getProductName());
        copy.setGroupId(source.getGroupId());
        copy.setGroupName(source.getGroupName());
        copy.setProtocolType(source.getProtocolType());
        copy.setConnectionType(source.getConnectionType());
        copy.setIpAddress(source.getIpAddress());
        copy.setPort(source.getPort());
        copy.setAuthConfig(source.getAuthConfig());
        copy.setCollectionInterval(source.getCollectionInterval());
        copy.setReportInterval(source.getReportInterval());
        copy.setCloudTarget(source.getCloudTarget());
        copy.setMaxRetryCount(source.getMaxRetryCount());
        copy.setCreateTime(source.getCreateTime());
        copy.setUpdateTime(source.getUpdateTime());
        copy.setRemark(source.getRemark());
        copy.setSourceScope(source.getSourceScope());
        return copy;
    }

    /** 网络读取在事务外完成，只有完整校验且 SQLite 原子提交成功后才切换运行快照。 */
    private void persistRemoteSnapshotIfRequired(ConfigSnapshot snapshot, ConfigLoadResult loadResult) {
        if (localConfigurationPersistence == null) {
            return;
        }
        if (loadResult.sourceRevision() <= 0) {
            // file/legacy-json 加载器没有远端来源修订号，必须保持既有文件来源语义，不能误当远端快照。
            if (!(configLoader instanceof RemoteConfigLoader)) {
                return;
            }
            throw new IllegalStateException("远端配置缺少合法来源修订，拒绝绕过 SQLite 持久化");
        }
        String source = "remote:" + configProperties.getTenantId() + ":" + configProperties.getServiceId();
        localConfigurationPersistence.persistRemoteSnapshot(snapshot, source,
                requireSourceVersion(loadResult.sourceVersion()), loadResult.sourceRevision());
    }

    private String requireSourceVersion(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("远端配置缺少内容版本");
        }
        return value;
    }

    /** 校验远端快照的来源版本，避免未知版本绕过 SQLite current。 */
    private void validateRemoteSnapshotMetadata(ConfigLoadResult loadResult) {
        if (!(configLoader instanceof RemoteConfigLoader)) {
            return;
        }
        requireSourceVersion(loadResult.sourceVersion());
        if (loadResult.sourceRevision() < 1) {
            throw new IllegalStateException("远端配置缺少合法来源修订");
        }
    }

    /** 远端定时探测只取得候选，不自动替换 current；显式同步才允许提交。 */
    private boolean shouldDeferAutomaticRemoteApply() {
        return configLoader instanceof RemoteConfigLoader;
    }

    private boolean hasPersistedSnapshot() {
        return localConfigurationPersistence != null
                && configLoader instanceof RemoteConfigLoader
                && localConfigurationPersistence.hasRemoteSnapshot(remoteSource());
    }

    boolean usesSqliteRemoteCurrent() {
        return configLoader instanceof RemoteConfigLoader && localConfigurationPersistence != null;
    }

    /** 读取一次稳定的选择依据；发布锁内不做数据库 I/O。 */
    <T> T readAuthority(Function<RemoteRead, T> read) {
        if (!usesSqliteRemoteCurrent()) return read.apply(null);
        for (int attempt = 0; attempt < 3; attempt++) {
            PendingRemoteCommit pending;
            RemoteAuthority authority;
            synchronized (cacheLock) {
                pending = pendingRemoteCommit;
                authority = remoteAuthority;
            }
            RemoteRead selection = new RemoteRead(remoteSource(), authority, pending != null,
                    pending == null ? null : pending.previous());
            try {
                T result = read.apply(selection);
                synchronized (cacheLock) {
                    if (pendingRemoteCommit == pending && remoteAuthority == authority) return result;
                }
            } catch (RuntimeException failure) {
                synchronized (cacheLock) {
                    if (pendingRemoteCommit == pending && remoteAuthority == authority) throw failure;
                }
            }
        }
        throw new IllegalStateException("远端配置切换期间未取得稳定读取视图");
    }


    /** 锁内只执行内存安装，不执行数据库读取、事件通知或生命周期操作。 */
    boolean admitRemoteStart(String deviceId, long expectedRevision, long deviceRevision,
                             java.util.function.BooleanSupplier install) {
        synchronized (cacheLock) {
            return pendingRemoteCommit == null && remoteAuthority != null
                    && remoteAuthority.sourceRevision() == expectedRevision
                    && Objects.equals(remoteAuthority.deviceRevisions().get(deviceId), deviceRevision)
                    && install.getAsBoolean();
        }
    }

    private RemoteCurrent readRemoteCurrent() {
        return localConfigurationPersistence.readRemoteCurrent(remoteSource()).orElse(null);
    }

    /** 尚未确认的 SQLite current 不得覆盖上一份可信投影，也不回退到网络分接口。 */
    private ConfigSnapshot trustedRemoteProjection() {
        synchronized (cacheLock) {
            PendingRemoteCommit attempt = pendingRemoteCommit;
            if (attempt != null) return previousRemoteProjection(attempt);
            if (remoteSnapshotAvailable) return snapshotCurrentConfig();
        }
        RemoteCurrent current = readRemoteCurrent();
        synchronized (cacheLock) {
            PendingRemoteCommit attempt = pendingRemoteCommit;
            if (attempt != null) return previousRemoteProjection(attempt);
            if (remoteSnapshotAvailable) return snapshotCurrentConfig();
        }
        if (current == null) throw new IllegalStateException("远端 SQLite current 不存在");
        return current.snapshot();
    }

    private ConfigSnapshot previousRemoteProjection(PendingRemoteCommit attempt) {
        if (attempt.previous() == null) throw new IllegalStateException("远端 SQLite 尚无可信 current");
        return attempt.previousProjection();
    }


    private Set<String> persistedDeviceIds() {
        if (localConfigurationPersistence == null || !(configLoader instanceof RemoteConfigLoader)) {
            return Set.of();
        }
        return localConfigurationPersistence.remoteDeviceIds(remoteSource());
    }

    /** 当前采集服务的远端来源命名空间，不能与本地来源混用。 */
    private String remoteSource() {
        return "remote:" + configProperties.getTenantId() + ":" + configProperties.getServiceId();
    }

    /**
     * 执行当前业务逻辑。
     */
    private void pruneStaleDeviceState(Set<String> activeDeviceIds) {
        List<String> stalePointDeviceIds = new ArrayList<>();
        for (String deviceId : pointConfigs.keySet()) {
            if (!activeDeviceIds.contains(deviceId)) {
                stalePointDeviceIds.add(deviceId);
            }
        }
        for (String deviceId : stalePointDeviceIds) {
            pointConfigs.remove(deviceId);
        }

        List<String> staleConnectionDeviceIds = new ArrayList<>();
        for (String deviceId : connectionConfigs.keySet()) {
            if (!activeDeviceIds.contains(deviceId)) {
                staleConnectionDeviceIds.add(deviceId);
            }
        }
        for (String deviceId : staleConnectionDeviceIds) {
            connectionConfigs.remove(deviceId);
        }
    }

    /**
     * 清理或删除业务数据。
     */
    private void removeDeviceState(String deviceId) {
        if (!hasText(deviceId)) {
            return;
        }
        deviceConfigs.remove(deviceId);
        pointConfigs.remove(deviceId);
        connectionConfigs.remove(deviceId);
    }

    /**
     * 执行当前业务逻辑。
     */
    private List<DeviceInfo> sanitizeDevices(List<DeviceInfo> devices) {
        if (devices == null || devices.isEmpty()) {
            return Collections.emptyList();
        }
        List<DeviceInfo> safeDevices = new ArrayList<>();
        for (DeviceInfo device : devices) {
            if (device != null && hasText(device.getDeviceId())) {
                safeDevices.add(device);
            }
        }
        return Collections.unmodifiableList(safeDevices);
    }

    /**
     * 执行当前业务逻辑。
     */
    private List<DataPoint> sanitizePoints(List<DataPoint> points) {
        if (points == null || points.isEmpty()) {
            return Collections.emptyList();
        }
        List<DataPoint> safePoints = new ArrayList<>();
        for (DataPoint point : points) {
            if (point != null) {
                safePoints.add(point);
            }
        }
        return Collections.unmodifiableList(safePoints);
    }

    /**
     * 创建并返回业务对象。
     */
    private ConfigUpdateEvent createManualEvent(String configType, String deviceId) {
        ConfigUpdateType updateType = ConfigUpdateType.fromValue(configType).orElse(null);
        ConfigUpdateEvent event;
        if (updateType == null) {
            event = ConfigUpdateEvent.builder()
                    .configType(configType)
                    .deviceId(deviceId)
                    .createTime(new Date())
                    .status("pending")
                    .build();
        } else {
            event = switch (updateType) {
                case DEVICE -> createDeviceEvent(deviceId, false);
                case POINTS -> createPointsEvent(deviceId, 0);
                case CONNECTION -> createConnectionEvent(deviceId);
                case COLLECTION -> ConfigUpdateEvent.createCollectionUpdateEvent(deviceId);
                case ALL -> ConfigUpdateEvent.createAllUpdateEvent();
                default -> ConfigUpdateEvent.builder()
                        .configType(updateType.getValue())
                        .deviceId(deviceId)
                        .createTime(new Date())
                        .status("pending")
                        .build();
            };
        }
        event.setSource("manual");
        event.setUpdateTime(new Date());
        return event;
    }

    /**
     * 创建并返回业务对象。
     */
    private ConfigUpdateEvent createDeviceEvent(String deviceId, boolean connectionChanged) {
        return createDeviceEvent(deviceId, connectionChanged, sourceVersion, sourceRevision);
    }

    private ConfigUpdateEvent createDeviceEvent(String deviceId, boolean connectionChanged,
                                                String version, long revision) {
        ConfigUpdateEvent event = ConfigUpdateEvent.createDeviceUpdateEvent(deviceId, connectionChanged);
        event.setSource("config-sync");
        event.setSourceVersion(version);
        event.setSourceRevision(revision > 0 ? revision : null);
        event.setUpdateTime(new Date());
        return event;
    }

    /**
     * 创建并返回业务对象。
     */
    private ConfigUpdateEvent createPointsEvent(String deviceId, int pointCountChange) {
        ConfigUpdateEvent event = ConfigUpdateEvent.createPointsUpdateEvent(deviceId, pointCountChange);
        event.setSource("config-sync");
        event.setUpdateTime(new Date());
        return event;
    }

    /**
     * 创建并返回业务对象。
     */
    private ConfigUpdateEvent createConnectionEvent(String deviceId) {
        ConfigUpdateEvent event = ConfigUpdateEvent.createConnectionUpdateEvent(deviceId);
        event.setSource("config-sync");
        event.setUpdateTime(new Date());
        return event;
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
