package com.wangbin.collector.core.report.shadow;


import com.wangbin.collector.common.constant.CommonMapKeys;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.config.CloudOutboxRedisKeys;
import com.wangbin.collector.core.report.model.ReportData.AcquisitionSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 设备影子管理器：负责缓存设备最新属性、判断变化/事件触发，并维护需要刷新的设备列表。
 */
@Slf4j
@Component
public class ShadowManager {

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String DEFAULT_SHADOW_KEY_PREFIX = "collector:shadow:";
    private static final String DEFAULT_DIRTY_SET_KEY = "collector:shadow:dirty";
    private static final Set<String> STABLE_VALUE_METADATA_KEYS = Set.of(
            CommonMapKeys.ADDRESS,
            ShadowDocumentKeys.OBJECT_TYPE,
            ShadowDocumentKeys.INSTANCE_NUMBER,
            ShadowDocumentKeys.PROPERTY_IDENTIFIER,
            ShadowDocumentKeys.PROCESSING_MODE,
            ShadowDocumentKeys.BACNET_VALUE_TYPE,
            ShadowDocumentKeys.BACNET_COMPLEX_VALUE,
            ShadowDocumentKeys.BACNET_VALUE_METADATA,
            CommonMapKeys.SOURCE
    );
    // 以原始文档（包括内部确认标记和生命周期）为 CAS 条件，同时修改 dirty 索引。
    // Redis Lua 运行错误不会回滚已执行命令，先检查 dirty key 类型再执行任何写入。
    private static final String SHADOW_CAS_SCRIPT = """
            local current = redis.call('GET', KEYS[1])
            if (ARGV[1] == '1' and current ~= ARGV[2]) or (ARGV[1] == '0' and current) then
                local actual = '-1'
                if current then
                    local ok, doc = pcall(cjson.decode, current)
                    if ok and type(doc) == 'table' then
                        if type(doc[2]) == 'table' then doc = doc[2] end
                        if doc['version'] ~= nil then actual = tostring(doc['version']) end
                    end
                end
                return {0, actual}
            end
            local dirtyType = redis.call('TYPE', KEYS[2]).ok
            if KEYS[1] == KEYS[2] or (dirtyType ~= 'none' and dirtyType ~= 'set') then
                return redis.error_reply('invalid shadow dirty key')
            end
            if #KEYS == 3 and ARGV[6] == 'remove' then
                if redis.call('SISMEMBER', KEYS[3], ARGV[8]) ~= 1
                        or redis.call('SCARD', KEYS[3]) ~= 1 then
                    return redis.error_reply('shadow window pending index changed')
                end
            end
            local ttlMs = tonumber(ARGV[4])
            if ARGV[3] == 'write' then
                if ttlMs > 0 then
                    redis.call('PSETEX', KEYS[1], ttlMs, ARGV[5])
                else
                    redis.call('SET', KEYS[1], ARGV[5])
                end
            elseif ARGV[3] == 'delete' then
                redis.call('DEL', KEYS[1])
            end
            if ARGV[6] == 'add' then
                redis.call('SADD', KEYS[2], ARGV[7])
            elseif ARGV[6] == 'remove' then
                redis.call('SREM', KEYS[2], ARGV[7])
            end
            if ttlMs > 0 and (ARGV[3] == 'write' or ARGV[6] == 'add') then
                redis.call('PEXPIRE', KEYS[2], ttlMs)
            end
            return {1}
            """;

    private static final int LOCK_STRIPES = 256;
    private final Object[] mutationLocks = new Object[LOCK_STRIPES];
    private final ReportProperties reportProperties;
    private final Map<String, DeviceShadow> shadows = new ConcurrentHashMap<>();
    private final Set<String> dirtyDevices = ConcurrentHashMap.newKeySet();
    @Nullable
    private final RedisTemplate<String, Object> redisTemplate;
    @Nullable
    private final StringRedisTemplate stringRedisTemplate;
    @Nullable
    private final ObjectMapper objectMapper;

    /**
     * 创建设备影子管理器。
     */
    public ShadowManager(ReportProperties reportProperties,
                         @Qualifier("cacheRedisTemplate") @Nullable RedisTemplate<String, Object> redisTemplate,
                         @Nullable StringRedisTemplate stringRedisTemplate,
                         @Nullable ObjectMapper objectMapper) {
        this.reportProperties = reportProperties;
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
        this.objectMapper = objectMapper;
        java.util.Arrays.setAll(mutationLocks, index -> new Object());
    }

