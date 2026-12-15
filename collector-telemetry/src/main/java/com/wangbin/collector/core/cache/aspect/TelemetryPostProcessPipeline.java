package com.wangbin.collector.core.cache.aspect;

import com.wangbin.collector.common.logging.RateLimitedLogReporter;
import com.wangbin.collector.core.cache.config.TelemetryExecutorNames;
import com.wangbin.collector.core.collector.scheduler.CollectionProcessingReason;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.port.DeviceDataActivityReporter;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.LongAdder;

/**
 * 执行遥测后处理阶段，并隔离单个阶段的执行失败。
 */
@Slf4j
@Component
public class TelemetryPostProcessPipeline {

    private static final int LATENCY_SAMPLE_LIMIT = 20_000;

    /** 仅标识已核对身份后被采样时间门拒绝的点，不代表其他提交许可失效。 */
    static final class StaleSampleException extends CancellationException {
        StaleSampleException(String message) {
            super(message);
        }
    }

    private ConfigManager configManager;
    private TelemetryPressure pressure;
    private volatile boolean stopping;
    private AcquisitionRuntimeTracker acquisitionRuntimeTracker;
    private DeviceDataActivityReporter activityReporter;
    private final List<TelemetryPostProcessStage> stageCandidates;
    private final Map<TelemetryStageType, Executor> stageExecutors;
    private final TelemetryLatencyReservoir processLatencyNanos = new TelemetryLatencyReservoir(LATENCY_SAMPLE_LIMIT);
    private final TelemetryLatencyReservoir stageSubmissionLatencyNanos =
            new TelemetryLatencyReservoir(LATENCY_SAMPLE_LIMIT);
    private final RateLimitedLogReporter rejectedLogReporter = new RateLimitedLogReporter(log);
    private final LongAdder processedItems = new LongAdder();
    private final LongAdder stageSubmissions = new LongAdder();
    private final LongAdder stageRejectedEvents = new LongAdder();
    private final LongAdder stageRejectedCompensatedEvents = new LongAdder();
    private final LongAdder stageRejectedUncompensatedEvents = new LongAdder();
    private final LongAdder stageRejectedShutdownEvents = new LongAdder();
    private volatile List<TelemetryPostProcessStage> orderedStageSnapshot = List.of();

    /** 生产装配必须核对当前点位身份，并在核心完成后通知活动统计。 */
    @Autowired
    public TelemetryPostProcessPipeline(List<TelemetryPostProcessStage> stages,
            @Qualifier(TelemetryExecutorNames.CACHE_STAGE) Executor cacheExecutor,
            @Qualifier(TelemetryExecutorNames.STREAM_STAGE) Executor streamExecutor,
            @Qualifier(TelemetryExecutorNames.HISTORY_STAGE) Executor historyExecutor,
            @Qualifier(TelemetryExecutorNames.REPORT_STAGE) Executor reportExecutor,
            AcquisitionRuntimeTracker tracker, DeviceDataActivityReporter reporter, ConfigManager configManager,
            @Qualifier("ioIntensiveExecutor") ExecutorService io) {
        this(stages, cacheExecutor, streamExecutor, historyExecutor, reportExecutor, tracker, reporter, configManager);
        pressure = new TelemetryPressure(io);
    }

    /** 保留非容器调用的显式执行器契约。 */
    public TelemetryPostProcessPipeline(List<TelemetryPostProcessStage> stages,
            @Qualifier(TelemetryExecutorNames.CACHE_STAGE) Executor cacheExecutor,
            @Qualifier(TelemetryExecutorNames.STREAM_STAGE) Executor streamExecutor,
            @Qualifier(TelemetryExecutorNames.HISTORY_STAGE) Executor historyExecutor,
            @Qualifier(TelemetryExecutorNames.REPORT_STAGE) Executor reportExecutor,
            AcquisitionRuntimeTracker tracker, DeviceDataActivityReporter reporter,
            ConfigManager configManager) {
        this(stages, cacheExecutor, streamExecutor, historyExecutor, reportExecutor);
        acquisitionRuntimeTracker = tracker;
        activityReporter = reporter;
        this.configManager = configManager;
    }

