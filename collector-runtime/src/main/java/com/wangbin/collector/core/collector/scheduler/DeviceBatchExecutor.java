package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.core.collector.manager.CollectionManager;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Outcome;
import com.wangbin.collector.core.collector.runtime.PointMappingException;
import com.wangbin.collector.core.collector.statistics.CollectionStatistics;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.manager.ConfigManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ExecutionException;
import com.wangbin.collector.common.logging.RateLimitedLogReporter;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 执行时间片分发出的设备批量采集任务，并负责在途任务取消和旧代次隔离。
 */
@Slf4j
@Component
public class DeviceBatchExecutor {

    private final RateLimitedLogReporter overloadLogs = new RateLimitedLogReporter(log);
    private final CollectionManager collectionManager;
    private final ConfigManager configManager;
    private final CollectionStatistics collectionStatistics;
    private final CollectorProperties collectorProperties;
    private final CollectedDataProcessor collectedDataProcessor;
    private final CollectionTaskGuard collectionTaskGuard;
    private final SchedulerRuntimeState runtimeState;
    private final PerformanceMonitor performanceMonitor;
    private AcquisitionRuntimeTracker acquisitionRuntimeTracker;

    @Autowired(required = false)
    public void setAcquisitionRuntimeTracker(AcquisitionRuntimeTracker acquisitionRuntimeTracker) {
        this.acquisitionRuntimeTracker = acquisitionRuntimeTracker;
    }
    private final ReconnectCoordinator reconnectCoordinator;
    private final ExecutorService batchDispatcherExecutor;
    private final ThreadPoolExecutor asyncCollectorExecutor;
    private final Semaphore slowReads;

    private final ThreadPoolExecutor dataProcessorExecutor;
    private final Map<String, Set<Future<?>>> deviceInFlightCollectFutures = new ConcurrentHashMap<>();
    private final Map<String, Set<CompletableFuture<?>>> deviceInFlightProcessFutures = new ConcurrentHashMap<>();
    private final AtomicLong batchDispatchRejectedCount = new AtomicLong(0);
    private final AtomicLong collectRejectedCount = new AtomicLong(0);
    private final AtomicLong processRejectedCount = new AtomicLong(0);

    public DeviceBatchExecutor(CollectionManager collectionManager,
                               ConfigManager configManager,
                               CollectionStatistics collectionStatistics,
                               CollectorProperties collectorProperties,
                               CollectedDataProcessor collectedDataProcessor,
                               CollectionTaskGuard collectionTaskGuard,
                               SchedulerRuntimeState runtimeState,
                               PerformanceMonitor performanceMonitor,
                               ReconnectCoordinator reconnectCoordinator,
                               @Qualifier("batchDispatcherExecutor") ExecutorService batchDispatcherExecutor,
                               @Qualifier("asyncCollectorExecutor") ThreadPoolExecutor asyncCollectorExecutor,
                               @Qualifier("dataProcessorExecutor") ThreadPoolExecutor dataProcessorExecutor) {
        this.collectionManager = collectionManager;
        this.configManager = configManager;
        this.collectionStatistics = collectionStatistics;
        this.collectorProperties = collectorProperties;
        this.collectedDataProcessor = collectedDataProcessor;
        this.collectionTaskGuard = collectionTaskGuard;
        this.runtimeState = runtimeState;
        this.performanceMonitor = performanceMonitor;
        this.reconnectCoordinator = reconnectCoordinator;
        this.batchDispatcherExecutor = batchDispatcherExecutor;
        this.asyncCollectorExecutor = asyncCollectorExecutor;
        // 首读与慢读共用半数核心线程的额度；已证实快速的设备不占用此额度。
        this.slowReads = new Semaphore(Math.max(1, asyncCollectorExecutor.getCorePoolSize() / 2));
        this.dataProcessorExecutor = dataProcessorExecutor;
    }

    public CompletableFuture<Void> submit(DeviceBatchTask task) {
        return submitBatchDispatchTask(task, task != null ? task.points : List.of());
    }

    public CompletableFuture<Void> submit(DeviceBatchTask task, long claimNanos) {
        return submitBatchDispatchTask(task, task != null ? task.points : List.of(), claimNanos);
    }

    public CompletableFuture<Void> submit(DeviceBatchTask task, List<DataPoint> duePoints) {
        return submitBatchDispatchTask(task, duePoints);
    }

