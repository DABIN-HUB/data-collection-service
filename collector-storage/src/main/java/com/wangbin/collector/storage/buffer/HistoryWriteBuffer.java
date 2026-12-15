package com.wangbin.collector.storage.buffer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.logging.RateLimitedLogReporter;
import com.wangbin.collector.storage.service.TimeSeriesService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.wangbin.collector.storage.buffer.HistoryRecoveryMetrics.Reason;
import com.wangbin.collector.storage.config.TdengineProperties;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * 历史数据写入缓冲器，拒绝时只在内存有界准入，后台独立转存和补写。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "telemetry.tdengine", name = "enabled", havingValue = "true")
public class HistoryWriteBuffer {

    /** 原子检查待写与处理中消息总量，批量请求必须全部准入或全部拒绝。 */
    private static final DefaultRedisScript<Long> BOUNDED_PENDING_PUSH = new DefaultRedisScript<>(
            "local capacity=tonumber(ARGV[1]); "
                    + "if redis.call('LLEN',KEYS[1])+redis.call('LLEN',KEYS[2])+#ARGV-1>capacity then return 0 end; "
                    + "for i=2,#ARGV do redis.call('LPUSH',KEYS[1],ARGV[i]) end; return #ARGV-1",
            Long.class);
    /** 隔离队列达到上限时不确认 processing，避免静默丢失原消息。 */
    private static final DefaultRedisScript<Long> BOUNDED_DEAD_LETTER_PUSH = new DefaultRedisScript<>(
            "if redis.call('LLEN',KEYS[1])>=tonumber(ARGV[1]) then return 0 end; "
                    + "redis.call('LPUSH',KEYS[1],ARGV[2]); return 1",
            Long.class);

    private final TimeSeriesService timeSeriesService;
    private final StringRedisTemplate redisTemplate;
    private final HistoryRetryCodec codec;
    private final HistoryDiskSpool spool;
    private final HistoryRecoveryMetrics evidence = new HistoryRecoveryMetrics();
    private final AtomicBoolean replaying = new AtomicBoolean();
    private final AtomicBoolean consumingLocal = new AtomicBoolean();
    private final Object admission = new Object();
    /** 只索引在队行的时间，受队列容量约束；迟到样本不能用队首代替最早事件。 */
    private final TreeMap<Long, Integer> pendingTimes = new TreeMap<>();
    /** 除总行数外额外约束内存 JSON 字符数，最坏按每字符两个字节计。 */
    private static final long MEMORY_CHARS = 32L * 1024 * 1024;
    private long queuedChars;
    private volatile boolean closing;
    private volatile RedisView redisView = RedisView.unknown();
    private volatile Double liveUtilization;
    private int nextSource;
    /** 仅由回放单消费者推进。跳过的行留在原列表；遇失败、扫完且待写为空时从头复核。 */
    private long processingOffset;
    /** Redis 每 5 秒采样，超过三轮未更新时不使用陈旧的健康结论。 */
    private static final long REDIS_STALE_MS = 15_000L;
    /** 限制单轮转存的行数和编码体积，避免对大值整批复制。 */
    private static final int TRANSFER_BYTES = 512 * 1024;
    /** 限制停机时尚未转存的数据量，不在停机线程进行网络补写。 */
    private static final long STOP_BUDGET_NANOS = 2_000_000_000L;
    private final HistoryBufferProperties properties;
    private final ObjectProvider<HistoryBatchWriter> historyBatchWriterProvider;
    private final BlockingQueue<Deferred> localQueue;
    private final RateLimitedLogReporter overloadLogReporter = new RateLimitedLogReporter(log);
    private static final int METRIC_SAMPLE_LIMIT = 10_000;
    private final LongAdder writeFailureRedisBuffered = new LongAdder();
    private final LongAdder rejectedRedisBuffered = new LongAdder();
    private final LongAdder writeFailureLocalBuffered = new LongAdder();
    private final LongAdder rejectedLocalBuffered = new LongAdder();
    private final LongAdder writeFailureDropped = new LongAdder();
    private final LongAdder rejectedDropped = new LongAdder();
    private final LongAdder writeFailureDisabled = new LongAdder();
    private final LongAdder rejectedDisabled = new LongAdder();
    private final LongAdder replayClaimedRows = new LongAdder();
    private final LongAdder replaySuccessfulRows = new LongAdder();
    private final LongAdder replayFailedRows = new LongAdder();
    private final LongAdder replayBatchCount = new LongAdder();
    private final LongAdder replayPausedForLivePressureCount = new LongAdder();
    private final AtomicInteger replayProcessingRows = new AtomicInteger();
    private final LongAdder batchFallbackRedisRows = new LongAdder();
    private final LongAdder batchFallbackRedisOps = new LongAdder();
    private final LongAdder batchFallbackLocalRows = new LongAdder();
    private final LongAdder batchFallbackDroppedRows = new LongAdder();
    private final List<Integer> replayBatchSizeSamples = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> replayBatchWriteLatencyNanos = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> batchFallbackLatencyNanos = Collections.synchronizedList(new ArrayList<>());
    private final long createdAtNanos = System.nanoTime();
    private volatile Supplier<LivePressureSnapshot> livePressureSupplier;