    /** 测试兼容构造器，不作为生产装配入口。 */
    public TelemetryPostProcessPipeline(
            List<TelemetryPostProcessStage> stageCandidates,
            @Qualifier(TelemetryExecutorNames.CACHE_STAGE) Executor cacheExecutor,
            @Qualifier(TelemetryExecutorNames.STREAM_STAGE) Executor streamExecutor,
            @Qualifier(TelemetryExecutorNames.HISTORY_STAGE) Executor historyExecutor,
            @Qualifier(TelemetryExecutorNames.REPORT_STAGE) Executor reportExecutor) {
        pressure = new TelemetryPressure(cacheExecutor);
        this.stageCandidates = stageCandidates == null ? List.of() : stageCandidates;
        EnumMap<TelemetryStageType, Executor> executors = new EnumMap<>(TelemetryStageType.class);
        executors.put(TelemetryStageType.CACHE, cacheExecutor);
        executors.put(TelemetryStageType.STREAM, streamExecutor);
        executors.put(TelemetryStageType.HISTORY, historyExecutor);
        executors.put(TelemetryStageType.REPORT, reportExecutor);
        this.stageExecutors = Map.copyOf(executors);
        rebuildStageSnapshot();
    }

    /**
     * 提交所有启用的后处理阶段。
     */
    public void process(TelemetryPostProcessContext context) {
        processCore(context);
    }

    /** 只等待核心实时处理，不等待历史、云上报或 ACK。 */
    public CompletableFuture<Boolean> processCore(TelemetryPostProcessContext context) {
        if (context == null || context.deviceId() == null || context.point() == null || context.processResult() == null) {
            return CompletableFuture.completedFuture(false);
        }
        CompletableFuture<Boolean> core = null;
        long receivedAt = System.currentTimeMillis();
        long startedAt = System.nanoTime();
        try {
            processedItems.increment();
            for (TelemetryPostProcessStage stage : orderedStageSnapshot) {
                if (stage == null || !stage.enabled(context)) continue;
                if (context.historicalOnly() && (stage.type() == TelemetryStageType.CACHE
                        || stage.type() == TelemetryStageType.STREAM)) continue;
                CompletableFuture<Boolean> completion = executeStage(stage,
                        stage.type() == TelemetryStageType.CACHE ? context.received(receivedAt) : context, receivedAt);
                if (stage.type() == TelemetryStageType.CACHE) core = completion;
            }
        } finally {
            processLatencyNanos.add(System.nanoTime() - startedAt);
        }
        return core != null ? core : CompletableFuture.completedFuture(false);
    }

    public TelemetryPressure pressure() {
        return pressure;
    }

    public List<TelemetryPressure.Snapshot> pressureSnapshot(Executor entry) {
        List<TelemetryPressure.Snapshot> result = new ArrayList<>();
        result.add(snapshot(TelemetryPressure.Lane.ENTRY, entry));
        stageExecutors.forEach((type, executor) -> result.add(snapshot(TelemetryPressure.Lane.valueOf(type.name()), executor)));
        result.add(pressure.snapshot(TelemetryPressure.Lane.REPLAY, -1, -1, -1));
        return List.copyOf(result);
    }

    private TelemetryPressure.Snapshot snapshot(TelemetryPressure.Lane lane, Executor executor) {
        ThreadPoolExecutor pool = threadPool(executor);
        if (pool == null) return pressure.snapshot(lane, -1, -1, -1);
        int queued = pool.getQueue().size();
        return pressure.snapshot(lane, queued, pool.getActiveCount(), queued + pool.getQueue().remainingCapacity());
    }

    @jakarta.annotation.PreDestroy
    void stopRecovery() {
        stopping = true;
        for (var row : pressure.counters()) {
            if (row.compensating() > 0) log.warn("停机时仍有未确认的补偿任务，阶段={}，在途={}", row.stage(), row.compensating());
        }
    }

    public CompletableFuture<Void> processRecovery(TelemetryPostProcessContext context) {
        return recoverEntry(context).thenAccept(accepted -> {
            if (!accepted) throw new IllegalStateException("无法确认原目标，须隔离入口载荷");
        });
    }

