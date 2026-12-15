package com.wangbin.collector.core.cache.aspect;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.logging.RateLimitedLogReporter;
import com.wangbin.collector.core.cache.ingress.TelemetryIngressBuffer;
import com.wangbin.collector.core.cache.ingress.TelemetryIngressBufferResult;
import com.wangbin.collector.core.collector.scheduler.CollectionProcessingReason;
import com.wangbin.collector.core.collector.scheduler.CollectionProcessingReceipt;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * 遥测后处理的异步入口。
 */
@Slf4j
@Component
public class CollectorDataPostProcessor {

    private static final int LATENCY_SAMPLE_LIMIT = 20_000;

    private final Executor cacheAsyncExecutor;
    private final TelemetryPostProcessPipeline pipeline;
    private final CollectionTaskGuard collectionTaskGuard;
    private final TelemetryIngressBuffer telemetryIngressBuffer;
    private final RateLimitedLogReporter entryRejectionLogReporter = new RateLimitedLogReporter(log);
    private final LongAdder batchTaskCount = new LongAdder();
    private final LongAdder batchTaskItems = new LongAdder();
    private final TelemetryLatencyReservoir batchTaskLatencyNanos = new TelemetryLatencyReservoir(LATENCY_SAMPLE_LIMIT);
    private final TelemetryLatencyReservoir batchTaskSizes = new TelemetryLatencyReservoir(LATENCY_SAMPLE_LIMIT);

    @Autowired
    public CollectorDataPostProcessor(@Qualifier("cacheAsyncExecutor") Executor cacheAsyncExecutor,
                                      TelemetryPostProcessPipeline pipeline,
                                      CollectionTaskGuard collectionTaskGuard,
                                      TelemetryIngressBuffer telemetryIngressBuffer) {
        this.cacheAsyncExecutor = cacheAsyncExecutor;
        this.pipeline = pipeline;
        this.collectionTaskGuard = collectionTaskGuard;
        this.telemetryIngressBuffer = telemetryIngressBuffer;
    }

    public CollectorDataPostProcessor(Executor cacheAsyncExecutor,
                                      TelemetryPostProcessPipeline pipeline,
                                      CollectionTaskGuard collectionTaskGuard) {
        this(cacheAsyncExecutor, pipeline, collectionTaskGuard, TelemetryIngressBuffer.noop());
    }

    /**
     * 异步写入单点遥测后处理流水线。
     */
    public void savePointAsync(String deviceId, DataPoint point, Object value) {
        savePointAsync(deviceId, point, value, captureGeneration(deviceId));
    }

    /** 推送回调没有线程内调度上下文，必须携带采集器创建时的代次。 */
    public void savePointAsync(String deviceId, DataPoint point, Object value, Long generation) {
        submitContexts(deviceId, point, generation, contextForPoint(deviceId, point, value, generation));
    }

    /**
     * 异步写入批量遥测后处理流水线。
     */
    public void saveBatchAsync(String deviceId,
                               List<DataPoint> points,
                               Map<String, Object> values,
                               Map<String, ProcessResult> processResults) {
        Long generation = captureGeneration(deviceId);
        submitContexts(deviceId, null, generation,
                contextsForBatch(deviceId, points, values, processResults, generation));
    }

