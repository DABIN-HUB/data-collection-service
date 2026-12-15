package com.wangbin.collector.core.cache.aspect;

import com.wangbin.collector.core.port.HistoryTelemetrySink;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import com.wangbin.collector.storage.constant.TelemetryStorageJsonKeys;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.RejectedExecutionException;

@Component
@Order(30)
@RequiredArgsConstructor
@ConditionalOnBean(HistoryTelemetrySink.class)
class HistoryTelemetryPostProcessStage implements TelemetryPostProcessStage {

    private final HistoryTelemetrySink historyTelemetrySink;

    @Override
    public TelemetryStageType type() {
        return TelemetryStageType.HISTORY;
    }

    @Override
    public String name() {
        return "history";
    }

    @Override
    public boolean enabled(TelemetryPostProcessContext context) {
        return historyTelemetrySink.isEnabled()
                && context.point() != null
                && context.point().isEnabled()
                && context.processResult() != null
                && Boolean.TRUE.equals(context.point().getAdditionalConfig("historyEnabled", Boolean.TRUE));
    }

    @Override
    public void process(TelemetryPostProcessContext context) {
        historyTelemetrySink.savePoint(context.deviceId(), context.point(), historyResult(context));
    }

    @Override
    public boolean onRejected(TelemetryPostProcessContext context, RejectedExecutionException exception) {
        return historyTelemetrySink.deferPoint(
                context.deviceId(), context.point(), historyResult(context), exception);
    }

    /** 正常和拒绝补写使用同一历史副本，不能修改其它并发阶段的元数据或信任业务自填修订。 */
    private ProcessResult historyResult(TelemetryPostProcessContext context) {
        ProcessResult result = context.processResult().snapshot();
        result.clearSourceCommitGuard();
        var metadata = result.getMetadata();
        freezeStoreSource(context, result);
        metadata.remove(TelemetryStorageJsonKeys.SAMPLE_ID);
        metadata.remove(TelemetryStorageJsonKeys.RECEIVED_AT);
        metadata.remove(TelemetryStorageJsonKeys.COLLECTION_MODE);
        metadata.remove(TelemetryStorageJsonKeys.COLLECTION_INTERVAL);
        var sample = context.historySample();
        if (sample != null) {
            metadata.put(TelemetryStorageJsonKeys.SAMPLE_ID, sample.id());
            metadata.put(TelemetryStorageJsonKeys.RECEIVED_AT, sample.receivedAt());
            if (sample.mode() != null) metadata.put(TelemetryStorageJsonKeys.COLLECTION_MODE, sample.mode());
            if (sample.interval() != null) metadata.put(TelemetryStorageJsonKeys.COLLECTION_INTERVAL, sample.interval());
        }
        metadata.remove(TelemetryStorageJsonKeys.EVENT_TIME_FALLBACK);
        metadata.remove(TelemetryStorageJsonKeys.SOURCE_EVENT_TS);
        if (context.eventTs() > 0) metadata.put(TelemetryStorageJsonKeys.SOURCE_EVENT_TS, context.eventTs());
        metadata.remove(TelemetryStorageJsonKeys.SOURCE_INCARNATION);
        metadata.remove(TelemetryStorageJsonKeys.SOURCE_REVISION);
        metadata.remove(TelemetryStorageJsonKeys.SOURCE_PROTOCOL);
        var source = context.historySource();
        if (source != null && context.deviceId().equals(source.deviceId()) && source.revision() > 0
                && context.deviceId().equals(context.point().getDeviceId())
                && source.incarnation() != null && !source.incarnation().isBlank()
                && source.protocol() != null && !source.protocol().isBlank()) {
            metadata.put(TelemetryStorageJsonKeys.SOURCE_INCARNATION, source.incarnation());
            metadata.put(TelemetryStorageJsonKeys.SOURCE_REVISION, source.revision());
            metadata.put(TelemetryStorageJsonKeys.SOURCE_PROTOCOL, source.protocol());
        }
        return result;
    }

    /** 入口重放的 guard 属于接收进程，不能据此给原载荷补进程号；身份冲突时仍写库但不认领。 */
    private void freezeStoreSource(TelemetryPostProcessContext context, ProcessResult result) {
        var metadata = result.getMetadata();
        Object runtime = metadata.remove(ProcessResultMetadataKeys.RUNTIME_ID);
        Object generation = metadata.remove(ProcessResultMetadataKeys.SOURCE_GENERATION);
        metadata.remove(TelemetryStorageJsonKeys.STORE_DEVICE_ID);
        metadata.remove(TelemetryStorageJsonKeys.REQUIRE_STORE_CONFIRMATION);
        if (context.historicalOnly()) {
            // 无代次的普通历史入口也使用 historicalOnly，不能一概绕过其失败补偿。
            if (context.generation() != null) metadata.put(TelemetryStorageJsonKeys.REQUIRE_STORE_CONFIRMATION, true);
            return;
        }
        String id = context.deviceId();
        if (id == null || !id.equals(context.point().getDeviceId()) || context.guard() == null
                || context.generation() == null || context.generation() <= 0
                || "CACHE_READ".equals(metadata.get(ProcessResultMetadataKeys.SOURCE))) return;
        String owner = context.guard().runtimeId();
        if (owner == null || owner.isBlank() || (runtime != null && !owner.equals(runtime))) return;
        if (generation != null && (!(generation instanceof Integer || generation instanceof Long)
                || ((Number) generation).longValue() != context.generation())) return;
        metadata.put(TelemetryStorageJsonKeys.STORE_DEVICE_ID, id);
        metadata.put(ProcessResultMetadataKeys.RUNTIME_ID, owner);
        metadata.put(ProcessResultMetadataKeys.SOURCE_GENERATION, context.generation());
    }
}
