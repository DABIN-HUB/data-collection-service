package com.wangbin.collector.core.alarm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Redis告警状态仓库。写入先进入本地合并队列，避免阻塞数据处理线程。
 */
@Slf4j
@Primary
@Repository
public class RedisAlarmStateRepository implements AlarmStateRepository {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AlarmStateProperties properties;
    private final ConcurrentLinkedQueue<String> dirty = new ConcurrentLinkedQueue<>();
    private final ConcurrentMap<String, AlarmStateSnapshot> pendingSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> pendingAlarmKeys = new ConcurrentHashMap<>();

    /**
     * 创建当前组件实例。
     */
    public RedisAlarmStateRepository(StringRedisTemplate redisTemplate,
                                     ObjectMapper objectMapper,
                                     AlarmStateProperties properties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    /**
     * 查询并返回业务数据。
     */
    @Override
    public Optional<AlarmStateSnapshot> find(String stateKey) {
        AlarmStateSnapshot pending = pendingSnapshots.get(stateKey);
        if (pending != null) {
            return Optional.of(pending);
        }
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(redisKey(stateKey));
            return json == null ? Optional.empty() : Optional.of(deserialize(json));
        } catch (RuntimeException exception) {
            throw new IllegalStateException("无法核实已有告警状态，拒绝覆盖", exception);
        }
    }

    /** 待写队列优先；持久化索引仅定位规则键，必须校验当前事件标识。 */
    @Override
    public Optional<AlarmStateSnapshot> findByAlarmId(String alarmId) {
        if (alarmId == null) {
            return Optional.empty();
        }
        String pendingKey = pendingAlarmKeys.get(alarmId);
        if (pendingKey != null) {
            Optional<AlarmStateSnapshot> pending = find(pendingKey)
                    .filter(snapshot -> alarmId.equals(snapshot.getAlarmId()));
            if (pending.isPresent()) {
                return pending;
            }
        }
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        try {
            String stateKey = redisTemplate.opsForValue().get(alarmIndexKey(alarmId));
            return stateKey == null ? Optional.empty()
                    : find(stateKey).filter(snapshot -> alarmId.equals(snapshot.getAlarmId()));
        } catch (RuntimeException exception) {
            throw new IllegalStateException("无法核实告警索引", exception);
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    @Override
    public void save(AlarmStateSnapshot snapshot) {
        if (snapshot == null || snapshot.getStateKey() == null) {
            return;
        }
        pendingSnapshots.compute(snapshot.getStateKey(), (key, previous) -> {
            if (previous == null && properties.isEnabled()) dirty.offer(key);
            index(snapshot, previous);
            return snapshot;
        });
    }

    private void index(AlarmStateSnapshot snapshot, AlarmStateSnapshot previous) {
        if (previous != null && previous.getAlarmId() != null
                && !previous.getAlarmId().equals(snapshot.getAlarmId())) {
            pendingAlarmKeys.remove(previous.getAlarmId(), snapshot.getStateKey());
        }
        if (snapshot.getAlarmId() != null) {
            pendingAlarmKeys.put(snapshot.getAlarmId(), snapshot.getStateKey());
        }
    }

    /**
     * 合并同一规则的高频状态更新，仅持久化每批次中的最新快照。
     */
    @Scheduled(fixedDelayString = "${collector.alarm.state.retry-interval-ms:5000}")
    public void flushPendingSnapshots() {
        flushPendingSnapshots(0L);
    }

    /** 关停预算在批内逐条检查；已经开始的网络操作仍受客户端超时约束。 */
    private synchronized void flushPendingSnapshots(long deadlineNanos) {
        if (!properties.isEnabled()) return;
        // 热键只保留一个队列位置，写入期间发生的更新排到队尾，避免持续挤占冷键。
        int batch = Math.min(pendingSnapshots.size(), Math.max(1, properties.getRetryBatchSize()));
        Duration ttl = Duration.ofSeconds(Math.max(1L, properties.getTtlSeconds()));
        for (int index = 0; index < batch; index++) {
            if (deadlineNanos != 0L && System.nanoTime() - deadlineNanos >= 0L) break;
            String key = dirty.poll();
            if (key == null) break;
            AlarmStateSnapshot snapshot = pendingSnapshots.computeIfPresent(key, (ignored, value) -> value);
            if (snapshot == null) continue;
            try {
                redisTemplate.opsForValue().set(redisKey(key), serialize(snapshot), ttl);
                if (snapshot.getAlarmId() != null) {
                    redisTemplate.opsForValue().set(alarmIndexKey(snapshot.getAlarmId()), key, ttl);
                }
                pendingSnapshots.computeIfPresent(key, (ignored, current) -> {
                    if (current != snapshot) {
                        dirty.offer(key);
                        return current;
                    }
                    if (current.getAlarmId() != null) pendingAlarmKeys.remove(current.getAlarmId(), key);
                    return null;
                });
            } catch (RuntimeException failure) {
                dirty.offer(key);
                log.warn("告警状态写入失败，保留待写快照：设备={}，点位={}，类型={}",
                        snapshot.getDeviceId(), snapshot.getPointId(), failure.getClass().getSimpleName());
                return;
            }
        }
    }

    /** 关停只在预算内尽量排空；失败或超时保留明确缺口，不能承诺崩溃零损失。 */
    @jakarta.annotation.PreDestroy
    public void drainOnShutdown() {
        if (!properties.isEnabled()) return;
        long started = System.nanoTime();
        while (!pendingSnapshots.isEmpty() && System.nanoTime() - started < Duration.ofSeconds(5).toNanos()) {
            int count = pendingSnapshots.size();
            flushPendingSnapshots(started + Duration.ofSeconds(5).toNanos());
            if (pendingSnapshots.size() >= count) break;
        }
        if (!pendingSnapshots.isEmpty()) log.warn("关停时仍有 {} 条告警状态未持久化", pendingSnapshots.size());
    }

    @Override
    public Optional<WriteRisk> writeRisk(String alarmId) {
        if (!properties.isEnabled()) return Optional.of(WriteRisk.MEMORY_ONLY);
        if (alarmId == null || alarmId.isBlank()) return Optional.of(WriteRisk.UNKNOWN);
        return pendingAlarmKeys.containsKey(alarmId) ? Optional.of(WriteRisk.PENDING) : Optional.empty();
    }

    public int getPendingWriteCount() {
        return properties.isEnabled() ? pendingSnapshots.size() : 0;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String redisKey(String stateKey) {
        String prefix = properties.getKeyPrefix();
        return prefix.endsWith(":") ? prefix + stateKey : prefix + ":" + stateKey;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String alarmIndexKey(String alarmId) {
        return redisKey("id:" + alarmId);
    }

    private String serialize(AlarmStateSnapshot snapshot) {
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("序列化告警状态失败", exception);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private AlarmStateSnapshot deserialize(String json) {
        try {
            return objectMapper.readValue(json, AlarmStateSnapshot.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("反序列化告警状态失败", exception);
        }
    }
}
