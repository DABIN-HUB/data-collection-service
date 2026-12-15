package com.wangbin.collector.core.alarm;

import com.wangbin.collector.common.domain.entity.AlarmRule;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;

/** 每个本地设备、稳定点位和规则串行推进；确认时间永不作为采样水位。 */
@Component
public class AlarmStateTracker {
    /** 保护运行态与待写队列；达到上限不驱逐未恢复的告警。 */
    private static final int MAX_RULES = 200_000;
    private final Semaphore capacity = new Semaphore(MAX_RULES);
    private final ConcurrentMap<String, Slot> states = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Slot> events = new ConcurrentHashMap<>();
    private final AlarmStateRepository stateRepository;
    private final String runtimeId = UUID.randomUUID().toString();

    public AlarmStateTracker(AlarmStateRepository stateRepository) {
        this.stateRepository = stateRepository;
    }

    /** 实例分区不能使用设备名、当前修订或连接键。无实例仅供旧调用方使用。 */
    public record Scope(String instanceKey, long generation, long configVersion) {
        /** 未取到持久实例时只在原进程和原代次内去重，不跨重启恢复。 */
        public static Scope capture(CollectionTaskGuard guard, String deviceId, long generation, long version) {
            var source = guard.runningSource(deviceId, generation, version);
            if (source != null && deviceId.equals(source.deviceId()) && source.revision() > 0
                    && StringUtils.hasText(source.incarnation()) && !source.incarnation().startsWith("revision:")) {
                return new Scope("local:" + source.incarnation(), generation, version);
            }
            return new Scope("run:" + guard.runtimeId() + ":" + generation + ":" + version, generation, version);
        }

        public String signature(AlarmRulePolicy policy) {
            if (policy == null) return null;
            return instanceKey == null ? policy.toString() : UUID.nameUUIDFromBytes(
                    (part(instanceKey) + "|" + policy).getBytes(StandardCharsets.UTF_8)).toString();
        }
    }

    /** 在设备提交门外完成首次读取，不在锁内访问远端。 */
    public void prepareState(String deviceId, String pointId, AlarmRule rule) {
        prepareState(deviceId, pointId, rule, new Scope(null, 0, 0));
    }

    public void prepareState(String deviceId, String pointId, AlarmRule rule, Scope scope) {
        if (rule != null) slot(stateKey(deviceId, pointId, rule, scope));
    }

    public AlarmTransition evaluate(String deviceId, String pointId, AlarmRule rule, double value, long timestamp) {
        return evaluate(deviceId, pointId, rule, value, timestamp, true, 0L);
    }

    /** 同时间戳重传和迟到样本不推进状态；坏值打断连续计数但保留原事件。 */
    public AlarmTransition evaluate(String deviceId, String pointId, AlarmRule rule, double value,
                                    long timestamp, boolean usable, long generation) {
        return evaluate(deviceId, pointId, rule, value, timestamp, usable, new Scope(null, generation, 0));
    }

    /** 预读、状态转换、事件标识和历史分区使用同一实例；不从无归属的旧键迁移状态。 */
    public AlarmTransition evaluate(String deviceId, String pointId, AlarmRule rule, double value,
                                    long timestamp, boolean usable, Scope scope) {
        if (rule == null || Boolean.FALSE.equals(rule.getEnabled())) return AlarmTransition.none(AlarmLifecycleState.NORMAL);
        Slot slot = slot(stateKey(deviceId, pointId, rule, scope));
        synchronized (slot) {
            AlarmStateSnapshot old = slot.current;
            if (old.getDeviceId() != null && (!Objects.equals(scope.instanceKey(), old.getInstanceKey())
                    || !Objects.equals(deviceId, old.getDeviceId()) || !Objects.equals(pointId, old.getPointId())
                    || !Objects.equals(rule.getRuleId(), old.getRuleId()))) {
                throw new IllegalStateException("告警实例归属不匹配");
            }
            if (timestamp <= old.getLastSampleAt() || timestamp <= 0) {
                return AlarmTransition.none(old.getLifecycleState());
            }
            AlarmRulePolicy policy = AlarmRulePolicy.resolve(rule);
            boolean known = usable && Double.isFinite(value) && policy != null;
            String signature = scope.signature(policy);
            AlarmStateSnapshot next = old.toBuilder().deviceId(deviceId).pointId(pointId)
                    .ruleId(rule.getRuleId()).ruleName(rule.getRuleName()).level(rule.getLevel())
                    .lastSampleAt(timestamp).updatedAt(timestamp).generation(scope.generation()).runtimeId(runtimeId)
                    .instanceKey(scope.instanceKey()).configVersion(scope.configVersion())
                    .maxGapMillis(policy == null ? 0 : policy.maxGapMillis()).ruleSignature(signature)
                    .qualityKnown(known).build();
            if (!known || !old.isQualityKnown() || !runtimeId.equals(old.getRuntimeId())
                    || scope.generation() != old.getGeneration() || !Objects.equals(signature, old.getRuleSignature())
                    || timestamp - old.getLastSampleAt() > next.getMaxGapMillis()) {
                interrupt(next);
            }
            AlarmTransition result = known ? advance(next, rule, policy, value, timestamp)
                    : AlarmTransition.none(next.getLifecycleState());
            publish(slot, next);
            return result;
        }
    }