    /**
     * 创建历史写入缓冲器。
     */
    public HistoryWriteBuffer(TimeSeriesService timeSeriesService,
                              StringRedisTemplate redisTemplate,
                              ObjectMapper objectMapper,
                              HistoryBufferProperties properties) {
        this(timeSeriesService, redisTemplate, objectMapper, properties, null);
    }

    /**
     * 创建历史写入缓冲器，恢复路径通过 ObjectProvider 延迟读取实时写入压力，避免 Spring 构造期循环依赖。
     */
    public HistoryWriteBuffer(TimeSeriesService timeSeriesService,
                              StringRedisTemplate redisTemplate,
                              ObjectMapper objectMapper,
                              HistoryBufferProperties properties,
                              ObjectProvider<HistoryBatchWriter> historyBatchWriterProvider) {
        this(timeSeriesService, redisTemplate, objectMapper, properties, historyBatchWriterProvider, null, null);
    }

    /** Spring 装配始终从真实历史配置绑定目标；原有独立调用构造器只操作无目标的旧格式。 */
    @Autowired
    public HistoryWriteBuffer(TimeSeriesService timeSeriesService, StringRedisTemplate redisTemplate,
                              ObjectMapper objectMapper, HistoryBufferProperties properties,
                              ObjectProvider<HistoryBatchWriter> historyBatchWriterProvider,
                              TdengineProperties tdengine, Environment environment) {
        this.timeSeriesService = timeSeriesService;
        this.redisTemplate = redisTemplate;
        this.codec = new HistoryRetryCodec(objectMapper, tdengine, environment, properties.getTargetId());
        this.properties = properties;
        this.historyBatchWriterProvider = historyBatchWriterProvider;
        this.localQueue = new ArrayBlockingQueue<>(Math.max(1, properties.getLocalQueueCapacity()));
        this.spool = new HistoryDiskSpool(properties, codec, evidence);
    }

    /**
     * 正常写入路径，优先同步写 TDengine，失败后进入既有缓冲链路。
     */
    public void writeOrBuffer(HistoryWriteRequest request) {
        try {
            write(request);
        } catch (RuntimeException exception) {
            if (!properties.isEnabled()) {
                incrementDisabled(BufferReason.WRITE_FAILURE);
                evidence.row(Reason.DISABLED, request);
                log.error("TDengine 写入失败，且历史缓冲已关闭，数据未进入补偿链路，设备={}，点位={}",
                        request.getDeviceId(), pointId(request));
                throw exception;
            }
            if (!buffer(request, BufferReason.WRITE_FAILURE).buffered()) throw exception;
        }
    }

