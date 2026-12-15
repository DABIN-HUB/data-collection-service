package com.wangbin.collector.core.cache.ingress;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.cache.aspect.TelemetryPostProcessContext;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Source;

/**
 * 可重放的单条遥测入口载荷。
 */
public final class TelemetryIngressEnvelope {

    private String deviceId;
    private DataPoint point;
    private ProcessResult processResult;
    private Object cacheValue;
    private ProcessResult cacheProcessResult;
    private boolean cacheValueProcessResult;
    private long eventTs;
    private Long generation;
    private String runtimeId;
    /** 只传输采集入口已经冻结的配置身份；兼容无此字段的旧载荷。 */
    private TelemetryPostProcessContext.HistorySample historySample;
    private Source historySource;

    /**
     * Jackson 反序列化构造器。
     */
    public TelemetryIngressEnvelope() {
    }

    private TelemetryIngressEnvelope(String deviceId,
                                     DataPoint point,
                                     ProcessResult processResult,
                                     Object cacheValue,
                                     ProcessResult cacheProcessResult,
                                     boolean cacheValueProcessResult,
                                     long eventTs,
                                     Long generation,
                                     String runtimeId, Source historySource) {
        this.historySource = historySource;
        this.deviceId = deviceId;
        this.point = point;
        this.processResult = processResult;
        this.cacheValue = cacheValue;
        this.cacheProcessResult = cacheProcessResult;
        this.cacheValueProcessResult = cacheValueProcessResult;
        this.eventTs = eventTs;
        this.generation = generation;
        this.runtimeId = runtimeId;
    }

    static TelemetryIngressEnvelope from(TelemetryPostProcessContext context, String runtimeId) {
        Object cacheValue = context.cacheValue();
        boolean cacheIsProcessResult = cacheValue instanceof ProcessResult;
        TelemetryIngressEnvelope envelope = new TelemetryIngressEnvelope(
                context.deviceId(),
                context.point(),
                snapshot(context.processResult()),
                cacheIsProcessResult ? null : cacheValue,
                cacheIsProcessResult ? snapshot((ProcessResult) cacheValue) : null,
                cacheIsProcessResult,
                context.eventTs(),
                context.generation(),
                runtimeId, context.historySource());
        envelope.historySample = context.historySample();
        return envelope;
    }

    TelemetryPostProcessContext toContext() {
        return toContext(null);
    }

    TelemetryPostProcessContext toContext(com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard guard) {
        // 所有可靠重放保留源时间，只恢复历史和可靠上报，不能授予本代实时成功。
        return new TelemetryPostProcessContext(deviceId, point, processResult,
                cacheValueProcessResult ? cacheProcessResult : cacheValue, eventTs, generation, guard, null, true,
                historySource, null, historySample);
    }

    String deviceId() {
        return deviceId;
    }

    Long generation() {
        return generation;
    }

    String runtimeId() {
        return runtimeId;
    }

    private static ProcessResult snapshot(ProcessResult result) {
        return result == null ? null : result.snapshot();
    }
}
