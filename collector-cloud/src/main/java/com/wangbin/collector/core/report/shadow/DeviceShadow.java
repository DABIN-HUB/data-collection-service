package com.wangbin.collector.core.report.shadow;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.report.model.ReportData.AcquisitionSource;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 设备影子，保存设备最新属性、期望属性，以及上报/事件判断所需的运行态信息。
 */
@Data
public class DeviceShadow {

    private static final AtomicLong LAST_CREATION = new AtomicLong();
    /** 字段最新采样版本与已确认快照版本分别持久化，不能用全局确认版本替代。 */
    @Getter(AccessLevel.NONE)
    private final Map<String, Long> latestSampleVersions = new ConcurrentHashMap<>();
    /** 与最新字段同寿命；不持久化，不参与影子版本、脏标记或提交裁决。 */
    @Getter(AccessLevel.NONE)
    @lombok.ToString.Exclude
    private final transient Map<String, AcquisitionSource> sampleSources = new ConcurrentHashMap<>();
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    @lombok.ToString.Exclude
    private transient boolean explicitSampleVersions;
    @Getter(AccessLevel.NONE)
    private final Map<String, Long> committedSampleVersions = new ConcurrentHashMap<>();

    /** 设备 ID。 */
    private final String deviceId;

    /** 当前最新采集值，对应影子文档 state.reported。 */
    private final Map<String, ValueMeta> latest = new ConcurrentHashMap<>();

    /** 平台或接口下发的期望值，对应影子文档 state.desired。 */
    private final Map<String, ValueMeta> desired = new ConcurrentHashMap<>();

    /** reportField 到原始点位信息的映射，用于上报快照时补充 pointId/pointCode/pointName。 */
    private final Map<String, PointInfo> pointInfos = new ConcurrentHashMap<>();

    /** 最近一次成功上报的属性值，用于和当前采集值比较，判断是否触发变化上报。 */
    private final Map<String, Object> lastReportedValues = Collections.synchronizedMap(new LinkedHashMap<>());

    /** 每个字段上一次触发变化上报的时间，用于执行 changeMinIntervalMs 限频。 */
    private final Map<String, Long> lastChangeTriggerAt = new ConcurrentHashMap<>();

    /** 每个字段/事件类型上一次触发事件的时间，用于执行 eventMinIntervalMs 限频。 */
    private final Map<String, Long> lastEventTriggerAt = new ConcurrentHashMap<>();

    /** 相同事件签名上一次触发时间，用于避免同类事件在短时间内重复上报。 */
    private final Map<String, Long> eventSignatureTimes = new ConcurrentHashMap<>();

    /** 当前设备影子生成上报消息时使用的递增序号，写入上报 metadata.seq。 */
    @Setter(AccessLevel.NONE)
    private AtomicLong sequence = new AtomicLong(0);

    /** 影子版本号。采样、期望值及确认状态发生变更时递增。 */
    private final AtomicLong version = new AtomicLong(0);

    /** 这个设备影子第一次创建的时间，毫秒时间戳。 */
    private long createdAt;

    /** 持久生命周期身份，避免不同 JVM 同一毫秒创建影子时误认。 */
    private String lifecycleId;

    /** 已确认但尚未完成窗口推进的最大窗口证据。 */
    private long acceptedWindowStart;
    private long acceptedWindowEnd;

    /** 最近一次上报链路标记“已上报”的时间，不等于最近一次采集时间。 */
    private volatile long lastReportAt;

    /** 最近一次完成上报的聚合窗口开始时间，0 表示尚未完成过窗口上报。 */
    private volatile long lastWindowStart;

    /** 最近一次完成上报的聚合窗口结束时间，0 表示尚未完成过窗口上报。 */
    private volatile long lastWindowEnd;

    /** 影子文档最后更新时间，reported 或 desired 变化时刷新。 */
    private volatile long updatedAt;

    /**
     * 创建当前组件实例。
     */
    public DeviceShadow(String deviceId) {
        this(deviceId, nextCreationTime());
        lifecycleId = java.util.UUID.randomUUID().toString();
    }

    DeviceShadow(String deviceId, long createdAt) {
        this.deviceId = deviceId;
        this.createdAt = createdAt;
        LAST_CREATION.accumulateAndGet(createdAt, Math::max);
        this.lastReportAt = createdAt;
        this.updatedAt = createdAt;
    }

    private static long nextCreationTime() {
        return LAST_CREATION.updateAndGet(previous -> Math.max(System.currentTimeMillis(), previous + 1));
    }

    void ensureLifecycleIdentity() {
        if (createdAt <= 0) {
            createdAt = nextCreationTime();
            touch();
        }
        if (lifecycleId == null) {
            lifecycleId = java.util.UUID.randomUUID().toString();
        }
    }

