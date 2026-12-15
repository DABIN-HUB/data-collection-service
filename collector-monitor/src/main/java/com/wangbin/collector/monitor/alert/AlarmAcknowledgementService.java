package com.wangbin.collector.monitor.alert;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.core.alarm.AlarmStateProperties;
import com.wangbin.collector.core.alarm.AlarmStateTracker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 告警确认服务。
 *
 * <p>明确关闭持久化时只在进程内保留；启用后读取或写入失败不得伪造首次确认。</p>
 */
@Slf4j
@Service
public class AlarmAcknowledgementService {

    private static final int MAX_RECORD_COUNT = 10_000;
    private static final int MAX_ALARM_ID_LENGTH = 256;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AlarmStateProperties properties;
    private final AlarmStateTracker alarmStateTracker;
    private final Map<String, AlarmAcknowledgement> records = new LinkedHashMap<>();

    /**
     * 创建当前组件实例。
     */
    public AlarmAcknowledgementService(StringRedisTemplate redisTemplate,
                                       ObjectMapper objectMapper,
                                       AlarmStateProperties properties,
                                       AlarmStateTracker alarmStateTracker) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.alarmStateTracker = alarmStateTracker;
    }

    /**
     * 幂等确认告警。
     */
    public synchronized AlarmAcknowledgement acknowledge(String alarmId,
                                                          String operator,
                                                          AlarmAcknowledgementRequest request) {
        String normalizedAlarmId = validateAlarmId(alarmId);
        AlarmAcknowledgement existing = findExisting(normalizedAlarmId);
        if (existing == null) {
            // 独立确认键过期或内存记录淘汰后，不得覆盖仍有快照凭据的首次确认。
            existing = alarmStateTracker.acknowledged(normalizedAlarmId)
                    .map(state -> new AlarmAcknowledgement(normalizedAlarmId, state.getAckedBy(), state.getAckedAt(),
                            state.getAckNote(), state.getAckIdempotencyKey())).orElse(null);
        }
        if (existing != null) {
            updateRuntimeState(existing);
            return existing;
        }

        AlarmAcknowledgement acknowledgement = new AlarmAcknowledgement(
                normalizedAlarmId,
                StringUtils.hasText(operator) ? operator.trim() : "未知操作人",
                System.currentTimeMillis(),
                request.note() == null ? "" : request.note().trim(),
                request.idempotencyKey().trim());
        AlarmAcknowledgement persisted = persistIfAbsent(acknowledgement);
        AlarmAcknowledgement result = persisted == null ? acknowledgement : persisted;
        records.put(normalizedAlarmId, result);
        removeOldestIfNecessary();
        updateRuntimeState(result);
        return result;
    }

    /** 审计落盘优先；运行态缺失时仍返回幂等确认记录。 */
    private void updateRuntimeState(AlarmAcknowledgement acknowledgement) {
        try {
            alarmStateTracker.acknowledgeByAlarmId(acknowledgement.alarmId(),
                    acknowledgement.operator(), acknowledgement.acknowledgedAt(),
                    acknowledgement.note(), acknowledgement.idempotencyKey());
        } catch (RuntimeException exception) {
            log.warn("告警确认记录已保存，更新运行态失败: alarmId={}", acknowledgement.alarmId(), exception);
        }
    }

    /**
     * 批量读取确认状态。
     */
    public synchronized Map<String, AlarmAcknowledgement> findAll(List<String> alarmIds) {
        Map<String, AlarmAcknowledgement> result = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String alarmId : alarmIds) {
            if (!StringUtils.hasText(alarmId)) {
                continue;
            }
            String normalizedAlarmId = alarmId.trim();
            AlarmAcknowledgement acknowledgement = records.get(normalizedAlarmId);
            if (acknowledgement != null) {
                result.put(normalizedAlarmId, acknowledgement);
            } else if (properties.isEnabled() && !missing.contains(normalizedAlarmId)) {
                missing.add(normalizedAlarmId);
            }
        }
        if (!missing.isEmpty()) {
            try {
                List<String> keys = missing.stream().map(this::redisKey).toList();
                List<String> payloads = redisTemplate.opsForValue().multiGet(keys);
                if (payloads == null || payloads.size() != missing.size()) {
                    throw new IllegalStateException("确认记录读取不完整");
                } else {
                    for (int index = 0; index < Math.min(missing.size(), payloads.size()); index++) {
                        String payload = payloads.get(index);
                        if (!StringUtils.hasText(payload)) continue;
                        AlarmAcknowledgement acknowledgement = objectMapper.readValue(payload, AlarmAcknowledgement.class);
                        if (!missing.get(index).equals(acknowledgement.alarmId())) {
                            throw new IllegalStateException("确认记录身份不匹配");
                        }
                        records.put(missing.get(index), acknowledgement);
                        result.put(missing.get(index), acknowledgement);
                    }
                    removeOldestIfNecessary();
                }
            } catch (RuntimeException | JsonProcessingException exception) {
                throw new IllegalStateException("无法核实确认记录", exception);
            }
        }
        return Map.copyOf(result);
    }

    /**
     * 查询并返回业务数据。
     */
    private AlarmAcknowledgement findExisting(String alarmId) {
        AlarmAcknowledgement cached = records.get(alarmId);
        if (cached != null || !properties.isEnabled()) {
            return cached;
        }
        try {
            String payload = redisTemplate.opsForValue().get(redisKey(alarmId));
            if (!StringUtils.hasText(payload)) {
                return null;
            }
            AlarmAcknowledgement acknowledgement = objectMapper.readValue(payload, AlarmAcknowledgement.class);
            if (!alarmId.equals(acknowledgement.alarmId())) throw new IllegalStateException("确认身份不匹配");
            records.put(alarmId, acknowledgement);
            removeOldestIfNecessary();
            return acknowledgement;
        } catch (RuntimeException | JsonProcessingException exception) {
            throw new IllegalStateException("无法核实原确认记录", exception);
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    private AlarmAcknowledgement persistIfAbsent(AlarmAcknowledgement acknowledgement) {
        if (!properties.isEnabled()) {
            return null;
        }
        String key = redisKey(acknowledgement.alarmId());
        try {
            String payload = objectMapper.writeValueAsString(acknowledgement);
            Duration ttl = Duration.ofSeconds(Math.max(1L, properties.getTtlSeconds()));
            Boolean inserted = redisTemplate.opsForValue().setIfAbsent(key, payload, ttl);
            if (Boolean.TRUE.equals(inserted)) {
                return null;
            }
            String existingPayload = redisTemplate.opsForValue().get(key);
            if (!StringUtils.hasText(existingPayload)) throw new IllegalStateException("确认结果待核对");
            AlarmAcknowledgement existing = objectMapper.readValue(existingPayload, AlarmAcknowledgement.class);
            if (!acknowledgement.alarmId().equals(existing.alarmId())) throw new IllegalStateException("确认身份不匹配");
            return existing;
        } catch (RuntimeException | JsonProcessingException exception) {
            throw new IllegalStateException("确认结果待核对，请回读确认记录", exception);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private String redisKey(String alarmId) {
        String prefix = properties.getAcknowledgementKeyPrefix();
        if (!StringUtils.hasText(prefix)) {
            throw new IllegalStateException("告警确认 Redis 键前缀不能为空");
        }
        return prefix.endsWith(":") ? prefix + alarmId : prefix + ":" + alarmId;
    }

    /**
     * 校验业务条件和参数边界。
     */
    private String validateAlarmId(String alarmId) {
        if (!StringUtils.hasText(alarmId)) {
            throw new IllegalArgumentException("告警标识不能为空");
        }
        String normalized = alarmId.trim();
        if (normalized.length() > MAX_ALARM_ID_LENGTH) {
            throw new IllegalArgumentException("告警标识不能超过 256 个字符");
        }
        return normalized;
    }

    /**
     * 清理或删除业务数据。
     */
    private void removeOldestIfNecessary() {
        while (records.size() > MAX_RECORD_COUNT) {
            String oldestKey = records.keySet().iterator().next();
            records.remove(oldestKey);
        }
    }
}