    private Object mutationLock(String deviceId) {
        return mutationLocks[(deviceId.hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES];
    }

    /**
     * 处理当前业务流程。
     */
    public ShadowUpdateResult apply(String deviceId, DataPoint point, ProcessResult result) {
        return apply(deviceId, point, result, null);
    }

    public ShadowUpdateResult apply(String deviceId, DataPoint point, ProcessResult result, AcquisitionSource source) {
        if (deviceId == null || deviceId.isBlank() || point == null || result == null) {
            return ShadowUpdateResult.EMPTY;
        }
        return applySample(deviceId, point, result, source, 0L, null);
    }

    /** 只为过载移交使用；不改变正常上报的影子更新、节流和提交策略。 */
    public Optional<ShadowUpdateResult> applyDelayed(String deviceId, DataPoint point, ProcessResult result,
                                                      AcquisitionSource source, long sampleAt,
                                                      java.util.function.BooleanSupplier current) {
        if (sampleAt <= 0L || current == null || !current.getAsBoolean()) return Optional.empty();
        try {
            return Optional.of(applySample(deviceId, point, result, source, sampleAt, current));
        } catch (SupersededSample ignored) {
            return Optional.empty();
        }
    }

    /** 在原影子变更门内中止本次尝试，不写入空影子或更新脏索引。 */
    private static final class SupersededSample extends RuntimeException {
        private SupersededSample() { super(null, null, false, false); }
    }

    private ShadowUpdateResult applySample(String deviceId, DataPoint point, ProcessResult result,
                                            AcquisitionSource source, long sampleAt,
                                            java.util.function.BooleanSupplier current) {
        String reportField = point.getReportField();
        boolean shouldMarkDirty = reportField != null && !reportField.isBlank() && point.isReportEnabled();
        ShadowUpdateResult updateResult = mutateShadow(deviceId, true, shadowMergeAttempts(),
                ShadowDocumentKeys.REPORTED_UPDATE_ACTION, shadow -> {
                    // 读取持久影子可能阻塞或重试；每次实际合并前用无锁代次快照重新判断。
                    if (current != null && (!current.getAsBoolean()
                            || (shouldMarkDirty && !shadow.canApplyDelayed(reportField, sampleAt)))) {
                        throw new SupersededSample();
                    }
                    ShadowUpdateResult update = applyToShadow(shadow, deviceId, point, result, source);
                    return new Mutation<>(update, shouldMarkDirty ? DirtyChange.ADD : DirtyChange.KEEP);
                });
        return updateResult != null ? updateResult : ShadowUpdateResult.EMPTY;
    }

    /**
     * 处理当前业务流程。
     */
    private ShadowUpdateResult applyToShadow(DeviceShadow shadow,
                                             String deviceId,
                                             DataPoint point,
                                             ProcessResult result, AcquisitionSource source) {
        boolean changeTriggered = false;
        EventInfo eventInfo = null;
        String field = point.getReportField();

        if (field != null && !field.isBlank() && point.isReportEnabled()) {
            QualityEnum qualityEnum = QualityEnum.fromCode(result.getQuality());
            ValueMeta meta = new ValueMeta(
                    result.getFinalValue(),
                    System.currentTimeMillis(),
                    qualityEnum.getText(),
                    metadataToString(result.getMetadata(), "source"),
                    System.currentTimeMillis(),
                    stableValueMetadata(result)
            );
            shadow.update(field, meta, point, source);
            changeTriggered = shouldTriggerChange(shadow, point, result, field);
        }

        if (point.isEventReportingEnabled()) {
            String eventFieldKey = field != null
                    ? field
                    : Optional.ofNullable(point.getPointCode()).orElse(point.getPointId());
            eventInfo = evaluateEvent(shadow, point, result, eventFieldKey);
        }
        return new ShadowUpdateResult(changeTriggered, eventInfo);
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean shouldTriggerChange(DeviceShadow shadow,
                                        DataPoint point,
                                        ProcessResult result,
                                        String field) {
        if (field == null || !point.isChangeTriggerEnabled()) {
            return false;
        }

        Double threshold = point.getChangeThreshold();
        if (threshold == null || threshold <= 0) {
            return false;
        }

        Double lastReported = toDouble(shadow.getLastReportedValue(field));
        Double current = toDouble(result.getFinalValue());
        if (lastReported == null || current == null) {
            return false;
        }
        if (Math.abs(current - lastReported) < threshold) {
            return false;
        }

        long now = System.currentTimeMillis();
        long minInterval = point.getChangeMinIntervalMs(reportProperties.getMinReportIntervalMs());
        String changeKey = field + ":change";
        if (now - shadow.getLastChangeTriggerAt(changeKey) < minInterval) {
            return false;
        }
        shadow.markChangeTrigger(changeKey, now);
        return true;
    }

    /**
     * 执行当前业务逻辑。
     */
    private EventInfo evaluateEvent(DeviceShadow shadow,
                                    DataPoint point,
                                    ProcessResult result,
                                    String fieldKey) {
        long now = System.currentTimeMillis();
        long minInterval = point.getEventMinIntervalMs(reportProperties.getEventMinIntervalMs());

        EventInfo info = evaluateProcessResultEvent(result);
        if (info == null) {
            return null;
        }

        String eventType = info.eventType() != null ? info.eventType() : "EVENT";
        String eventKey = (fieldKey != null ? fieldKey : point.getPointId()) + "|" + eventType;
        if (now - shadow.getLastEventTriggerAt(eventKey) < minInterval) {
            return null;
        }

        String signatureBase = eventType + ":" + Objects.hash(info.message(), info.ruleId(), info.ruleName());
        if (now - shadow.getLastEventSignatureAt(signatureBase) < minInterval) {
            return null;
        }

        shadow.markEventTrigger(eventKey, now);
        shadow.markEventSignature(signatureBase, now);
        return info;
    }

    /**
     * 执行当前业务逻辑。
     */
    private EventInfo evaluateProcessResultEvent(ProcessResult result) {
        Map<String, Object> metadata = result.getMetadata();
        if (metadata != null) {
            Object eventFlag = metadata.get(ShadowDocumentKeys.EVENT_TRIGGERED);
            if (eventFlag instanceof Boolean bool && bool) {
                return new EventInfo(
                        metadataToString(metadata, CommonMapKeys.RULE_ID),
                        metadataToString(metadata, CommonMapKeys.RULE_NAME),
                        String.valueOf(metadata.getOrDefault(ShadowDocumentKeys.EVENT_LEVEL, "WARNING")),
                        String.valueOf(metadata.getOrDefault(ShadowDocumentKeys.EVENT_MESSAGE, result.getMessage())),
                        String.valueOf(metadata.getOrDefault(CommonMapKeys.EVENT_TYPE, "EVENT")));
            }
            if (metadata.get(CommonMapKeys.EVENT_TYPE) != null) {
                return new EventInfo(
                        metadataToString(metadata, CommonMapKeys.RULE_ID),
                        metadataToString(metadata, CommonMapKeys.RULE_NAME),
                        String.valueOf(metadata.getOrDefault(ShadowDocumentKeys.EVENT_LEVEL, "INFO")),
                        String.valueOf(metadata.getOrDefault(ShadowDocumentKeys.EVENT_MESSAGE, result.getMessage())),
                        String.valueOf(metadata.get(CommonMapKeys.EVENT_TYPE)));
            }
        }

        if (!result.isSuccess() || result.getQuality() < QualityEnum.WARNING.getCode()) {
            return new EventInfo(null, null, "WARNING",
                    result.getMessage() != null ? result.getMessage() : "quality degraded",
                    "QUALITY");
        }
        return null;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String metadataToString(Map<String, Object> metadata, String key) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get(key);
        return value != null ? value.toString() : null;
    }

    /**
     * 解析或转换业务数据。
     */
    private Double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text) {
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    public DeviceShadow getShadow(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return null;
        }
        synchronized (mutationLock(deviceId)) {
            DeviceShadow shadow = shadows.get(deviceId);
            if (isReliableCommitAvailable()) {
                DeviceShadow restored = readReliableShadow(deviceId).shadow();
                publishLocal(deviceId, restored);
                return restored;
            }
            if (shadow != null) {
                return shadow;
            }
            DeviceShadow restored = loadShadow(deviceId);
            if (restored != null) shadows.put(deviceId, restored);
            return restored;
        }
    }

    public Set<String> getDirtyDevices() {
        if (isReliableCommitAvailable()) {
            // 可靠模式下持久 dirty 集合为唯一依据，不能将进程内过期缓存并入。
            Set<String> members = stringRedisTemplate.opsForSet().members(dirtySetKey());
            if (members == null) {
                throw new IllegalStateException("shadow dirty index read failed");
            }
            return Collections.unmodifiableSet(new java.util.LinkedHashSet<>(members));
        }
        Set<String> devices = new java.util.LinkedHashSet<>(dirtyDevices);
        devices.addAll(loadPersistedDirtyDevices());
        return Collections.unmodifiableSet(devices);
    }

    /** 非可靠调用保留显式清理；可靠模式下只回收无有效样本的 dirty 项。 */
    public void clearDirty(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return;
        }
        synchronized (mutationLock(deviceId)) {
            if (!isReliableCommitAvailable()) {
                dirtyDevices.remove(deviceId);
                removePersistedDirty(deviceId);
                return;
            }
            for (int attempt = 0; attempt < shadowMergeAttempts(); attempt++) {
                PersistedShadow current = readReliableShadow(deviceId);
                if (current.shadow() != null && !current.shadow().isEmpty()) {
                    publishLocal(deviceId, current.shadow());
                    return;
                }
                try {
                    persistReliable(deviceId, current, "keep", null, DirtyChange.REMOVE);
                    publishLocal(deviceId, current.shadow());
                    return;
                } catch (ShadowVersionConflictException e) {
                    if (attempt + 1 == shadowMergeAttempts()) throw e;
                }
            }
        }
    }

