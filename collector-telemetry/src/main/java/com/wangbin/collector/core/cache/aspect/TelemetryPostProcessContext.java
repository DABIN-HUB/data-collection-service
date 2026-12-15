package com.wangbin.collector.core.cache.aspect;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.collector.scheduler.CollectionProcessingReceipt;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Source;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.TimeSource;

/**
 * 所有后处理阶段共享的不可变遥测上下文。
 */
public record TelemetryPostProcessContext(String deviceId,
                                          DataPoint point,
                                          ProcessResult processResult,
                                          Object cacheValue,
                                          long eventTs,
                                          Long generation,
                                          CollectionTaskGuard guard,
                                          CollectionProcessingReceipt receipt,
                                          boolean historicalOnly,
                                          Source historySource,
                                          Long pipelineReceivedAt,
                                          HistorySample historySample) {
    /** 只随历史副本与可靠入口传输；同一入队样本跨进程重放不重新生成身份。 */
    public record HistorySample(String id, String mode, Long interval, long receivedAt) {
        private static HistorySample freeze(DataPoint point, ProcessResult result, CollectionProcessingReceipt receipt) {
            if (point == null || !point.isEnabled()
                    || !Boolean.TRUE.equals(point.getAdditionalConfig("historyEnabled", Boolean.TRUE))) return null;
            Long period = receipt == null ? null : receipt.readIntervalMs(point.getPointId());
            String mode = point.getCollectionMode();
            // 订阅降级后只有实际轮询回执才可改用轮询断档口径；推送或缓存读不推定为轮询。
            if (period != null && result != null && "POLLING".equals(result.getMetadata(ProcessResultMetadataKeys.SOURCE))) {
                mode = "POLLING";
            }
            if (period == null && point.getCurrentCollectionInterval() > 0) period = point.getCurrentCollectionInterval();
            if (period == null) period = point.getBaseCollectionInterval();
            return new HistorySample(java.util.UUID.randomUUID().toString(), mode,
                    period != null && period > 0 ? period : null, System.currentTimeMillis());
        }
    }

    public TelemetryPostProcessContext(String deviceId, DataPoint point, ProcessResult result, Object cacheValue,
                                       long eventTs, Long generation, CollectionTaskGuard guard,
                                       CollectionProcessingReceipt receipt, boolean historicalOnly, Source historySource,
                                       Long pipelineReceivedAt) {
        this(deviceId, point, result, cacheValue, eventTs, generation, guard, receipt, historicalOnly,
                historySource, pipelineReceivedAt, historicalOnly ? null : HistorySample.freeze(point, result, receipt));
    }

    public TelemetryPostProcessContext(String deviceId, DataPoint point, ProcessResult result, Object cacheValue,
                                       long eventTs, Long generation, CollectionTaskGuard guard,
                                       CollectionProcessingReceipt receipt, boolean historicalOnly, Source historySource) {
        this(deviceId, point, result, cacheValue, eventTs, generation, guard, receipt, historicalOnly, historySource, null);
    }

    /** 仅核心阶段需要关联本次进入流水线的时间，沿用入队前冻结的配置来源。 */
    TelemetryPostProcessContext received(long at) {
        return new TelemetryPostProcessContext(deviceId, point, processResult, cacheValue, eventTs, generation,
                guard, receipt, historicalOnly, historySource, at, historySample);
    }

    public TimeSource timeSource() {
        Object source = processResult.getMetadata(ProcessResultMetadataKeys.COLLECT_TIME_SOURCE);
        if (source instanceof String value) {
            try {
                return TimeSource.valueOf(value);
            } catch (IllegalArgumentException unknown) {
                // 旧版本或无法识别的来源不推断为设备时钟。
                return TimeSource.COLLECTION_METADATA;
            }
        }
        return TimeSource.COLLECTION_METADATA;
    }
    /** 在进入异步队列之前冻结，不能由历史执行线程、旧重放或无代次入口认领当前配置。 */
    public TelemetryPostProcessContext(String deviceId, DataPoint point, ProcessResult result, Object cacheValue,
                                       long eventTs, Long generation, CollectionTaskGuard guard,
                                       CollectionProcessingReceipt receipt, boolean historicalOnly) {
        this(deviceId, point, result, cacheValue, eventTs, generation, guard, receipt, historicalOnly,
                historicalOnly ? null : capture(deviceId, point, result, generation, guard), null,
                // 无代次的新接入也需要独立行键；可靠重放走完整构造器，沿用原键（含旧载荷的空键）。
                HistorySample.freeze(point, result, receipt));
    }

    private static Source capture(String id, DataPoint point, ProcessResult result, Long generation,
                                  CollectionTaskGuard guard) {
        if (guard == null || generation == null || id == null || point == null || !id.equals(point.getDeviceId())
                || point.getPointId() == null || point.getPointId().isBlank() || result == null
                || result.getMetadata() == null) return null;
        Object version = result.getMetadata(ProcessResultMetadataKeys.CONFIG_VERSION);
        Object source = result.getMetadata(ProcessResultMetadataKeys.SOURCE);
        Object time = result.getMetadata(ProcessResultMetadataKeys.COLLECT_TIME);
        if (!(version instanceof Long token) || !(time instanceof Long collected) || collected <= 0
                || !(source instanceof String name) || name.isBlank() || "CACHE_READ".equals(name)
                || "UNKNOWN".equals(name)) return null;
        return guard.runningSource(id, generation, token);
    }

    public TelemetryPostProcessContext(String deviceId, DataPoint point, ProcessResult processResult,
                                      Object cacheValue, long eventTs, Long generation) {
        this(deviceId, point, processResult, cacheValue, eventTs, generation, null, null, true);
    }

    public String source() {
        return processResult.getMetadata(ProcessResultMetadataKeys.SOURCE, "UNKNOWN");
    }

    public long sampleAt() {
        Object time = processResult.getMetadata(ProcessResultMetadataKeys.COLLECT_TIME);
        return time instanceof Number number ? number.longValue() : 0L;
    }

    public boolean validValue() {
        return processResult.isSuccess() && processResult.getFinalValue() != null
                && processResult.getQuality() >= 0 && processResult.getQuality() <= 100
                && processResult.isQualityAcceptable() && sampleAt() > 0L && sampleAt() <= System.currentTimeMillis()
                && !"UNKNOWN".equals(source()) && !"CACHE_READ".equals(source());
    }

    public boolean live() {
        return !historicalOnly && guard != null && generation != null
                && guard.isCurrent(deviceId, generation)
                && (receipt == null || !receipt.isCancelled()) && !"CACHE_READ".equals(source());
    }
}
