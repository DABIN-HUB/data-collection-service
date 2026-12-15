package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.collector.runtime.PointRuntimeStateService;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Source;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 将本地设备 ID 转换为启动准备结果，不负责连接、调度注册和停止清理。
 */
@Slf4j
@Component
public class DeviceStartPreparer {

    private final ConfigManager configManager;
    private final CollectorProperties collectorProperties;
    private final CollectionTaskGuard collectionTaskGuard;
    private final PointRuntimeStateService pointRuntimeStateService;
    private final SchedulerRuntimeState runtimeState;
    private final ReconnectCoordinator reconnectCoordinator;
    private final ObjectProvider<SqliteConfigService> storage;

    public DeviceStartPreparer(ConfigManager configManager,
                               CollectorProperties collectorProperties,
                               CollectionTaskGuard collectionTaskGuard,
                               PointRuntimeStateService pointRuntimeStateService,
                               SchedulerRuntimeState runtimeState,
                               ReconnectCoordinator reconnectCoordinator) {
        this(configManager, collectorProperties, collectionTaskGuard, pointRuntimeStateService, runtimeState,
                reconnectCoordinator, null);
    }

    @Autowired
    public DeviceStartPreparer(ConfigManager configManager, CollectorProperties collectorProperties,
                               CollectionTaskGuard collectionTaskGuard, PointRuntimeStateService pointRuntimeStateService,
                               SchedulerRuntimeState runtimeState, ReconnectCoordinator reconnectCoordinator,
                               ObjectProvider<SqliteConfigService> storage) {
        this.storage = storage;
        this.configManager = configManager;
        this.collectorProperties = collectorProperties;
        this.collectionTaskGuard = collectionTaskGuard;
        this.pointRuntimeStateService = pointRuntimeStateService;
        this.runtimeState = runtimeState;
        this.reconnectCoordinator = reconnectCoordinator;
    }

    StartPreparation prepare(String deviceId) throws Exception {
        DeviceLifecycleCoordinator.StartReservation reservation = reserve(deviceId);
        if (reservation == null) {
            return null;
        }
        return prepareReserved(reservation);
    }

    DeviceLifecycleCoordinator.StartReservation reserve(String deviceId) throws Exception {
        long generation = 0L;
        boolean generationActivated = false;
        try {
            if (runtimeState.isClosed()
                    || runtimeState.getDesiredState(deviceId) != SchedulerRuntimeState.DesiredState.RUNNING
                    || !runtimeState.markStartingIfNotActive(deviceId)) {
                return null;
            }

            generation = collectionTaskGuard.activateNextGeneration(deviceId);
            generationActivated = true;
            runtimeState.markStartingGeneration(deviceId, generation);
            reconnectCoordinator.clear(deviceId);
            if (!isReservationCurrent(deviceId, generation)) {
                cleanupReservedStart(deviceId, generation, false);
                return null;
            }
            return new DeviceLifecycleCoordinator.StartReservation(deviceId, generation,
                    runtimeState.getIntentRevision(deviceId));
        } catch (Exception e) {
            if (generationActivated) {
                collectionTaskGuard.clearDeviceIfCurrent(deviceId, generation);
            }
            runtimeState.clearStarting(deviceId);
            reconnectCoordinator.clear(deviceId);
            throw e;
        }
    }

