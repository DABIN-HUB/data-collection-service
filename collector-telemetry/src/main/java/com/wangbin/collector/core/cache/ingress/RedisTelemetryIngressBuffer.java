package com.wangbin.collector.core.cache.ingress;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.logging.RateLimitedLogReporter;
import com.wangbin.collector.core.cache.aspect.TelemetryPostProcessContext;
import com.wangbin.collector.core.cache.aspect.TelemetryPostProcessPipeline;
import com.wangbin.collector.core.cache.aspect.TelemetryPressure;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 基于 Redis pending 与本地有界队列的遥测入口过载缓冲。
 */
@Slf4j
@Component
public class RedisTelemetryIngressBuffer implements TelemetryIngressBuffer {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final TelemetryIngressBufferProperties properties;
    private final TelemetryPostProcessPipeline pipeline;
    private final CollectionTaskGuard collectionTaskGuard;
    private final RuntimeInstanceIdentity runtimeInstanceIdentity;
    private final BlockingQueue<TelemetryIngressEnvelope> localQueue;
    /** 每个回放周期、每种来源的硬上限，防止大配置在短时间内挤占实时流量。 */
    private static final int MAX_REPLAY_PER_SOURCE = 32;
    /** 停机最多等两秒，预算包含排队、序列化及外部存储等待。 */
    private static final long STOP_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(2);
    /** 单次命令不展开超长参数表，先查额度；不裁剪旧消息，失败保留原件。 */
    private static final int PUSH_BATCH = 128;
    private static final DefaultRedisScript<Long> BOUNDED_PUSH = new DefaultRedisScript<>("""
            local n = #ARGV - 1
            if n < 1 or redis.call('LLEN', KEYS[1]) + n > tonumber(ARGV[1]) then return 0 end
            return redis.call('LPUSH', KEYS[1], unpack(ARGV, 2))
            """, Long.class);
    private final Object localOwnership = new Object();
    private final LongAdder retained = new LongAdder();
    private final LongAdder isolated = new LongAdder();
    private final LongAdder unconfirmed = new LongAdder();
    private volatile boolean stopping;
    private final AtomicBoolean redisReplayActive = new AtomicBoolean();
    private final AtomicBoolean localReplayActive = new AtomicBoolean();
    private final RateLimitedLogReporter overloadLogReporter = new RateLimitedLogReporter(log);
    private final LongAdder rejectedTasks = new LongAdder();
    private final LongAdder rejectedItems = new LongAdder();
    private final LongAdder redisBufferedItems = new LongAdder();
    private final LongAdder localBufferedItems = new LongAdder();
    private final LongAdder droppedItems = new LongAdder();
    private final LongAdder replayCompletedItems = new LongAdder();
    private final LongAdder pendingRemoveFailures = new LongAdder();
    private final LongAdder poisonDeadLetterItems = new LongAdder();
    private final LongAdder staleSameRuntimeDroppedItems = new LongAdder();
    private final LongAdder crossRuntimeRecoveredItems = new LongAdder();
    private final LongAdder legacyEnvelopeRecoveredItems = new LongAdder();

