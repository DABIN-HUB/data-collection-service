package com.wangbin.collector.api.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.api.controller.dto.AlarmLifecycleResponse;
import com.wangbin.collector.api.exception.AlarmQueryValidationException;
import com.wangbin.collector.monitor.alert.AlarmAcknowledgement;
import com.wangbin.collector.monitor.alert.AlarmAcknowledgementService;
import com.wangbin.collector.core.alarm.AlarmStateRepository;
import com.wangbin.collector.core.alarm.AlarmStateTracker;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.alarm.AlarmNotificationPolicy;
import com.wangbin.collector.core.alarm.AlarmLifecycleState;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeState;
import com.wangbin.collector.core.collector.runtime.PointAcquisitionSnapshot;
import com.wangbin.collector.core.collector.runtime.RuntimeStateCoordinator;
import com.wangbin.collector.core.alarm.AlarmStateSnapshot;
import com.wangbin.collector.storage.service.AlarmHistoryService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 告警触发、恢复及确认记录的查询编排。 */
@Service
public class AlarmLifecycleApplicationService {
    private final AlarmHistoryService history;
    private final AlarmAcknowledgementService acknowledgements;
    private final ObjectMapper objectMapper;
    private final AlarmStateRepository states;

    private final RuntimeStateCoordinator runtime;
    private final AlarmStateTracker tracker;
    private final AlarmNotificationPolicy policy;
    private final CollectionTaskGuard taskGuard;

    public AlarmLifecycleApplicationService(ObjectProvider<AlarmHistoryService> historyProvider,
                                            AlarmAcknowledgementService acknowledgements,
                                            ObjectMapper objectMapper, ObjectProvider<AlarmStateRepository> stateProvider,
                                            RuntimeStateCoordinator runtime, AlarmStateTracker tracker,
                                            AlarmNotificationPolicy policy) {
        this(historyProvider, acknowledgements, objectMapper, stateProvider, runtime, tracker, policy, null);
    }

    @Autowired
    public AlarmLifecycleApplicationService(ObjectProvider<AlarmHistoryService> historyProvider,
                                            AlarmAcknowledgementService acknowledgements,
                                            ObjectMapper objectMapper, ObjectProvider<AlarmStateRepository> stateProvider,
                                            RuntimeStateCoordinator runtime, AlarmStateTracker tracker,
                                            AlarmNotificationPolicy policy, CollectionTaskGuard taskGuard) {
        this.taskGuard = taskGuard;
        this.history = historyProvider.getIfAvailable();
        this.acknowledgements = acknowledgements;
        this.objectMapper = objectMapper;
        this.states = stateProvider == null ? null : stateProvider.getIfAvailable();
        this.runtime = runtime;
        this.tracker = tracker;
        this.policy = policy;
    }

    public AlarmLifecycleApplicationService(ObjectProvider<AlarmHistoryService> historyProvider,
                                            AlarmAcknowledgementService acknowledgements,
                                            ObjectMapper objectMapper,
                                            ObjectProvider<AlarmStateRepository> stateProvider) {
        this(historyProvider, acknowledgements, objectMapper, stateProvider, null, null, null);
    }

    /** 保持已有三参数构造调用方的兼容性。 */
    public AlarmLifecycleApplicationService(ObjectProvider<AlarmHistoryService> historyProvider,
                                            AlarmAcknowledgementService acknowledgements,
                                            ObjectMapper objectMapper) {
        this(historyProvider, acknowledgements, objectMapper, null);
    }

    /** 维护与历史可用性独立；总账不可用不允许新建静默。 */
    public AlarmNotificationPolicy.Overview overview(String deviceId) {
        return policy.overview(deviceId == null || deviceId.isBlank() ? null : deviceId);
    }

    /** 以当前事件反查目标，拒绝沿用历史事件或客户端指定的任意范围。 */
    public AlarmNotificationPolicy.Lease maintain(String revision, String actor, String permission, String cancelId,
                                                   String alarmId, String deviceId, String pointId, String ruleId,
                                                   String reason, int minutes) {
        AlarmStateSnapshot target = null;
        if (cancelId == null) {
            target = tracker.current(alarmId).orElseThrow(AlarmNotificationPolicy.Conflict::new);
            if (!java.util.Objects.equals(deviceId, target.getDeviceId())
                    || !java.util.Objects.equals(pointId, target.getPointId())
                    || !java.util.Objects.equals(ruleId, target.getRuleId()) || !maintainable(target)
                    || !currentInstance(target, new HashMap<>())) {
                throw new AlarmNotificationPolicy.Conflict();
            }
        }
        return policy.update(revision, actor, permission, cancelId, target, reason, minutes);
    }