    CompletableFuture<Void> submitBatchDispatchTask(DeviceBatchTask task, List<DataPoint> duePoints) {
        return submitBatchDispatchTask(task, duePoints, Long.MIN_VALUE);
    }

    CompletableFuture<Void> submitBatchDispatchTask(DeviceBatchTask task, List<DataPoint> duePoints, long claimNanos) {
        if (task == null || duePoints == null || duePoints.isEmpty()) {
            return null;
        }
        if (!isBatchTaskDispatchable(task)) {
            return null;
        }
        DeviceScheduleInfo owner = runtimeState.getScheduleInfo(task.deviceId);
        if (owner == null || owner.getGeneration() != task.generation) return null;
        DeviceDispatchWindow.Permit permit = owner.dispatch.reserve(task);
        if (permit == null) return null;
        if (!task.tryStartExecution()) {
            permit.release(false);
            return null;
        }
        SchedulerRuntimeState.PointDispatchClaim claim;
        try {
            claim = claimNanos == Long.MIN_VALUE ? task.claimDuePoints(runtimeState, duePoints)
                    : task.claimDuePoints(runtimeState, duePoints, claimNanos);
        } catch (RuntimeException error) {
            task.finishExecution();
            permit.release(false);
            throw error;
        }
        if (claim.isEmpty() || !isBatchTaskExecutionStillValid(task)) {
            if (!claim.isEmpty()) runtimeState.rollbackClaim(claim);
            task.finishExecution();
            permit.release(false);
            return null;
        }
        try {
            if (acquisitionRuntimeTracker != null) {
                permit.observeDispatch(acquisitionRuntimeTracker.beginStage(task.deviceId, task.generation,
                        AcquisitionDiagnostics.Stage.DISPATCH));
            }
            // 分发线程只提交，不等待协议返回。即使调用方取消返回的副本，仍由实际任务释放认领。
            return CompletableFuture.supplyAsync(() -> startBatch(task, claim.points(), permit), batchDispatcherExecutor)
                    .thenCompose(future -> future)
                    .whenComplete((ignored, error) -> {
                        permit.finishDispatch(Outcome.CANCELLED);
                        if (permit.isDeferred()) {
                            runtimeState.rollbackClaim(claim);
                            task.finishExecution();
                        } else {
                            task.finishExecution(runtimeState, claim);
                        }
                        permit.release(true);
                    }).copy();
        } catch (RejectedExecutionException e) {
            runtimeState.rollbackClaim(claim);
            task.finishExecution();
            permit.finishDispatch(Outcome.REJECTED);
            owner.dispatch.limit("批量分发队列拒绝");
            permit.release(false);
            batchDispatchRejectedCount.incrementAndGet();
            task.recordFailure();
            overloadLogs.warn("dispatch", "批量分发被拒绝，设备={}，分片={}，队列长度={}",
                    task.deviceId, task.timeSliceIndex, executorQueueSize(batchDispatcherExecutor));
            return null;
        }
    }

    void processDeviceBatch(DeviceBatchTask batchTask) {
        processDeviceBatch(batchTask, batchTask != null ? batchTask.points : List.of());
    }

    /** 同步调用仅等待协议结果，时间片分发不经过此入口。 */
    void processDeviceBatch(DeviceBatchTask task, List<DataPoint> duePoints) {
        if (task == null || duePoints == null || duePoints.isEmpty()) return;
        DeviceScheduleInfo owner = runtimeState.getScheduleInfo(task.deviceId);
        if (owner == null || owner.getGeneration() != task.generation) return;
        DeviceDispatchWindow.Permit permit = owner.dispatch.reserve(task);
        if (permit == null) return;
        try {
            startBatch(task, duePoints, permit).join();
        } finally {
            permit.release(true);
        }
    }