    /** 旧直发模式确认窗口；可靠 Outbox 必须使用 commitOutbox。 */
    public void markReportedWindowCommitted(String deviceId, long windowStart, long windowEnd) {
        mutateShadow(deviceId, false, shadowMergeAttempts(), ShadowDocumentKeys.REPORTED_UPDATE_ACTION, shadow -> {
            if (shadow.allLatestValuesReported() && windowEnd >= shadow.getLastWindowEnd()) {
                shadow.markReportedWindowCommitted(System.currentTimeMillis(), windowStart, windowEnd);
                return new Mutation<Void>(null, DirtyChange.REMOVE);
            }
            return new Mutation<Void>(null, DirtyChange.KEEP);
        });
    }

    /** 兼容无快照身份的非可靠直发模式。 */
    public void markReportedValuesChunk(String deviceId, Map<String, Object> properties) {
        mutateShadow(deviceId, false, shadowMergeAttempts(), ShadowDocumentKeys.REPORTED_UPDATE_ACTION, shadow -> {
            shadow.markReportedValues(properties);
            return new Mutation<Void>(null, DirtyChange.KEEP);
        });
    }

    /** 兼容历史调用；可靠 Outbox 不允许使用此入口替代带身份的确认。 */
    public void markOutboxReported(String deviceId, Map<String, Object> properties,
                                   long windowStart, long windowEnd, boolean allowWindowCommit) {
        mutateShadow(deviceId, false, shadowMergeAttempts(), ShadowDocumentKeys.REPORTED_UPDATE_ACTION, shadow -> {
            shadow.markReportedValues(properties);
            if (allowWindowCommit && shadow.allLatestValuesReported() && windowEnd >= shadow.getLastWindowEnd()) {
                shadow.markReportedWindowCommitted(System.currentTimeMillis(), windowStart, windowEnd);
                return new Mutation<Void>(null, DirtyChange.REMOVE);
            }
            return new Mutation<Void>(null, DirtyChange.KEEP);
        });
    }

    /** 是否具备可靠 Outbox 提交的持久化原子 CAS 能力，而非网络连通性证明。 */
    public boolean isReliableCommitAvailable() {
        return redisCasEnabled();
    }

    /**
     * 只确认同一生命周期内有效的字段快照；读取或写入失败必须向调用方传播，
     * 让已确认的 Outbox 消息继续停留在待本地提交状态。
     */
    void commitOutbox(String messageId, long messageCreatedAt, String localDeviceId,
                             long shadowCreatedAt, long snapshotVersion, Map<String, Object> properties,
                             long windowStart, long windowEnd, boolean allowWindowCommit) {
        commitOutboxInternal(messageId, messageCreatedAt, localDeviceId, shadowCreatedAt, snapshotVersion,
                properties, windowStart, windowEnd, allowWindowCommit, null, false);
    }

    public void commitOutbox(String messageId, long messageCreatedAt, String localDeviceId,
                             long shadowCreatedAt, long snapshotVersion, Map<String, Object> properties,
                             long windowStart, long windowEnd, boolean allowWindowCommit, String lifecycleId) {
        commitOutboxInternal(messageId, messageCreatedAt, localDeviceId, shadowCreatedAt, snapshotVersion,
                properties, windowStart, windowEnd, allowWindowCommit, lifecycleId, true);
    }

    private void commitOutboxInternal(String messageId, long messageCreatedAt, String localDeviceId,
                             long shadowCreatedAt, long snapshotVersion, Map<String, Object> properties,
                             long windowStart, long windowEnd, boolean allowWindowCommit, String lifecycleId,
                             boolean guardPendingIndex) {
        if (!isReliableCommitAvailable()) {
            throw new IllegalStateException("shadow reliable commit unavailable");
        }
        if (messageId == null || messageId.isBlank() || localDeviceId == null || localDeviceId.isBlank()) {
            throw new IllegalArgumentException("shadow commit identity required");
        }
        mutateShadow(localDeviceId, false, shadowMergeAttempts(), ShadowDocumentKeys.REPORTED_UPDATE_ACTION,
                guardPendingIndex ? messageId : null, shadow -> {
            long actualGeneration = shadow.getCreatedAt();
            boolean sameGeneration = lifecycleId != null ? lifecycleId.equals(shadow.getLifecycleId())
                    : actualGeneration > 0 && (shadowCreatedAt > 0
                    ? shadowCreatedAt == actualGeneration
                    : shadowCreatedAt == 0 && messageCreatedAt > actualGeneration);
            boolean propertySnapshot = sameGeneration && snapshotVersion > 0
                    && snapshotVersion <= shadow.currentVersion();
            // 无版本事件只解除最后一条积压，不提供任何字段或窗口确认；收尾仅依赖当前影子已持久的证据。
            boolean eventOnly = snapshotVersion == 0 && (properties == null || properties.isEmpty())
                    && ((lifecycleId == null && shadowCreatedAt == 0) || sameGeneration);
            if (!propertySnapshot && !eventOnly) {
                return new Mutation<Void>(null, DirtyChange.KEEP);
            }
            if (propertySnapshot && properties != null && !properties.isEmpty()) {
                shadow.commitFields(snapshotVersion, properties);
                shadow.acceptWindow(windowStart, windowEnd);
            }
            if (allowWindowCommit && !shadow.isEmpty() && shadow.allLatestSamplesCommitted()
                    && shadow.getAcceptedWindowEnd() > 0
                    && shadow.getAcceptedWindowEnd() >= shadow.getLastWindowEnd()) {
                shadow.markReportedWindowCommitted(System.currentTimeMillis(),
                        shadow.getAcceptedWindowStart(), shadow.getAcceptedWindowEnd());
                return new Mutation<Void>(null, DirtyChange.REMOVE);
            }
            return new Mutation<Void>(null, DirtyChange.KEEP);
        });
    }