    /** 恢复持久化文档时，仅继承同一生命周期的进程内限频及序号状态。 */
    void inheritRuntime(DeviceShadow cached) {
        if (cached == null || createdAt != cached.createdAt
                || !Objects.equals(lifecycleId, cached.lifecycleId)) {
            return;
        }
        sequence = cached.sequence;
        if (explicitSampleVersions && lifecycleId != null && !lifecycleId.isBlank() && Objects.equals(deviceId, cached.deviceId)) {
            cached.sampleSources.forEach((field, source) -> {
                Long version = latestSampleVersions.get(field);
                if (version != null && version.equals(cached.latestSampleVersions.get(field))) {
                    sampleSources.put(field, source);
                }
            });
        }
        pointInfos.putAll(cached.pointInfos);
        lastChangeTriggerAt.putAll(cached.lastChangeTriggerAt);
        lastEventTriggerAt.putAll(cached.lastEventTriggerAt);
        eventSignatureTimes.putAll(cached.eventSignatureTimes);
    }

    /**
     * 更新或刷新业务状态。
     */
    public void update(String field, ValueMeta valueMeta, DataPoint point) {
        update(field, valueMeta, point, null);
    }

    void update(String field, ValueMeta valueMeta, DataPoint point, AcquisitionSource source) {
        if (field == null || field.isBlank() || valueMeta == null) {
            return;
        }
        latest.put(field, valueMeta);
        if (point != null) {
            pointInfos.put(field, new PointInfo(point.getPointId(), point.getPointCode(), point.getPointName()));
        }
        clearDesiredIfSatisfied(field, valueMeta.getValue());
        // 每次真实采样都是新的快照证据，即使值和质量没有变化。
        touch();
        latestSampleVersions.put(field, currentVersion());
        if (source != null && Objects.equals(source.localDeviceId(), deviceId)) sampleSources.put(field, source);
        else sampleSources.remove(field);
    }

    /** 仅认领同一来源的完整设备快照；含未知字段或跨代混合的快照不估算。 */
    public List<AcquisitionSource> snapshotSources() {
        if (sampleSources.isEmpty() || sampleSources.size() != latest.size()) return List.of();
        AcquisitionSource owner = null;
        for (String field : latest.keySet()) {
            AcquisitionSource source = sampleSources.get(field);
            if (source == null || (owner != null && !owner.equals(source))) return List.of();
            owner = source;
        }
        return owner == null ? List.of() : List.of(owner);
    }

    /**
     * 读取单字段最近一次影子写入的服务时间，避免补偿覆盖已更新的值。
     */
    boolean canApplyDelayed(String field, long sampleAt) {
        ValueMeta previous = latest.get(field);
        return previous == null || (previous.getUpdatedAt() > 0 && previous.getUpdatedAt() < sampleAt);
    }

