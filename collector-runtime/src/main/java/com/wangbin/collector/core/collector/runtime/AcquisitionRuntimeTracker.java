package com.wangbin.collector.core.collector.runtime;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.collector.scheduler.AdaptiveCollectionUtil;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Cadence;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.ClockIssue;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Evidence;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Origin;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Sample;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.TimeSource;
import com.wangbin.collector.core.config.validator.ProtocolPointValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** 只记录当前设备代次的点位采集事实，不把缓存命中或批次提交当作点位成功。 */
@Slf4j
@Component
public class AcquisitionRuntimeTracker {
    private final CollectionTaskGuard taskGuard;
    private final List<ProtocolPointValidator> validators;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    private final boolean monitoring;

    @Autowired
    public AcquisitionRuntimeTracker(CollectionTaskGuard taskGuard, List<ProtocolPointValidator> validators,
                                     CollectorProperties properties) {
        this.taskGuard = taskGuard;
        this.validators = List.copyOf(validators);
        this.monitoring = properties.getCommon().isEnableMonitor();
    }

    public AcquisitionRuntimeTracker(CollectionTaskGuard taskGuard, List<ProtocolPointValidator> validators) {
        this.taskGuard = taskGuard;
        this.validators = List.copyOf(validators);
        this.monitoring = true;
    }

    public AcquisitionRuntimeTracker(CollectionTaskGuard taskGuard) {
        this(taskGuard, List.of());
    }

    /** 启动新代次时重置首次有效值窗口，同时限定可记录的稳定点位身份。 */
    public void open(String deviceId, long generation, List<DataPoint> configuredPoints) {
        open(deviceId, generation, null, configuredPoints);
    }

    /** 按协议扩展校验单点，坏点保留失败事实但不进入读取计划。 */
    public void open(String deviceId, long generation, DeviceInfo device, List<DataPoint> configuredPoints) {
        if (!taskGuard.isCurrent(deviceId, generation)) return;
        Window window = new Window(generation, device == null ? null : device.getProtocolType());
        if (configuredPoints != null) {
            for (DataPoint point : configuredPoints) {
                if (point == null || point.getPointId() == null || point.getPointId().isBlank()) continue;
                PointFact fact = new PointFact(point.getPointCode(), point.getAddress(), point.getDataType());
                window.points.put(point.getPointId(), fact);
                fact.participating = point.isEnabled() && !"W".equalsIgnoreCase(point.getReadWrite());
                if (monitoring && fact.participating && !"EVENT".equalsIgnoreCase(point.getCollectionMode())
                        && !"SUBSCRIPTION".equalsIgnoreCase(point.getCollectionMode())) {
                    fact.configuredMs = point.getBaseCollectionInterval() != null && point.getBaseCollectionInterval() > 0
                            ? point.getBaseCollectionInterval()
                            : device != null && device.getCollectionInterval() != null && device.getCollectionInterval() > 0
                            ? device.getCollectionInterval().longValue() : AdaptiveCollectionUtil.DEFAULT_BASE_COLLECTION_INTERVAL;
                }
                if (device == null) continue;
                for (ProtocolPointValidator validator : validators) {
                    if (!validator.supports(device)) continue;
                    try {
                        validator.validate(List.of(point));
                    } catch (IllegalArgumentException invalid) {
                        fact.configError = invalid.getMessage();
                        fact.lastAttemptAt = System.currentTimeMillis();
                        failure(fact, fact.lastAttemptAt, "CONFIG_ERROR");
                        break;
                    }
                }
            }
        }
        taskGuard.commitIfCurrent(deviceId, generation, () -> windows.put(deviceId, window));
    }