    /**
     * 正常批量写入路径，批量失败时逐条进入既有 Redis 或本地补偿。
     */
    public HistoryBatchWriteResult writeBatchOrBuffer(List<HistoryWriteRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return HistoryBatchWriteResult.empty();
        }
        int rows = countRows(requests);
        try {
            writeBatch(requests);
            return HistoryBatchWriteResult.directSuccess(rows);
        } catch (RuntimeException exception) {
            if (!properties.isEnabled()) {
                writeFailureDisabled.add(rows);
                evidence.rows(Reason.DISABLED, requests);
                log.error("TDengine 批量写入失败，且历史缓冲已关闭，整批数据未进入补偿链路，rows={}", rows);
                return HistoryBatchWriteResult.disabled(rows);
            }
            return bufferBatch(requests, BufferReason.WRITE_FAILURE);
        }
    }

    /**
     * 执行器过载时的延迟写入路径，不在调用线程同步访问 TDengine。
     */
    public HistoryBufferOutcome deferForRetry(HistoryWriteRequest request, RuntimeException cause) {
        if (!properties.isEnabled()) {
            incrementDisabled(BufferReason.REJECTION);
            evidence.row(Reason.DISABLED, request);
            log.error("历史阶段执行器过载，但历史缓冲已关闭，数据未进入补偿链路，设备={}，点位={}",
                    request != null ? request.getDeviceId() : null,
                    request != null ? pointId(request) : null);
            return HistoryBufferOutcome.DISABLED;
        }
        return buffer(request, BufferReason.REJECTION);
    }

    /**
     * 批量延迟写入路径，供历史批量刷新执行器拒绝或失败时快速进入既有可靠补偿。
     */
    public HistoryBatchWriteResult deferBatchForRetry(List<HistoryWriteRequest> requests, RuntimeException cause) {
        return bufferBatch(requests, BufferReason.REJECTION);
    }

    private record Deferred(String json, long timestamp, long queuedAt, BufferReason reason,
                            String deviceId, String pointId) { }

    private void recordDeferred(Reason reason, Deferred entry) {
        evidence.event(reason, entry.timestamp(), entry.deviceId(), entry.pointId());
    }

    private record RedisView(Long count, Long processing, Long isolated, Long oldestAt,
                             Long first, Long last, long sampledAt) {
        static RedisView unknown() { return new RedisView(null, null, null, null, null, null, 0); }
    }

    /** 拒绝时只冻结样本并有界准入；慢存储与采集线程、停机提交线程隔离。 */
    private HistoryBufferOutcome buffer(HistoryWriteRequest request, BufferReason reason) {
        if (request == null) {
            incrementDropped(reason);
            evidence.event(Reason.ENCODING, 0);
            return HistoryBufferOutcome.DROPPED;
        }
        HistoryBatchWriteResult result = admit(List.of(request), reason);
        if (result.redisBufferedRows() != 0) return HistoryBufferOutcome.REDIS_BUFFERED;
        if (result.localBufferedRows() != 0) return HistoryBufferOutcome.LOCAL_BUFFERED;
        return HistoryBufferOutcome.DROPPED;
    }

    private HistoryBatchWriteResult bufferBatch(List<HistoryWriteRequest> requests, BufferReason reason) {
        if (requests == null || requests.isEmpty()) return HistoryBatchWriteResult.empty();
        if (!properties.isEnabled()) {
            int rows = countRows(requests);
            incrementDisabled(reason, rows);
            evidence.rows(Reason.DISABLED, requests);
            return HistoryBatchWriteResult.disabled(rows);
        }
        long start = System.nanoTime();
        var result = admit(requests, reason);
        batchFallbackRedisRows.add(result.redisBufferedRows());
        batchFallbackLocalRows.add(result.localBufferedRows());
        batchFallbackDroppedRows.add(result.droppedRows());
        recordBatchFallbackLatency(System.nanoTime() - start);
        return result;
    }

    private HistoryBatchWriteResult admit(List<HistoryWriteRequest> requests, BufferReason reason) {
        int rows = countRows(requests);
        int local = 0, redis = 0;
        // 未托管调用者没有后台调度，保留同步 Redis 准入。Spring 构造器不走此分支。
        List<Deferred> immediate = codec.target() == null ? new ArrayList<>() : null;
        for (var row : requests) {
            if (row == null) continue;
            evidence.row(reason == BufferReason.REJECTION ? Reason.REJECTED : Reason.WRITE_FAILED, row);
            if (closing || (immediate == null && localQueue.remainingCapacity() == 0)) {
                evidence.row(closing ? Reason.CLOSED : Reason.QUEUE_FULL, row);
                continue;
            }
            try {
                var entry = new Deferred(codec.freeze(row), row.getEventTs(), System.currentTimeMillis(), reason,
                        row.getDeviceId(), HistoryRecoveryMetrics.pointId(row));
                if (immediate != null) immediate.add(entry);
                else if (offer(entry)) local++;
            } catch (RuntimeException failure) {
                evidence.row(Reason.ENCODING, row);
            }
        }
        if (immediate != null && !immediate.isEmpty()) {
            if (transferRedis(immediate)) redis = immediate.size();
            else for (var entry : immediate) if (offer(entry)) local++;
        }
        int dropped = rows - local - redis;
        incrementLocalBuffered(reason, local);
        incrementDropped(reason, dropped);
        if (dropped > 0) overloadLogReporter.warn("history-drop", "历史补偿未接收，涉及行数={}，请核对缺口证据", dropped);
        return new HistoryBatchWriteResult(false, rows, redis, local, dropped, 0);
    }

    private boolean offer(Deferred entry) {
        synchronized (admission) {
            if (!closing && queuedChars + entry.json().length() <= MEMORY_CHARS && localQueue.offer(entry)) {
                queuedChars += entry.json().length();
                pendingTimes.merge(entry.timestamp(), 1, Integer::sum);
                evidence.memory.record(1, 0, 0);
                return true;
            }
        }
        recordDeferred(closing ? Reason.CLOSED : Reason.QUEUE_FULL, entry);
        return false;
    }

    /** 持有队首直到转存或真实写入确认，禁止先 drain 后因生产者占满而遗失失败批次。 */
    private List<Deferred> prefix() {
        List<Deferred> entries = new ArrayList<>();
        int bytes = 0;
        int limit = batchSize();
        for (var entry : localQueue) {
            int encoded = entry.json().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (entries.size() >= limit || bytes + encoded > TRANSFER_BYTES) break;
            bytes += encoded;
            entries.add(entry);
        }
        return entries;
    }

    private void releasePrefix(int count, boolean confirmed) {
        synchronized (admission) {
            for (int i = 0; i < count; i++) {
                Deferred removed = localQueue.remove();
                queuedChars -= removed.json().length();
                pendingTimes.computeIfPresent(removed.timestamp(), (time, n) -> n == 1 ? null : n - 1);
            }
            evidence.memory.record(0, count, confirmed ? count : 0);
        }
    }

    /** 与历史回放分离，即使实时压力暂停补写，也继续在既有调度器上有界转存。 */
    @Scheduled(fixedDelay = 100)
    public void stagePending() {
        if (!properties.isEnabled() || closing || localQueue.isEmpty() || !consumingLocal.compareAndSet(false, true)) return;
        try {
            for (int i = 0; i < maxBatches() && !closing; i++) {
                if (!stagePrefix(true)) break;
            }
        } finally {
            consumingLocal.set(false);
        }
    }

    private boolean stagePrefix(boolean allowRedis) {
        List<Deferred> entries = prefix();
        if (entries.isEmpty()) return false;
        int count = spool.append(entries.stream().map(Deferred::json).toList());
        if (count == 0 && allowRedis && !closing && transferRedis(entries)) count = entries.size();
        if (count > 0) releasePrefix(count, false);
        return count > 0;
    }

    private boolean transferRedis(List<Deferred> entries) {
        try {
            if (!pushPending(entries.stream().map(Deferred::json).toList())) {
                for (var entry : entries) recordDeferred(Reason.REDIS_FULL, entry);
                return false;
            }
        } catch (RuntimeException failure) {
            redisView = RedisView.unknown();
            for (var entry : entries) recordDeferred(Reason.REDIS_ADMISSION, entry);
            overloadLogReporter.warn("history-redis-admission", "Redis 历史准入未确认，保留本地原样本");
            return false;
        }
        for (var entry : entries) incrementRedisBuffered(entry.reason());
        evidence.redis.record(entries.size(), 0, 0);
        batchFallbackRedisOps.increment();
        return true;
    }

    private int batchSize() { return Math.max(1, Math.min(properties.getReplayBatchSize(), 1000)); }
    private int maxBatches() { return Math.max(1, Math.min(properties.getReplayMaxBatchesPerCycle(), 32)); }

    /** 共用本轮批次预算，轮转起点，失败的载体本轮不再重试。 */
    @Scheduled(fixedDelayString = "${telemetry.tdengine.buffer.replay-interval-ms:500}")
    public void replay() {
        if (!properties.isEnabled() || closing || !replaying.compareAndSet(false, true)) return;
        try {
            int budget = replayBatchesAllowedByLivePressure();
            boolean[] idle = new boolean[3];
            int exhausted = 0;
            while (!closing && budget > 0 && exhausted < idle.length) {
                int source = nextSource;
                nextSource = (nextSource + 1) % idle.length;
                if (idle[source]) continue;
                int result = switch (source) {
                    case 0 -> replayRedisQueue();
                    case 1 -> replayDisk();
                    default -> replayLocalQueue();
                };
                if (result != 0) budget--;
                if (result <= 0) {
                    idle[source] = true;
                    exhausted++;
                }
            }
            // 严格档在本轮实际回执结算后保存非磁盘载体的证据，异常中断仍由脏窗口标记。
            if (properties.getTier() == HistoryBufferProperties.Tier.STRICT) spool.checkpointEvidence();
        } finally {
            replaying.set(false);
        }
    }

    private int replayDisk() {
        HistoryDiskSpool.Claim claim = spool.claim(batchSize());
        if (claim == null) return 0;
        List<HistoryWriteRequest> rows = claim.rows();
        if (!attempt(rows)) return -1;
        if (!spool.confirm(claim)) {
            evidence.rows(Reason.CHECKPOINT, rows);
            replayFailedRows.add(rows.size());
            return -1;
        }
        replaySuccessfulRows.add(rows.size());
        return rows.size();
    }

    private int replayLocalQueue() {
        if (localQueue.isEmpty() || !consumingLocal.compareAndSet(false, true)) return 0;
        try {
            var entries = prefix();
            if (entries.isEmpty()) return 0;
            List<HistoryWriteRequest> rows = new ArrayList<>(entries.size());
            for (Deferred entry : entries) {
                HistoryWriteRequest row = codec.decode(entry.json());
                if (!codec.matches(row)) {
                    recordDeferred(Reason.TARGET, entry);
                    return -1;
                }
                rows.add(row);
            }
            if (!attempt(rows)) return -1;
            releasePrefix(rows.size(), true);
            evidence.rows(Reason.MEMORY_REPLAY, rows);
            replaySuccessfulRows.add(rows.size());
            return rows.size();
        } catch (IOException | RuntimeException failure) {
            evidence.event(Reason.CORRUPT, 0);
            return -1;
        } finally {
            consumingLocal.set(false);
        }
    }

    private boolean attempt(List<HistoryWriteRequest> rows) {
        replayClaimedRows.add(rows.size());
        replayProcessingRows.addAndGet(rows.size());
        long started = System.nanoTime();
        try {
            if (closing) return false;
            writeBatch(rows);
            recordReplayBatch(rows.size(), System.nanoTime() - started);
            return true;
        } catch (RuntimeException failure) {
            replayFailedRows.add(rows.size());
            evidence.rows(Reason.UNCONFIRMED, rows);
            overloadLogReporter.warn("history-replay", "历史补写未确认，保留原任务，涉及行数={}", rows.size());
            return false;
        } finally {
            replayProcessingRows.addAndGet(-rows.size());
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (admission) {
            if (closing) return;
            closing = true;
        }
        boolean owner = consumingLocal.compareAndSet(false, true);
        try {
            long start = System.nanoTime();
            if (owner) {
                while (!localQueue.isEmpty() && System.nanoTime() - start < STOP_BUDGET_NANOS) {
                    if (!stagePrefix(false)) break;
                }
            }
            if (!localQueue.isEmpty()) {
                for (var entry : localQueue) recordDeferred(Reason.SHUTDOWN, entry);
                log.warn("停机仍有未持久确认的历史样本，行数={}，请核对缺口", localQueue.size());
            }
        } finally {
            spool.close(owner && localQueue.isEmpty() && !replaying.get());
            if (owner) consumingLocal.set(false);
        }
    }

    private int replayRedisQueue() {
        long skipped = processingOffset;
        processingOffset = 0;
        List<String> claimed;
        try {
            claimed = claimRedisBatch(skipped, batchSize());
        } catch (RuntimeException failure) {
            redisView = RedisView.unknown();
            evidence.event(Reason.REDIS_UNAVAILABLE, 0);
            return 0;
        }
        if (claimed.isEmpty()) return 0;
        List<HistoryWriteRequest> rows = new ArrayList<>();
        List<String> valid = new ArrayList<>();
        for (String json : claimed) {
            try {
                var row = codec.decode(json);
                if (codec.matches(row)) {
                    rows.add(row);
                    valid.add(json);
                } else {
                    // 不改动异目标和旧格式的原文，也不将其身份归入本目标的补写范围。
                    evidence.event(Reason.TARGET, row.getEventTs());
                    skipped++;
                }
            } catch (IOException | RuntimeException failure) {
                if (codec.foreignOrOversized(json)) {
                    evidence.event(Reason.TARGET, 0);
                    skipped++;
                    continue;
                }
                evidence.event(Reason.ISOLATED, 0);
                if (moveToDeadLetter(json)) evidence.redis.record(0, 1, 0);
                else skipped++;
            }
        }
        if (rows.isEmpty()) {
            processingOffset = skipped;
            return claimed.size();
        }
        if (!attempt(rows)) return -1;
        int confirmed = 0;
        try {
            for (String json : valid) {
                if (closing) break;
                Long removed = redisTemplate.opsForList().remove(properties.getProcessingKey(), 1L, json);
                if (!Long.valueOf(1).equals(removed)) break;
                evidence.row(Reason.REDIS_REPLAY, rows.get(confirmed++));
            }
        } catch (RuntimeException failure) {
            overloadLogReporter.warn("history-ack", "Redis 历史写库后确认异常，可能按原键重复补写");
        }
        replaySuccessfulRows.add(confirmed);
        evidence.redis.record(0, confirmed, confirmed);
        if (confirmed != rows.size()) {
            replayFailedRows.add(rows.size() - confirmed);
            evidence.rows(Reason.REDIS_ACK, rows.subList(confirmed, rows.size()));
            return -1;
        }
        processingOffset = skipped;
        return claimed.size();
    }

    private List<String> claimRedisBatch(long offset, int batchSize) {
        List<String> processing = redisTemplate.opsForList().range(
                properties.getProcessingKey(), offset, offset + batchSize - 1L);
        if (processing == null) throw new IllegalStateException("Redis 历史处理中列表读取未确认");
        if (!processing.isEmpty()) {
            return processing;
        }
        List<String> claimed = new ArrayList<>(batchSize);
        for (int index = 0; index < batchSize && !closing; index++) {
            String json = redisTemplate.opsForList().rightPopAndLeftPush(
                    properties.getPendingKey(), properties.getProcessingKey());
            if (json == null) {
                break;
            }
            claimed.add(json);
        }
        return claimed;
    }

    private boolean moveToDeadLetter(String json) {
        try {
            if (properties.getDeadLetterCapacity() > 0) {
                Long added = redisTemplate.execute(BOUNDED_DEAD_LETTER_PUSH,
                        List.of(properties.getDeadLetterKey()),
                        String.valueOf(properties.getDeadLetterCapacity()), json);
                if (!Long.valueOf(1L).equals(added)) {
                    overloadLogReporter.warn("history-dead-letter-full",
                            "历史隔离队列已满或状态未知，保留 processing 消息等待处理");
                    return false;
                }
            } else {
                Long size = redisTemplate.opsForList().leftPush(properties.getDeadLetterKey(), json);
                if (size == null || size <= 0) return false;
            }
            if (!Long.valueOf(1L).equals(redisTemplate.opsForList().remove(properties.getProcessingKey(), 1L, json))) return false;
            overloadLogReporter.warn("history-poison", "历史待写消息无法解析，已转入隔离队列");
            return true;
        } catch (RuntimeException redisException) {
            overloadLogReporter.warn("history-isolate", "历史隔离未确认，保留处理中消息");
            return false;
        }
    }

    /** 后台读取两条列表的边界，不扫描队列，不让诊断 HTTP 请求等待外部存储。 */
    @Scheduled(fixedDelay = 5000)
    public void sampleRecovery() {
        if (!properties.isEnabled() || closing) return;
        spool.checkpointEvidence();
        try {
            long pending = listSize(properties.getPendingKey());
            long processing = listSize(properties.getProcessingKey());
            long isolated = listSize(properties.getDeadLetterKey());
            Long oldest = null, first = null, last = null;
            for (String key : List.of(properties.getPendingKey(), properties.getProcessingKey())) {
                for (long index : new long[]{-1, 0}) {
                    String json = redisTemplate.opsForList().index(key, index);
                    if (json == null) continue;
                    try {
                        var row = codec.decode(json);
                        if (!codec.matches(row)) {
                            evidence.event(Reason.TARGET, row.getEventTs());
                            continue;
                        }
                        if (row.getQueuedAt() > 0 && (oldest == null || oldest > row.getQueuedAt())) oldest = row.getQueuedAt();
                        if (first == null || first > row.getEventTs()) first = row.getEventTs();
                        if (last == null || last < row.getEventTs()) last = row.getEventTs();
                    } catch (IOException | RuntimeException invalid) {
                        evidence.event(codec.foreignOrOversized(json) ? Reason.TARGET : Reason.ISOLATED, 0);
                    }
                }
            }
            redisView = new RedisView(pending + processing, processing, isolated, oldest, first, last, System.currentTimeMillis());
        } catch (RuntimeException failure) {
            redisView = RedisView.unknown();
            evidence.event(Reason.REDIS_UNAVAILABLE, 0);
        }
    }

    /** 只返回已采集的统计和时间范围，不向外投影设备样本、文件路径或原始异常。 */
    public HistoryRecoverySnapshot recoverySnapshot() {
        var redis = redisView;
        long now = System.currentTimeMillis();
        if (now < redis.sampledAt() || now - redis.sampledAt() > REDIS_STALE_MS) redis = RedisView.unknown();
        HistoryRecoverySnapshot.Queue memory;
        long characters;
        synchronized (admission) {
            Deferred head = localQueue.peek();
            memory = evidence.memory.sample((long) localQueue.size(), Math.max(1, properties.getLocalQueueCapacity()),
                    head == null ? null : head.queuedAt(), pendingTimes.isEmpty() ? null : pendingTimes.firstKey(),
                    pendingTimes.isEmpty() ? null : pendingTimes.lastKey());
            characters = queuedChars;
        }
        var remote = evidence.redis.sample(redis.count(), properties.getRedisQueueCapacity(), redis.oldestAt(),
                redis.first(), redis.last());
        synchronized (evidence) {
            return new HistoryRecoverySnapshot(properties.isEnabled(), properties.getTier(), now, memory, characters,
                    MEMORY_CHARS, remote, redis.processing(), redis.isolated(), properties.getDeadLetterCapacity(),
                    redis.sampledAt(), spool.snapshot(), replayPausedForLivePressureCount.sum(), liveUtilization,
                    evidence.snapshot());
        }
    }

    /**
     * 返回历史缓冲队列与过载补偿计数。
     */
    public HistoryBufferMetrics metrics() {
        try {
            return newMetrics(
                    listSize(properties.getPendingKey()),
                    listSize(properties.getProcessingKey()),
                    listSize(properties.getDeadLetterKey()));
        } catch (RuntimeException exception) {
            return newMetrics(-1L, -1L, -1L);
        }
    }

    /** 健康端点复用后台采样，不同步探测 Redis；兼容旧指标的负数未知约定。 */
    public HistoryBufferMetrics sampledMetrics(HistoryRecoverySnapshot snapshot) {
        Long count = snapshot.redis().pending();
        Long processing = snapshot.processing();
        Long isolated = snapshot.isolated();
        return newMetrics(count == null || processing == null ? -1L : count - processing,
                processing == null ? -1L : processing, isolated == null ? -1L : isolated);
    }

    private HistoryBufferMetrics newMetrics(long redisPending,
                                            long redisProcessing,
                                            long redisDeadLetter) {
        return new HistoryBufferMetrics(
                redisPending,
                redisProcessing,
                redisDeadLetter,
                localQueue.size(),
                properties.getLocalQueueCapacity(),
                writeFailureRedisBuffered.sum(),
                rejectedRedisBuffered.sum(),
                writeFailureLocalBuffered.sum(),
                rejectedLocalBuffered.sum(),
                writeFailureDropped.sum(),
                rejectedDropped.sum(),
                writeFailureDisabled.sum(),
                rejectedDisabled.sum(),
                replayClaimedRows.sum(),
                replaySuccessfulRows.sum(),
                replayFailedRows.sum(),
                replayBatchCount.sum(),
                replayAverageBatchSize(),
                percentileInt(replayBatchSizeSamples, 0.95D),
                maxInt(replayBatchSizeSamples),
                replayRowsPerSecond(),
                percentileMillis(replayBatchWriteLatencyNanos, 0.50D),
                percentileMillis(replayBatchWriteLatencyNanos, 0.95D),
                percentileMillis(replayBatchWriteLatencyNanos, 0.99D),
                replayPausedForLivePressureCount.sum(),
                replayProcessingRows.get(),
                batchFallbackRedisRows.sum(),
                batchFallbackRedisOps.sum(),
                batchFallbackLocalRows.sum(),
                batchFallbackDroppedRows.sum(),
                percentileMillis(batchFallbackLatencyNanos, 0.50D),
                percentileMillis(batchFallbackLatencyNanos, 0.95D),
                percentileMillis(batchFallbackLatencyNanos, 0.99D),
                livePressureSnapshot().queueUtilization());
    }

    private void write(HistoryWriteRequest request) {
        timeSeriesService.append(
                request.getDeviceId(),
                request.getProtocolType(),
                request.getPoint(),
                request.getProcessResult(),
                request.getEventTs());
    }

    private void writeBatch(List<HistoryWriteRequest> requests) {
        List<TimeSeriesService.AppendRequest> appendRequests = new ArrayList<>(requests.size());
        for (HistoryWriteRequest request : requests) {
            if (request == null) {
                continue;
            }
            appendRequests.add(new TimeSeriesService.AppendRequest(
                    request.getDeviceId(),
                    request.getProtocolType(),
                    request.getPoint(),
                    request.getProcessResult(),
                    request.getEventTs()));
        }
        timeSeriesService.appendBatch(appendRequests);
    }

    private int countRows(List<HistoryWriteRequest> requests) {
        int rows = 0;
        for (HistoryWriteRequest request : requests) {
            if (request != null) {
                rows++;
            }
        }
        return rows;
    }

    private boolean pushPending(List<String> payloads) {
        if (payloads.isEmpty()) {
            return true;
        }
        if (properties.getRedisQueueCapacity() <= 0) {
            Long size = payloads.size() == 1
                    ? redisTemplate.opsForList().leftPush(properties.getPendingKey(), payloads.get(0))
                    : redisTemplate.opsForList().leftPushAll(properties.getPendingKey(), payloads);
            if (size == null || size < payloads.size()) throw new IllegalStateException("Redis 历史待写队列准入结果未知");
            return true;
        }
        String[] arguments = new String[payloads.size() + 1];
        arguments[0] = String.valueOf(properties.getRedisQueueCapacity());
        for (int index = 0; index < payloads.size(); index++) {
            arguments[index + 1] = payloads.get(index);
        }
        Long pushed = redisTemplate.execute(BOUNDED_PENDING_PUSH,
                List.of(properties.getPendingKey(), properties.getProcessingKey()),
                (Object[]) arguments);
        if (pushed == null || pushed != 0 && pushed != payloads.size()) {
            throw new IllegalStateException("Redis 历史待写队列准入结果未知");
        }
        return pushed == payloads.size();
    }

    private String pointId(HistoryWriteRequest request) {
        return request.getPoint() == null ? null : request.getPoint().getPointId();
    }

    private long listSize(String key) {
        Long size = redisTemplate.opsForList().size(key);
        if (size == null) throw new IllegalStateException("Redis 队列长度未知");
        return size;
    }

    private void incrementRedisBuffered(BufferReason reason) {
        if (reason == BufferReason.REJECTION) {
            rejectedRedisBuffered.increment();
        } else {
            writeFailureRedisBuffered.increment();
        }
    }

    private void incrementLocalBuffered(BufferReason reason, int rows) {
        if (rows <= 0) {
            return;
        }
        if (reason == BufferReason.REJECTION) {
            rejectedLocalBuffered.add(rows);
        } else {
            writeFailureLocalBuffered.add(rows);
        }
    }

    private void incrementDropped(BufferReason reason) {
        if (reason == BufferReason.REJECTION) {
            rejectedDropped.increment();
        } else {
            writeFailureDropped.increment();
        }
    }

    private void incrementDropped(BufferReason reason, int rows) {
        if (rows <= 0) {
            return;
        }
        if (reason == BufferReason.REJECTION) {
            rejectedDropped.add(rows);
        } else {
            writeFailureDropped.add(rows);
        }
    }

    private void incrementDisabled(BufferReason reason) {
        if (reason == BufferReason.REJECTION) {
            rejectedDisabled.increment();
        } else {
            writeFailureDisabled.increment();
        }
    }

    private void incrementDisabled(BufferReason reason, int rows) {
        if (rows <= 0) {
            return;
        }
        if (reason == BufferReason.REJECTION) {
            rejectedDisabled.add(rows);
        } else {
            writeFailureDisabled.add(rows);
        }
    }

    private int replayBatchesAllowedByLivePressure() {
        LivePressureSnapshot pressure = livePressureSnapshot();
        liveUtilization = pressure.queueUtilization();
        int maxBatches = maxBatches();
        int limitedBatches = Math.max(1, properties.getReplayLimitedBatchesPerCycle());
        double utilizationPercent = pressure.queueUtilization() * 100D;
        if (utilizationPercent >= Math.max(0, properties.getReplayLiveQueuePauseThresholdPercent())) {
            replayPausedForLivePressureCount.increment();
            return 0;
        }
        if (utilizationPercent >= Math.max(0, properties.getReplayLiveQueueLimitedThresholdPercent())) {
            return Math.min(maxBatches, limitedBatches);
        }
        return maxBatches;
    }

    private LivePressureSnapshot livePressureSnapshot() {
        Supplier<LivePressureSnapshot> supplier = livePressureSupplier;
        if (supplier != null) {
            return supplier.get();
        }
        if (historyBatchWriterProvider == null) {
            return LivePressureSnapshot.none();
        }
        HistoryBatchWriter writer = historyBatchWriterProvider.getIfAvailable();
        if (writer == null) {
            return LivePressureSnapshot.none();
        }
        HistoryBatchMetrics metrics = writer.metrics();
        int capacity = Math.max(1, writer.flushExecutorQueueCapacity());
        return new LivePressureSnapshot(
                Math.max(0D, (double) metrics.flushExecutorQueueCurrent() / capacity));
    }

    private void recordReplayBatch(int size, long nanos) {
        replayBatchCount.increment();
        recordIntSample(replayBatchSizeSamples, size);
        recordLongSample(replayBatchWriteLatencyNanos, nanos);
    }

    private void recordBatchFallbackLatency(long nanos) {
        recordLongSample(batchFallbackLatencyNanos, nanos);
    }

    private void recordIntSample(List<Integer> samples, int value) {
        synchronized (samples) {
            if (samples.size() < METRIC_SAMPLE_LIMIT) {
                samples.add(value);
            }
        }
    }

    private void recordLongSample(List<Long> samples, long value) {
        synchronized (samples) {
            if (samples.size() < METRIC_SAMPLE_LIMIT) {
                samples.add(value);
            }
        }
    }

    private double replayAverageBatchSize() {
        long batches = replayBatchCount.sum();
        return batches <= 0L ? 0D : (double) replaySuccessfulRows.sum() / batches;
    }

    private double replayRowsPerSecond() {
        long rows = replaySuccessfulRows.sum();
        long elapsedNanos = Math.max(1L, System.nanoTime() - createdAtNanos);
        return rows * 1_000_000_000D / elapsedNanos;
    }

    private int percentileInt(List<Integer> values, double percentile) {
        List<Integer> sorted = snapshot(values);
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * percentile) - 1);
        return sorted.get(Math.max(0, index));
    }

    private int maxInt(List<Integer> values) {
        List<Integer> sorted = snapshot(values);
        return sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1);
    }

    private double percentileMillis(List<Long> values, double percentile) {
        List<Long> sorted = snapshot(values);
        if (sorted.isEmpty()) {
            return 0D;
        }
        int index = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * percentile) - 1);
        return sorted.get(Math.max(0, index)) / 1_000_000.0D;
    }

    private <T extends Comparable<? super T>> List<T> snapshot(List<T> values) {
        synchronized (values) {
            return values.stream().sorted().toList();
        }
    }

    void livePressureSupplierForTest(Supplier<LivePressureSnapshot> livePressureSupplier) {
        this.livePressureSupplier = livePressureSupplier;
    }

    record LivePressureSnapshot(double queueUtilization) {
        private static LivePressureSnapshot none() {
            return new LivePressureSnapshot(0D);
        }
    }

    private enum BufferReason { WRITE_FAILURE, REJECTION }
}