    /** 所有下游结束后才能处置原件；不可认领的上报与执行失败分开处理。 */
    public CompletableFuture<Boolean> recoverEntry(TelemetryPostProcessContext context) {
        if (!context.historicalOnly()) throw new IllegalArgumentException("补偿只能使用历史上下文");
        List<TelemetryPostProcessStage> enabled = orderedStageSnapshot.stream()
                .filter(stage -> stage.type() == TelemetryStageType.HISTORY || stage.type() == TelemetryStageType.REPORT)
                .filter(stage -> stage.enabled(context)).toList();
        // 全部需要的队列均有余量才启动一条回放；不要在另一阶段已满时反复发送半条。
        for (var stage : enabled) {
            ThreadPoolExecutor pool = threadPool(stageExecutors.get(stage.type()));
            if (stopping || (pool != null && (pool.isShutdown()
                    || pool.getQueue().size() > 0 && pool.getQueue().size() >= pool.getQueue().remainingCapacity()))) {
                pressure.replayIssue(context, "下游关闭或队列过半，暂停回放", true);
                return CompletableFuture.failedFuture(new RejectedExecutionException("等待下游恢复"));
            }
        }
        if (enabled.isEmpty()) {
            pressure.replayIssue(context, "没有可确认的历史或上报阶段", true);
            return CompletableFuture.failedFuture(new IllegalStateException("缺少可用补偿阶段"));
        }
        List<CompletableFuture<Boolean>> results = enabled.stream()
                .map(stage -> executeStage(stage, context, 0L)).toList();
        return CompletableFuture.allOf(results.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> results.stream().allMatch(result -> Boolean.TRUE.equals(result.getNow(false))));
    }

    private boolean commitStage(TelemetryPostProcessStage stage, TelemetryPostProcessContext context,
                                Runnable action) {
        if (context.historicalOnly()) {
            if (stage.type() != TelemetryStageType.HISTORY && stage.type() != TelemetryStageType.REPORT) return false;
            action.run();
            return true;
        }
        if (!context.live()) return false;
        if (stage.type() != TelemetryStageType.CACHE) {
            // 下游只在执行入口取得归属许可；网络/历史/上报不能持有设备提交门阻塞 STOP 或背压补偿。
            // 已进入的下游工作允许完成，但不会写实时缓存或授予本代成功事实。
            if (!commitLiveContext(stage, context, () -> {}) || !context.live()) return false;
            action.run();
            return true;
        }
        // 核心实时缓存与采集事实必须在同一设备/配置/回执门内完成，保持 STOP 和精准失效线性化。
        return commitLiveContext(stage, context, action);
    }

    private boolean commitLiveContext(TelemetryPostProcessStage stage, TelemetryPostProcessContext context,
                                      Runnable action) {
        return context.guard().commitIfCurrent(context.deviceId(), context.generation(), () -> {
            Runnable commit = () -> commitLiveStage(stage, context, action);
            if (context.receipt() != null) {
                Runnable guarded = commit;
                commit = () -> {
                    if (!context.receipt().commitIfOpen(guarded)) {
                        throw new CancellationException("本轮核心处理已取消");
                    }
                };
            }
            if (configManager == null) {
                commit.run();
                return;
            }
            Object sourceVersion = context.processResult().getMetadata(ProcessResultMetadataKeys.CONFIG_VERSION);
            // 版本核对和最终副作用在同一配置读锁中；配置提交不能穿过核对与缓存写入的间隙。
            if (!(sourceVersion instanceof Number version) || !configManager.runIfConfigurationCurrent(
                    context.deviceId(), version.longValue(), commit)) {
                throw new CancellationException("源配置版本已失效或缺失");
            }
        });
    }

    private void commitLiveStage(TelemetryPostProcessStage stage, TelemetryPostProcessContext context,
                                 Runnable action) {
        if (!context.live() || (acquisitionRuntimeTracker != null
                && !acquisitionRuntimeTracker.matchesPoint(context.deviceId(), context.generation(), context.point()))) {
            throw new CancellationException("代次或点位身份已失效");
        }
        if (configManager != null) {
            com.wangbin.collector.common.domain.entity.DataPoint current = configManager.getDataPointByPointId(
                    context.deviceId(), context.point().getPointId());
            if (current == null || !java.util.Objects.equals(current.getDeviceId(), context.deviceId())
                    || !java.util.Objects.equals(current.getPointCode(), context.point().getPointCode())
                    || !java.util.Objects.equals(current.getAddress(), context.point().getAddress())
                    || !java.util.Objects.equals(current.getDataType(), context.point().getDataType())) {
                throw new CancellationException("点位配置身份已失效");
            }
        }
        if (stage.type() == TelemetryStageType.CACHE && acquisitionRuntimeTracker != null
                && !acquisitionRuntimeTracker.acceptsSample(
                context.deviceId(), context.generation(), context.point(), context.sampleAt())) {
            throw new StaleSampleException("样本时间缺失、越界或早于已提交的点位事实");
        }
        // 已在 guard/config/receipt/point 门内；源许可必须覆盖 CACHE 的最终写入而非仅入口预检。
        if (!context.processResult().commitIfSourceCurrent(action)) {
            throw new CancellationException("原物理采样源已失效");
        }
    }