    private boolean maintainable(AlarmStateSnapshot snapshot) {
        return snapshot != null && snapshot.getRuleId() != null && !snapshot.getRuleId().isBlank()
                && snapshot.getRuleSignature() != null && !AlarmNotificationPolicy.critical(snapshot.getLevel())
                && (snapshot.getLifecycleState() == AlarmLifecycleState.ACTIVE
                || snapshot.getLifecycleState() == AlarmLifecycleState.ACKED);
    }

    /** 查询触发事件并叠加不限于级别过滤范围内的恢复事件。 */
    public AlarmLifecycleResponse query(String deviceId, String pointId, String pointCode, String ruleId,
                                        String level, String state, Long startTs, Long endTs, Integer limit) {
        String normalizedState = normalizeState(state);
        int targetLimit = resolveLimit(limit);
        long now = System.currentTimeMillis();
        Map<String, DeviceRuntimeState> devices = new HashMap<>();
        if (history == null || !history.isEnabled()) {
            return new AlarmLifecycleResponse("disabled", List.of(), 0);
        }
        if (normalizedState == null) {
            List<Map<String, Object>> activations = history.queryRecentAlarmActivations(
                    deviceId, pointId, pointCode, ruleId, level, startTs, endTs, targetLimit);
            List<AlarmLifecycleResponse.AlarmItem> items = overlay(activations, null, devices, now);
            return new AlarmLifecycleResponse("success", items, items.size(), activations.size() >= targetLimit);
        }

        int batchSize = Math.max(targetLimit, 100);
        int offset = 0;
        int scanned = 0;
        List<AlarmLifecycleResponse.AlarmItem> items = new ArrayList<>();
        while (scanned < 2000 && items.size() < targetLimit) {
            int requestSize = Math.min(batchSize, 2000 - scanned);
            List<Map<String, Object>> activations = offset == 0
                    ? history.queryRecentAlarmActivations(deviceId, pointId, pointCode, ruleId, level,
                    startTs, endTs, requestSize)
                    : history.queryRecentAlarmActivations(deviceId, pointId, pointCode, ruleId, level,
                    startTs, endTs, offset, requestSize);
            if (activations.isEmpty()) {
                break;
            }
            scanned += activations.size();
            items.addAll(overlay(activations, normalizedState, devices, now));
            if (activations.size() < requestSize) {
                break;
            }
            offset += activations.size();
        }
        if (items.size() > targetLimit) {
            items = new ArrayList<>(items.subList(0, targetLimit));
        }
        // 筛选先触达扫描上限时，空结果也不能证明全窗没有此类告警。
        return new AlarmLifecycleResponse("success", items, items.size(), scanned >= 2000 || items.size() >= targetLimit);
    }