    /**
     * 创建遥测入口缓冲。
     */
    public RedisTelemetryIngressBuffer(StringRedisTemplate redisTemplate,
                                       ObjectMapper objectMapper,
                                       TelemetryIngressBufferProperties properties,
                                       TelemetryPostProcessPipeline pipeline,
                                       CollectionTaskGuard collectionTaskGuard,
                                       RuntimeInstanceIdentity runtimeInstanceIdentity) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper.copy()
                .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
                .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
        this.properties = properties;
        this.pipeline = pipeline;
        this.collectionTaskGuard = collectionTaskGuard;
        this.runtimeInstanceIdentity = java.util.Objects.requireNonNull(
                runtimeInstanceIdentity, "runtimeInstanceIdentity must not be null");
        this.localQueue = new ArrayBlockingQueue<>(Math.max(1, properties.getLocalQueueCapacity()));
    }

    @Override
    public TelemetryIngressBufferResult defer(List<TelemetryPostProcessContext> contexts, RuntimeException cause) {
        return defer(contexts, cause, false);
    }

    @Override
    public TelemetryIngressBufferResult offerLocal(List<TelemetryPostProcessContext> contexts, RuntimeException cause) {
        return defer(contexts, cause, true);
    }

    private TelemetryIngressBufferResult defer(List<TelemetryPostProcessContext> contexts, RuntimeException cause,
                                               boolean localOnly) {
        List<TelemetryIngressEnvelope> envelopes = toEnvelopes(contexts);
        int itemCount = envelopes.size();
        if (itemCount == 0) {
            return new TelemetryIngressBufferResult(0, 0, 0, 0);
        }
        rejectedTasks.increment();
        rejectedItems.add(itemCount);
        if (!properties.isEnabled()) {
            droppedItems.add(itemCount);
            overloadLogReporter.warn("entry-disabled", "遥测入口缓冲未启用，过载遥测被明确丢弃，条数={}，原因={}",
                    itemCount, failureMessage(cause));
            return new TelemetryIngressBufferResult(itemCount, 0, 0, itemCount);
        }
        int confirmed = 0;
        try {
            while (confirmed < itemCount) {
                int end = Math.min(itemCount, confirmed + PUSH_BATCH);
                push(properties.getPendingKey(), envelopes.subList(confirmed, end).stream().map(this::serialize).toList());
                redisBufferedItems.add(end - confirmed);
                confirmed = end;
            }
            return new TelemetryIngressBufferResult(itemCount, confirmed, 0, 0);
        } catch (RuntimeException exception) {
            // 只降级未确认的尾部。命令超时不证明未写入，下一次重放仍使用原样本身份。
            unconfirmed.add(itemCount - confirmed);
            var fallback = deferToLocal(envelopes.subList(confirmed, itemCount), exception);
            return new TelemetryIngressBufferResult(itemCount, confirmed, fallback.localBufferedItems(), fallback.droppedItems());
        }
    }

    @Override
    public void recordDropped(int itemCount, RuntimeException cause) {
        if (itemCount <= 0) {
            return;
        }
        droppedItems.add(itemCount);
        overloadLogReporter.warn("entry-drop", "遥测入口过载补偿自身异常，数据被显式丢弃，条数={}，原因={}",
                itemCount, failureMessage(cause));
    }

    /**
     * 按固定节奏回放入口缓冲，避免过载后形成递归重试。
     */
    @Scheduled(fixedDelayString = "${collector.telemetry-ingress-buffer.replay-interval-ms:1000}")
    public void replay() {
        if (stopping || !properties.isEnabled()) {
            return;
        }
        replayRedisQueue();
        replayLocalQueue();
    }

    @Override
    public LocalPressure localPressure() {
        return new LocalPressure(properties.isEnabled(), localQueue.size(), properties.getLocalQueueCapacity(),
                properties.getRedisQueueCapacity(), droppedItems.sum(), isolated.sum(), retained.sum(),
                unconfirmed.sum(), stopping);
    }

    private void push(String key, List<String> payloads) {
        if (payloads.isEmpty() || payloads.size() > PUSH_BATCH) throw new IllegalArgumentException("入口批次越界");
        List<String> args = new ArrayList<>(payloads.size() + 1);
        args.add(Integer.toString(properties.getRedisQueueCapacity()));
        args.addAll(payloads);
        Long length = redisTemplate.execute(BOUNDED_PUSH, List.of(key), args.toArray());
        if (length == null || length < payloads.size()) throw new IllegalStateException("入口队列已满或移交未确认");
    }

    /** 先交接队首所有权，再在已有 I/O 池限时转存，停止线程不直接访问 Redis。 */
    @Override
    @PreDestroy
    public void shutdown() {
        synchronized (localOwnership) {
            if (stopping) return;
            stopping = true;
        }
        long deadline = System.nanoTime() + STOP_BUDGET_NANOS;
        var pressure = pipeline.pressure();
        if (!localQueue.isEmpty() || pressure.inFlight(TelemetryPressure.Lane.ENTRY) > 0) {
            CompletableFuture<Void> finished = new CompletableFuture<>();
            try {
                boolean submitted = pressure.offload(TelemetryPressure.Lane.REPLAY, () -> {
                    try {
                        preserveLocal(deadline);
                        finished.complete(null);
                    } catch (RuntimeException failed) {
                        finished.completeExceptionally(failed);
                    }
                });
                if (submitted) finished.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                else pressure.replayIssue(null, "停机移交未获额度，内存任务未确认", true);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                pressure.replayIssue(null, "停机移交被中断", true);
            } catch (java.util.concurrent.ExecutionException | TimeoutException | RuntimeException failed) {
                pressure.replayIssue(null, "停机移交失败或超时，保留未确认队首", false);
                log.warn("停机入口转存未确认，类型={}", failed.getClass().getSimpleName());
            }
        }
        if (retained.sum() > 0 || redisReplayActive.get() || localReplayActive.get()
                || !localQueue.isEmpty() || pressure.inFlight(TelemetryPressure.Lane.ENTRY) > 0) {
            log.warn("停机入口转存 Redis 已接收={}，本地未确认={}，入口在途={}，回放中 Redis={}、本地={}；可能重复或丢失",
                    retained.sum(), localQueue.size(), pressure.inFlight(TelemetryPressure.Lane.ENTRY),
                    redisReplayActive.get(), localReplayActive.get());
        }
    }

    private void preserveLocal(long deadline) {
        while (System.nanoTime() - deadline < 0 && !Thread.currentThread().isInterrupted()) {
            List<TelemetryIngressEnvelope> batch = localQueue.stream().limit(PUSH_BATCH).toList();
            if (batch.isEmpty()) {
                if (pipeline.pressure().inFlight(TelemetryPressure.Lane.ENTRY) == 0) return;
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                continue;
            }
            List<String> payloads = batch.stream().map(this::serialize).toList();
            if (System.nanoTime() - deadline >= 0) return;
            push(properties.getPendingKey(), payloads);
            // 停机交接后只有当前任务能移除队首。逐对象核对，迟到的回调不能误删下一条。
            for (var item : batch) {
                if (localQueue.peek() != item) throw new IllegalStateException("停机队首已变化");
                localQueue.remove();
                retained.increment();
            }
        }
    }

    @Override
    public TelemetryIngressBufferMetrics metrics() {
        try {
            return newMetrics(
                    listSize(properties.getPendingKey()),
                    listSize(properties.getProcessingKey()),
                    listSize(properties.getDeadLetterKey()));
        } catch (RuntimeException exception) {
            return newMetrics(-1L, -1L, -1L);
        }
    }

    private TelemetryIngressBufferMetrics newMetrics(long redisPending,
                                                     long redisProcessing,
                                                     long redisDeadLetter) {
        return new TelemetryIngressBufferMetrics(
                redisPending,
                redisProcessing,
                redisDeadLetter,
                localQueue.size(),
                properties.getLocalQueueCapacity(),
                rejectedTasks.sum(),
                rejectedItems.sum(),
                redisBufferedItems.sum(),
                localBufferedItems.sum(),
                droppedItems.sum(),
                replayCompletedItems.sum(),
                pendingRemoveFailures.sum(),
                poisonDeadLetterItems.sum(),
                staleSameRuntimeDroppedItems.sum(),
                crossRuntimeRecoveredItems.sum(),
                legacyEnvelopeRecoveredItems.sum());
    }

    private List<TelemetryIngressEnvelope> toEnvelopes(List<TelemetryPostProcessContext> contexts) {
        if (contexts == null || contexts.isEmpty()) {
            return List.of();
        }
        List<TelemetryIngressEnvelope> envelopes = new ArrayList<>(contexts.size());
        for (TelemetryPostProcessContext context : contexts) {
            if (context == null || context.deviceId() == null
                    || context.point() == null || context.processResult() == null) {
                continue;
            }
            envelopes.add(TelemetryIngressEnvelope.from(context, runtimeInstanceIdentity.runtimeId()));
        }
        return envelopes;
    }

    private TelemetryIngressBufferResult deferToLocal(List<TelemetryIngressEnvelope> envelopes, RuntimeException cause) {
        int local = 0;
        for (TelemetryIngressEnvelope envelope : envelopes) {
            synchronized (localOwnership) {
                if (stopping || !localQueue.offer(envelope)) break;
                local++;
            }
        }
        int dropped = envelopes.size() - local;
        if (local > 0) {
            localBufferedItems.add(local);
            overloadLogReporter.warn("entry-local-buffered",
                    "异步入口暂存不可用，遥测已进入本地有界入口队列，条数={}，原因={}",
                    local, failureMessage(cause));
        }
        if (dropped > 0) {
            droppedItems.add(dropped);
            overloadLogReporter.warn("entry-full", "本地入口已满或关闭，遥测被明确丢弃，条数={}，停机={}，原因={}",
                    dropped, stopping, failureMessage(cause));
        }
        return new TelemetryIngressBufferResult(envelopes.size(), 0, local, dropped);
    }

    private void replayRedisQueue() {
        if (redisReplayActive.compareAndSet(false, true)) {
            onReplayExecutor(() -> replayRedisNext(replayBudget()));
        }
    }

    private int replayBudget() {
        return Math.min(MAX_REPLAY_PER_SOURCE, Math.max(1, properties.getReplayBatchSize()));
    }

    /** Redis 领取、确认与下一次读取都不在调度或下游完成回调线程执行。 */
    private void onReplayExecutor(Runnable operation) {
        if (stopping || !pipeline.pressure().offload(TelemetryPressure.Lane.REPLAY, operation)) {
            redisReplayActive.set(false);
            pipeline.pressure().replayIssue(null, "补偿额度不足或停机，保留 Redis 队首", true);
        }
    }

    private void replayRedisNext(int remaining) {
        if (stopping || remaining <= 0) {
            redisReplayActive.set(false);
            return;
        }
        String json;
        try {
            json = currentOrClaim();
        } catch (RuntimeException exception) {
            redisReplayActive.set(false);
            pipeline.pressure().replayIssue(null, "Redis 领取失败，检查网络和服务", false);
            overloadLogReporter.warn("redis-claim", "读取遥测入口 Redis 待处理队列失败");
            return;
        }
        if (json == null) {
            redisReplayActive.set(false);
            return;
        }
        try {
            replayOne(deserialize(json)).whenComplete((outcome, error) -> {
                if (error != null) {
                    redisReplayActive.set(false);
                    overloadLogReporter.warn("replay-wait", "遥测可靠补偿尚未完成，保留待处理消息");
                    return;
                }
                onReplayExecutor(() -> {
                    try {
                        if (outcome == Replay.ISOLATE) isolate(json);
                        removeProcessing(json);
                        if (outcome == Replay.COMPLETED) replayCompletedItems.increment();
                        replayRedisNext(remaining - 1);
                    } catch (RuntimeException exception) {
                        redisReplayActive.set(false);
                        pipeline.pressure().replayIssue(null, "Redis 移除未确认，存在重复回放风险", false);
                        overloadLogReporter.warn("replay-ack", "遥测补偿确认移除失败，保留重试");
                    }
                });
            });
        } catch (JsonProcessingException exception) {
            moveToDeadLetter(json);
            redisReplayActive.set(false);
        } catch (RuntimeException exception) {
            redisReplayActive.set(false);
            pipeline.pressure().replayIssue(null, "入口回放异常，保留下一周期重试", false);
            overloadLogReporter.warn("entry-retry", "遥测入口缓冲回放失败，保留下一周期重试");
        }
    }

    private void replayLocalQueue() {
        if (localReplayActive.compareAndSet(false, true)) replayLocalNext(replayBudget());
    }

    private void replayLocalNext(int remaining) {
        if (stopping || remaining <= 0) {
            localReplayActive.set(false);
            return;
        }
        TelemetryIngressEnvelope envelope = localQueue.peek();
        if (envelope == null) {
            localReplayActive.set(false);
            return;
        }
        try {
            replayOne(envelope).whenComplete((outcome, error) -> {
                if (error != null) {
                    localReplayActive.set(false);
                    overloadLogReporter.warn("local-wait", "遥测入口本地补偿尚未完成，保留消息");
                    return;
                }
                if (outcome == Replay.ISOLATE) {
                    // 下游完成线程只请求移交，不能在此访问 Redis。
                    if (stopping || !pipeline.pressure().offload(TelemetryPressure.Lane.REPLAY, () -> {
                        try {
                            if (!stopping) {
                                isolate(serialize(envelope));
                                finishLocal(envelope, outcome, remaining);
                            } else localReplayActive.set(false);
                        } catch (RuntimeException failed) {
                            localReplayActive.set(false);
                            pipeline.pressure().replayIssue(null, "隔离写入未确认，保留本地原件", false);
                        }
                    })) {
                        localReplayActive.set(false);
                        pipeline.pressure().replayIssue(null, "隔离等待额度，保留本地原件", true);
                    }
                    return;
                }
                finishLocal(envelope, outcome, remaining);
            });
        } catch (RuntimeException exception) {
            localReplayActive.set(false);
            pipeline.pressure().replayIssue(null, "本地回放异常，保留下一周期重试", false);
            overloadLogReporter.warn("local-retry", "遥测入口本地回放失败，保留下一周期重试");
        }
    }

    private void finishLocal(TelemetryIngressEnvelope envelope, Replay outcome, int remaining) {
        synchronized (localOwnership) {
            if (stopping || localQueue.peek() != envelope) {
                localReplayActive.set(false);
                return;
            }
            localQueue.remove();
            if (outcome == Replay.COMPLETED) replayCompletedItems.increment();
        }
        replayLocalNext(remaining - 1);
    }

    /** 陈旧丢弃、身份隔离都不是成功恢复。执行异常仅留原件，下一周期再尝试。 */
    private enum Replay { COMPLETED, STALE, ISOLATE }

    private CompletableFuture<Replay> replayOne(TelemetryIngressEnvelope envelope) {
        if (!shouldReplay(envelope)) {
            droppedItems.increment();
            return CompletableFuture.completedFuture(Replay.STALE);
        }
        // 不同进程的代次数字可能相同。旧载荷只能使用原历史身份，严禁借用当前运行门。
        boolean owned = runtimeInstanceIdentity.runtimeId().equals(envelope.runtimeId())
                && runtimeInstanceIdentity.runtimeId().equals(collectionTaskGuard.runtimeId());
        var context = envelope.toContext(owned ? collectionTaskGuard : null);
        return pipeline.recoverEntry(context).thenApply(accepted -> accepted ? Replay.COMPLETED : Replay.ISOLATE);
    }

    private void isolate(String json) {
        push(properties.getDeadLetterKey(), List.of(json));
        isolated.increment();
        pipeline.pressure().replayIssue(null, "上报身份、时序或事件唯一性未确认，原件已隔离，勿直接重投", false);
    }

    private boolean shouldReplay(TelemetryIngressEnvelope envelope) {
        Long generation = envelope.generation();
        if (generation == null) {
            return true;
        }
        String ownerRuntimeId = envelope.runtimeId();
        if (ownerRuntimeId == null) {
            legacyEnvelopeRecoveredItems.increment();
            return true;
        }
        if (!ownerRuntimeId.equals(runtimeInstanceIdentity.runtimeId())) {
            crossRuntimeRecoveredItems.increment();
            return true;
        }
        boolean current = collectionTaskGuard.isCurrent(envelope.deviceId(), generation);
        if (!current) {
            staleSameRuntimeDroppedItems.increment();
        }
        // 同进程旧代次沿用明确丢弃策略；跨进程与旧格式消息不得认领当前运行身份。
        return current;
    }

    private String currentOrClaim() {
        String processing = redisTemplate.opsForList().index(properties.getProcessingKey(), 0L);
        if (processing != null) {
            return processing;
        }
        return redisTemplate.opsForList().rightPopAndLeftPush(
                properties.getPendingKey(), properties.getProcessingKey());
    }

    private void removeProcessing(String json) {
        try {
            Long removed = redisTemplate.opsForList().remove(properties.getProcessingKey(), 1L, json);
            if (!Long.valueOf(1L).equals(removed)) throw new IllegalStateException("未确认移除原队首");
        } catch (RuntimeException exception) {
            pendingRemoveFailures.increment();
            throw exception;
        }
    }

    private void moveToDeadLetter(String json) {
        try {
            // 必须先确认隔离副本，再移除原队首。两步之间中断可能重复，不能反过来造成静默丢失。
            push(properties.getDeadLetterKey(), List.of(json));
            removeProcessing(json);
            poisonDeadLetterItems.increment();
            pipeline.pressure().replayIssue(null, "消息无法解析，已转入隔离队列", false);
            overloadLogReporter.warn("poison", "入口消息无法解析，已隔离");
        } catch (RuntimeException redisException) {
            pipeline.pressure().replayIssue(null, "隔离或移除未确认，检查 Redis 队列", false);
            overloadLogReporter.warn("poison-defer", "入口消息隔离或移除未确认");
        }
    }

    private String serialize(TelemetryIngressEnvelope envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("序列化遥测入口待处理消息失败", exception);
        }
    }

    private TelemetryIngressEnvelope deserialize(String json) throws JsonProcessingException {
        return objectMapper.readValue(json, TelemetryIngressEnvelope.class);
    }

    private long listSize(String key) {
        Long size = redisTemplate.opsForList().size(key);
        return size == null ? -1L : size;
    }

    private String failureMessage(RuntimeException exception) {
        if (exception == null) {
            return "unknown";
        }
        return exception.getClass().getSimpleName();
    }
}