    private AcquisitionRuntimeTracker.StageObservation observeStage(TelemetryStageType type,
                                                                    TelemetryPostProcessContext context) {
        if (acquisitionRuntimeTracker == null || context.historicalOnly()) return null;
        return acquisitionRuntimeTracker.beginStage(context.deviceId(), context.generation(), switch (type) {
            case CACHE -> AcquisitionDiagnostics.Stage.CACHE;
            case STREAM -> AcquisitionDiagnostics.Stage.STREAM;
            case HISTORY -> AcquisitionDiagnostics.Stage.HISTORY;
            case REPORT -> AcquisitionDiagnostics.Stage.REPORT;
        });
    }

    private CompletableFuture<Boolean> executeStage(TelemetryPostProcessStage stage, TelemetryPostProcessContext context,
                                                    long receivedAt) {
        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        Executor executor = stageExecutors.get(stage.type());
        if (executor == null) {
            completion.completeExceptionally(new IllegalStateException("遥测阶段缺少执行器：" + stage.name()));
            return completion;
        }
        var observation = observeStage(stage.type(), context);
        var lane = TelemetryPressure.Lane.valueOf(stage.type().name());
        var count = pressure.counter(lane);
        long startedAt = System.nanoTime();
        try {
            executor.execute(() -> {
                long executingAt = System.nanoTime();
                try {
                    if (receivedAt == 0L) {
                        // 回放不是采集，不评价采样质量；历史和上报各自决定能否接收该原件。
                        if (stopping) throw new CancellationException("停机保留入口原件");
                        boolean accepted = stage.recover(context);
                        if (!accepted) {
                            observeUnconfirmed(stage, context, false);
                            count.failed.increment();
                            count.impact(context, "无法核实原目标，等待隔离原件");
                        }
                        completion.complete(accepted);
                        return;
                    }
                    boolean committed = commitStage(stage, context, () -> {
                        stage.process(context);
                        if (stage.type() == TelemetryStageType.CACHE && context.validValue()
                                && activityReporter != null && !"POLLING".equals(context.source())) {
                            activityReporter.recordSuccessfulData(context.deviceId(), context.generation(), context.sampleAt());
                        }
                    });
                    boolean valid = committed && context.validValue();
                    if (observation != null) {
                        // 在触发后续回调之前结算阶段，不能把异步提交当作完成或把入口当作入库和确认。
                        observation.finish(committed ? AcquisitionDiagnostics.Outcome.COMPLETED
                                        : AcquisitionDiagnostics.Outcome.CANCELLED,
                                System.nanoTime() - executingAt, executingAt - startedAt);
                    }
                    completion.complete(valid);
                } catch (Exception exception) {
                    if (observation != null) {
                        observation.finish(exception instanceof CancellationException ? AcquisitionDiagnostics.Outcome.CANCELLED
                                        : AcquisitionDiagnostics.Outcome.FAILED,
                                System.nanoTime() - executingAt, executingAt - startedAt);
                    }
                    if (exception instanceof CancellationException) {
                        log.debug("跳过失效遥测阶段，阶段={}，设备={}，点位={}，原因={}",
                                stage.name(), context.deviceId(), context.point().getPointId(), exception.getMessage());
                    } else {
                        observeUnconfirmed(stage, context, false);
                        recordCoreFailure(stage, context);
                        count.failed.increment();
                        count.impact(context, "阶段处理异常，未确认完成");
                        rejectedLogReporter.warn("stage-failure-" + lane,
                                "遥测阶段处理异常，阶段={}，设备={}，点位={}，类型={}", stage.name(), context.deviceId(),
                                context.point().getPointId(), exception.getClass().getSimpleName());
                    }
                    completion.completeExceptionally(exception);
                }
            });
            stageSubmissions.increment();
            stageSubmissionLatencyNanos.add(System.nanoTime() - startedAt);
        } catch (RejectedExecutionException exception) {
            if (observation != null) observation.finish(AcquisitionDiagnostics.Outcome.REJECTED, 0L, -1L);
            stageSubmissionLatencyNanos.add(System.nanoTime() - startedAt);
            observeUnconfirmed(stage, context, true);
            recordCoreFailure(stage, context);
            completion.completeExceptionally(exception);
            // 补偿只保留可靠数据，不把任务提交或后续重放当作本轮核心成功。
            stageRejectedEvents.increment();
            count.rejected.increment();
            if (stopping || isShuttingDown(executor)) {
                stageRejectedShutdownEvents.increment();
                count.shutdown.increment();
                count.impact(context, "执行器关闭，未确认处理");
            } else if (receivedAt == 0L) {
                // 入口回放由原队首重试，不能再制造一份独立的拒绝补偿。
                count.paused.increment();
                count.impact(context, "回放被拒，保留原消息");
            } else if (lane == TelemetryPressure.Lane.CACHE) {
                uncompensated(count, context, lane, "核心队列拒绝，本轮不记有效采样");
            } else if (lane == TelemetryPressure.Lane.REPORT && !context.live()) {
                uncompensated(count, context, lane, "上报拒绝，原采集归属已失效或缺失");
            } else {
                count.impact(context, "队列拒绝，尝试异步补偿");
                if (!pressure.offload(lane, () -> compensate(stage, context, exception, lane, count))) {
                    uncompensated(count, context, lane, "补偿额度或 I/O 队列已满");
                }
            }
        }
        return completion;
    }