    private String normalizeState(String state) {
        if (state == null || state.isBlank()) {
            return null;
        }
        String normalized = state.trim().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("ACTIVE", "ACKED", "RECOVERED", "UNKNOWN", "SUPPRESSED").contains(normalized)) {
            throw new AlarmQueryValidationException("告警状态仅支持 ACTIVE、ACKED、RECOVERED、UNKNOWN、SUPPRESSED");
        }
        return normalized;
    }

    private int resolveLimit(Integer limit) {
        if (limit == null) {
            return 100;
        }
        if (limit <= 0) {
            throw new AlarmQueryValidationException("limit 必须大于 0");
        }
        return Math.min(limit, 200);
    }

    private List<AlarmLifecycleResponse.AlarmItem> overlay(List<Map<String, Object>> activations, String state,
                                                           Map<String, DeviceRuntimeState> devices, long now) {
        List<String> ids = activations.stream().map(row -> text(row, "alarmId", "alarm_id", "eventId"))
                .filter(id -> id != null && !id.isBlank()).distinct().toList();
        Map<String, Map<String, Object>> recoveryById = new HashMap<>();
        for (Map<String, Object> recovery : history.queryRecoveriesByAlarmIds(ids)) {
            String relatedId = text(recovery, "relatedAlarmId", "related_alarm_id", "relatedEventId");
            if (relatedId != null) {
                recoveryById.putIfAbsent(relatedId, recovery);
            }
        }
        Map<String, AlarmAcknowledgement> ackById = acknowledgements.findAll(ids);
        List<AlarmLifecycleResponse.AlarmItem> items = new ArrayList<>();
        for (Map<String, Object> activation : activations) {
            String id = text(activation, "alarmId", "alarm_id", "eventId");
            Map<String, Object> recovery = id == null || id.isBlank() ? null : recoveryById.get(id);
            AlarmAcknowledgement acknowledgement = id == null ? null : ackById.get(id);
            long occurredAt = number(activation, "event_ts", "eventTs");
            long startedAt = number(activation, "alarmStartedAt", "alarm_started_at", "startedAt");
            if (startedAt <= 0) startedAt = occurredAt;
            String deviceId = text(activation, "deviceId", "device_id");
            String pointId = text(activation, "pointId", "point_id");
            String ruleId = text(activation, "ruleId", "rule_id");
            if (recovery != null && (!matches(deviceId, text(recovery, "deviceId", "device_id"))
                    || !matches(pointId, text(recovery, "pointId", "point_id"))
                    || !matches(ruleId, text(recovery, "ruleId", "rule_id"))
                    || !sameStart(startedAt, number(recovery, "alarmStartedAt", "alarm_started_at", "startedAt"))
                    || number(recovery, "event_ts", "eventTs") <= occurredAt)) {
                recovery = null;
            }
            AlarmStateSnapshot live = tracker == null || id == null ? null : tracker.current(id).orElse(null);
            AlarmStateSnapshot snapshot = live != null || states == null || id == null || recovery != null ? live
                    : states.findByAlarmId(id).orElse(null);
            if (snapshot != null && (!id.equals(snapshot.getAlarmId())
                    || !matches(deviceId, snapshot.getDeviceId()) || !matches(pointId, snapshot.getPointId())
                    || !matches(ruleId, snapshot.getRuleId()) || !sameStart(startedAt, snapshot.getActiveSince()))) {
                snapshot = null;
                live = null;
            }
            long recovered = recovery == null ? 0 : number(recovery, "event_ts", "eventTs");
            if (recovered <= 0 && snapshot != null && snapshot.getLifecycleState() == AlarmLifecycleState.RECOVERED) {
                recovered = snapshot.getRecoveredAt();
            }
            Long recoveredAt = occurredAt > 0 && recovered > occurredAt ? recovered : null;
            Long duration = recovery == null ? null : number(recovery, "alarmDurationMs", "alarm_duration_ms", "durationMillis");
            if (recoveredAt == null || duration == null || duration <= 0) {
                duration = startedAt > 0 ? Math.max(0L, (recoveredAt == null ? now : recoveredAt) - startedAt) : null;
            }
            if (acknowledgement == null && snapshot != null && snapshot.getAckedAt() > 0) {
                acknowledgement = new AlarmAcknowledgement(id, snapshot.getAckedBy(), snapshot.getAckedAt(),
                        snapshot.getAckNote(), snapshot.getAckIdempotencyKey());
            }
            String lifecycle = recoveredAt != null ? "RECOVERED" : acknowledgement != null ? "ACKED" : "ACTIVE";
            boolean current = recoveredAt == null && currentInstance(live, devices);
            boolean unknown = recoveredAt == null && (!current || !known(live, devices, now));
            boolean suppressed = current && policy != null && policy.suppressed(live, now);
            if (state != null && !(switch (state) {
                case "UNKNOWN" -> unknown;
                case "SUPPRESSED" -> suppressed;
                default -> state.equals(lifecycle);
            })) continue;
            long lastOccurredAt = number(recovery == null ? activation : recovery,
                    "alarmLastOccurredAt", "alarm_last_occurred_at", "lastOccurredAt");
            if (snapshot != null) lastOccurredAt = Math.max(lastOccurredAt, snapshot.getLastOccurredAt());
            if (lastOccurredAt <= 0) lastOccurredAt = occurredAt;
            items.add(new AlarmLifecycleResponse.AlarmItem(id,
                    text(activation, "deviceId", "device_id"), text(activation, "deviceName", "device_name"),
                    text(activation, "pointId", "point_id"), text(activation, "pointCode", "point_code"),
                    text(activation, "ruleId", "rule_id"), text(activation, "ruleName", "rule_name"),
                    text(activation, "level", "alarm_level"), text(activation, "message"),
                    value(activation, "valueText", "value_text", "valueDouble", "value_double", "valueLong", "value_long", "value"),
                    text(activation, "unit"), lifecycle, acknowledgement != null,
                    acknowledgement == null ? null : acknowledgement.acknowledgedAt(),
                    acknowledgement == null ? null : acknowledgement.operator(),
                    acknowledgement == null ? null : acknowledgement.note(),
                    startedAt, occurredAt, lastOccurredAt, recoveredAt, duration, unknown, suppressed,
                    snapshot == null || snapshot.getLastSampleAt() <= 0 ? null : snapshot.getLastSampleAt(),
                    unknown || recoveredAt != null || live == null || live.getRecoverySince() <= 0 ? null : live.getRecoverySince(),
                    current && maintainable(live) && !suppressed, text(activation, "delivery"),
                    states == null ? AlarmStateRepository.WriteRisk.UNKNOWN.name()
                            : states.writeRisk(id).map(Enum::name).orElse(null)));
        }
        return items;
    }

    /** 旧历史可能缺列；已知身份和事件起点不符时不能叠加。 */
    private boolean matches(String expected, String actual) {
        return actual == null || actual.equals(expected);
    }

    private boolean sameStart(long expected, long actual) {
        return actual <= 0 || expected == actual;
    }

    /** 旧实例未恢复事件仍可查、可按事件确认，但不能授予当前质量或维护权限。 */
    private boolean currentInstance(AlarmStateSnapshot live, Map<String, DeviceRuntimeState> devices) {
        if (live == null || live.getDeviceId() == null || live.getGeneration() <= 0 || live.getConfigVersion() <= 0
                || live.getInstanceKey() == null || runtime == null || taskGuard == null
                || !taskGuard.isCurrent(live.getDeviceId(), live.getGeneration())) return false;
        DeviceRuntimeState device = devices.computeIfAbsent(live.getDeviceId(), runtime::snapshot);
        return device != null && device.runtime() != null && device.runtime().running()
                && live.getGeneration() == device.generation() && live.getConfigVersion() == device.runtime().configVersion()
                && live.getInstanceKey().equals(AlarmStateTracker.Scope.capture(taskGuard, live.getDeviceId(),
                        live.getGeneration(), live.getConfigVersion()).instanceKey())
                && taskGuard.isCurrent(live.getDeviceId(), live.getGeneration());
    }

    /** 当前质量只是读投影，失联、未知代次和过期样本均不能结束原告警。 */
    private boolean known(AlarmStateSnapshot live, Map<String, DeviceRuntimeState> devices, long now) {
        if (runtime == null || live == null || !live.isQualityKnown() || live.getLastSampleAt() > now
                || now - live.getLastSampleAt() > live.getMaxGapMillis() || live.getDeviceId() == null
                || live.getPointId() == null) return false;
        DeviceRuntimeState device = devices.computeIfAbsent(live.getDeviceId(), runtime::snapshot);
        if (device == null || device.runtime() == null || !device.runtime().running() || !device.runtime().connected()
                || !device.ready() || (live.getGeneration() > 0 && live.getGeneration() != device.generation())
                || live.getLastSampleAt() < device.runtime().startedAt()) return false;
        PointAcquisitionSnapshot point = device.points().get(live.getPointId());
        return point != null && point.participating() && !point.stale()
                && point.outcome() == PointAcquisitionSnapshot.Outcome.OBSERVED && point.qualityCode() != null
                && point.qualityCode() >= 80 && point.qualityCode() <= 100;
    }

    private String text(Map<String, Object> row, String... keys) {
        Object value = value(row, keys);
        return value == null ? null : String.valueOf(value);
    }

    private long number(Map<String, Object> row, String... keys) {
        Object value = value(row, keys);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                // 历史记录字段格式不可解析时保留未知时间戳。
            }
        }
        return 0L;
    }

    private Object value(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            if (row.get(key) != null) {
                return row.get(key);
            }
        }
        Object json = row.getOrDefault("payload_json", row.get("payloadJson"));
        if (json instanceof String payload && !payload.isBlank()) {
            try {
                Map<?, ?> legacy = objectMapper.readValue(payload, Map.class);
                for (String key : keys) {
                    if (legacy.get(key) != null) {
                        return legacy.get(key);
                    }
                }
            } catch (JsonProcessingException ignored) {
                // 兼容历史不规范载荷，不中断查询。
            }
        }
        return null;
    }
}
