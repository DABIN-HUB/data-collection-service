package com.wangbin.collector.core.collector.runtime;

import java.lang.management.ManagementFactory;

/** 设备统一运行态快照。 */
public record DeviceRuntimeSnapshot(String deviceId,
                                    DeviceRuntimePhase phase,
                                    boolean running,
                                    boolean starting,
                                    boolean connected,
                                    boolean reconnecting,
                                    long reconnectNextRetryAt,
                                    long startedAt,
                                    long generation,
                                    long lastSuccessfulCollectionAt,
                                    int consecutiveFailures,
                                    long backoffUntil,
                                    String degradedReason,
                                    long generatedAt,
                                    boolean ready,
                                    long firstSampleAt,
                                    int configuredPointCount,
                                    String lastError,
                                    long configVersion,
                                    String desiredState,
                                    DeviceRuntimeState.TransportStatus transport,
                                    DeviceRuntimeState.ProtocolStatus protocol,
                                    DeviceRuntimeState.DeviceHealth deviceHealth,
                                    String healthReason,
                                    int participatingPointCount,
                                    int goodPointCount,
                                    int failedPointCount,
                                    int stalePointCount,
                                    int waitingPointCount,
                                    long lastValidSampleAt,
                                    AcquisitionDiagnostics.Evidence acquisitionEvidence,
                                    Integer readFailedPointCount,
                                    Integer processFailedPointCount,
                                    Integer oldValuePointCount) {
    /** 设备代次只在同一服务进程内可比；对外提供进程启动时间，不参与采集调度或持久修订。 */
    private static final long RUNTIME_STARTED_AT = ManagementFactory.getRuntimeMXBean().getStartTime();

    public long getRuntimeStartedAt() {
        return RUNTIME_STARTED_AT;
    }

    public DeviceRuntimeSnapshot(String deviceId, DeviceRuntimePhase phase, boolean running, boolean starting,
                                 boolean connected, boolean reconnecting, long reconnectNextRetryAt, long startedAt,
                                 long generation, long lastSuccessfulCollectionAt, int consecutiveFailures,
                                 long backoffUntil, String degradedReason, long generatedAt, boolean ready,
                                 long firstSampleAt, int configuredPointCount, String lastError, long configVersion) {
        this(deviceId, phase, running, starting, connected, reconnecting, reconnectNextRetryAt, startedAt,
                generation, lastSuccessfulCollectionAt, consecutiveFailures, backoffUntil, degradedReason, generatedAt,
                ready, firstSampleAt, configuredPointCount, lastError, configVersion,
                null, null, null, null, null, 0, 0, 0, 0, 0, 0L, null, null, null, null);
    }

    public DeviceRuntimeSnapshot withHealth(DeviceRuntimeState state, String desiredState) {
        // 原有健康计数按互斥结果分组；有旧值的失败点仍需同时出现在过期筛选内。
        var quality = AcquisitionDiagnosticsQualityWindow.summarize(state);
        return new DeviceRuntimeSnapshot(deviceId, phase, running, starting, connected, reconnecting,
                reconnectNextRetryAt, startedAt, generation, state.lastValueAt(), consecutiveFailures,
                backoffUntil, degradedReason, state.generatedAt(), state.ready(), state.firstValueAt(),
                state.configuredPointCount(), lastError, configVersion, desiredState,
                state.transport(), state.protocol(), state.health(), state.healthReason(),
                Math.toIntExact(quality.expected()), state.goodPointCount(), Math.toIntExact(quality.failed()),
                state.stalePointCount(), Math.toIntExact(quality.unassessed()), state.lastValueAt(), state.acquisitionEvidence(),
                Math.toIntExact(quality.readFailed()), Math.toIntExact(quality.processFailed()), Math.toIntExact(quality.stale()));
    }
    public DeviceRuntimeSnapshot(String deviceId, DeviceRuntimePhase phase, boolean running, boolean starting,
                                 boolean connected, boolean reconnecting, long reconnectNextRetryAt, long startedAt,
                                 long generation, long lastSuccessfulCollectionAt, int consecutiveFailures,
                                 long backoffUntil, String degradedReason, long generatedAt) {
        this(deviceId, phase, running, starting, connected, reconnecting, reconnectNextRetryAt, startedAt,
                generation, lastSuccessfulCollectionAt, consecutiveFailures, backoffUntil, degradedReason,
                generatedAt, phase == DeviceRuntimePhase.ONLINE, lastSuccessfulCollectionAt, 0, degradedReason, 0L);
    }
}