    /** 查询并返回业务数据。 */
    public Map<String, ValueMeta> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(latest));
    }

    /**
     * 执行当前业务逻辑。
     */
    public Map<String, ValueMeta> desiredSnapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(desired));
    }

    /**
     * 执行当前业务逻辑。
     */
    public Map<String, ValueMeta> deltaSnapshot() {
        Map<String, ValueMeta> delta = new LinkedHashMap<>();
        desired.forEach((field, meta) -> {
            if (meta != null && !isDesiredSatisfied(field, meta.getValue())) {
                delta.put(field, meta);
            }
        });
        return Collections.unmodifiableMap(delta);
    }

    /**
     * 查询并返回业务数据。
     */
    public Map<String, PointInfo> snapshotPointInfos() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(pointInfos));
    }

    /**
     * 查询并返回业务数据。
     */
    public Map<String, Object> snapshotLastReportedValues() {
        synchronized (lastReportedValues) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(lastReportedValues));
        }
    }

    public PointInfo getPointInfo(String field) {
        return pointInfos.get(field);
    }

    public boolean isEmpty() {
        return latest.isEmpty();
    }

    /**
     * 执行当前业务逻辑。
     */
    public long nextSeq() {
        return sequence.incrementAndGet();
    }

    /**
     * 执行当前业务逻辑。
     */
    public long currentVersion() {
        return version.get();
    }

    /**
     * 更新或刷新业务状态。
     */
    public void updateDesired(Map<String, Object> values, String source) {
        if (values == null || values.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean changed = false;
        String resolvedSource = source == null || source.isBlank() ? "api" : source;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String field = entry.getKey();
            if (field == null || field.isBlank()) {
                continue;
            }
            ValueMeta meta = new ValueMeta(entry.getValue(), now, "DESIRED", resolvedSource);
            if (isDesiredSatisfied(field, entry.getValue())) {
                changed |= desired.remove(field) != null;
            } else if (isMetaChanged(desired.get(field), meta)) {
                desired.put(field, meta);
                changed = true;
            }
        }
        if (changed) {
            touch();
        }
    }

    /**
     * 清理或删除业务数据。
     */
    public void clearDesired(Collection<String> fields) {
        boolean changed = false;
        if (fields == null || fields.isEmpty()) {
            changed = !desired.isEmpty();
            desired.clear();
        } else {
            for (String field : fields) {
                if (field != null && desired.remove(field) != null) {
                    changed = true;
                }
            }
        }
        if (changed) {
            touch();
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    public void restoreReported(String field, ValueMeta valueMeta) {
        if (field != null && !field.isBlank() && valueMeta != null) {
            latest.put(field, valueMeta);
            sampleSources.remove(field);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    public void restoreDesired(String field, ValueMeta valueMeta) {
        if (field != null && !field.isBlank() && valueMeta != null) {
            desired.put(field, valueMeta);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    public void restoreVersion(long version) {
        this.version.set(Math.max(0, version));
    }

    /**
     * 记录或统计业务状态。
     */
    public void markReportedWindowCommitted(long reportTimestamp, long start, long end) {
        if (end <= lastWindowEnd) {
            return;
        }
        this.lastReportAt = Math.max(lastReportAt, reportTimestamp);
        this.lastWindowStart = start;
        this.lastWindowEnd = end;
        touchReportedState();
    }

    /** 最大已接受窗口独立于最终窗口，避免乱序完成后遗失证据。 */
    void acceptWindow(long start, long end) {
        if (end > Math.max(acceptedWindowEnd, lastWindowEnd) && start <= end) {
            acceptedWindowStart = start;
            acceptedWindowEnd = end;
            touchReportedState();
        }
    }

    public void setLastWindow(long start, long end) {
        this.lastWindowStart = start;
        this.lastWindowEnd = end;
    }

    public Object getLastReportedValue(String field) {
        return lastReportedValues.get(field);
    }

    /**
     * 记录或统计业务状态。
     */
    public void markReportedValues(Map<String, Object> values) {
        if (values == null) {
            return;
        }
        boolean changed = false;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String field = entry.getKey();
            Object value = entry.getValue();
            if (field != null) {
                boolean present = lastReportedValues.containsKey(field);
                Object previous = lastReportedValues.put(field, value);
                if (!present || !valuesEqual(previous, value)) {
                    committedSampleVersions.remove(field);
                    changed = true;
                }
            }
        }
        if (changed) {
            touchReportedState();
        }
    }

    /**
     * 判断当前全部最新值是否已经完成上报。
     *
     * @return 全部最新值已上报时返回true
     */
    public boolean allLatestValuesReported() {
        if (latest.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, ValueMeta> entry : latest.entrySet()) {
            ValueMeta valueMeta = entry.getValue();
            Object latestValue = valueMeta == null ? null : valueMeta.getValue();
            if (!lastReportedValues.containsKey(entry.getKey())
                    || !valuesEqual(lastReportedValues.get(entry.getKey()), latestValue)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 执行当前业务逻辑。
     */
    public void restoreLastReportedValues(Map<String, Object> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        values.forEach((field, value) -> {
            if (field != null && !field.isBlank()) {
                lastReportedValues.put(field, value);
            }
        });
    }

    /**
     * 执行当前业务逻辑。
     */
    public long latestValueTimestamp() {
        long latestTimestamp = 0L;
        for (ValueMeta meta : latest.values()) {
            if (meta != null) {
                latestTimestamp = Math.max(latestTimestamp, meta.getTimestamp());
            }
        }
        return latestTimestamp;
    }

    /** 按字段确认快照版本。旧快照仍可以补齐尚未被更新快照确认的其他字段。 */
    void commitFields(long snapshotVersion, Map<String, Object> properties) {
        if (properties == null || properties.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            String field = entry.getKey();
            if (field == null || !latest.containsKey(field)) {
                continue;
            }
            Long committed = committedSampleVersions.get(field);
            if (committed != null && committed >= snapshotVersion) {
                continue;
            }
            Long sampled = latestSampleVersions.get(field);
            // 快照若声称已经包含当前样本，值也必须一致；否则不能建立确认版本证据。
            if (sampled != null && snapshotVersion >= sampled
                    && !valuesEqual(latest.get(field).getValue(), entry.getValue())) {
                continue;
            }
            // 旧格式只有上报值，没有确认版本；不得推断其已被某个快照覆盖。
            if (committed == null && lastReportedValues.containsKey(field)
                    && snapshotVersion < latestSampleVersions.getOrDefault(field, currentVersion())) {
                continue;
            }
            lastReportedValues.put(field, entry.getValue());
            committedSampleVersions.put(field, snapshotVersion);
            changed = true;
        }
        if (changed) {
            touchReportedState();
        }
    }

    /** 值相等不足以证明新采样已经上报，还需确认版本覆盖字段最新采样。 */
    boolean allLatestSamplesCommitted() {
        if (latest.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, ValueMeta> entry : latest.entrySet()) {
            String field = entry.getKey();
            Long sampled = latestSampleVersions.get(field);
            Long committed = committedSampleVersions.get(field);
            if (sampled == null || committed == null || committed < sampled
                    || !lastReportedValues.containsKey(field)
                    || !valuesEqual(lastReportedValues.get(field), entry.getValue().getValue())) {
                return false;
            }
        }
        return true;
    }

    void restoreSampleVersions(Map<String, Long> sampled, Map<String, Long> committed) {
        // 旧文档补齐的版本上界不证明字段来自本进程的哪次采样。
        explicitSampleVersions = sampled.keySet().containsAll(latest.keySet());
        // 对旧文档只使用当前版本作为最新采样的保守上界，不补造确认版本。
        latest.keySet().forEach(field -> latestSampleVersions.put(field,
                sampled.getOrDefault(field, currentVersion())));
        committed.forEach((field, version) -> {
            if (latest.containsKey(field) && lastReportedValues.containsKey(field)) {
                committedSampleVersions.put(field, version);
            }
        });
    }

    Map<String, Long> snapshotLatestSampleVersions() {
        return new LinkedHashMap<>(latestSampleVersions);
    }

    Map<String, Long> snapshotCommittedSampleVersions() {
        return new LinkedHashMap<>(committedSampleVersions);
    }

    public long getLastChangeTriggerAt(String field) {
        return lastChangeTriggerAt.getOrDefault(field, 0L);
    }

    /**
     * 记录或统计业务状态。
     */
    public void markChangeTrigger(String field, long timestamp) {
        if (field != null) {
            lastChangeTriggerAt.put(field, timestamp);
        }
    }

    public long getLastEventTriggerAt(String field) {
        return lastEventTriggerAt.getOrDefault(field, 0L);
    }

    /**
     * 记录或统计业务状态。
     */
    public void markEventTrigger(String field, long timestamp) {
        if (field != null) {
            lastEventTriggerAt.put(field, timestamp);
        }
    }

    public long getLastEventSignatureAt(String signature) {
        return eventSignatureTimes.getOrDefault(signature, 0L);
    }

    /**
     * 记录或统计业务状态。
     */
    public void markEventSignature(String signature, long timestamp) {
        if (signature != null) {
            eventSignatureTimes.put(signature, timestamp);
        }
    }

    /**
     * 清理或删除业务数据。
     */
    private boolean clearDesiredIfSatisfied(String field, Object reportedValue) {
        ValueMeta desiredMeta = desired.get(field);
        if (desiredMeta == null || !valuesEqual(desiredMeta.getValue(), reportedValue)) {
            return false;
        }
        desired.remove(field);
        return true;
    }

    private boolean isDesiredSatisfied(String field, Object desiredValue) {
        ValueMeta reported = latest.get(field);
        return reported != null && valuesEqual(reported.getValue(), desiredValue);
    }

    private boolean isMetaChanged(ValueMeta previous, ValueMeta current) {
        if (previous == null && current == null) {
            return false;
        }
        if (previous == null || current == null) {
            return true;
        }
        return !valuesEqual(previous.getValue(), current.getValue())
                || !Objects.equals(previous.getQuality(), current.getQuality())
                || !Objects.equals(previous.getSource(), current.getSource())
                || !Objects.equals(previous.getMetadata(), current.getMetadata());
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean valuesEqual(Object left, Object right) {
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            try {
                return new BigDecimal(leftNumber.toString()).compareTo(new BigDecimal(rightNumber.toString())) == 0;
            } catch (NumberFormatException e) {
                return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue()) == 0;
            }
        }
        if (left instanceof Map<?, ?> leftMap && right instanceof Map<?, ?> rightMap) {
            return leftMap.keySet().equals(rightMap.keySet()) && leftMap.entrySet().stream()
                    .allMatch(entry -> valuesEqual(entry.getValue(), rightMap.get(entry.getKey())));
        }
        if (left instanceof List<?> leftList && right instanceof List<?> rightList) {
            if (leftList.size() != rightList.size()) {
                return false;
            }
            for (int i = 0; i < leftList.size(); i++) {
                if (!valuesEqual(leftList.get(i), rightList.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(left, right);
    }

    /**
     * 解析或转换业务数据。
     */
    private void touch() {
        updatedAt = Math.max(updatedAt, System.currentTimeMillis());
        version.incrementAndGet();
    }

    /**
     * 解析或转换业务数据。
     */
    private void touchReportedState() {
        updatedAt = Math.max(updatedAt, System.currentTimeMillis());
        version.incrementAndGet();
    }

    /**
     * 定义当前模块的不可变数据记录。
     */
    public record PointInfo(String pointId, String pointCode, String pointName) {
    }
}