    private void observeUnconfirmed(TelemetryPostProcessStage stage, TelemetryPostProcessContext context,
                                    boolean rejected) {
        try {
            stage.onUnconfirmed(context, rejected);
        } catch (RuntimeException failure) {
            rejectedLogReporter.warn("stage-evidence-" + stage.type(),
                    "阶段缺口记录失败，阶段={}，类型={}", stage.name(), failure.getClass().getSimpleName());
        }
    }

    private void recordCoreFailure(TelemetryPostProcessStage stage, TelemetryPostProcessContext context) {
        if (stage.type() != TelemetryStageType.CACHE || acquisitionRuntimeTracker == null || !context.live()) return;
        try {
            commitStage(stage, context, () -> {
                acquisitionRuntimeTracker.recordPointFailure(context.deviceId(), context.generation(),
                        context.point().getPointId(), CollectionProcessingReason.PROCESS_ERROR.legacyCode(), context.sampleAt());
            });
        } catch (CancellationException cancelled) {
            log.debug("旧配置或旧样本的核心失败不覆盖当前事实，设备={}，点位={}",
                    context.deviceId(), context.point().getPointId());
        } catch (Exception exception) {
            log.error("记录核心处理失败事实时发生错误，设备={}，点位={}",
                    context.deviceId(), context.point().getPointId(), exception);
        }
    }

    private void compensate(TelemetryPostProcessStage stage, TelemetryPostProcessContext context,
                            RejectedExecutionException rejection, TelemetryPressure.Lane lane,
                            TelemetryPressure.Counter count) {
        try {
            // 延迟执行时再次核对设备、配置、点位和物理源；实际存储 I/O 在提交门外。
            if (stopping) {
                count.shutdown.increment();
                uncompensated(count, context, lane, "停机时补偿尚未进入下游");
                return;
            }
            boolean entered = commitStage(stage, context, () -> {
                if (stage.onRejected(context, rejection)) {
                    stageRejectedCompensatedEvents.increment();
                    count.compensated.increment();
                    count.impact(context, "已交补偿路径，最终结果待核对");
                } else {
                    uncompensated(count, context, lane, lane == TelemetryPressure.Lane.REPORT
                            ? "无法确认原采集归属或上报入口不可用，未重投" : "补偿入口未接收");
                }
            });
            if (!entered) uncompensated(count, context, lane, "设备或采样身份失效");
        } catch (CancellationException cancelled) {
            uncompensated(count, context, lane, "设备或采样身份失效");
        } catch (RuntimeException failed) {
            observeUnconfirmed(stage, context, false);
            count.failed.increment();
            uncompensated(count, context, lane, "补偿结果不明，核对下游回执，勿直接重投");
        }
    }