    private CompletableFuture<Void> startBatch(DeviceBatchTask task, List<DataPoint> points,
                                                DeviceDispatchWindow.Permit permit) {
        if (!isBatchTaskExecutionStillValid(task)) return CompletableFuture.completedFuture(null);
        String id = task.deviceId;
        long start = System.currentTimeMillis();
        long startNanos = System.nanoTime();
        long timeoutMs = resolveCollectTimeoutMs(id);
        CollectionProcessingReceipt receipt = new CollectionProcessingReceipt(
                points, permit.deadlineNanos(timeoutMs), task::readIntervalMs);
        boolean slowLane = !receipt.isCancelled() && permit.slowLane(timeoutMs);
        // 未抢到名额不是协议失败。入队前让出，回滚本次认领，不触发设备失败退避。
        if (slowLane && !slowReads.tryAcquire()) {
            permit.deferRead();
            permit.finishDispatch(Outcome.REJECTED);
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Map<String, Object>> response = new CompletableFuture<>();
        permit.retain();
        FutureTask<Map<String, Object>> read = new FutureTask<>(() -> {
            if (!isReadCurrent(task)) throw new CancellationException();
            permit.finishDispatch(Outcome.COMPLETED);
            if (receipt.isCancelled()) throw new TimeoutException();
            boolean connected = collectionManager.isDeviceConnected(id);
            // 探测也可能忽略中断，返回后不能凭过期结果再触发重连或读请求。
            if (!isReadCurrent(task)) throw new CancellationException();
            if (receipt.isCancelled()) throw new TimeoutException();
            if (!connected) {
                reconnectCoordinator.scheduleIfNeeded(id, task.generation);
                return null;
            }
            return collectionTaskGuard.callWithContext(
                    new CollectionTaskGuard.CollectionTaskContext(id, task.generation, receipt),
                    () -> collectionManager.readPoints(id, points));
        }) {
            // 只有未启动取消可以在 done 中归还；一旦 run 接手，即使中断无效也必须等它真正退出。
            private final AtomicBoolean claimed = new AtomicBoolean();

            @Override
            public void run() {
                if (!claimed.compareAndSet(false, true)) return;
                try {
                    super.run();
                } finally {
                    releaseRead();
                    // 正常完成时先结清底层登记，再发布结果；只有取消允许先于驱动退出返回。
                    if (!isCancelled()) completeResponse();
                }
            }

            private void releaseRead() {
                task.unregisterInFlight(this);
                unregisterCollectFuture(id, this);
                if (slowLane) slowReads.release();
                permit.release(true);
            }

            @Override
            protected void done() {
                if (!isCancelled()) return;
                if (claimed.compareAndSet(false, true)) releaseRead();
                completeResponse();
            }

            private void completeResponse() {
                try {
                    if (permit.remainingNanos(timeoutMs) <= 0) throw new TimeoutException();
                    response.complete(get());
                } catch (ExecutionException failure) {
                    response.completeExceptionally(failure.getCause());
                } catch (Exception failure) {
                    response.completeExceptionally(failure);
                }
            }
        };
        registerCollectFuture(id, read);
        task.registerInFlight(read);
        // 设备级撤销可能发生在两处登记之间，不能让先完成的取消遗留任务引用。
        if (read.isCancelled()) task.unregisterInFlight(read);
        long remaining = permit.remainingNanos(timeoutMs);
        if (remaining <= 0) response.completeExceptionally(new TimeoutException());
        else if (read.isCancelled() || !isReadCurrent(task)) read.cancel(false);
        else {
            try {
                asyncCollectorExecutor.execute(read);
            } catch (RejectedExecutionException rejected) {
                permit.finishDispatch(Outcome.REJECTED);
                collectRejectedCount.incrementAndGet();
                response.completeExceptionally(rejected);
                overloadLogs.warn("read", "采集池拒绝，设备={}，队列长度={}", id, asyncCollectorExecutor.getQueue().size());
            }
        }
        return response.orTimeout(Math.max(0L, permit.remainingNanos(timeoutMs)), TimeUnit.NANOSECONDS)
                .handle((values, error) -> {
                    if (error != null || values == null) {
                        read.cancel(true);
                        if (read.isCancelled()) asyncCollectorExecutor.remove(read);
                        permit.finishDispatch(error instanceof RejectedExecutionException
                                ? Outcome.REJECTED : error instanceof TimeoutException ? Outcome.FAILED : Outcome.CANCELLED);
                        receipt.cancelWithReason(CollectionProcessingReason.COMM_ERROR);
                        if (error instanceof TimeoutException) permit.timeout("采集截止时间已到");
                        settleFailure(task, points, receipt, startNanos, error);
                    } else if (isBatchTaskExecutionStillValid(task)) {
                        permit.markSampled();
                        observeCore(task, points, receipt, start, startNanos, timeoutMs, permit, values);
                    } else {
                        receipt.cancelWithReason(CollectionProcessingReason.PROCESS_ERROR);
                    }
                    return null;
                });
    }

    private void settleFailure(DeviceBatchTask task, List<DataPoint> points, CollectionProcessingReceipt receipt,
                               long startNanos, Throwable error) {
        String id = task.deviceId;
        CollectionProcessingReason reason = error instanceof RejectedExecutionException
                ? CollectionProcessingReason.PROCESS_ERROR : classifyFailure(error);
        String detail;
        if (error == null) detail = "设备未连接或未返回数据";
        else if (error instanceof TimeoutException) detail = "采集超时";
        else if (error instanceof RejectedExecutionException) detail = "采集队列拒绝";
        else detail = failureDetail(error);
        collectionTaskGuard.commitIfCurrent(id, task.generation, () -> {
            if (!isBatchTaskExecutionStillValid(task)) return;
            DeviceScheduleInfo owner = runtimeState.getScheduleInfo(id);
            if (owner != null && owner.getGeneration() == task.generation) owner.dispatch.limit(detail);
            task.recordFailure();
            if (acquisitionRuntimeTracker != null) acquisitionRuntimeTracker.recordPollingFailure(
                    id, task.generation, points, reason.legacyCode(), detail);
            collectionStatistics.collectionFailed(id);
            performanceMonitor.recordBatchOutcome(id, task.generation, 0,
                    receipt.completion().join().size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos), 0L);
        });
    }

