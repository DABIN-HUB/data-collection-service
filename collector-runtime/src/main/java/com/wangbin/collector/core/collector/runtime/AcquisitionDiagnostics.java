package com.wangbin.collector.core.collector.runtime;

import java.util.List;

/** 当前服务进程内的观测；绝对时间为纪元毫秒，耗时只由单调时钟求差。 */
public record AcquisitionDiagnostics(String runtimeId, boolean enabled, long generatedAt,
                                     int stageWindowSize, int intervalWindowSize, List<Device> devices) {
    /** 窗口身份独立于用户操作标识和持久修订；空首采表示尚无本代可信样本。 */
    public record Evidence(String runtimeId, long generation, long openedAt, Sample first, Sample latest,
                           ClockIssue clockIssue, Long rejectedSampleAt, Long clockIssueAt, StartBinding start) {
        public Evidence(String runtimeId, long generation, long openedAt, Sample first, Sample latest,
                        ClockIssue clockIssue, Long rejectedSampleAt, Long clockIssueAt) {
            this(runtimeId, generation, openedAt, first, latest, clockIssue, rejectedSampleAt, clockIssueAt, null);
        }
    }

    /** 由服务端创建，不从浏览器接收；只沿实际新建的启动预留传递。 */
    public record StartOperation(String operationId, String deviceId, long acceptedAt) {
        public static StartOperation create(String deviceId) {
            return new StartOperation(java.util.UUID.randomUUID().toString(), deviceId, System.currentTimeMillis());
        }
    }

    /** 仅运行提交并核实配置来源后发布；所属进程和代次来自同一不可变窗口快照。 */
    public record StartBinding(StartOperation operation, long configVersion, long persistedRevision, String incarnation) {}

    /** 采样、进入后处理和核心提交随同一次执行冻结，不用异步回执重新查找点位。 */
    public record Sample(String pointId, long sampleAt, Long pipelineReceivedAt, long committedAt,
                         Origin origin, TimeSource timeSource) {
        public Sample(String pointId, long sampleAt, Long pipelineReceivedAt, long committedAt, Origin origin) {
            this(pointId, sampleAt, pipelineReceivedAt, committedAt, origin, TimeSource.COLLECTION_METADATA);
        }

        public String getTimeNote() {
            String note = switch (timeSource) {
                case COLLECTOR_READ -> "采集端读取时刻，非设备时钟";
                case COLLECTOR_PUSH -> "采集端回调时刻，非设备时钟";
                case INGRESS_FALLBACK -> "原时间缺失或无效，使用服务入口接收时刻";
                case UPSTREAM -> "上游提供时间，设备时钟未核实";
                case COLLECTION_METADATA -> "采集元数据未区分设备时间与采集端回填";
            };
            return pipelineReceivedAt == null ? note + "；未关联流水线接收时刻" : note;
        }
    }

    /** 仅累计明确观测到的应采点次。旧值可能同时存在读取或处理故障，原因不互斥。 */
    public record Quality(int minutes, int observations, Long fromAt, Long throughAt, long expected,
                          long valid, long failed, long stale, long readFailed, long processFailed,
                          long unassessed, Long lastValidAt) {}

    /** 当前与回看窗口随运行代次回收，不作为历史库或完整采集次数。 */
    public record QualityReport(long generation, long configVersion, Quality current, List<Quality> windows) {}

    public enum TimeSource { COLLECTOR_READ, COLLECTOR_PUSH, UPSTREAM, INGRESS_FALLBACK, COLLECTION_METADATA }
    public enum Origin { POLLING, PUSH, OTHER }
    public enum ClockIssue { MISSING_TIME, FUTURE_TIME, BEFORE_WINDOW, OUT_OF_ORDER }
    public enum Stage { DISPATCH, CONNECT, READ, CONVERT, QUALITY, CACHE, STREAM, HISTORY, REPORT, STORE, SEND, ACK }
    public enum Outcome { COMPLETED, FAILED, REJECTED, CANCELLED }

    /** 计数覆盖当前代次，分位仅覆盖最近实际结束的调用，不将拒绝或失效记成短耗时。 */
    public record Timing(Stage stage, long requests, long inFlight, long completed, long failed,
                         long rejected, long cancelled, int samples, Double p50Ms, Double p95Ms,
                         Double queueP95Ms, Double latestMs, Long latestAt, Outcome latestOutcome) {}

    /** 周期按点计窗。实际发起包含迟发；超期为应发减按时发起，达标率为按时发起占应发的比例。 */
    public record Cadence(String pointId, long configuredMs, long effectiveMs, long fromAt,
                          long expected, int executed, long overdue, int consecutiveFailures,
                          int intervalSamples, int validSamples, Double startP95Ms, Double validP95Ms,
                          Double startGapMs, Double validGapMs, Double compliancePct) {}

    /**
     * 每台设备返回最差点及全体轮询点计数；配置替换中不拼接新旧事实。
     * validSampleCount 为本代应采点的有效核心提交次数，包含推送，不是去重后的点数。
     * driverReadRequestCount 为采集器显式调用驱动读取的次数，未接入为 null，不推算内部重试或网络帧数。
     */
    public record Device(String deviceId, String protocolType, long generation, long configVersion,
                         Evidence evidence, List<Timing> stages, int periodicPoints, int evaluatedPoints,
                         int latePoints, Cadence worstPoint, boolean cadenceIncomplete,
                         Long validSampleCount, Long driverReadRequestCount) {
        public Device(String deviceId, String protocolType, long generation, long configVersion,
                      Evidence evidence, List<Timing> stages, int periodicPoints, int evaluatedPoints,
                      int latePoints, Cadence worstPoint, boolean cadenceIncomplete) {
            this(deviceId, protocolType, generation, configVersion, evidence, stages, periodicPoints,
                    evaluatedPoints, latePoints, worstPoint, cadenceIncomplete, null, null);
        }
    }
}