    StartPreparation prepareReserved(DeviceLifecycleCoordinator.StartReservation reservation) throws Exception {
        String deviceId = reservation.deviceId();
        long generation = reservation.generation();
        boolean adaptiveInitialized = false;
        try {
            if (!isReservationCurrent(deviceId, generation)) {
                cleanupReservedStart(deviceId, generation, false);
                return null;
            }
            long configVersion = configManager.getDeviceConfigVersion(deviceId);
            DeviceInfo deviceInfo = configManager.getDevice(deviceId);
            if (deviceInfo == null) {
                cleanupReservedStart(deviceId, generation, false);
                return null;
            }
            List<DataPoint> dataPoints = configManager.getDataPoints(deviceId);
            if (dataPoints == null || dataPoints.isEmpty()) {
                cleanupReservedStart(deviceId, generation, false);
                return null;
            }

            if (!isReservationCurrent(deviceId, generation)) {
                cleanupReservedStart(deviceId, generation, false);
                return null;
            }
            if (collectorProperties.getAdaptiveCollection().isEnabled()) {
                // 自适应参数在准备阶段加载，迟到连接回调不再改写点位状态。
                loadDataPointsAndAdaptiveConfig(deviceId);
                if (!isReservationCurrent(deviceId, generation)) {
                    cleanupReservedStart(deviceId, generation, false);
                    return null;
                }
                pointRuntimeStateService.initializeDevice(deviceId, dataPoints);
                adaptiveInitialized = true;
            }
            if (!isReservationCurrent(deviceId, generation)) {
                cleanupReservedStart(deviceId, generation, adaptiveInitialized);
                return null;
            }

            if (configManager.getDeviceConfigVersion(deviceId) != configVersion) {
                cleanupReservedStart(deviceId, generation, adaptiveInitialized);
                return null;
            }
            runtimeState.recordAppliedConfigVersion(deviceId, generation, configVersion);
            long connectTimeoutMs = resolveDeviceStartTimeoutMs(deviceId);
            return new StartPreparation(deviceInfo, List.copyOf(dataPoints), generation, connectTimeoutMs);
        } catch (Exception e) {
            cleanupReservedStart(deviceId, generation, adaptiveInitialized);
            throw e;
        }
    }

    ConfigManager.LocalStartConfiguration loadLocalStartConfiguration(String deviceId) {
        return configManager.loadLocalStartConfiguration(deviceId);
    }

    /** 仅接受预留启动所读的同一修订和真实版本实例。旧库的恢复占位标识不是历史证据。 */
    Source captureSource(String id, ConfigManager.LocalStartConfiguration loaded) {
        if (loaded == null || loaded.sourceRevision() != 0 || loaded.persistedRevision() <= 0 || storage == null) return null;
        try {
            DeviceInfo device = loaded.context().getDeviceInfo();
            if (!id.equals(device.getDeviceId()) || !ConfigManager.CONFIG_SOURCE_LOCAL.equals(device.getConfigSource())
                    || !Boolean.TRUE.equals(device.getTemporaryConfig()) || device.getProtocolType() == null
                    || device.getProtocolType().isBlank()) return null;
            var service = storage.getIfAvailable();
            if (service == null) return null;
            var current = service.recoveryDevice(id).orElse(null);
            if (current == null || !id.equals(current.deviceId()) || current.revision() != loaded.persistedRevision()
                    || !ConfigManager.CONFIG_SOURCE_LOCAL.equals(current.source())
                    || current.scope() != null && !ConfigManager.LOCAL_SOURCE_SCOPE.equals(current.scope())
                    || current.incarnation() == null || current.incarnation().isBlank()
                    || current.incarnation().startsWith("revision:")) return null;
            return new Source(id, current.incarnation(), loaded.persistedRevision(), device.getProtocolType());
        } catch (RuntimeException unavailable) {
            log.warn("无法冻结点位历史来源，设备={}，类型={}", id, unavailable.getClass().getSimpleName());
            return null;
        }
    }