    private ProcessResult toProcessResult(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof ProcessResult processResult) {
            return processResult;
        }
        ProcessResult fallback = new ProcessResult();
        fallback.setSuccess(true);
        fallback.setRawValue(value);
        fallback.setProcessedValue(value);
        fallback.setQuality(-1);
        fallback.addMetadata(ProcessResultMetadataKeys.COLLECT_TIME, 0L);
        fallback.addMetadata(ProcessResultMetadataKeys.SOURCE, "UNKNOWN");
        fallback.setMessage("缺少本轮质量处理快照，仅保留数据，不授予采集成功");
        return fallback;
    }

    private void submitContexts(String deviceId, DataPoint point, Long generation,
                                List<TelemetryPostProcessContext> contexts) {
        CollectionTaskGuard.CollectionTaskContext invocation = collectionTaskGuard.captureCurrentContext();
        CollectionProcessingReceipt receipt = invocation != null && deviceId.equals(invocation.deviceId())
                ? invocation.receipt() : null;
        if (receipt != null) contexts = contexts.stream()
                .filter(context -> receipt.claim(context.point().getPointId())).toList();
        List<TelemetryPostProcessContext> submitted = contexts;
        submit(deviceId, point, generation, () -> {
            long startedAt = System.nanoTime();
            try {
                for (TelemetryPostProcessContext context : submitted) {
                    var core = pipeline.processCore(context);
                    if (receipt != null) {
                        core.whenComplete((valid, error) -> receipt.complete(context.point().getPointId(),
                                coreReason(context, valid, error), context.sampleAt()));
                    }
                }
            } finally {
                batchTaskCount.increment();
                batchTaskItems.add(submitted.size());
                batchTaskSizes.add(submitted.size());
                batchTaskLatencyNanos.add(System.nanoTime() - startedAt);
            }
        }, () -> submitted, receipt);
    }

    /** 只解释核心完成结果；其他取消异常即使说明相同，也不能当作迟到样本。 */
    private CollectionProcessingReason coreReason(TelemetryPostProcessContext context, Boolean valid, Throwable error) {
        if (CollectionProcessingReason.CACHE_READ.legacyCode().equals(context.source())) {
            return CollectionProcessingReason.CACHE_READ;
        }
        while ((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause() != null) {
            error = error.getCause();
        }
        if (error instanceof TelemetryPostProcessPipeline.StaleSampleException) {
            return CollectionProcessingReason.STALE_SAMPLE;
        }
        if (error != null) return CollectionProcessingReason.PROCESS_ERROR;
        if (Boolean.TRUE.equals(valid)) return CollectionProcessingReason.VALID;
        return context.live() ? CollectionProcessingReason.QUALITY_BAD : CollectionProcessingReason.PROCESS_ERROR;
    }

    private void submit(String deviceId, DataPoint point, Long generation, Runnable task,
                        Supplier<List<TelemetryPostProcessContext>> rejectedContextsSupplier,
                        CollectionProcessingReceipt receipt) {
        if (deviceId == null || deviceId.isBlank() || task == null) return;
        try {
            cacheAsyncExecutor.execute(() -> {
                if (!shouldProcess(deviceId, generation)) {
                    if (receipt != null) receipt.cancelWithReason(CollectionProcessingReason.PROCESS_ERROR);
                    return;
                }
                try {
                    task.run();
                } catch (Exception exception) {
                    if (receipt != null) receipt.cancelWithReason(CollectionProcessingReason.PROCESS_ERROR);
                    var counter = pipeline.pressure().counter(TelemetryPressure.Lane.ENTRY);
                    counter.failed.increment();
                    counter.impact(first(rejectedContextsSupplier.get()), "入口处理异常");
                    entryRejectionLogReporter.warn("entry-failed", "异步遥测入口处理失败，设备={}，类型={}",
                            deviceId, exception.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException exception) {
            if (receipt != null) receipt.cancelWithReason(CollectionProcessingReason.PROCESS_ERROR);
            List<TelemetryPostProcessContext> contexts = rejectedContextsSupplier.get();
            var pressure = pipeline.pressure();
            var count = pressure.counter(TelemetryPressure.Lane.ENTRY);
            count.rejected.increment();
            count.impact(first(contexts), "入口队列拒绝，转入异步补偿");
            if (!pressure.offload(TelemetryPressure.Lane.ENTRY, () -> {
                // 核心回执已经失败，只能保留源时间和原身份供历史及上报恢复。
                if (!shouldProcess(deviceId, generation)) {
                    dropEntry(contexts, count, "补偿前设备代次失效");
                    return;
                }
                handleEntryRejection(deviceId, point, contexts, count, exception, false);
            })) {
                handleEntryRejection(deviceId, point, contexts, count,
                        new RejectedExecutionException("入口补偿额度或 I/O 队列已满"), true);
            }
        }
    }

    private TelemetryPostProcessContext newContext(String deviceId, DataPoint point,
                                                  ProcessResult result, Long generation) {
        CollectionTaskGuard.CollectionTaskContext invocation = collectionTaskGuard.captureCurrentContext();
        CollectionProcessingReceipt receipt = invocation != null && deviceId.equals(invocation.deviceId())
                ? invocation.receipt() : null;
        ProcessResult snapshot = result.snapshot();
        Object collectTime = snapshot.getMetadata(ProcessResultMetadataKeys.COLLECT_TIME);
        long sampleAt = collectTime instanceof Number number ? number.longValue() : 0L;
        return new TelemetryPostProcessContext(deviceId, point, snapshot, snapshot,
                sampleAt, generation, collectionTaskGuard, receipt, generation == null);
    }

    private List<TelemetryPostProcessContext> contextForPoint(String deviceId,
                                                              DataPoint point,
                                                              Object value,
                                                              Long generation) {
        if (!shouldProcess(deviceId, generation)) {
            return Collections.emptyList();
        }
        ProcessResult processResult = toProcessResult(value);
        if (point == null || processResult == null || !deviceId.equals(point.getDeviceId())) {
            return Collections.emptyList();
        }
        return List.of(newContext(deviceId, point, processResult, generation));
    }

    private List<TelemetryPostProcessContext> contextsForBatch(String deviceId,
                                                               List<DataPoint> points,
                                                               Map<String, Object> values,
                                                               Map<String, ProcessResult> processResults,
                                                               Long generation) {
        if (points == null || values == null || values.isEmpty() || !shouldProcess(deviceId, generation)) {
            return Collections.emptyList();
        }
        List<TelemetryPostProcessContext> contexts = new ArrayList<>(points.size());
        for (DataPoint point : points) {
            if (!shouldProcess(deviceId, generation)) {
                return contexts;
            }
            TelemetryPostProcessContext context = contextForBatchPoint(
                    deviceId, point, values, processResults, generation);
            if (context != null) {
                contexts.add(context);
            }
        }
        return contexts;
    }

    private TelemetryPostProcessContext contextForBatchPoint(String deviceId,
                                                             DataPoint point,
                                                             Map<String, Object> values,
                                                             Map<String, ProcessResult> processResults,
                                                             Long generation) {
        if (!shouldProcess(deviceId, generation)) {
            return null;
        }
        if (point == null || !deviceId.equals(point.getDeviceId())) {
            return null;
        }
        String pointId = point.getPointId();
        Object value = values.get(pointId);
        ProcessResult collectorResult = processResults != null ? processResults.get(pointId) : null;
        if (value == null && collectorResult == null) return null;
        Object cacheValue = collectorResult != null ? collectorResult : value;
        ProcessResult processResult = toProcessResult(cacheValue);
        if (processResult == null) {
            return null;
        }
        return newContext(deviceId, point, processResult, generation);
    }

    private TelemetryPostProcessContext first(List<TelemetryPostProcessContext> contexts) {
        return contexts.isEmpty() ? null : contexts.get(0);
    }

    private void dropEntry(List<TelemetryPostProcessContext> contexts, TelemetryPressure.Counter counter, String detail) {
        counter.uncompensated.increment();
        counter.impact(first(contexts), detail);
        recordExplicitDropped(contexts.size(), new RejectedExecutionException(detail));
    }

    private void handleEntryRejection(String deviceId, DataPoint point,
                                      List<TelemetryPostProcessContext> contexts, TelemetryPressure.Counter count,
                                      RejectedExecutionException exception, boolean localOnly) {
        TelemetryIngressBufferResult result;
        try {
            result = localOnly ? telemetryIngressBuffer.offerLocal(contexts, exception)
                    : telemetryIngressBuffer.defer(contexts, exception);
        } catch (Exception fallbackException) {
            recordExplicitDropped(contexts.size(), fallbackException);
            count.uncompensated.increment();
            count.impact(first(contexts), "入口补偿异常，已记录丢弃");
            entryRejectionLogReporter.warn("entry-fallback-failed", "入口过载补偿失败，设备={}，条数={}", deviceId, contexts.size());
            return;
        }
        if (result.droppedItems() > 0) {
            count.uncompensated.increment();
            count.impact(first(contexts), "入口缓冲不可用或已满，存在明确丢弃");
        } else if (result.bufferedItems() > 0) {
            count.compensated.increment();
            count.impact(first(contexts), result.localBufferedItems() > 0
                    ? "异步入口暂存不可用，转入本地内存，异常退出可能丢失" : "入口已暂存 Redis，等待限速回放");
        }
        if (result.inputItems() == 0) {
            entryRejectionLogReporter.warn("entry-rejected-empty",
                    "遥测后处理入口任务被拒绝，设备={}，点位={}，无可缓冲数据，原因={}",
                    deviceId, point != null ? point.getPointId() : "batch", exception.getClass().getSimpleName());
            return;
        }
        entryRejectionLogReporter.warn("entry-rejected-deferred",
                "遥测入口任务被拒绝，已执行入口过载处理，设备={}，点位={}，条数={}，Redis缓冲={}，本地缓冲={}，明确丢弃={}",
                deviceId,
                point != null ? point.getPointId() : "batch",
                result.inputItems(),
                result.redisBufferedItems(),
                result.localBufferedItems(),
                result.droppedItems());
    }

    private void recordExplicitDropped(int itemCount, Exception fallbackException) {
        try {
            telemetryIngressBuffer.recordDropped(itemCount, asRuntimeException(fallbackException));
        } catch (Exception metricsException) {
            fallbackException.addSuppressed(metricsException);
        }
    }

    private RuntimeException asRuntimeException(Exception exception) {
        if (exception instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        return new IllegalStateException(exception);
    }

    private boolean shouldProcess(String deviceId, Long generation) {
        if (generation == null) {
            return true;
        }
        return collectionTaskGuard.isCurrent(deviceId, generation);
    }

    private Long captureGeneration(String deviceId) {
        CollectionTaskGuard.CollectionTaskContext context = collectionTaskGuard.captureCurrentContext();
        if (context == null) {
            return null;
        }
        if (deviceId != null && !deviceId.equals(context.deviceId())) {
            return null;
        }
        return context.generation();
    }

    /**
     * 返回入口执行器任务热路径内部观测快照。
     */
    public CollectorDataPostProcessorMetrics metrics() {
        RateLimitedLogReporter.Snapshot logSnapshot = entryRejectionLogReporter.snapshot();
        TelemetryLatencyReservoir.Snapshot batchSizeSnapshot = batchTaskSizes.snapshot();
        TelemetryLatencyReservoir.Snapshot batchTaskLatencySnapshot = batchTaskLatencyNanos.snapshot();
        return new CollectorDataPostProcessorMetrics(
                batchTaskCount.sum(),
                batchTaskItems.sum(),
                batchSizeSnapshot.percentileInt(0.50D),
                batchSizeSnapshot.percentileInt(0.95D),
                batchSizeSnapshot.maxInt(),
                batchSizeSnapshot.sampleCount(),
                batchSizeSnapshot.totalRecorded(),
                batchSizeSnapshot.overwrittenSamples(),
                batchTaskLatencySnapshot.percentileMillis(0.50D),
                batchTaskLatencySnapshot.percentileMillis(0.95D),
                batchTaskLatencySnapshot.percentileMillis(0.99D),
                batchTaskLatencySnapshot.sampleCount(),
                batchTaskLatencySnapshot.totalRecorded(),
                batchTaskLatencySnapshot.overwrittenSamples(),
                batchSizeSnapshot.internalErrors() + batchTaskLatencySnapshot.internalErrors(),
                logSnapshot.emittedEvents(),
                logSnapshot.suppressedEvents());
    }

    /**
     * 重置入口任务观测采样，不影响可靠缓冲计数。
     */
    public void resetMetrics() {
        batchTaskCount.reset();
        batchTaskItems.reset();
        batchTaskLatencyNanos.reset();
        batchTaskSizes.reset();
        entryRejectionLogReporter.reset();
    }
}
