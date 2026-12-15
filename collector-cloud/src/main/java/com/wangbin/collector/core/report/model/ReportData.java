package com.wangbin.collector.core.report.model;


import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.core.processor.ProcessResult;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 统一的设备上报数据模型：支持单点与快照。
 */
@Data
public class ReportData {

    private static final Logger log = LoggerFactory.getLogger(ReportData.class);

    private String deviceId;
    private String pointCode;
    private String pointId;
    private String pointName;
    private Object value;
    private long timestamp;
    private String method = MessageConstant.MESSAGE_TYPE_PROPERTY_POST;
    private String quality = QualityEnum.GOOD.getText();
    private Map<String, Object> metadata = new LinkedHashMap<>();
    private final Map<String, Object> properties = new LinkedHashMap<>();
    private final Map<String, String> propertyQuality = new LinkedHashMap<>();
    private final Map<String, Long> propertyTs = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> propertyMetadata = new LinkedHashMap<>();
    private final Map<String, Object> events = new LinkedHashMap<>();

    // 只标记本次从持久快照恢复的独占对象，不进入业务报文、配置或下次投递快照。
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    @ToString.Exclude
    private transient boolean singleAttempt;

    /** 只沿本进程的实际样本传递，不进入业务元数据、云报文或持久快照。 */
    public record AcquisitionSource(String localDeviceId, String runtimeId, long generation) {}

    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    @ToString.Exclude
    private transient List<AcquisitionSource> acquisitionSources = List.of();

    public List<AcquisitionSource> acquisitionSources() {
        return acquisitionSources;
    }

    public void attachSources(List<AcquisitionSource> sources) {
        acquisitionSources = List.copyOf(sources);
    }

    /** 领取发布尝试后禁止处理器内部重试，不能再切回普通直发。 */
    public void requireSingleAttempt() {
        singleAttempt = true;
    }

    public boolean requiresSingleAttempt() {
        return singleAttempt;
    }

    /**
     * 执行当前业务逻辑。
     */
    public void addMetadata(String key, Object v) {
        metadata.put(key, v);
    }

    /**
     * 执行当前业务逻辑。
     */
    public void addProperty(String field, Object fieldValue, long fieldTimestamp, String qualityText) {
        addProperty(field, fieldValue, fieldTimestamp, qualityText, null);
    }