    private void observeCore(DeviceBatchTask batchTask, List<DataPoint> duePoints, CollectionProcessingReceipt receipt,
                             long startTime, long startNanos, long timeoutMs, DeviceDispatchWindow.Permit permit, Map<String, Object> values) {
        String deviceId = batchTask.deviceId;
        long generation = batchTask.generation;
        receipt.seal();
        // 只使用扣除排队与读取后的剩余预算，超时副本不能破坏逐点回执。
        CompletableFuture<Void> coreFuture = receipt.completion().copy()
                .orTimeout(Math.max(0L, permit.remainingNanos(timeoutMs)), TimeUnit.NANOSECONDS)
                .exceptionally(error -> {
                    if (error instanceof TimeoutException) permit.timeout("核心回执超时");
                    receipt.cancelWithReason(CollectionProcessingReason.PROCESS_ERROR);
                    return receipt.completion().join();
                }).thenAccept(results -> {
            collectionTaskGuard.commitIfCurrent(deviceId, generation, () -> {
                if (!isBatchTaskExecutionStillValid(batchTask)) return;
                Map<String, DataPoint> observedPointById = new java.util.LinkedHashMap<>();
                for (DataPoint point : duePoints) {
                    if (point == null) continue;
                    CollectionProcessingReceipt.PointCompletion result = results.get(point.getPointId());
                    if (result != null && result.typedReason().countsAsAttempt()) {
                        observedPointById.putIfAbsent(point.getPointId(), point);
                    }
                }
                List<DataPoint> observedPoints = List.copyOf(observedPointById.values());
                if (observedPoints.isEmpty()) return;
                if (acquisitionRuntimeTracker != null) {
                    AcquisitionRuntimeTracker.WindowSnapshot snapshot = null;
                    for (DataPoint point : observedPoints) {
                        CollectionProcessingReceipt.PointCompletion result = results.get(point.getPointId());
                        if (!result.valid() && result.sampleAt() == 0L
                                && result.typedReason() == CollectionProcessingReason.PROCESS_ERROR) {
                            if (snapshot == null) snapshot = acquisitionRuntimeTracker.snapshot(deviceId, generation);
                            AcquisitionRuntimeTracker.PointFactSnapshot fact = snapshot.points().get(point.getPointId());
                            if (fact == null || fact.lastFailureAt() < startTime) {
                                // 入口拒绝和回执超时没有核心点位事实，先补错误，避免 null 返回值覆盖原因或重复计数。
                                acquisitionRuntimeTracker.recordPollingFailure(deviceId, generation,
                                        List.of(point), result.reason());
                            }
                        }
                    }
                    acquisitionRuntimeTracker.recordPollingResults(deviceId, generation, observedPoints, values, startTime);
                }
                Map<String, Object> validValues = new java.util.LinkedHashMap<>();
                long sampleAt = 0L;
                for (String pointId : observedPointById.keySet()) {
                    CollectionProcessingReceipt.PointCompletion result = results.get(pointId);
                    if (result.valid() && values != null && values.get(pointId) != null) {
                        validValues.put(pointId, values.get(pointId));
                        sampleAt = Math.max(sampleAt, result.sampleAt());
                    }
                }
                int validCount = validValues.size();
                int failedCount = observedPoints.size() - validCount;
                long executionTime = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                if (failedCount == 0 && validCount > 0) {
                    batchTask.recordSuccess();
                    collectionStatistics.collectionSuccess(deviceId, executionTime);
                } else {
                    batchTask.recordFailure();
                    collectionStatistics.collectionFailed(deviceId);
                }
                performanceMonitor.recordBatchOutcome(deviceId, generation, validCount, failedCount,
                        executionTime, sampleAt);
                if (!validValues.isEmpty()) {
                    List<DataPoint> validPoints = observedPoints.stream()
                            .filter(point -> validValues.containsKey(point.getPointId())).toList();
                    submitProcessTask(deviceId, generation, validPoints, validValues);
                }
                if (executionTime > 100) adjustBatchSize(deviceId, -10);
                else if (executionTime < 20) adjustBatchSize(deviceId, 5);
            });
        });
        batchTask.registerInFlight(coreFuture);
        registerProcessFuture(deviceId, coreFuture);
        permit.retain();
        coreFuture.whenComplete((ignored, error) -> {
            permit.release(true);
            if (coreFuture.isCancelled()) receipt.cancelWithReason(CollectionProcessingReason.PROCESS_ERROR);
            batchTask.unregisterInFlight(coreFuture);
            unregisterProcessFuture(deviceId, coreFuture);
            if (error != null && !(error instanceof CancellationException)) {
                log.error("核心采集回执结算失败，设备={}", deviceId, error);
            }
        });
        if (!isBatchTaskExecutionStillValid(batchTask)) coreFuture.cancel(true);
    }