    public boolean isValidPoint(String deviceId, long generation, String pointId) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return false;
        synchronized (window) {
            PointFact fact = window.points.get(pointId);
            return fact != null && fact.configError == null && taskGuard.isCurrent(deviceId, generation);
        }
    }

    /** 已实际建出的轮询计划是模式事实；未命中轮询计划的点位仍可能由事件源产生。 */
    public void markPollingPlan(String deviceId, long generation, Set<String> pointIds) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || pointIds == null) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            for (String pointId : pointIds) {
                PointFact fact = window.points.get(pointId);
                if (fact == null) continue;
                fact.polling = true;
                if (fact.configError == null && fact.configuredMs > 0L && fact.cadence == null) {
                    fact.cadence = new PollingCadence(fact.configuredMs);
                }
            }
        }
    }

    /** 成功完成一次轮询读取后逐点核对，缺失/null 是失败而不是成功点位。 */
    public void recordPollingResults(String deviceId, long generation, List<DataPoint> points,
                                     Map<String, Object> values) {
        recordPollingResults(deviceId, generation, points, values, System.currentTimeMillis());
    }

    public void recordPollingResults(String deviceId, long generation, List<DataPoint> points,
                                     Map<String, Object> values, long requestedAt) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || points == null) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            long now = System.currentTimeMillis();
            for (DataPoint point : points) {
                if (point == null) continue;
                PointFact fact = window.points.get(point.getPointId());
                if (fact == null || fact.configError != null) continue;
                // 本代次真实轮询返回了可解码的点值，证明协议读取成功；TCP 连通和空响应均不计入。
                if (values != null && values.get(point.getPointId()) != null && window.protocolReadyAt == 0L) {
                    window.protocolReadyAt = now;
                }
                fact.polling = true;
                fact.lastAttemptAt = now;
                if (values == null || values.get(point.getPointId()) == null) {
                    if (fact.failureReason != null && fact.lastFailureAt >= requestedAt) continue;
                    failure(fact, now, values != null && values.containsKey(point.getPointId())
                            ? "NO_VALUE" : "MAPPING_ERROR");
                }
            }
        }
    }

    /** 超时、异常或执行器拒绝时给本轮已请求点位记失败；旧代次一律丢弃。 */
    public void recordPollingFailure(String deviceId, long generation, List<DataPoint> points, String reason) {
        recordPollingFailure(deviceId, generation, points, reason, null);
    }

    public void recordPollingFailure(String deviceId, long generation, List<DataPoint> points,
                                     String reason, String detail) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || points == null) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            long now = System.currentTimeMillis();
            for (DataPoint point : points) {
                if (point == null) continue;
                PointFact fact = window.points.get(point.getPointId());
                if (fact != null && fact.configError == null) {
                    fact.polling = true;
                    fact.lastAttemptAt = now;
                    failure(fact, now, normalizeReason(reason));
                    fact.failureMessage = detail;
                }
            }
        }
    }

    /** 现有推送回调只有设备身份：可确认设备有事件，但不能凭空归属到某个点位。 */
    public void recordDeviceEvent(String deviceId, long generation, long collectTime) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            long now = System.currentTimeMillis();
            long timestamp = normalizedTime(collectTime, now);
            window.lastEventAt = Math.max(window.lastEventAt, timestamp);
        }
    }

    /** 事件仅记录收到点位事实；有效值须由缓存后处理的 recordCachedPoint 确认。 */
    public void recordPointEvent(String deviceId, long generation, String pointId,
                                 boolean succeeded, Integer qualityCode, long collectTime) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || pointId == null) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            PointFact fact = window.points.get(pointId);
            if (fact == null || fact.configError != null) return;
            long now = System.currentTimeMillis();
            long timestamp = normalizedTime(collectTime, now);
            if (timestamp < Math.max(fact.lastObservedAt, fact.lastFailureAt)) return;
            fact.event = true;
            fact.lastAttemptAt = timestamp;
            if (succeeded) {
                window.lastEventAt = Math.max(window.lastEventAt, timestamp);
            } else {
                failure(fact, timestamp, "COMM_ERROR");
            }
        }
    }

    /** 外部协议事件可显式上报点位错误，未知类型才降级为通信错误。 */
    public void recordPointFailure(String deviceId, long generation, String pointId, String reason, long at) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || pointId == null) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            PointFact fact = window.points.get(pointId);
            if (fact == null || fact.configError != null) return;
            long timestamp = normalizedTime(at, System.currentTimeMillis());
            fact.lastAttemptAt = Math.max(fact.lastAttemptAt, timestamp);
            failure(fact, timestamp, normalizeReason(reason));
        }
    }

    private String normalizeReason(String reason) {
        if (reason == null) return "COMM_ERROR";
        return switch (reason) {
            case "CONFIG_ERROR", "COMM_ERROR", "MAPPING_ERROR", "DECODE_ERROR", "NO_VALUE",
                    "QUALITY_BAD", "PROCESS_ERROR", "CACHE_ERROR" -> reason;
            default -> "COMM_ERROR";
        };
    }

    /** 订阅确认只更新有效期，不刷新最后采样时间或制造一次采集成功。 */
    public void recordEventLease(String deviceId, long generation, String pointId, long expiresAt) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return;
        synchronized (window) {
            if (!taskGuard.isCurrent(deviceId, generation)) return;
            PointFact fact = window.points.get(pointId);
            if (fact != null) fact.eventLeaseExpiresAt = Math.max(0L, expiresAt);
        }
    }

    public long eventLeaseExpiresAt(String deviceId, long generation, String pointId) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return 0L;
        synchronized (window) {
            PointFact fact = window.points.get(pointId);
            return fact != null && taskGuard.isCurrent(deviceId, generation) ? fact.eventLeaseExpiresAt : 0L;
        }
    }

    /** 启动失败只能清理自己的代次，不能覆盖已经启动的新窗口。 */
    public void clearIfGeneration(String deviceId, long generation) {
        windows.computeIfPresent(deviceId, (ignored, window) -> window.generation == generation ? null : window);
    }

    /** 最终提交前核对设备与点位定义，不能只匹配点位编号。 */
    public boolean matchesPoint(String deviceId, Long generation, DataPoint point) {
        if (generation == null || point == null || !Objects.equals(deviceId, point.getDeviceId())) return false;
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return false;
        synchronized (window) {
            PointFact fact = window.points.get(point.getPointId());
            return windows.get(deviceId) == window && taskGuard.isCurrent(deviceId, generation)
                    && fact != null && fact.configError == null
                    && Objects.equals(fact.pointCode, point.getPointCode())
                    && Objects.equals(fact.address, point.getAddress())
                    && Objects.equals(fact.dataType, point.getDataType());
        }
    }

    public boolean acceptsSample(String deviceId, Long generation, DataPoint point, long sampleAt) {
        if (!matchesPoint(deviceId, generation, point)) return false;
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return false;
        synchronized (window) {
            PointFact fact = window.points.get(point.getPointId());
            return fact != null && acceptsTime(window, fact, sampleAt, System.currentTimeMillis());
        }
    }

    /** 核心处理回执完成后的事实入口，缓存禁用点同样可以记录真实有效值。 */
    public void recordCoreProcessedPoint(String deviceId, DataPoint point, Long generation,
                                         boolean good, Integer quality, long sampleAt, String source) {
        recordCoreProcessedPoint(deviceId, point, generation, good, quality, sampleAt, source,
                TimeSource.COLLECTION_METADATA, null);
    }

    public void recordCoreProcessedPoint(String deviceId, DataPoint point, Long generation,
                                         boolean good, Integer quality, long sampleAt, String source,
                                         TimeSource timeSource, Long receivedAt) {
        if (!matchesPoint(deviceId, generation, point)) return;
        if (!"POLLING".equals(source)) {
            recordPointEvent(deviceId, generation, point.getPointId(), true, quality, sampleAt);
        }
        Origin origin = "POLLING".equals(source) ? Origin.POLLING : "PUSH".equals(source) ? Origin.PUSH : Origin.OTHER;
        recordCachedPoint(deviceId, point, generation, good, quality, sampleAt, origin, timeSource, receivedAt, true);
    }

    /** 兼容旧入口；时间必须是源采样时间而不是缓存写入时间。 */
    public void recordCachedPoint(String deviceId, DataPoint point, Long sourceGeneration,
                                  boolean good, Integer qualityCode, long at) {
        recordCachedPoint(deviceId, point, sourceGeneration, good, qualityCode, at, Origin.OTHER,
                TimeSource.COLLECTION_METADATA, null, false);
    }

    private void recordCachedPoint(String deviceId, DataPoint point, Long sourceGeneration,
                                   boolean good, Integer qualityCode, long at, Origin origin,
                                   TimeSource timeSource, Long receivedAt, boolean coreProcessed) {
        Window window = windows.get(deviceId);
        if (window == null || point == null || point.getPointId() == null
                || sourceGeneration == null || window.generation != sourceGeneration) return;
        synchronized (window) {
            if (windows.get(deviceId) != window || !taskGuard.isCurrent(deviceId, window.generation)) return;
            PointFact fact = window.points.get(point.getPointId());
            if (fact == null || fact.configError != null || !Objects.equals(fact.pointCode, point.getPointCode())
                    || !Objects.equals(fact.address, point.getAddress())
                    || !Objects.equals(fact.dataType, point.getDataType())) return;
            long now = System.currentTimeMillis();
            if (!acceptsTime(window, fact, at, now)) return;
            long timestamp = at;
            fact.lastAttemptAt = Math.max(fact.lastAttemptAt, timestamp);
            if (good && qualityCode != null && qualityCode >= 60 && qualityCode <= 100) {
                boolean accepted = coreProcessed && fact.participating;
                success(fact, timestamp, qualityCode, accepted ? window : null, point.getPointId(), now);
                if (!fact.participating) return;
                Sample committed = new Sample(point.getPointId(), at, receivedAt, now, origin, timeSource);
                window.latest = committed;
                // 兼容入口只有缓存事实，不能替代核心回执；同点多次有效提交分别计数。
                if (accepted) {
                    window.validSampleCount++;
                    window.lastCoreAt = now;
                }
                if (window.first == null) {
                    window.first = committed;
                    log.info("本代首个有效点位 deviceId={} pointId={} generation={} sampleAt={} quality={}",
                            deviceId, point.getPointId(), sourceGeneration, timestamp, qualityCode);
                }
                if (fact.cadence != null && origin == Origin.POLLING) fact.cadence.arrived(System.nanoTime());
            } else {
                fact.qualityCode = qualityCode;
                failure(fact, timestamp, qualityCode == null || qualityCode < 60 || qualityCode > 100
                        ? "QUALITY_BAD" : "PROCESS_ERROR");
            }
        }
    }

    /** 仅接收当前代次真实协议握手或订阅确认，不能由 TCP/UDP 连接或缓存值推断。 */
    public void recordProtocolReady(String deviceId, long generation) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return;
        synchronized (window) {
            if (windows.get(deviceId) == window && taskGuard.isCurrent(deviceId, generation)) {
                window.protocolReadyAt = System.currentTimeMillis();
            }
        }
    }

    /** 同一代次重新连接时，先清除旧会话的握手事实。 */
    public void resetProtocolReady(String deviceId, long generation) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation) return;
        synchronized (window) {
            if (windows.get(deviceId) == window && taskGuard.isCurrent(deviceId, generation)) {
                window.protocolReadyAt = 0L;
                long now = System.currentTimeMillis();
                window.points.values().stream().filter(fact -> fact.lastObservedAt > 0L)
                        .forEach(fact -> failure(fact, now, "COMM_ERROR"));
            }
        }
    }

    /** 停止或删除设备时回收运行态，旧在途回调不能重建它。 */
    public void clear(String deviceId) {
        windows.remove(deviceId);
    }

    /** 该句柄只持有创建时的阶段环，旧任务结束不会写入新一代窗口。 */
    @FunctionalInterface
    public interface StageObservation {
        void finish(AcquisitionDiagnostics.Outcome outcome, long elapsedNanos, long queueNanos);
    }

    public boolean monitoringEnabled() {
        return monitoring;
    }

    /** 只绑定原窗口的计数器，发起请求时不在协议锁内获取设备提交锁或查询配置。 */
    @FunctionalInterface
    public interface DriverReadObservation {
        void started();
    }

    /** 仅由已覆盖驱动读入口的采集器声明；同代重连复用累计量，旧句柄不能写入新窗口。 */
    public DriverReadObservation bindDriverReads(String deviceId, long generation) {
        if (!monitoring || deviceId == null) return null;
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || !taskGuard.isCurrent(deviceId, generation)) return null;
        window.driverReadsObserved = true;
        return window.driverReadRequestCount::incrementAndGet;
    }

    /** 指标采集异常只使诊断失效，不修改任何采集成功、失败或启停状态。 */
    public void recordObservationGap(String deviceId, long generation) {
        if (deviceId == null) return;
        Window window = windows.get(deviceId);
        if (window != null && window.generation == generation) window.cadenceIncomplete = true;
    }

    public StageObservation beginStage(String deviceId, Long generation, AcquisitionDiagnostics.Stage stage) {
        if (!monitoring || deviceId == null || generation == null || stage == null) return null;
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || !taskGuard.isCurrent(deviceId, generation)) return null;
        return window.stages.begin(stage);
    }

    /** 实际进入采集器批读时记录；仅匹配当前代次已注册且应轮询的配置点。 */
    public void recordReadStart(String deviceId, long generation, DataPoint point, long targetMs, long nowNanos) {
        if (!monitoring || point == null || !Objects.equals(point.getDeviceId(), deviceId)) return;
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || !taskGuard.isCurrent(deviceId, generation)) return;
        PointFact fact = window.points.get(point.getPointId());
        if (fact != null && fact.cadence != null) fact.cadence.started(nowNanos, targetMs, fact.consecutiveFailures);
    }

    /** 只在显式读取诊断时计算分位，避免在采集提交门内排序或加载设备配置。 */
    public AcquisitionDiagnostics.Device diagnostics(String deviceId, long generation, long configVersion) {
        Window window = windows.get(deviceId);
        if (!monitoring || window == null || window.generation != generation
                || !taskGuard.isCurrent(deviceId, generation)) return null;
        int periodic = 0;
        int evaluated = 0;
        int late = 0;
        Cadence worst = null;
        long at = System.currentTimeMillis();
        long now = System.nanoTime();
        for (var entry : window.points.entrySet()) {
            PointFact fact = entry.getValue();
            if (fact.cadence == null) continue;
            periodic++;
            Cadence cadence = fact.cadence.snapshot(entry.getKey(), fact.consecutiveFailures, now, at);
            if (cadence.compliancePct() != null) {
                evaluated++;
                if (cadence.compliancePct() < 100D) late++;
            }
            if (worst == null || worse(cadence, worst)) worst = cadence;
        }
        Evidence observation;
        long validSamples;
        Long driverReads;
        synchronized (window) {
            if (windows.get(deviceId) != window || !taskGuard.isCurrent(deviceId, generation)) return null;
            observation = evidence(window);
            validSamples = window.validSampleCount;
            driverReads = window.driverReadsObserved ? window.driverReadRequestCount.get() : null;
        }
        return new AcquisitionDiagnostics.Device(deviceId, window.protocolType, generation, configVersion,
                observation, window.stages.snapshot(), periodic, evaluated, late, worst, window.cadenceIncomplete,
                validSamples, driverReads);
    }

    /** 复用协调器的新鲜度和应采范围；点位遍历与窗口统计不占用核心提交锁。 */
    public AcquisitionDiagnostics.QualityReport observeQuality(AcquisitionDiagnostics.Device device,
                                                                 DeviceRuntimeState state) {
        Window window = windows.get(device.deviceId());
        if (!monitoring || window == null || window.generation != device.generation()
                || !device.deviceId().equals(state.deviceId()) || !state.runtime().running()
                || state.runtime().configVersion() != device.configVersion() || state.generation() != window.generation
                || state.acquisitionEvidence() == null || !taskGuard.runtimeId().equals(state.acquisitionEvidence().runtimeId())
                || state.acquisitionEvidence().openedAt() != window.openedAt
                || state.points().size() != state.configuredPointCount() || !window.points.keySet().equals(state.points().keySet())
                || !taskGuard.isCurrent(device.deviceId(), window.generation)) return null;
        var report = window.quality.observe(state);
        return windows.get(device.deviceId()) == window && taskGuard.isCurrent(device.deviceId(), window.generation)
                ? report : null;
    }

    private static boolean worse(Cadence candidate, Cadence previous) {
        if (!Objects.equals(candidate.compliancePct(), previous.compliancePct())) {
            return candidate.compliancePct() != null && (previous.compliancePct() == null
                    || candidate.compliancePct() < previous.compliancePct());
        }
        if (candidate.consecutiveFailures() != previous.consecutiveFailures()) {
            return candidate.consecutiveFailures() > previous.consecutiveFailures();
        }
        return candidate.overdue() > previous.overdue();
    }

    public AcquisitionDiagnostics diagnostics(List<AcquisitionDiagnostics.Device> devices) {
        return new AcquisitionDiagnostics(taskGuard.runtimeId(), monitoring, System.currentTimeMillis(),
                AcquisitionStageWindow.CAPACITY, PollingCadence.LIMIT, List.copyOf(devices));
    }

    /** 最新一次故障结束事件，不把重连或任意新样本当成有效恢复。 */
    public record Recovery(String pointId, long detectedAt, long recoveredAt, long durationMs) { }

    /** 同一个运行窗口的两个独立事实；整机查看无需复制点表。 */
    public record CommitSummary(long lastValidAt, Recovery recovery) { }

    public CommitSummary commitSummary(String deviceId, long generation) {
        Window window = windows.get(deviceId);
        if (window != null && window.generation == generation) {
            synchronized (window) {
                if (windows.get(deviceId) == window && taskGuard.isCurrent(deviceId, generation)) {
                    return new CommitSummary(window.lastCoreAt, window.latestRecovery);
                }
            }
        }
        return new CommitSummary(0L, null);
    }

    public long latestValidCommitAt(String deviceId, long generation) {
        return commitSummary(deviceId, generation).lastValidAt();
    }

    public WindowSnapshot snapshot(String deviceId, long generation) {
        Window window = windows.get(deviceId);
        if (window == null || window.generation != generation || !taskGuard.isCurrent(deviceId, generation)) {
            return new WindowSnapshot(generation, 0L, 0L, 0L, Map.of());
        }
        synchronized (window) {
            if (windows.get(deviceId) != window || !taskGuard.isCurrent(deviceId, generation)) {
                return new WindowSnapshot(generation, 0L, 0L, 0L, Map.of());
            }
            Map<String, PointFactSnapshot> copy = new LinkedHashMap<>();
            window.points.forEach((id, fact) -> copy.put(id, new PointFactSnapshot(
                    fact.polling, fact.event, fact.lastAttemptAt, fact.lastObservedAt, fact.lastFailureAt,
                    fact.consecutiveFailures, fact.failureReason, fact.qualityCode,
                    fact.configError != null ? fact.configError : fact.failureMessage, fact.interruption)));
            return new WindowSnapshot(generation, window.first == null ? 0L : window.first.sampleAt(),
                    window.lastEventAt, window.protocolReadyAt, Map.copyOf(copy), evidence(window));
        }
    }

    /** 仅给仍在运行且已绑定同一持久来源的窗口补充启动归属，不改动首个核心提交事实。 */
    public void bindStart(String deviceId, long generation, long configVersion, AcquisitionDiagnostics.StartOperation operation) {
        Window window = windows.get(deviceId);
        if (operation == null || !deviceId.equals(operation.deviceId()) || window == null || window.generation != generation) return;
        var source = taskGuard.runningSource(deviceId, generation, configVersion);
        if (source == null || !deviceId.equals(source.deviceId())) return;
        synchronized (window) {
            if (windows.get(deviceId) != window || window.start != null || !taskGuard.isCurrent(deviceId, generation)) return;
            window.start = new AcquisitionDiagnostics.StartBinding(operation, configVersion, source.revision(), source.incarnation());
        }
    }

    private Evidence evidence(Window window) {
        return new Evidence(taskGuard.runtimeId(), window.generation, window.openedAt, window.first,
                window.latest, window.clockIssue, window.rejectedSampleAt, window.clockIssueAt, window.start);
    }

    /** 迟到或越界的时间只留诊断证据，不能用缓存提交时刻替换为本代有效值。 */
    private boolean acceptsTime(Window window, PointFact fact, long sampleAt, long now) {
        ClockIssue issue = sampleAt <= 0L ? ClockIssue.MISSING_TIME
                : sampleAt > now ? ClockIssue.FUTURE_TIME
                : sampleAt < window.openedAt ? ClockIssue.BEFORE_WINDOW
                : sampleAt < Math.max(fact.lastObservedAt, fact.lastFailureAt) ? ClockIssue.OUT_OF_ORDER : null;
        if (issue == null) return true;
        window.clockIssue = issue;
        window.rejectedSampleAt = sampleAt;
        window.clockIssueAt = now;
        return false;
    }

    private void success(PointFact fact, long timestamp, Integer qualityCode, Window coreWindow,
                         String pointId, long committedAt) {
        // 只有参与采集的有效核心提交能结束故障。冻结首个恢复，后续正常读数不推迟恢复时间。
        var episode = fact.interruption;
        if (coreWindow != null && episode != null && episode.recoveredAt() == 0L) {
            long elapsed = System.nanoTime() - fact.failureNanos;
            long duration = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Math.max(0L, elapsed));
            fact.interruption = new Interruption(episode.detectedAt(), episode.reason(), committedAt, duration);
            coreWindow.latestRecovery = new Recovery(pointId, episode.detectedAt(), committedAt, duration);
        }
        fact.lastObservedAt = timestamp;
        fact.lastAttemptAt = Math.max(fact.lastAttemptAt, timestamp);
        fact.consecutiveFailures = 0;
        fact.failureReason = null;
        fact.failureMessage = null;
        fact.qualityCode = qualityCode;
    }

    private void failure(PointFact fact, long timestamp, String reason) {
        if (timestamp < Math.max(fact.lastObservedAt, fact.lastFailureAt)) return;
        if (fact.interruption == null || fact.interruption.recoveredAt() != 0L) {
            fact.failureNanos = System.nanoTime();
            fact.interruption = new Interruption(System.currentTimeMillis(), reason, 0L, null);
        }
        fact.lastFailureAt = timestamp;
        fact.consecutiveFailures++;
        fact.failureReason = reason;
        fact.failureMessage = null;
    }

    private long normalizedTime(long eventTime, long now) {
        return eventTime > 0L && eventTime <= now ? eventTime : now;
    }

    public record WindowSnapshot(long generation, long firstValueAt, long lastEventAt,
                                 long protocolReadyAt, Map<String, PointFactSnapshot> points, Evidence evidence) {
        public WindowSnapshot(long generation, long firstValueAt, long lastEventAt,
                              long protocolReadyAt, Map<String, PointFactSnapshot> points) {
            this(generation, firstValueAt, lastEventAt, protocolReadyAt, points, null);
        }
    }

    /** 本代每点仅保留最近一段故障。事件时刻取服务检测与提交时刻，耗时另用单调时钟。 */
    public record Interruption(long detectedAt, String reason, long recoveredAt, Long durationMs) { }

    public record PointFactSnapshot(boolean polling, boolean event, long lastAttemptAt, long lastObservedAt,
                                    long lastFailureAt, int consecutiveFailures,
                                    String failureReason, Integer qualityCode, String errorMessage, Interruption interruption) {
        public PointFactSnapshot(boolean polling, boolean event, long lastAttemptAt, long lastObservedAt,
                                 long lastFailureAt, int consecutiveFailures, String failureReason,
                                 Integer qualityCode, String errorMessage) {
            this(polling, event, lastAttemptAt, lastObservedAt, lastFailureAt, consecutiveFailures, failureReason,
                    qualityCode, errorMessage, null);
        }
    }

    private static final class Window {
        private final long generation;
        private final Map<String, PointFact> points = new LinkedHashMap<>();
        private final long openedAt = System.currentTimeMillis();
        private final String protocolType;
        private final AcquisitionStageWindow stages = new AcquisitionStageWindow();
        private final AcquisitionDiagnosticsQualityWindow quality = new AcquisitionDiagnosticsQualityWindow();
        private final AtomicLong driverReadRequestCount = new AtomicLong();
        private volatile boolean driverReadsObserved;
        private long validSampleCount;
        private volatile boolean cadenceIncomplete;
        private AcquisitionDiagnostics.StartBinding start;
        private Sample first;
        private Sample latest;
        private long lastCoreAt;
        private Recovery latestRecovery;
        private ClockIssue clockIssue;
        private Long rejectedSampleAt;
        private Long clockIssueAt;
        private long lastEventAt;
        private long protocolReadyAt;

        private Window(long generation, String protocolType) {
            this.generation = generation;
            this.protocolType = protocolType;
        }
    }

    private static final class PointFact {
        private final String pointCode;
        private final String address;
        private final String dataType;
        private boolean participating;
        private long configuredMs;
        private volatile PollingCadence cadence;
        private boolean polling;
        private boolean event;
        private long eventLeaseExpiresAt;
        private long lastAttemptAt;
        private long lastObservedAt;
        private long lastFailureAt;
        private long failureNanos;
        private Interruption interruption;
        private volatile int consecutiveFailures;
        private String failureReason;
        private Integer qualityCode;
        private String configError;
        private String failureMessage;

        private PointFact(String pointCode, String address, String dataType) {
            this.pointCode = pointCode;
            this.address = address;
            this.dataType = dataType;
        }
    }
}