    /**
     * 执行当前业务逻辑。
     */
    public void addProperty(String field,
                            Object fieldValue,
                            long fieldTimestamp,
                            String qualityText,
                            Map<String, Object> metadata) {
        if (field == null || field.trim().isEmpty()) {
            return;
        }
        if (properties.containsKey(field)) {
            log.warn("重复字段 {}，忽略后续写入", field);
            return;
        }
        properties.put(field, fieldValue);
        propertyTs.put(field, fieldTimestamp);
        if (qualityText != null) {
            propertyQuality.put(field, qualityText);
        }
        if (metadata != null && !metadata.isEmpty()) {
            propertyMetadata.put(field, new LinkedHashMap<>(metadata));
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    public boolean hasProperties() {
        return !properties.isEmpty();
    }

    /**
     * 执行当前业务逻辑。
     */
    public void addEvent(String identifier, Object value) {
        addEvent(identifier, value, timestamp > 0 ? timestamp : System.currentTimeMillis());
    }

    /**
     * 执行当前业务逻辑。
     */
    public void addEvent(String identifier, Object value, long eventTime) {
        if (identifier == null || identifier.trim().isEmpty()) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put(CommonMapKeys.VALUE, value);
        event.put("time", eventTime > 0 ? eventTime : System.currentTimeMillis());
        events.put(identifier, event);
    }

    /**
     * 执行当前业务逻辑。
     */
    public boolean hasEvents() {
        return !events.isEmpty();
    }

    /**
     * 执行当前业务逻辑。
     */
    public int size() {
        return properties.size();
    }

    /**
     * 执行当前业务逻辑。
     */
    public int estimatePayloadSize() {
        int size = 0;
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            size += entry.getKey().getBytes(StandardCharsets.UTF_8).length;
            Object v = entry.getValue();
            if (v != null) {
                size += v.toString().getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return size;
    }

    /**
     * 兼容旧逻辑的大小估算
     */
    public int getDataSize() {
        if (hasProperties()) {
            return estimatePayloadSize();
        }
        int size = 0;
        if (pointCode != null) {
            size += pointCode.getBytes(StandardCharsets.UTF_8).length;
        }
        if (pointName != null) {
            size += pointName.getBytes(StandardCharsets.UTF_8).length;
        }
        if (value != null) {
            size += value.toString().getBytes(StandardCharsets.UTF_8).length;
        }
        return size;
    }

    /**
     * 执行当前业务逻辑。
     */
    public ReportData shallowCopy() {
        ReportData copy = new ReportData();
        copy.setDeviceId(deviceId);
        copy.setPointCode(pointCode);
        copy.setPointId(pointId);
        copy.setPointName(pointName);
        copy.setValue(value);
        copy.setTimestamp(timestamp);
        copy.setMethod(method);
        copy.setQuality(quality);
        copy.acquisitionSources = acquisitionSources;
        copy.getMetadata().putAll(metadata);
        propertyMetadata.forEach((field, value) -> copy.propertyMetadata.put(field, new LinkedHashMap<>(value)));
        copy.events.putAll(events);
        return copy;
    }

    public Map<String, Object> getProperties() {
        return Collections.unmodifiableMap(properties);
    }

    public Map<String, String> getPropertyQuality() {
        return Collections.unmodifiableMap(propertyQuality);
    }

    public Map<String, Long> getPropertyTs() {
        return Collections.unmodifiableMap(propertyTs);
    }

    public Map<String, Map<String, Object>> getPropertyMetadata() {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        propertyMetadata.forEach((field, value) -> copy.put(field, Collections.unmodifiableMap(value)));
        return Collections.unmodifiableMap(copy);
    }

    public Map<String, Object> getEvents() {
        return Collections.unmodifiableMap(events);
    }

    /**
     * 处理当前业务流程。
     */
    public void applyChunkMetadata(String batchId, int chunkIndex, int chunkTotal) {
        metadata.put(CommonMapKeys.BATCH_ID, batchId == null ? UUID.randomUUID().toString() : batchId);
        metadata.put("chunkIndex", chunkIndex);
        metadata.put("chunkTotal", chunkTotal);
    }

    public String getBatchId() {
        Object id = metadata.get(CommonMapKeys.BATCH_ID);
        return id != null ? String.valueOf(id) : null;
    }

    /**
     * 创建并返回业务对象。
     */
    public static ReportData buildReportData(String deviceId, String method, DataPoint point, Object cacheValue) {
        Object value = extractValue(cacheValue);
        if (value == null) {
            return null;
        }

        ReportData reportData = new ReportData();
        reportData.setDeviceId(deviceId);
        applyPointInfo(reportData, point);
        reportData.setValue(value);
        reportData.setTimestamp(System.currentTimeMillis());
        reportData.setMethod(method);

        ProcessResult result = cacheValue instanceof ProcessResult processResult ? processResult : null;
        QualityEnum qualityEnum = result != null ? QualityEnum.fromCode(result.getQuality()) : QualityEnum.GOOD;
        reportData.setQuality(qualityEnum.getText());

        reportData.addMetadata(CommonMapKeys.POINT_ID, point.getPointId());
        reportData.addMetadata(CommonMapKeys.ADDRESS, point.getAddress());
        reportData.addMetadata(CommonMapKeys.UNIT, point.getUnit());
        reportData.addMetadata("dataType", point.getDataType());
        reportData.addMetadata(CommonMapKeys.POINT_CODE, resolvePointCode(point));
        reportData.addMetadata(CommonMapKeys.POINT_NAME, point.getPointName());

        long valueTimestamp = System.currentTimeMillis();
        if (result != null) {
            reportData.addMetadata("val", result.getFinalValue());
            reportData.addMetadata(CommonMapKeys.QUALITY, qualityEnum.getText());
            if (result.getMetadata() != null && !result.getMetadata().isEmpty()) {
                reportData.getMetadata().putAll(result.getMetadata());
            }
            if (result.getMessage() != null) {
                reportData.addMetadata(CommonMapKeys.MESSAGE, result.getMessage());
            }
        }

        String field = point.getReportField();
        reportData.addProperty(field,
                value,
                valueTimestamp,
                qualityEnum.getText(),
                result != null ? extractStableValueMetadata(result) : Collections.emptyMap());
        return reportData;
    }

    /**
     * 处理当前业务流程。
     */
    public static void applyPointInfo(ReportData target, DataPoint point) {
        if (target == null || point == null) {
            return;
        }
        applyPointInfo(target, point.getPointId(), resolvePointCode(point), point.getPointName());
    }

    /**
     * 处理当前业务流程。
     */
    public static void applyPointInfo(ReportData target, String pointId, String pointCode, String pointName) {
        if (target == null) {
            return;
        }
        target.setPointId(pointId);
        target.setPointCode(pointCode);
        target.setPointName(pointName);
    }

    /**
     * 解析或转换业务数据。
     */
    private static String resolvePointCode(DataPoint point) {
        if (point == null) {
            return null;
        }
        String pointCode = point.getPointCode();
        if (pointCode != null && !pointCode.trim().isEmpty()) {
            return pointCode;
        }
        return point.getPointId();
    }

    /**
     * 解析或转换业务数据。
     */
    private static Object extractValue(Object cacheValue) {
        if (cacheValue instanceof ProcessResult processResult) {
            return processResult.getFinalValue();
        }
        return cacheValue;
    }

    /**
     * 解析或转换业务数据。
     */
    private static Map<String, Object> extractStableValueMetadata(ProcessResult result) {
        if (result == null || result.getMetadata() == null || result.getMetadata().isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        copyIfPresent(result, metadata, "address");
        copyIfPresent(result, metadata, "objectType");
        copyIfPresent(result, metadata, "instanceNumber");
        copyIfPresent(result, metadata, "propertyIdentifier");
        copyIfPresent(result, metadata, "processingMode");
        copyIfPresent(result, metadata, "bacnetValueType");
        copyIfPresent(result, metadata, "bacnetComplexValue");
        copyIfPresent(result, metadata, "bacnetValueMetadata");
        copyIfPresent(result, metadata, "source");
        return metadata;
    }

    /**
     * 执行当前业务逻辑。
     */
    private static void copyIfPresent(ProcessResult result, Map<String, Object> target, String key) {
        Object value = result.getMetadata(key);
        if (value != null) {
            target.put(key, value);
        }
    }
}
