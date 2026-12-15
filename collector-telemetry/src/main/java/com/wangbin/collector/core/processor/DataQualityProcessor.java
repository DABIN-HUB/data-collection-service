package com.wangbin.collector.core.processor;


import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.domain.entity.AlarmRule;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.enums.DataQuality;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.core.alarm.AlarmStateTracker;
import com.wangbin.collector.core.alarm.AlarmStateTracker.Scope;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wangbin.collector.core.alarm.AlarmNotificationPolicy;
import com.wangbin.collector.core.alarm.AlarmRulePolicy;
import com.wangbin.collector.core.alarm.AlarmStateSnapshot;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.collector.scheduler.CollectionProcessingReceipt;
import com.wangbin.collector.common.domain.alert.AlertNotification.Delivery;
import org.springframework.beans.factory.annotation.Autowired;
import com.wangbin.collector.core.alarm.AlarmMetadataKeys;
import com.wangbin.collector.core.alarm.AlarmTransition;
import com.wangbin.collector.core.alarm.AlarmTransitionType;
import com.wangbin.collector.common.domain.alert.AlertNotification;
import com.wangbin.collector.core.port.AlertPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 校验采集数据质量，并为异常数据补充可上报的告警元数据。
 */
@Slf4j
@Component
public class DataQualityProcessor extends AbstractDataProcessor {

    private static final String QUALITY_EVENT_TYPE = "QUALITY";
    private static final String ALARM_EVENT_TYPE = "ALARM";
    private static final String ALARM_RECOVERED_EVENT_TYPE = "ALARM_RECOVERED";
    /** 风暴摘要只走通知渠道，不作为生命周期事件。 */
    private static final String STORM_EVENT_TYPE = "ALARM_STORM";
    private final AlarmNotificationPolicy notifications;
    private final CollectionTaskGuard taskGuard;
    private final ConfigManager configManager;
    /** 未携带原始代次的推送仅在同一采样对象内隔离，弱引用按对象身份而非点位字段相等性比较。 */
    private final Cache<DataPoint, String> unboundPoints = Caffeine.newBuilder().weakKeys().maximumSize(200_000).build();
    private final AlertPublisher alertPublisher;
    private final AlarmStateTracker alarmStateTracker;
    /**
     * 创建当前组件实例。
     */
    public DataQualityProcessor(AlertPublisher alertPublisher,
                                AlarmStateTracker alarmStateTracker) {
        this(alertPublisher, alarmStateTracker, null, null);
    }

    public DataQualityProcessor(AlertPublisher alertPublisher, AlarmStateTracker alarmStateTracker,
                                AlarmNotificationPolicy notifications, CollectionTaskGuard taskGuard) {
        this(alertPublisher, alarmStateTracker, notifications, taskGuard, null);
    }

    @Autowired
    public DataQualityProcessor(AlertPublisher alertPublisher, AlarmStateTracker alarmStateTracker,
                                AlarmNotificationPolicy notifications, CollectionTaskGuard taskGuard,
                                ConfigManager configManager) {
        this.configManager = configManager;
        this.notifications = notifications;
        this.taskGuard = taskGuard;
        this.alertPublisher = alertPublisher;
        this.alarmStateTracker = alarmStateTracker;
        this.name = "DataQualityProcessor";
        this.type = "QUALITY";
        this.description = "数据质量处理器";
        this.priority = 20;
    }

    /**
     * 在调用方提交门内评估并保存告警状态、接受事件；通知发布在门外执行。
     * 提交门必须同步执行接受的操作，拒绝时不执行；传入空门保持普通处理行为。
     */
    public ProcessResult processWithSideEffectGuard(ProcessContext context, DataPoint point,
                                                    Object rawValue, Predicate<Runnable> commitGuard) {
        if (commitGuard == null) {
            return super.process(context, point, rawValue);
        }
        ProcessContext guardedContext = context != null ? context : new ProcessContext();
        return guardedCall(guardedContext, commitGuard,
                () -> super.process(guardedContext, point, rawValue));
    }