    private AlarmTransition advance(AlarmStateSnapshot state, AlarmRule rule, AlarmRulePolicy policy,
                                    double value, long at) {
        boolean matched = rule.checkAlarm(value);
        if (active(state)) {
            if (matched) state.setLastOccurredAt(at);
            if (!policy.recovered(value, matched)) {
                interrupt(state);
            } else {
                if (state.getRecoverySince() == 0) state.setRecoverySince(at);
                state.setConsecutive(Math.min(policy.recoveryCount(), state.getConsecutive() + 1));
                if (at - state.getRecoverySince() >= policy.recoveryMillis()
                        && state.getConsecutive() >= policy.recoveryCount()) {
                    interrupt(state);
                    state.setLifecycleState(AlarmLifecycleState.RECOVERED);
                    state.setRecoveredAt(at);
                    return AlarmTransition.recovered(state.getAlarmId(), state.getActiveSince(), at, state.getLastOccurredAt());
                }
            }
        } else if (!matched) {
            interrupt(state);
        } else {
            if (state.getPendingSince() == 0) state.setPendingSince(at);
            state.setConsecutive(Math.min(policy.triggerCount(), state.getConsecutive() + 1));
            // 新事件尚未成立时仍保留上次恢复的标识和确认记录。
            if (state.getRecoveredAt() == 0) state.setLifecycleState(AlarmLifecycleState.PENDING);
            if (at - state.getPendingSince() >= policy.triggerMillis() && state.getConsecutive() >= policy.triggerCount()) {
                long start = state.getPendingSince();
                interrupt(state);
                state.setLifecycleState(AlarmLifecycleState.ACTIVE);
                state.setActiveSince(start);
                state.setLastOccurredAt(at);
                state.setRecoveredAt(0);
                state.setAckedAt(0);
                state.setAckedBy(null);
                state.setAckNote(null);
                state.setAckIdempotencyKey(null);
                state.setAlarmId(UUID.nameUUIDFromBytes((state.getStateKey() + "|" + start)
                        .getBytes(StandardCharsets.UTF_8)).toString());
                return AlarmTransition.activated(state.getAlarmId(), start, at);
            }
        }
        return AlarmTransition.none(state.getLifecycleState());
    }

    private void interrupt(AlarmStateSnapshot state) {
        state.setConsecutive(0);
        state.setPendingSince(0);
        state.setRecoverySince(0);
        if (state.getLifecycleState() == AlarmLifecycleState.PENDING) state.setLifecycleState(AlarmLifecycleState.NORMAL);
    }

    public boolean acknowledge(String deviceId, String pointId, AlarmRule rule) {
        Slot slot = slot(stateKey(deviceId, pointId, rule));
        synchronized (slot) {
            if (slot.current.getLifecycleState() != AlarmLifecycleState.ACTIVE) return false;
            publish(slot, slot.current.toBuilder().lifecycleState(AlarmLifecycleState.ACKED).build());
            return true;
        }
    }

    /** 仅确认指定事件，不清除恢复候选，不覆盖首次确认。 */
    public boolean acknowledgeByAlarmId(String alarmId, String operator, long ackedAt,
                                        String note, String idempotencyKey) {
        if (!StringUtils.hasText(alarmId)) return false;
        Slot slot = events.get(alarmId);
        if (slot == null) {
            AlarmStateSnapshot stored = stateRepository.findByAlarmId(alarmId).orElse(null);
            if (stored == null) return false;
            slot = slot(stored.getStateKey());
        }
        synchronized (slot) {
            AlarmStateSnapshot current = slot.current;
            if (!alarmId.equals(current.getAlarmId()) || (!active(current) && current.getRecoveredAt() <= 0)) return false;
            if (current.getAckedAt() > 0) return true;
            publish(slot, current.toBuilder().ackedBy(operator).ackedAt(ackedAt).ackNote(note)
                    .ackIdempotencyKey(idempotencyKey).updatedAt(Math.max(current.getUpdatedAt(), ackedAt))
                    .lifecycleState(active(current) ? AlarmLifecycleState.ACKED : AlarmLifecycleState.RECOVERED).build());
            return true;
        }
    }