    /** 证据获取失败只降级历史，不得将已经成功的运行切换送入失败清理。 */
    boolean bindSource(Source source, long generation, long applied) {
        try {
            return applied > 0 && applied == getConfigVersion(source.deviceId())
                    && collectionTaskGuard.bindRunningSource(generation, applied, source);
        } catch (RuntimeException unavailable) {
            log.warn("无法核实点位运行版本，设备={}，代次={}，类型={}", source.deviceId(), generation,
                    unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /** 不持有生命周期锁或采集提交门做数据库操作，失败不回滚运行事实，也不重试不明提交。 */
    void recordActivation(Source source, long generation, long startedMs) {
        try {
            storage.getObject().recordPointActivation(source, startedMs,
                    () -> collectionTaskGuard.isCurrent(source.deviceId(), generation));
        } catch (RuntimeException unavailable) {
            log.warn("点位生效证据未确认，设备={}，代次={}，修订={}，类型={}", source.deviceId(), generation,
                    source.revision(), unavailable.getClass().getSimpleName());
        }
    }

    boolean installLocalStartConfiguration(String deviceId, long generation,
                                           ConfigManager.LocalStartConfiguration configuration) {
        return configuration == null || configManager.installLocalStartConfiguration(deviceId, generation, configuration);
    }

    void releaseLocalRuntimeConfiguration(String deviceId, long generation) {
        configManager.releaseLocalRuntimeConfiguration(deviceId, generation);
    }

    void releaseStoppedLocalRuntimeConfiguration(String deviceId) {
        configManager.releaseStoppedLocalRuntimeConfiguration(deviceId);
    }

    private boolean isReservationCurrent(String deviceId, long generation) {
        return !runtimeState.isClosed()
                && runtimeState.getDesiredState(deviceId) == SchedulerRuntimeState.DesiredState.RUNNING
                && runtimeState.isStartingGeneration(deviceId, generation)
                && collectionTaskGuard.isCurrent(deviceId, generation);
    }

    private void cleanupReservedStart(String deviceId, long generation, boolean removePointRuntime) {
        boolean owner = collectionTaskGuard.clearDeviceIfCurrent(deviceId, generation);
        owner |= runtimeState.clearStartingIfGeneration(deviceId, generation);
        if (owner) {
            if (removePointRuntime) pointRuntimeStateService.removeDevice(deviceId);
            reconnectCoordinator.clear(deviceId);
        }
    }

    List<String> getStartableDeviceIds() {
        List<String> startableDeviceIds = new ArrayList<>();
        for (String deviceId : configManager.getAllDeviceIds()) {
            try {
                DeviceContext context = configManager.getDeviceContext(deviceId);
                if (context != null
                        && context.getDeviceInfo() != null
                        && context.getConnectionConfig() != null) {
                    startableDeviceIds.add(deviceId);
                }
            } catch (Exception e) {
                log.error("启动设备失败, 设备={}", deviceId, e);
            }
        }
        return List.copyOf(startableDeviceIds);
    }

    long getConfigVersion(String deviceId) {
        return configManager.getDeviceConfigVersion(deviceId);
    }

    boolean containsDevice(String deviceId) {
        return configManager.getDevice(deviceId) != null;
    }

    void loadDataPointsAndAdaptiveConfig(String deviceId) {
        configManager.getDataPointsAndAdaptiveConfig(deviceId);
    }

    long resolveDeviceStartTimeoutMs(String deviceId) {
        long defaultTimeoutMs = Math.max(1000L, collectorProperties.getScheduler().getDeviceStartTimeoutMs());
        DeviceConnection connection = configManager.getConnectionConfig(deviceId);
        if (connection == null) {
            return defaultTimeoutMs;
        }

        Long configuredTimeout = firstPositive(
                toLong(connection.getConnectTimeout()),
                toLong(connection.getInt("connectTimeoutMs", null)),
                toLong(connection.getInt("connectTimeout", null)),
                toLong(connection.getTimeout()));
        if (configuredTimeout == null) {
            return defaultTimeoutMs;
        }
        return Math.max(1000L, Math.min(configuredTimeout, defaultTimeoutMs));
    }

    private Long firstPositive(Long... candidates) {
        if (candidates == null) {
            return null;
        }
        for (Long candidate : candidates) {
            if (candidate != null && candidate > 0) {
                return candidate;
            }
        }
        return null;
    }

    private Long toLong(Integer value) {
        return value == null ? null : value.longValue();
    }
}