    /** 保留异常因果链中的映射失败，避免把 HTTP 响应映射错误误归为通信失败。 */
    private CollectionProcessingReason classifyFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof PointMappingException) return CollectionProcessingReason.MAPPING_ERROR;
        }
        return CollectionProcessingReason.COMM_ERROR;
    }

    private String failureDetail(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof PointMappingException) return "响应已到达，但未匹配配置的点位或 JSONPath";
            String message = current.getMessage();
            if (message != null && message.contains("404")) return "HTTP 请求返回 404";
        }
        return "协议读取或通信失败";
    }

    CompletableFuture<Void> submitProcessTask(String deviceId,
                                              long generation,
                                              List<DataPoint> points,
                                              Map<String, Object> values) {
        try {
            return CompletableFuture.runAsync(
                    () -> collectionTaskGuard.runWithContext(
                            deviceId,
                            generation,
                            () -> processCollectedData(deviceId, generation, points, values)
                    ),
                    dataProcessorExecutor
            );
        } catch (RejectedExecutionException e) {
            processRejectedCount.incrementAndGet();
            overloadLogs.warn("process", "处理任务被拒绝，设备={}，队列长度={}", deviceId, dataProcessorExecutor.getQueue().size());
            DeviceScheduleInfo owner = runtimeState.getScheduleInfo(deviceId);
            if (owner != null && owner.getGeneration() == generation) owner.dispatch.limit("自适应处理队列拒绝");
            return null;
        }
    }

    void processCollectedData(String deviceId,
                              long generation,
                              List<DataPoint> points,
                              Map<String, Object> values) {
        if (!collectionTaskGuard.isCurrent(deviceId, generation)) {
            log.debug("跳过旧代次采集数据, 设备={}, 运行代次={}", deviceId, generation);
            return;
        }
        collectionTaskGuard.commitIfCurrent(deviceId, generation,
                () -> collectedDataProcessor.process(deviceId, points, values));
    }

    void adjustBatchSize(String deviceId, int percentChange) {
        performanceMonitor.adjustBatchSize(deviceId, percentChange);
    }

    long resolveCollectTimeoutMs(String deviceId) {
        long defaultTimeoutMs = Math.max(100L, collectorProperties.getScheduler().getCollectTimeoutMs());
        DeviceConnection connection = configManager.getConnectionConfig(deviceId);
        if (connection == null) {
            return defaultTimeoutMs;
        }

        Long configuredTimeout = firstPositive(
                toLong(connection.getReadTimeout()),
                toLong(connection.getInt("requestTimeoutMs", null)),
                toLong(connection.getInt("requestTimeout", null)),
                toLong(connection.getTimeout()));
        if (configuredTimeout == null) {
            return defaultTimeoutMs;
        }

        long bufferMs = Math.max(250L, Math.min(1000L, configuredTimeout / 10L));
        return Math.max(defaultTimeoutMs, configuredTimeout + bufferMs);
    }

    boolean isBatchTaskActive(DeviceBatchTask batchTask) {
        return isBatchTaskDispatchable(batchTask);
    }

    boolean isBatchTaskDispatchable(DeviceBatchTask batchTask) {
        return isReadCurrent(batchTask) && batchTask.timeSliceRevision == runtimeState.getTimeSliceRevision();
    }

    boolean isBatchTaskExecutionStillValid(DeviceBatchTask batchTask) {
        return isReadCurrent(batchTask);
    }

    private boolean isReadCurrent(DeviceBatchTask batchTask) {
        if (batchTask == null || batchTask.isCancelled() || runtimeState.hasStopIntent(batchTask.deviceId)) {
            return false;
        }
        DeviceScheduleInfo scheduleInfo = runtimeState.getScheduleInfo(batchTask.deviceId);
        if (scheduleInfo == null || !scheduleInfo.isRunning()) {
            return false;
        }
        return scheduleInfo.getGeneration() == batchTask.generation
                && collectionTaskGuard.isCurrent(batchTask.deviceId, batchTask.generation);
    }

    int executorQueueSize(ExecutorService executor) {
        if (executor instanceof ThreadPoolExecutor threadPoolExecutor) {
            return threadPoolExecutor.getQueue().size();
        }
        return -1;
    }

    double estimateWorkerLoad() {
        int activeThreads = asyncCollectorExecutor.getActiveCount() + dataProcessorExecutor.getActiveCount();
        int maxThreads = asyncCollectorExecutor.getMaximumPoolSize() + dataProcessorExecutor.getMaximumPoolSize();
        return maxThreads <= 0 ? 0D : Math.min(1.0, (double) activeThreads / maxThreads);
    }

    void registerCollectFuture(String deviceId, Future<?> future) {
        if (future == null) {
            return;
        }
        deviceInFlightCollectFutures.compute(deviceId, (id, existing) -> {
            var registered = existing != null ? existing : ConcurrentHashMap.<Future<?>>newKeySet();
            registered.add(future);
            return registered;
        });
    }

    void unregisterCollectFuture(String deviceId, Future<?> future) {
        unregisterFuture(deviceInFlightCollectFutures, deviceId, future);
    }

    void registerProcessFuture(String deviceId, CompletableFuture<?> future) {
        if (future == null) {
            return;
        }
        deviceInFlightProcessFutures.compute(deviceId, (id, existing) -> {
            var registered = existing != null ? existing : ConcurrentHashMap.<CompletableFuture<?>>newKeySet();
            registered.add(future);
            return registered;
        });
    }

    void unregisterProcessFuture(String deviceId, CompletableFuture<?> future) {
        unregisterFuture(deviceInFlightProcessFutures, deviceId, future);
    }

    private <T> void unregisterFuture(Map<String, Set<T>> futureRegistry, String deviceId, T future) {
        if (future == null) return;
        futureRegistry.computeIfPresent(deviceId, (id, futures) -> {
            futures.remove(future);
            return futures.isEmpty() ? null : futures;
        });
    }

    void cancelDeviceInFlightTasks(String deviceId) {
        // 已开始的驱动可能吞掉中断，在真实退出前保留它自身的登记。
        cancelFutures(deviceInFlightCollectFutures.get(deviceId));
        cancelFutures(deviceInFlightProcessFutures.remove(deviceId));
    }

    private void cancelFutures(Set<? extends Future<?>> futures) {
        if (futures == null || futures.isEmpty()) {
            return;
        }
        for (Future<?> future : futures) {
            if (future != null && !future.isDone()) {
                future.cancel(true);
            }
        }
    }

    long getBatchDispatchRejectedCount() {
        return batchDispatchRejectedCount.get();
    }

    long getCollectRejectedCount() {
        return collectRejectedCount.get();
    }

    long getProcessRejectedCount() {
        return processRejectedCount.get();
    }

    int getInFlightCollectFutureCountForTest() {
        return futureCount(deviceInFlightCollectFutures);
    }

    int getInFlightProcessFutureCountForTest() {
        return futureCount(deviceInFlightProcessFutures);
    }

    int getTotalInFlightFutureCountForTest() {
        return getInFlightCollectFutureCountForTest() + getInFlightProcessFutureCountForTest();
    }

    private int futureCount(Map<String, ? extends Set<?>> futureRegistry) {
        return futureRegistry.values().stream().mapToInt(Set::size).sum();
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