    private ProcessResult guardedCall(ProcessContext guardedContext,
                                      Predicate<Runnable> commitGuard, java.util.function.Supplier<ProcessResult> action) {
        List<AlertNotification> notifications = new ArrayList<>();
        guardedContext.addAttribute(ProcessContext.QUALITY_SIDE_EFFECT_GUARD, commitGuard);
        guardedContext.addAttribute(ProcessContext.QUALITY_DEFERRED_ALERTS, notifications);
        try {
            return action.get();
        } finally {
            guardedContext.getAttributes().remove(ProcessContext.QUALITY_SIDE_EFFECT_GUARD);
            guardedContext.getAttributes().remove(ProcessContext.QUALITY_DEFERRED_ALERTS);
            // 通知已在原身份的提交门内接受，后续失效不能撤销该线性化结果。
            for (AlertNotification notification : notifications) {
                try {
                    alertPublisher.notifyAlert(notification, false);
                } catch (Exception exception) {
                    log.error("发布已接受的告警通知失败：设备={}, 点位={}",
                            notification.getDeviceId(), notification.getPointId(), exception);
                }
            }
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    protected void doInit() throws Exception {
        log.info("DataQualityProcessor 已初始化:{}", getName());
    }

    /** 在质量处理之前绑定采集器原身份与观测事实，不从回调线程推断版本。 */
    public static ProcessContext sampleContext(String deviceId, long generation, long version,
                                               long collectTime, int rawQuality) {
        ProcessContext context = ProcessContext.simpleContext(deviceId);
        context.addAttribute(ProcessResultMetadataKeys.SOURCE_GENERATION, generation);
        context.addAttribute(ProcessResultMetadataKeys.CONFIG_VERSION, version);
        context.setCollectTime(collectTime);
        context.setRawQuality(rawQuality);
        return context;
    }

    /** 缺读只打断原运行实例的规则连续性，不构造遥测值或额外的质量通知。 */
    public void interruptRead(String deviceId, DataPoint point, long generation, long version, long observedAt) {
        if (!enabled || point == null || !Integer.valueOf(1).equals(point.getAlarmEnabled())) return;
        ProcessContext context = sampleContext(deviceId, generation, version, observedAt, DataQuality.BAD.getCode());
        processSample(context, point, null, true);
    }

    @Override
    protected ProcessResult doProcess(ProcessContext context, DataPoint point, Object rawValue) throws Exception {
        return processSample(context, point, rawValue, false);
    }

    private ProcessResult processSample(ProcessContext context, DataPoint point, Object rawValue, boolean interrupted) {
        try {
            // 不覆盖公共 process 入口，保留质量阶段切面和处理历史。普通轮询同样要核对原代次。
            var task = taskGuard == null ? null : taskGuard.captureCurrentContext();
            Long sourceGeneration = context == null ? null : context.getAttribute(ProcessResultMetadataKeys.SOURCE_GENERATION);
            Long sourceVersion = context == null ? null : context.getAttribute(ProcessResultMetadataKeys.CONFIG_VERSION);
            boolean bound = sourceGeneration != null || sourceVersion != null;
            String id = point.getDeviceId();
            String owner = context == null ? null : context.getAttribute(CommonMapKeys.DEVICE_ID);
            if (bound && (sourceGeneration == null || sourceGeneration <= 0 || sourceVersion == null || sourceVersion <= 0
                    || owner == null || !owner.equals(id) || taskGuard == null || configManager == null
                    || (task != null && (task.generation() != sourceGeneration || !id.equals(task.deviceId())))
                    || !taskGuard.isCurrent(id, sourceGeneration) || configManager.getDeviceConfigVersion(id) != sourceVersion)) {
                return rejectedSample(rawValue, "采样运行实例已失效");
            }
            List<AlarmRule> rules = Integer.valueOf(1).equals(point.getAlarmEnabled()) ? point.getAlarmRule() : null;
            // 控制写也携带代次，但没有批读回执；待写值不能作为现场证据。
            boolean unverifiedWrite = taskGuard != null && (task == null || task.receipt() == null)
                    && sideEffectGuard(context) == null
                    && (context == null || context.getCollectTime() <= 0)
                    && ("W".equalsIgnoreCase(point.getReadWrite()) || "RW".equalsIgnoreCase(point.getReadWrite()));
            if (!bound && (rules == null || rules.isEmpty() || unverifiedWrite)) {
                return assess(context, point, rawValue, null, null, false);
            }
            if (!bound && ((owner != null && !owner.equals(id)) || (task != null && !task.deviceId().equals(id)))) {
                return ProcessResult.skip(rawValue, "告警采样设备归属不符");
            }
            if (!bound && task == null) {
                // 无原代次时禁止按设备 ID 借用现役实例；保留独立触发，不授予当前质量和维护资格。
                String key = taskGuard == null ? null : unboundPoints.get(point, ignored -> "unbound:" + java.util.UUID.randomUUID());
                return assess(context, point, rawValue, rules, new Scope(key, 0, 0), false);
            }
            long generation = bound ? sourceGeneration : task.generation();
            if (!bound && !taskGuard.isCurrent(id, generation)) return ProcessResult.skip(rawValue, "采集代次已失效");
            long version = bound ? sourceVersion : configManager == null ? 0 : configManager.getDeviceConfigVersion(id);
            if (bound && rules != null && !rules.isEmpty() && !matchesReadPoint(id, point)) {
                return rejectedSample(rawValue, "告警采样点位归属不符");
            }
            Scope scope = Scope.capture(taskGuard, id, generation, version);
            if (sideEffectGuard(context) != null) {
                // 协议提交门已持有原代次、配置及物理来源保护，不嵌套设备门。
                return assess(context, point, rawValue, rules, scope, interrupted);
            }
            ProcessContext guarded = context == null ? new ProcessContext() : context;
            CollectionProcessingReceipt receipt = task == null ? null : task.receipt();
            return guardedCall(guarded, action -> commitSample(id, scope, receipt, action),
                    () -> assess(guarded, point, rawValue, rules, scope, interrupted));
        } catch (Exception failure) {
            log.error("质量检查失败：设备={}，点位={}，类型={}", point.getDeviceId(), point.getPointId(),
                    failure.getClass().getSimpleName());
            return ProcessResult.error(rawValue, "质量检查异常", DataQuality.PROCESS_ERROR);
        }
    }

    /** 普通跳过（例如处理器关闭）可保留业务值，身份拒绝不能带着默认 GOOD 进入缓存。 */
    public static ProcessResult rejectedSample(Object rawValue, String reason) {
        ProcessResult result = ProcessResult.skip(rawValue, reason);
        result.setQuality(-1);
        return result;
    }

    private boolean matchesReadPoint(String id, DataPoint point) {
        if (point.getPointId() == null || point.getPointId().isBlank() || !point.isEnabled()
                || "W".equalsIgnoreCase(point.getReadWrite())) return false;
        DataPoint current = configManager.getDataPointByPointId(id, point.getPointId());
        return current != null && current.isEnabled() && Integer.valueOf(1).equals(current.getAlarmEnabled())
                && !"W".equalsIgnoreCase(current.getReadWrite()) && point.getPointId().equals(current.getPointId())
                && id.equals(current.getDeviceId()) && Objects.equals(current.getPointCode(), point.getPointCode())
                && Objects.equals(current.getAddress(), point.getAddress())
                && Objects.equals(current.getDataType(), point.getDataType());
    }

    /** 状态预读在门外；提交时再核对预读实例、配置和回执，通知由 guardedCall 在门外发布。 */
    private boolean commitSample(String id, Scope scope, CollectionProcessingReceipt receipt, Runnable action) {
        boolean[] accepted = {false};
        return taskGuard.commitIfCurrent(id, scope.generation(), () -> {
            if (!scope.equals(Scope.capture(taskGuard, id, scope.generation(), scope.configVersion()))) return;
            Runnable commit = () -> {
                if (receipt == null) {
                    action.run();
                    accepted[0] = true;
                } else {
                    accepted[0] = receipt.commitIfOpen(action);
                }
            };
            if (configManager == null) commit.run();
            else configManager.runIfConfigurationCurrent(id, scope.configVersion(), commit);
        }) && accepted[0];
    }

    private ProcessResult assess(ProcessContext context, DataPoint point, Object rawValue, List<AlarmRule> rules,
                                 Scope scope, boolean interrupted) {
        try {
            if (rules != null) {
                java.util.Set<String> keys = new java.util.HashSet<>();
                for (AlarmRule rule : rules) {
                    if (rule != null && !Boolean.FALSE.equals(rule.getEnabled())) {
                        if (!keys.add(AlarmStateTracker.stateKey(point.getDeviceId(), point.getPointId(), rule, scope))) {
                            throw new IllegalArgumentException("启用规则标识重复");
                        }
                        alarmStateTracker.prepareState(point.getDeviceId(), point.getPointId(), rule, scope);
                    }
                }
            }
            String issue = rawValue == null ? "数值为空" : rawValue instanceof Number number && !Double.isFinite(number.doubleValue())
                    ? "数值非有限" : validateRange(point, rawValue);
            DataQuality quality = rawValue == null ? DataQuality.BAD : DataQuality.VALUE_INVALID;
            ProcessResult result = issue == null ? ProcessResult.success(rawValue, rawValue, "质量检查通过")
                    : ProcessResult.error(rawValue, issue, quality);
            double value = rules == null || rules.isEmpty() ? Double.NaN : convertToDouble(rawValue);
            boolean accepted = commitSideEffects(context, () -> {
                if (rules != null && !rules.isEmpty()) {
                    evaluateRules(point, rules, value, issue == null, context, result, rawValue, scope);
                }
                if (issue != null && !interrupted) {
                    applyAlarmMetadata(result, point, new AlarmEvent(QUALITY_EVENT_TYPE, quality.getDescription(),
                            issue, null, null), context, rawValue);
                }
            });
            return accepted ? result : rejectedSample(rawValue, "副作用提交门已拒绝");
        } catch (Exception failure) {
            log.error("质量检查失败：设备={}，点位={}，类型={}", point.getDeviceId(), point.getPointId(),
                    failure.getClass().getSimpleName());
            ProcessResult error = ProcessResult.error(rawValue, "质量检查异常", DataQuality.PROCESS_ERROR);
            if (interrupted) return error;
            boolean accepted = commitSideEffects(context, () -> applyAlarmMetadata(error, point,
                    new AlarmEvent(QUALITY_EVENT_TYPE, "ERROR", "质量检查异常", null, null), context, rawValue));
            return accepted ? error : rejectedSample(rawValue, "副作用提交门已拒绝");
        }
    }

    private Predicate<Runnable> sideEffectGuard(ProcessContext context) {
        return context != null ? context.getAttribute(ProcessContext.QUALITY_SIDE_EFFECT_GUARD) : null;
    }

    private boolean commitSideEffects(ProcessContext context, Runnable action) {
        Predicate<Runnable> guard = sideEffectGuard(context);
        if (guard != null) {
            return guard.test(action);
        }
        action.run();
        return true;
    }

    /**
     * 校验业务条件和参数边界。
     */
    private String validateRange(DataPoint point, Object value) {
        if (point == null || (point.getMinValue() == null && point.getMaxValue() == null)) {
            return null;
        }

        double doubleValue = convertToDouble(value);
        if (!Double.isFinite(doubleValue)) {
            return "数值无法解析";
        }

        if (point.getMinValue() != null && doubleValue < point.getMinValue()) {
            log.warn("值 低于最小值:点位={}, 值={}, 最小值={}",
                    point.getPointName(), doubleValue, point.getMinValue());
            return "数值低于配置最小值";
        }

        if (point.getMaxValue() != null && doubleValue > point.getMaxValue()) {
            log.warn("值 高于最大值:点位={}, 值={}, 最大值={}",
                    point.getPointName(), doubleValue, point.getMaxValue());
            return "数值高于配置最大值";
        }

        return null;
    }

    /** 逐条评估并保留原始通知。公共上报元数据只有一个事件槽，优先关键告警。 */
    private void evaluateRules(DataPoint point, List<AlarmRule> rules, double value, boolean valid,
                               ProcessContext context, ProcessResult result, Object rawValue, Scope scope) {
        long processed = context != null && context.getProcessTime() > 0 ? context.getProcessTime() : System.currentTimeMillis();
        long sample = context != null && context.getCollectTime() > 0 ? context.getCollectTime() : processed;
        boolean good = valid && Double.isFinite(value) && (context == null || context.getRawQuality() == DataQuality.GOOD.getCode());
        boolean cached = context != null && "CACHE_READ".equals(context.getAttribute(ProcessResultMetadataKeys.SOURCE));

        AlarmEvent selected = null;
        int priority = 0;
        for (AlarmRule rule : rules) {
            if (rule == null || Boolean.FALSE.equals(rule.getEnabled())) continue;
            AlarmRulePolicy policy = AlarmRulePolicy.resolve(rule);
            boolean fresh = good && policy != null && sample <= processed && processed - sample <= policy.maxGapMillis();
            // 缓存命中不是新观测；坏质量或过期仍按原时标中断，不能用缓存好值推进触发或恢复。
            if (cached && fresh) continue;
            // 未来时间不能占用水位，防止后续有效样本永久失效。
            AlarmTransition transition = alarmStateTracker.evaluate(point.getDeviceId(), point.getPointId(), rule,
                    value, Math.min(sample, processed), fresh, scope);
            if (transition.type() == AlarmTransitionType.NONE) continue;
            boolean activation = transition.type() == AlarmTransitionType.ACTIVATED;
            String level = rule.getLevel() == null ? "WARNING" : rule.getLevel();
            boolean important = AlarmNotificationPolicy.critical(level);
            String description = rule.getDescription();
            String message = activation ? (description == null ? "触发告警" : description)
                    : (description == null ? "告警已恢复" : description + "，告警已恢复");
            AlarmEvent event = new AlarmEvent(activation ? ALARM_EVENT_TYPE : ALARM_RECOVERED_EVENT_TYPE,
                    activation ? level : "INFO", message, rule.getRuleId(), rule.getRuleName(),
                    activation ? transition.alarmId() : transition.alarmId() + ":recovered",
                    activation ? null : transition.alarmId(), transition.startedAt(), transition.occurredAt(),
                    transition.durationMillis(), transition.lastOccurredAt());
            if (activation) {
                result.setQuality(QualityEnum.WARNING.getCode());
                result.setQualityDescription(QualityEnum.WARNING.getText());
            }
            if (policy == null) continue;
            AlarmStateSnapshot target = AlarmStateSnapshot.builder().deviceId(point.getDeviceId()).pointId(point.getPointId())
                    .instanceKey(scope.instanceKey()).ruleId(rule.getRuleId()).level(level)
                    .ruleSignature(scope.signature(policy)).build();
            AlarmNotificationPolicy.Decision decision = notifications == null
                    ? new AlarmNotificationPolicy.Decision(Delivery.DIRECT, 1) : notifications.decide(target, important);
            notifyAlert(point, event, context, result, rawValue, decision,
                    AlarmStateTracker.stateKey(point.getDeviceId(), point.getPointId(), rule, scope));
            if (decision.delivery() == Delivery.AGGREGATED || decision.delivery() == Delivery.SUPPRESSED) continue;
            int rank = important ? (activation ? 5 : 4) : decision.delivery() == Delivery.SUMMARY ? 1 : activation ? 3 : 2;
            if (rank > priority) {
                selected = decision.delivery() == Delivery.SUMMARY
                        ? new AlarmEvent(STORM_EVENT_TYPE, "WARNING", "告警风暴：本分钟累计 " + decision.windowCount() + " 条原始事件", null, null)
                        : event;
                priority = rank;
            }
        }
        if (selected != null) applyAlarmMetadata(result, point, selected, context, rawValue);
    }

    private void applyAlarmMetadata(ProcessResult result,
                                    DataPoint point,
                                    AlarmEvent event,
                                    ProcessContext context,
                                    Object rawValue) {
        if (result == null || event == null) {
            return;
        }
        result.addMetadata(AlarmMetadataKeys.EVENT_TRIGGERED, true);
        result.addMetadata(AlarmMetadataKeys.EVENT_TYPE, event.type);
        result.addMetadata(AlarmMetadataKeys.EVENT_LEVEL, event.level);
        result.addMetadata(AlarmMetadataKeys.EVENT_MESSAGE, event.message);
        if (event.eventId != null) {
            result.addMetadata(AlarmMetadataKeys.EVENT_ID, event.eventId);
        }
        if (event.startedAt > 0L) {
            result.addMetadata(AlarmMetadataKeys.ALARM_STARTED_AT, event.startedAt);
            result.addMetadata(AlarmMetadataKeys.ALARM_OCCURRED_AT, event.occurredAt);
            result.addMetadata(AlarmMetadataKeys.ALARM_LAST_OCCURRED_AT, event.lastOccurredAt);
            result.addMetadata(AlarmMetadataKeys.ALARM_DURATION_MILLIS, event.durationMillis);
        }
        if (event.relatedEventId != null) {
            result.addMetadata(AlarmMetadataKeys.RELATED_EVENT_ID, event.relatedEventId);
        }
        if (event.ruleId != null) {
            result.addMetadata(CommonMapKeys.RULE_ID, event.ruleId);
        }
        if (event.ruleName != null) {
            result.addMetadata(CommonMapKeys.RULE_NAME, event.ruleName);
        }
        if (point != null) {
            if (point.getPointCode() != null) {
                result.addMetadata(CommonMapKeys.POINT_CODE, point.getPointCode());
            }
            if (point.getDeviceId() != null) {
                result.addMetadata(CommonMapKeys.RAW_DEVICE_ID, point.getDeviceId());
            }
        }
        if (QUALITY_EVENT_TYPE.equals(event.type)) {
            notifyAlert(point, event, context, result, rawValue, new AlarmNotificationPolicy.Decision(Delivery.DIRECT, 1), null);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private void notifyAlert(DataPoint point,
                             AlarmEvent event,
                             ProcessContext context,
                             ProcessResult result,
                             Object rawValue, AlarmNotificationPolicy.Decision decision, String partition) {
        if (alertPublisher == null || event == null) {
            return;
        }
        String contextDeviceId = null;
        if (context != null) {
            contextDeviceId = context.getAttribute(CommonMapKeys.DEVICE_ID, null);
            if (contextDeviceId == null && context.getDeviceInfo() != null) {
                contextDeviceId = context.getDeviceInfo().getDeviceId();
            }
        }
        AlertNotification notification =
                AlertNotification.builder()
                        .deviceId(point != null && point.getDeviceId() != null
                                ? point.getDeviceId()
                                : contextDeviceId)
                        .deviceName(point != null ? point.getDeviceName() : null)
                        .pointId(point != null ? point.getPointId() : null)
                        .pointCode(point != null ? point.getPointCode() : null)
                        .ruleId(event.ruleId)
                        .ruleName(event.ruleName)
                        .level(event.level)
                        .eventType(event.type)
                        .eventId(event.eventId)
                        .relatedEventId(event.relatedEventId)
                        .startedAt(event.startedAt)
                        .lastOccurredAt(event.lastOccurredAt)
                        .durationMillis(event.durationMillis)
                        .message(event.message)
                        .value(result != null ? result.getFinalValue(rawValue) : rawValue)
                        .unit(point != null ? point.getUnit() : null)
                        .rulePartition(partition)
                        .delivery(decision.delivery())
                        .windowCount(decision.windowCount())
                        .timestamp(event.occurredAt > 0 ? event.occurredAt
                                : context != null ? context.getProcessTime() : System.currentTimeMillis())
                        .build();
        List<AlertNotification> deferred = context != null
                ? context.getAttribute(ProcessContext.QUALITY_DEFERRED_ALERTS) : null;
        if (deferred != null) {
            deferred.add(notification);
        } else {
            alertPublisher.notifyAlert(notification, false);
        }
    }

    /**
     * 解析或转换业务数据。
     */
    private double convertToDouble(Object value) {
        if (value == null) {
            return Double.NaN;
        }

        try {
            if (value instanceof Number) {
                return ((Number) value).doubleValue();
            }
            if (value instanceof String) {
                return Double.parseDouble((String) value);
            }
            if (value instanceof Boolean) {
                return (Boolean) value ? 1.0 : 0.0;
            }
        } catch (Exception ignored) {
            return Double.NaN;
        }
        return Double.NaN;
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    protected void doDestroy() throws Exception {
        log.info("DataQualityProcessor 已销毁:{}", getName());
    }

    /**
     * 定义当前模块的业务组件。
     */
    private static final class AlarmEvent {
        private final String type;
        private final String level;
        private final String message;
        private final String ruleId;
        private final String ruleName;
        private final String eventId;
        private final String relatedEventId;
        private final long startedAt;
        private final long occurredAt;
        private final long lastOccurredAt;
        private final long durationMillis;

        /**
         * 创建当前组件实例。
         */
        private AlarmEvent(String type,
                           String level,
                           String message,
                           String ruleId,
                           String ruleName) {
            this(type, level, message, ruleId, ruleName,
                    null, null, 0L, 0L, 0L, 0L);
        }

        /**
         * 创建当前组件实例。
         */
        private AlarmEvent(String type,
                           String level,
                           String message,
                           String ruleId,
                           String ruleName,
                           String eventId,
                           String relatedEventId,
                           long startedAt,
                           long occurredAt,
                           long durationMillis,
                           long lastOccurredAt) {
            this.type = type;
            this.level = level;
            this.message = message;
            this.ruleId = ruleId;
            this.ruleName = ruleName;
            this.eventId = eventId;
            this.relatedEventId = relatedEventId;
            this.startedAt = startedAt;
            this.occurredAt = occurredAt;
            this.lastOccurredAt = lastOccurredAt;
            this.durationMillis = durationMillis;
        }
    }
}