    private void uncompensated(TelemetryPressure.Counter count, TelemetryPostProcessContext context,
                               TelemetryPressure.Lane lane, String reason) {
        stageRejectedUncompensatedEvents.increment();
        count.uncompensated.increment();
        count.impact(context, reason);
        rejectedLogReporter.warn("stage-uncompensated-" + lane,
                "阶段拒绝且未完成补偿，阶段={}，设备={}，点位={}，原因={}", lane, context.deviceId(),
                context.point().getPointId(), reason);
    }

    private boolean isShuttingDown(Executor executor) {
        if (executor instanceof ThreadPoolTaskExecutor taskExecutor) {
            try {
                return taskExecutor.getThreadPoolExecutor().isShutdown();
            } catch (IllegalStateException exception) {
                return false;
            }
        }
        return executor instanceof ExecutorService executorService && executorService.isShutdown();
    }

    /**
     * 在阶段注册列表变化后原子重建有序快照，正常处理路径只读取不可变快照。
     */
    void rebuildStageSnapshot() {
        List<TelemetryPostProcessStage> orderedStages = new ArrayList<>(stageCandidates.size());
        for (TelemetryPostProcessStage stage : stageCandidates) {
            if (stage != null) {
                orderedStages.add(stage);
            }
        }
        AnnotationAwareOrderComparator.sort(orderedStages);
        orderedStageSnapshot = List.copyOf(orderedStages);
    }

    List<TelemetryPostProcessStage> orderedStageSnapshot() {
        return orderedStageSnapshot;
    }

    /**
     * 返回流水线热路径内部观测快照。
     */
    public TelemetryPipelineMetrics metrics() {
        RateLimitedLogReporter.Snapshot logSnapshot = rejectedLogReporter.snapshot();
        TelemetryLatencyReservoir.Snapshot processLatencySnapshot = processLatencyNanos.snapshot();
        TelemetryLatencyReservoir.Snapshot stageSubmissionLatencySnapshot = stageSubmissionLatencyNanos.snapshot();
        return new TelemetryPipelineMetrics(
                processedItems.sum(),
                stageSubmissions.sum(),
                stageRejectedEvents.sum(),
                stageRejectedCompensatedEvents.sum(),
                stageRejectedUncompensatedEvents.sum(),
                stageRejectedShutdownEvents.sum(),
                processLatencySnapshot.percentileMillis(0.50D),
                processLatencySnapshot.percentileMillis(0.95D),
                processLatencySnapshot.percentileMillis(0.99D),
                processLatencySnapshot.sampleCount(),
                processLatencySnapshot.totalRecorded(),
                processLatencySnapshot.overwrittenSamples(),
                stageSubmissionLatencySnapshot.percentileMillis(0.50D),
                stageSubmissionLatencySnapshot.percentileMillis(0.95D),
                stageSubmissionLatencySnapshot.percentileMillis(0.99D),
                stageSubmissionLatencySnapshot.sampleCount(),
                stageSubmissionLatencySnapshot.totalRecorded(),
                stageSubmissionLatencySnapshot.overwrittenSamples(),
                processLatencySnapshot.internalErrors() + stageSubmissionLatencySnapshot.internalErrors(),
                logSnapshot.emittedEvents(),
                logSnapshot.suppressedEvents());
    }

    /**
     * 重置热路径观测采样，不影响阶段顺序和业务计数外部来源。
     */
    public void resetMetrics() {
        processedItems.reset();
        stageSubmissions.reset();
        stageRejectedEvents.reset();
        stageRejectedCompensatedEvents.reset();
        stageRejectedUncompensatedEvents.reset();
        stageRejectedShutdownEvents.reset();
        processLatencyNanos.reset();
        stageSubmissionLatencyNanos.reset();
        rejectedLogReporter.reset();
    }

    private ThreadPoolExecutor threadPool(Executor executor) {
        if (executor instanceof ThreadPoolExecutor threadPoolExecutor) {
            return threadPoolExecutor;
        }
        if (executor instanceof ThreadPoolTaskExecutor taskExecutor) {
            try {
                return taskExecutor.getThreadPoolExecutor();
            } catch (IllegalStateException exception) {
                return null;
            }
        }
        return null;
    }
}