    /** 独立确认记录可能比持续更新的状态先到期；只读原事件确认，不恢复运行身份。 */
    public Optional<AlarmStateSnapshot> acknowledged(String alarmId) {
        if (!StringUtils.hasText(alarmId)) return Optional.empty();
        Slot slot = events.get(alarmId);
        AlarmStateSnapshot value = slot == null ? stateRepository.findByAlarmId(alarmId).orElse(null) : slot.current;
        return value != null && alarmId.equals(value.getAlarmId()) && value.getAckedAt() > 0
                ? Optional.of(value.toBuilder().build()) : Optional.empty();
    }

    /** 仅返回本次进程确实观察到的当前事件，避免重启后把旧样本当作在线事实。 */
    public Optional<AlarmStateSnapshot> current(String alarmId) {
        Slot slot = alarmId == null ? null : events.get(alarmId);
        AlarmStateSnapshot value = slot == null ? null : slot.current;
        return value != null && alarmId.equals(value.getAlarmId()) && runtimeId.equals(value.getRuntimeId())
                ? Optional.of(value.toBuilder().build()) : Optional.empty();
    }

    private static boolean active(AlarmStateSnapshot state) {
        return state.getLifecycleState() == AlarmLifecycleState.ACTIVE || state.getLifecycleState() == AlarmLifecycleState.ACKED;
    }

    private Slot slot(String key) {
        return states.computeIfAbsent(key, k -> {
            if (!capacity.tryAcquire()) throw new IllegalStateException("告警状态容量已满");
            try {
                AlarmStateSnapshot state = stateRepository.find(k).map(value -> value.toBuilder().build())
                        .orElseGet(() -> new AlarmStateSnapshot(k, AlarmLifecycleState.NORMAL, 0, 0, null, 0));
                if (!k.equals(state.getStateKey()) || state.getLifecycleState() == null) {
                    throw new IllegalStateException("告警状态身份无效");
                }
                if (state.getLastOccurredAt() == 0) state.setLastOccurredAt(state.getActiveSince());
                if (state.getLastSampleAt() == 0) {
                    state.setLastSampleAt(Math.max(state.getLastOccurredAt(), state.getRecoveredAt()));
                }
                Slot slot = new Slot(state);
                if (state.getAlarmId() != null) events.put(state.getAlarmId(), slot);
                return slot;
            } catch (RuntimeException failure) {
                capacity.release();
                throw failure;
            }
        });
    }

    private void publish(Slot slot, AlarmStateSnapshot next) {
        stateRepository.save(next);
        String prior = slot.current.getAlarmId();
        slot.current = next;
        if (!Objects.equals(prior, next.getAlarmId())) {
            if (prior != null) events.remove(prior, slot);
            if (next.getAlarmId() != null) events.put(next.getAlarmId(), slot);
        }
    }

    /** 保持旧键兼容；分隔符按段转义，避免不同设备和点位串用状态。 */
    public static String stateKey(String deviceId, String pointId, AlarmRule rule) {
        String key = StringUtils.hasText(rule.getRuleId()) ? rule.getRuleId() : rule.getOperator() + ":" + rule.getThreshold();
        return part(deviceId) + "|" + part(pointId) + "|" + part(key);
    }

    /** 独立于旧三段键；原设备实例普通重启不分裂，删除重建不继承。 */
    public static String stateKey(String deviceId, String pointId, AlarmRule rule, Scope scope) {
        String key = stateKey(deviceId, pointId, rule);
        if (scope.instanceKey() == null) return key;
        if (!StringUtils.hasText(deviceId) || !StringUtils.hasText(pointId) || !StringUtils.hasText(scope.instanceKey())) {
            throw new IllegalArgumentException("告警实例或点位身份缺失");
        }
        return "v2|" + part(scope.instanceKey()) + "|" + key;
    }

    private static String part(String text) {
        return String.valueOf(text).replace("%", "%25").replace("|", "%7C");
    }

    /** 按键固定锁对象；已经发布给仓库的快照不再修改。 */
    private static final class Slot {
        private volatile AlarmStateSnapshot current;

        private Slot(AlarmStateSnapshot current) {
            this.current = current;
        }
    }
}