    /** 删除影子及 dirty 索引时也使用原始文档 CAS，避免删除并发重建的生命周期。 */
    public void removeShadow(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return;
        }
        synchronized (mutationLock(deviceId)) {
            if (!isReliableCommitAvailable()) {
                shadows.remove(deviceId);
                clearDirty(deviceId);
                deletePersistedShadow(deviceId);
                return;
            }
            PersistedShadow original = readReliableShadow(deviceId);
            PersistedShadow current = original;
            for (int attempt = 0; attempt < shadowMergeAttempts(); attempt++) {
                try {
                    persistReliable(deviceId, current, "delete", null, DirtyChange.REMOVE);
                    publishLocal(deviceId, null);
                    return;
                } catch (ShadowVersionConflictException e) {
                    if (attempt + 1 == shadowMergeAttempts()) throw e;
                    current = readReliableShadow(deviceId);
                    if (original.shadow() == null || current.shadow() == null
                            || original.shadow().getCreatedAt() != current.shadow().getCreatedAt()
                            || !Objects.equals(original.shadow().getLifecycleId(), current.shadow().getLifecycleId())) {
                        publishLocal(deviceId, current.shadow());
                        return;
                    }
                }
            }
        }
    }

    public Map<String, Object> getShadowDocument(String deviceId) {
        DeviceShadow shadow = getShadow(deviceId);
        return shadow == null ? null : buildShadowDocument(shadow);
    }

    public Map<String, Object> getShadowDelta(String deviceId) {
        DeviceShadow shadow = getShadow(deviceId);
        if (shadow == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(CommonMapKeys.DEVICE_ID, shadow.getDeviceId());
        result.put(ShadowDocumentKeys.VERSION, shadow.currentVersion());
        result.put(CommonMapKeys.TIMESTAMP, shadow.getUpdatedAt());
        result.put(ShadowDocumentKeys.DELTA, toValueMap(shadow.deltaSnapshot()));
        result.put(CommonMapKeys.METADATA, toMetaMap(shadow.deltaSnapshot()));
        return result;
    }

    public List<Map<String, Object>> getShadowHistory(String deviceId, int limit) {
        if (!shadowHistoryEnabled() || stringRedisTemplate == null || objectMapper == null
                || deviceId == null || deviceId.isBlank()) {
            return List.of();
        }
        int resolvedLimit = limit <= 0 ? 20 : Math.min(limit, 200);
        try {
            List<String> values = stringRedisTemplate.opsForList()
                    .range(historyKey(deviceId), 0, resolvedLimit - 1L);
            if (values == null || values.isEmpty()) {
                return List.of();
            }
            List<Map<String, Object>> history = new ArrayList<>();
            for (String value : values) {
                Map<String, Object> item = toMap(value);
                if (!item.isEmpty()) {
                    history.add(item);
                }
            }
            return history;
        } catch (Exception e) {
            log.warn("查询设备影子历史失败 设备={} err={}", deviceId, e.getMessage());
            return List.of();
        }
    }

    public Map<String, Object> updateDesired(String deviceId, Map<String, Object> desiredValues, String source) {
        return updateDesired(deviceId, desiredValues, source, null);
    }

    public Map<String, Object> updateDesired(String deviceId, Map<String, Object> desiredValues,
                                             String source, Long expectedVersion) {
        return mutateShadow(deviceId, true, desiredMergeAttempts(expectedVersion),
                ShadowDocumentKeys.DESIRED_UPDATE_ACTION, shadow -> {
                    checkVersion(shadow, expectedVersion);
                    shadow.updateDesired(desiredValues, source);
                    return new Mutation<>(buildShadowDocument(shadow), DirtyChange.KEEP);
                });
    }

    public Map<String, Object> clearDesired(String deviceId, Collection<String> fields) {
        return clearDesired(deviceId, fields, null);
    }

    public Map<String, Object> clearDesired(String deviceId, Collection<String> fields, Long expectedVersion) {
        return mutateShadow(deviceId, false, desiredMergeAttempts(expectedVersion),
                ShadowDocumentKeys.DESIRED_CLEAR_ACTION, shadow -> {
                    checkVersion(shadow, expectedVersion);
                    shadow.clearDesired(fields);
                    return new Mutation<>(buildShadowDocument(shadow), DirtyChange.KEEP);
                });
    }

    private int desiredMergeAttempts(Long expectedVersion) {
        return expectedVersion == null && shadowAutoMergeEnabled() ? shadowMergeAttempts() : 1;
    }

    private void checkVersion(DeviceShadow shadow, Long expectedVersion) {
        if (expectedVersion != null && shadow.currentVersion() != expectedVersion) {
            throw new ShadowVersionConflictException(expectedVersion, shadow.currentVersion());
        }
    }

    /** 所有持久 CAS 修改共用一个提交边界；候选变更不在 Redis 成功前发布到本地。 */
    private <T> T mutateShadow(String deviceId, boolean create, int attempts, String action,
                                Function<DeviceShadow, Mutation<T>> mutator) {
        return mutateShadow(deviceId, create, attempts, action, null, mutator);
    }

    private <T> T mutateShadow(String deviceId, boolean create, int attempts, String action,
                               String committingMessageId, Function<DeviceShadow, Mutation<T>> mutator) {
        if (deviceId == null || deviceId.isBlank()) {
            return null;
        }
        synchronized (mutationLock(deviceId)) {
            if (!isReliableCommitAvailable()) {
                DeviceShadow shadow = getShadow(deviceId);
                if (shadow == null) {
                    if (!create) return null;
                    shadow = new DeviceShadow(deviceId);
                }
                synchronized (shadow) {
                    long previousVersion = shadow.currentVersion();
                    Mutation<T> mutation = mutator.apply(shadow);
                    persistDocument(deviceId, buildPersistentDocument(shadow),
                            previousVersion != shadow.currentVersion() ? action : null);
                    publishLocal(deviceId, shadow);
                    if (mutation.dirty() == DirtyChange.ADD) markDirty(deviceId);
                    if (mutation.dirty() == DirtyChange.REMOVE) clearDirty(deviceId);
                    return mutation.value();
                }
            }
            for (int attempt = 0; attempt < attempts; attempt++) {
                PersistedShadow current = readReliableShadow(deviceId);
                DeviceShadow candidate = current.shadow();
                if (candidate == null && !create) {
                    publishLocal(deviceId, null);
                    return null;
                }
                if (candidate == null) candidate = new DeviceShadow(deviceId);
                long previousVersion = candidate.currentVersion();
                String previousLifecycle = candidate.getLifecycleId();
                if (create) candidate.ensureLifecycleIdentity();
                Mutation<T> mutation = mutator.apply(candidate);
                boolean changed = current.raw() == null || candidate.currentVersion() != previousVersion
                        || !Objects.equals(previousLifecycle, candidate.getLifecycleId());
                try {
                    if (changed || mutation.dirty() != DirtyChange.KEEP
                            || ShadowDocumentKeys.DESIRED_UPDATE_ACTION.equals(action)
                            || ShadowDocumentKeys.DESIRED_CLEAR_ACTION.equals(action)) {
                        persistReliable(deviceId, current, changed ? "write" : "keep",
                                changed ? buildPersistentDocument(candidate) : null, mutation.dirty(), committingMessageId);
                    }
                    publishLocal(deviceId, candidate);
                    if (changed && shouldRecordHistory(action, previousVersion, candidate.currentVersion())) {
                        appendShadowHistory(deviceId, action, buildShadowDocument(candidate), previousVersion);
                    }
                    return mutation.value();
                } catch (ShadowVersionConflictException e) {
                    if (attempt + 1 == attempts) throw e;
                }
            }
            throw new IllegalStateException("shadow CAS attempts exhausted");
        }
    }

    private void publishLocal(String deviceId, DeviceShadow shadow) {
        if (shadow == null) {
            shadows.remove(deviceId);
        } else {
            shadows.put(deviceId, shadow);
        }
    }

    private enum DirtyChange {
        KEEP("keep"), ADD("add"), REMOVE("remove");

        private final String command;
        DirtyChange(String command) { this.command = command; }
    }

    private record Mutation<T>(T value, DirtyChange dirty) { }

    private record PersistedShadow(String raw, DeviceShadow shadow) { }

    /**
     * 创建并返回业务对象。
     */
    private Map<String, Object> buildShadowDocument(DeviceShadow shadow) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put(CommonMapKeys.DEVICE_ID, shadow.getDeviceId());
        doc.put(ShadowDocumentKeys.VERSION, shadow.currentVersion());
        doc.put(CommonMapKeys.TIMESTAMP, shadow.getUpdatedAt());
        doc.put(ShadowDocumentKeys.CREATED_AT, shadow.getCreatedAt());
        doc.put(ShadowDocumentKeys.LAST_REPORT_AT, shadow.getLastReportAt());
        doc.put(ShadowDocumentKeys.LAST_WINDOW_START, shadow.getLastWindowStart());
        doc.put(ShadowDocumentKeys.LAST_WINDOW_END, shadow.getLastWindowEnd());

        Map<String, Object> state = new LinkedHashMap<>();
        state.put(ShadowDocumentKeys.REPORTED, toValueMap(shadow.snapshot()));
        state.put(ShadowDocumentKeys.DESIRED, toValueMap(shadow.desiredSnapshot()));
        state.put(ShadowDocumentKeys.DELTA, toValueMap(shadow.deltaSnapshot()));
        state.put(ShadowDocumentKeys.LAST_REPORTED, new LinkedHashMap<>(shadow.snapshotLastReportedValues()));
        doc.put(ShadowDocumentKeys.STATE, state);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ShadowDocumentKeys.REPORTED, toMetaMap(shadow.snapshot()));
        metadata.put(ShadowDocumentKeys.DESIRED, toMetaMap(shadow.desiredSnapshot()));
        doc.put(CommonMapKeys.METADATA, metadata);

        return doc;
    }

    /**
     * 解析或转换业务数据。
     */
    private Map<String, Object> publicDocument(Map<String, Object> document) {
        Map<String, Object> result = new LinkedHashMap<>(document);
        result.remove(ShadowDocumentKeys.LATEST_SAMPLE_VERSIONS);
        result.remove(ShadowDocumentKeys.COMMITTED_SAMPLE_VERSIONS);
        result.remove(ShadowDocumentKeys.LIFECYCLE_ID);
        result.remove(ShadowDocumentKeys.ACCEPTED_WINDOW_START);
        result.remove(ShadowDocumentKeys.ACCEPTED_WINDOW_END);
        return result;
    }

    private Map<String, Object> buildPersistentDocument(DeviceShadow shadow) {
        Map<String, Object> document = buildShadowDocument(shadow);
        document.put(ShadowDocumentKeys.LATEST_SAMPLE_VERSIONS, shadow.snapshotLatestSampleVersions());
        document.put(ShadowDocumentKeys.COMMITTED_SAMPLE_VERSIONS, shadow.snapshotCommittedSampleVersions());
        document.put(ShadowDocumentKeys.LIFECYCLE_ID, shadow.getLifecycleId());
        document.put(ShadowDocumentKeys.ACCEPTED_WINDOW_START, shadow.getAcceptedWindowStart());
        document.put(ShadowDocumentKeys.ACCEPTED_WINDOW_END, shadow.getAcceptedWindowEnd());
        return document;
    }

    private Map<String, Object> toValueMap(Map<String, ValueMeta> metas) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (metas == null) {
            return values;
        }
        metas.forEach((field, meta) -> {
            if (field != null && meta != null) {
                values.put(field, meta.getValue());
            }
        });
        return values;
    }

    /**
     * 解析或转换业务数据。
     */
    private Map<String, Object> toMetaMap(Map<String, ValueMeta> metas) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (metas == null) {
            return values;
        }
        metas.forEach((field, meta) -> {
            if (field == null || meta == null) {
                return;
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put(CommonMapKeys.TIMESTAMP, meta.getTimestamp());
            metadata.put(ShadowDocumentKeys.UPDATED_AT, meta.getUpdatedAt());
            if (meta.getQuality() != null) {
                metadata.put(CommonMapKeys.QUALITY, meta.getQuality());
            }
            if (meta.getSource() != null) {
                metadata.put(CommonMapKeys.SOURCE, meta.getSource());
            }
            if (meta.getMetadata() != null && !meta.getMetadata().isEmpty()) {
                metadata.put(ShadowDocumentKeys.VALUE_METADATA, meta.getMetadata());
            }
            values.put(field, metadata);
        });
        return values;
    }

    /** 严格读取可靠提交的依据，不能把读取或反序列化异常当作影子不存在。 */
    private PersistedShadow readReliableShadow(String deviceId) {
        try {
            String raw = stringRedisTemplate.opsForValue().get(shadowKey(deviceId));
            if (raw == null) {
                return new PersistedShadow(null, null);
            }
            Map<String, Object> document = toMap(objectMapper.readValue(raw, Object.class));
            Long version = asLong(document.get(ShadowDocumentKeys.VERSION));
            if (document.isEmpty() || version == null || version < 0
                    || !deviceId.equals(asString(document.get(CommonMapKeys.DEVICE_ID)))
                    || toMap(document.get(ShadowDocumentKeys.STATE)).isEmpty()) {
                throw new IllegalStateException("invalid persisted shadow document: " + deviceId);
            }
            DeviceShadow shadow = restoreShadow(deviceId, document);
            shadow.inheritRuntime(shadows.get(deviceId));
            return new PersistedShadow(raw, shadow);
        } catch (Exception e) {
            throw new IllegalStateException("shadow read failed: " + deviceId, e);
        }
    }

    private void persistReliable(String deviceId, PersistedShadow expected, String operation,
                                  Map<String, Object> document, DirtyChange dirtyChange) {
        persistReliable(deviceId, expected, operation, document, dirtyChange, null);
    }

    private void persistReliable(String deviceId, PersistedShadow expected, String operation,
                                 Map<String, Object> document, DirtyChange dirtyChange, String committingMessageId) {
        try {
            String payload = document == null ? "" : objectMapper.writeValueAsString(document);
            List<byte[]> params = new ArrayList<>();
            params.add(bytes(shadowKey(deviceId)));
            params.add(bytes(dirtySetKey()));
            boolean guardWindow = committingMessageId != null && dirtyChange == DirtyChange.REMOVE;
            if (guardWindow) params.add(bytes(CloudOutboxRedisKeys.device(reportProperties, deviceId)));
            int keyCount = params.size();
            Collections.addAll(params, bytes(expected.raw() == null ? "0" : "1"),
                    bytes(expected.raw() == null ? "" : expected.raw()), bytes(operation),
                    bytes(String.valueOf(shadowTtlMillis())), bytes(payload), bytes(dirtyChange.command), bytes(deviceId));
            if (guardWindow) params.add(bytes(committingMessageId));
            Object result = stringRedisTemplate.execute((RedisCallback<Object>) connection -> connection.eval(
                    bytes(SHADOW_CAS_SCRIPT), ReturnType.MULTI, keyCount, params.toArray(byte[][]::new)));
            CasResult cas = parseCasResult(result);
            if (!cas.success()) {
                if (cas.actualVersion() == null) {
                    throw new IllegalStateException("shadow CAS returned no result");
                }
                throw new ShadowVersionConflictException(expected.shadow() == null ? 0 :
                        // 候选对象可能已经被修改，冲突诊断应取原始文档中的版本。
                        Optional.ofNullable(asLong(toMap(expected.raw()).get(ShadowDocumentKeys.VERSION))).orElse(0L),
                        cas.actualVersion());
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("shadow CAS failed: " + deviceId, e);
        }
    }

    private byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 写入或持久化业务数据。
     */
    private void persistDocument(String deviceId, Map<String, Object> document, String action) {
        if (!shadowPersistenceEnabled() || deviceId == null || document == null) {
            return;
        }
        long ttlMs = shadowTtlMillis();
        long baseVersion = Optional.ofNullable(asLong(document.get(ShadowDocumentKeys.VERSION))).orElse(0L) - 1;
        try {
            if (stringRedisTemplate != null && objectMapper != null) {
                String payload = objectMapper.writeValueAsString(document);
                if (ttlMs > 0) {
                    stringRedisTemplate.opsForValue().set(shadowKey(deviceId), payload, ttlMs, TimeUnit.MILLISECONDS);
                } else {
                    stringRedisTemplate.opsForValue().set(shadowKey(deviceId), payload);
                }
                if (shouldRecordHistory(action, baseVersion, asLong(document.get(ShadowDocumentKeys.VERSION)))) {
                    appendShadowHistory(deviceId, action, publicDocument(document), Math.max(0, baseVersion));
                }
                return;
            }
            if (redisTemplate == null) {
                return;
            }
            if (ttlMs > 0) {
                redisTemplate.opsForValue().set(shadowKey(deviceId), document, ttlMs, TimeUnit.MILLISECONDS);
            } else {
                redisTemplate.opsForValue().set(shadowKey(deviceId), document);
            }
            if (shouldRecordHistory(action, baseVersion, asLong(document.get(ShadowDocumentKeys.VERSION)))) {
                appendShadowHistory(deviceId, action, publicDocument(document), Math.max(0, baseVersion));
            }
        } catch (Exception e) {
            log.warn("设备影子持久化失败 设备={} err={}", deviceId, e.getMessage());
        }
    }

    /**
     * 查询并返回业务数据。
     */
    private DeviceShadow loadShadow(String deviceId) {
        if (!shadowPersistenceEnabled() || deviceId == null) {
            return null;
        }
        if (stringRedisTemplate != null) {
            try {
                String stored = stringRedisTemplate.opsForValue().get(shadowKey(deviceId));
                if (stored != null) {
                    Map<String, Object> document = toMap(stored);
                    if (!document.isEmpty()) {
                        return restoreShadow(deviceId, document);
                    }
                }
            } catch (Exception e) {
                log.warn("设备影子字符串格式恢复失败 设备={} err={}", deviceId, e.getMessage());
            }
        }
        if (redisTemplate != null) {
            try {
                Object stored = redisTemplate.opsForValue().get(shadowKey(deviceId));
                if (stored == null) {
                    return null;
                }
                Map<String, Object> document = toMap(stored);
                if (document.isEmpty()) {
                    return null;
                }
                return restoreShadow(deviceId, document);
            } catch (Exception e) {
                log.warn("设备影子恢复失败 设备={} err={}", deviceId, e.getMessage());
            }
        }
        return null;
    }

    /**
     * 执行当前业务逻辑。
     */
    private DeviceShadow restoreShadow(String fallbackDeviceId, Map<String, Object> document) {
        String deviceId = asString(document.get(CommonMapKeys.DEVICE_ID));
        Long createdAt = asLong(document.get(ShadowDocumentKeys.CREATED_AT));
        DeviceShadow shadow = new DeviceShadow(deviceId != null ? deviceId : fallbackDeviceId,
                createdAt != null ? createdAt : 0L);
        shadow.setLifecycleId(asString(document.get(ShadowDocumentKeys.LIFECYCLE_ID)));
        shadow.setAcceptedWindowStart(Optional.ofNullable(asLong(document.get(ShadowDocumentKeys.ACCEPTED_WINDOW_START))).orElse(0L));
        shadow.setAcceptedWindowEnd(Optional.ofNullable(asLong(document.get(ShadowDocumentKeys.ACCEPTED_WINDOW_END))).orElse(0L));
        Long version = asLong(document.get(ShadowDocumentKeys.VERSION));
        if (version != null) {
            shadow.restoreVersion(version);
        }
        Long updatedAt = asLong(document.get(CommonMapKeys.TIMESTAMP));
        if (updatedAt != null) {
            shadow.setUpdatedAt(updatedAt);
        }
        Long lastReportAt = asLong(document.get(ShadowDocumentKeys.LAST_REPORT_AT));
        if (lastReportAt != null) {
            shadow.setLastReportAt(lastReportAt);
        }
        Long lastWindowStart = asLong(document.get(ShadowDocumentKeys.LAST_WINDOW_START));
        Long lastWindowEnd = asLong(document.get(ShadowDocumentKeys.LAST_WINDOW_END));
        if (lastWindowStart != null && lastWindowEnd != null) {
            shadow.setLastWindow(lastWindowStart, lastWindowEnd);
        }

        Map<String, Object> state = toMap(document.get(ShadowDocumentKeys.STATE));
        Map<String, Object> metadata = toMap(document.get(CommonMapKeys.METADATA));
        restoreValues(shadow, state.get(ShadowDocumentKeys.REPORTED), toMap(metadata.get(ShadowDocumentKeys.REPORTED)), true);
        restoreValues(shadow, state.get(ShadowDocumentKeys.DESIRED), toMap(metadata.get(ShadowDocumentKeys.DESIRED)), false);
        shadow.restoreLastReportedValues(toMap(state.get(ShadowDocumentKeys.LAST_REPORTED)));
        shadow.restoreSampleVersions(toVersionMap(document.get(ShadowDocumentKeys.LATEST_SAMPLE_VERSIONS), shadow.currentVersion()),
                toVersionMap(document.get(ShadowDocumentKeys.COMMITTED_SAMPLE_VERSIONS), shadow.currentVersion()));
        return shadow;
    }

    /**
     * 执行当前业务逻辑。
     */
    private Map<String, Long> toVersionMap(Object value, long currentVersion) {
        Map<String, Long> versions = new LinkedHashMap<>();
        toMap(value).forEach((field, raw) -> {
            Long version = asLong(raw);
            if (version != null && version > 0 && version <= currentVersion) {
                versions.put(field, version);
            }
        });
        return versions;
    }

    private void restoreValues(DeviceShadow shadow,
                               Object valuesObject,
                               Map<String, Object> metadata,
                               boolean reported) {
        Map<String, Object> values = toMap(valuesObject);
        values.forEach((field, value) -> {
            Map<String, Object> metaMap = toMap(metadata.get(field));
            long timestamp = Optional.ofNullable(asLong(metaMap.get(CommonMapKeys.TIMESTAMP))).orElse(shadow.getUpdatedAt());
            long updatedAt = Optional.ofNullable(asLong(metaMap.get(ShadowDocumentKeys.UPDATED_AT))).orElse(timestamp);
            String quality = asString(metaMap.get(CommonMapKeys.QUALITY));
            String source = asString(metaMap.get(CommonMapKeys.SOURCE));
            ValueMeta meta = new ValueMeta(
                    value,
                    timestamp,
                    quality,
                    source,
                    updatedAt,
                    toMap(metaMap.get(ShadowDocumentKeys.VALUE_METADATA))
            );
            if (reported) {
                shadow.restoreReported(field, meta);
            } else {
                shadow.restoreDesired(field, meta);
            }
        });
    }

    /**
     * 执行当前业务逻辑。
     */
    private Map<String, Object> stableValueMetadata(ProcessResult result) {
        Map<String, Object> metadata = result != null ? result.getMetadata() : null;
        if (metadata == null || metadata.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> stable = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (key != null && STABLE_VALUE_METADATA_KEYS.contains(key) && value != null) {
                stable.put(key, value);
            }
        });
        return stable;
    }

    /**
     * 清理或删除业务数据。
     */
    private void deletePersistedShadow(String deviceId) {
        if (deviceId == null) {
            return;
        }
        try {
            if (stringRedisTemplate != null) {
                stringRedisTemplate.delete(shadowKey(deviceId));
            }
            if (redisTemplate != null) {
                redisTemplate.delete(shadowKey(deviceId));
            }
        } catch (Exception e) {
            log.warn("删除设备影子持久化数据失败 设备={} err={}", deviceId, e.getMessage());
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private String shadowKey(String deviceId) {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        String prefix = shadow == null ? DEFAULT_SHADOW_KEY_PREFIX : shadow.getKeyPrefix();
        if (prefix == null || prefix.isBlank()) {
            prefix = DEFAULT_SHADOW_KEY_PREFIX;
        }
        return prefix + deviceId;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String historyKey(String deviceId) {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        String prefix = shadow == null ? DEFAULT_SHADOW_KEY_PREFIX + "history:" : shadow.getHistoryKeyPrefix();
        if (prefix == null || prefix.isBlank()) {
            prefix = DEFAULT_SHADOW_KEY_PREFIX + "history:";
        }
        return prefix + deviceId;
    }

    /**
     * 记录或统计业务状态。
     */
    private void markDirty(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return;
        }
        dirtyDevices.add(deviceId);
        try {
            if (stringRedisTemplate != null && shadowPersistenceEnabled()) {
                stringRedisTemplate.opsForSet().add(dirtySetKey(), deviceId);
                long ttlMs = shadowTtlMillis();
                if (ttlMs > 0) {
                    stringRedisTemplate.expire(dirtySetKey(), ttlMs, TimeUnit.MILLISECONDS);
                }
                return;
            }
            if (redisTemplate != null && shadowPersistenceEnabled()) {
                redisTemplate.opsForSet().add(dirtySetKey(), deviceId);
                long ttlMs = shadowTtlMillis();
                if (ttlMs > 0) {
                    redisTemplate.expire(dirtySetKey(), ttlMs, TimeUnit.MILLISECONDS);
                }
            }
        } catch (Exception e) {
            log.warn("标记影子 dirty 设备失败，设备={} err={}", deviceId, e.getMessage());
        }
    }

    /**
     * 查询并返回业务数据。
     */
    private Set<String> loadPersistedDirtyDevices() {
        if (!shadowPersistenceEnabled()) {
            return Collections.emptySet();
        }
        try {
            if (stringRedisTemplate != null) {
                Set<String> members = stringRedisTemplate.opsForSet().members(dirtySetKey());
                return members != null ? members : Collections.emptySet();
            }
            if (redisTemplate != null) {
                Set<Object> members = redisTemplate.opsForSet().members(dirtySetKey());
                if (members == null || members.isEmpty()) {
                    return Collections.emptySet();
                }
                Set<String> values = new java.util.LinkedHashSet<>();
                for (Object member : members) {
                    if (member != null) {
                        values.add(String.valueOf(member));
                    }
                }
                return values;
            }
        } catch (Exception e) {
            log.warn("加载影子 dirty 设备集合失败，err={}", e.getMessage());
        }
        return Collections.emptySet();
    }

    /**
     * 清理或删除业务数据。
     */
    private void removePersistedDirty(String deviceId) {
        try {
            if (stringRedisTemplate != null) {
                stringRedisTemplate.opsForSet().remove(dirtySetKey(), deviceId);
            }
            if (redisTemplate != null) {
                redisTemplate.opsForSet().remove(dirtySetKey(), deviceId);
            }
        } catch (Exception e) {
            log.warn("移除影子 dirty 设备失败，设备={} err={}", deviceId, e.getMessage());
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private String dirtySetKey() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        if (shadow == null || shadow.getKeyPrefix() == null || shadow.getKeyPrefix().isBlank()) {
            return DEFAULT_DIRTY_SET_KEY;
        }
        return shadow.getKeyPrefix() + "dirty";
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean redisCasEnabled() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        return shadowPersistenceEnabled()
                && shadow != null
                && shadow.isCasEnabled()
                && stringRedisTemplate != null
                && objectMapper != null;
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean shadowAutoMergeEnabled() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        return shadow == null || shadow.isAutoMergeEnabled();
    }

    /**
     * 执行当前业务逻辑。
     */
    private int shadowMergeAttempts() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        int retries = shadow == null ? 2 : Math.max(0, shadow.getMergeRetryTimes());
        return retries + 1;
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean shadowPersistenceEnabled() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        return shadow == null || shadow.isPersistenceEnabled();
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean shadowHistoryEnabled() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        return shadow != null && shadow.isHistoryEnabled();
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean shouldRecordHistory(String action, long baseVersion, Long nextVersion) {
        if (!shadowHistoryEnabled() || action == null || action.isBlank() || nextVersion == null) {
            return false;
        }
        if (!ShadowDocumentKeys.DESIRED_UPDATE_ACTION.equals(action) && !ShadowDocumentKeys.DESIRED_CLEAR_ACTION.equals(action)) {
            return false;
        }
        return nextVersion != baseVersion;
    }

    /**
     * 执行当前业务逻辑。
     */
    private long shadowTtlMillis() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        if (shadow == null || shadow.getTtlSeconds() <= 0) {
            return 0;
        }
        return TimeUnit.SECONDS.toMillis(shadow.getTtlSeconds());
    }

    /**
     * 执行当前业务逻辑。
     */
    private long shadowHistoryTtlSeconds() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        return shadow == null ? 0 : shadow.getHistoryTtlSeconds();
    }

    /**
     * 执行当前业务逻辑。
     */
    private int shadowHistoryMaxRecords() {
        ReportProperties.Shadow shadow = reportProperties.getShadow();
        return shadow == null ? 0 : shadow.getHistoryMaxRecords();
    }

    /**
     * 写入或持久化业务数据。
     */
    private void appendShadowHistory(String deviceId,
                                     String action,
                                     Map<String, Object> document,
                                     long baseVersion) {
        if (!shadowHistoryEnabled() || stringRedisTemplate == null || objectMapper == null
                || deviceId == null || document == null) {
            return;
        }
        try {
            Map<String, Object> history = new LinkedHashMap<>();
            history.put(CommonMapKeys.DEVICE_ID, deviceId);
            history.put(ShadowDocumentKeys.ACTION, action);
            history.put(ShadowDocumentKeys.BASE_VERSION, baseVersion);
            history.put(ShadowDocumentKeys.VERSION, document.get(ShadowDocumentKeys.VERSION));
            history.put(CommonMapKeys.TIMESTAMP, System.currentTimeMillis());
            history.put(ShadowDocumentKeys.DOCUMENT, document);

            String key = historyKey(deviceId);
            stringRedisTemplate.opsForList().leftPush(key, objectMapper.writeValueAsString(history));
            int maxRecords = shadowHistoryMaxRecords();
            if (maxRecords > 0) {
                stringRedisTemplate.opsForList().trim(key, 0, maxRecords - 1L);
            }
            long ttlSeconds = shadowHistoryTtlSeconds();
            if (ttlSeconds > 0) {
                stringRedisTemplate.expire(key, ttlSeconds, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            log.warn("记录设备影子历史失败 设备={} action={} err={}", deviceId, action, e.getMessage());
        }
    }

    /**
     * 解析或转换业务数据。
     */
    private CasResult parseCasResult(Object value) {
        if (value instanceof List<?> list && !list.isEmpty()) {
            Long success = asRedisLong(list.get(0));
            Long actualVersion = list.size() > 1 ? asRedisLong(list.get(1)) : null;
            return new CasResult(success != null && success == 1, actualVersion);
        }
        Long success = asRedisLong(value);
        return new CasResult(success != null && success == 1, null);
    }

    /**
     * 执行当前业务逻辑。
     */
    private Long asRedisLong(Object value) {
        if (value instanceof byte[] bytes) {
            return asLong(new String(bytes, StandardCharsets.UTF_8));
        }
        return asLong(value);
    }

    /**
     * 解析或转换业务数据。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                if (key != null) {
                    result.put(String.valueOf(key), item);
                }
            });
            return result;
        }
        if (value instanceof List<?> list && list.size() > 1 && list.get(1) instanceof Map<?, ?>) {
            return toMap(list.get(1));
        }
        if (value instanceof String text) {
            if (text.isBlank() || objectMapper == null) {
                return Collections.emptyMap();
            }
            try {
                return objectMapper.readValue(text, MAP_TYPE);
            } catch (Exception ignored) {
                try {
                    Object parsed = objectMapper.readValue(text, Object.class);
                    if (parsed != value) {
                        return toMap(parsed);
                    }
                } catch (Exception ignoredAgain) {
                    return Collections.emptyMap();
                }
            }
        }
        if (objectMapper != null && value != null) {
            try {
                return objectMapper.convertValue(value, MAP_TYPE);
            } catch (Exception ignored) {
                return Collections.emptyMap();
            }
        }
        return Collections.emptyMap();
    }

    /**
     * 执行当前业务逻辑。
     */
    private Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    /**
     * 定义当前模块的不可变数据记录。
     */
    public record ShadowUpdateResult(boolean changeTriggered, EventInfo eventInfo) {
        public static final ShadowUpdateResult EMPTY = new ShadowUpdateResult(false, null);
    }

    /**
     * 定义当前模块的不可变数据记录。
     */
    public record EventInfo(String ruleId,
                            String ruleName,
                            String level,
                            String message,
                            String eventType) {
    }

    /**
     * 定义当前模块的不可变数据记录。
     */
    private record CasResult(boolean success, Long actualVersion) {
    }

    /**
     * 表示当前模块的异常语义。
     */
    public static class ShadowVersionConflictException extends IllegalStateException {
        private final long expectedVersion;
        private final Long actualVersion;

        public ShadowVersionConflictException(long expectedVersion, Long actualVersion) {
            super("shadow version conflict: expected=" + expectedVersion + ", actual=" + actualVersion);
            this.expectedVersion = expectedVersion;
            this.actualVersion = actualVersion;
        }

        public long getExpectedVersion() { return expectedVersion; }
        public Long getActualVersion() { return actualVersion; }
    }
}
