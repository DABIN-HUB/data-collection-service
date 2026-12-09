package com.wangbin.collector.core.report.outbox;

import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.cloud.config.CloudAckCommitMode;
import com.wangbin.collector.common.constant.CommonMapKeys;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 云端上报持久化消息，云身份在创建后不得随设备配置变化。
 */
@Data
@NoArgsConstructor
public class CloudOutboxMessage {

    private String messageId;
    private String localDeviceId;
    private String productKey;
    private String deviceName;
    private String gatewayDeviceId;
    private long shadowVersion;
    private long shadowCreatedAt;
    private String shadowLifecycleId;
    private long windowStart;
    private long windowEnd;
    private long createdAt;
    private long publishedAt;
    private long ackReceivedAt;
    private long nextAttemptAt;
    private int attempts;
    private CloudOutboxStatus status;
    /** 已持久化的提交事实，恢复时不得根据当前配置重新推断。 */
    private CloudReportResultStatus commitResult;
    private long commitAcceptedAt;
    /** 持久状态修订，用于拒绝并发和迟到写回。 */
    private long revision;
    /** 当前发布尝试的身份，业务 messageId 在重试间保持不变。 */
    private long publishAttempt;
    /** 发布前冻结该尝试的提交策略，旧持久消息缺少此字段。 */
    private CloudAckCommitMode publishCommitMode;
    private String lastError;
    private ReportDataSnapshot reportData;
    private List<CloudOutboxCommit> commits;

    /**
     * 保留历史构造签名，兼容已有 Redis 消息；发布时间和 ACK 时间在状态机推进时补充。
     */
    public CloudOutboxMessage(String messageId,
                              String localDeviceId,
                              String productKey,
                              String deviceName,
                              String gatewayDeviceId,
                              long shadowVersion,
                              long windowStart,
                              long windowEnd,
                              long createdAt,
                              long nextAttemptAt,
                              int attempts,
                              CloudOutboxStatus status,
                              String lastError,
                              ReportDataSnapshot reportData,
                              List<CloudOutboxCommit> commits) {
        this.messageId = messageId;
        this.localDeviceId = localDeviceId;
        this.productKey = productKey;
        this.deviceName = deviceName;
        this.gatewayDeviceId = gatewayDeviceId;
        this.shadowVersion = shadowVersion;
        this.windowStart = windowStart;
        this.windowEnd = windowEnd;
        this.createdAt = createdAt;
        this.nextAttemptAt = nextAttemptAt;
        this.attempts = attempts;
        this.status = status;
        this.lastError = lastError;
        this.reportData = reportData;
        this.commits = commits;
    }

    /**
     * 解析或转换业务数据。
     */
    public ReportData toReportData() {
        return reportData == null ? null : reportData.toReportData();
    }

    /** 独立的状态转换快照；消息负载和提交项在 staging 后保持不变。 */
    public CloudOutboxMessage copyState() {
        CloudOutboxMessage copy = new CloudOutboxMessage(messageId, localDeviceId, productKey, deviceName,
                gatewayDeviceId, shadowVersion, windowStart, windowEnd, createdAt, nextAttemptAt,
                attempts, status, lastError, reportData, commits);
        copy.shadowCreatedAt = shadowCreatedAt;
        copy.shadowLifecycleId = shadowLifecycleId;
        copy.publishedAt = publishedAt;
        copy.ackReceivedAt = ackReceivedAt;
        copy.commitResult = commitResult;
        copy.commitAcceptedAt = commitAcceptedAt;
        copy.revision = revision;
        copy.publishAttempt = publishAttempt;
        copy.publishCommitMode = publishCommitMode;
        return copy;
    }

    /**
     * 解析或转换业务数据。
     */
    public List<CloudOutboxCommit> resolveCommits() {
        if (commits != null && !commits.isEmpty()) {
            return List.copyOf(commits);
        }
        Map<String, Object> properties = reportData == null
                ? Map.of() : new LinkedHashMap<>(reportData.getProperties());
        return List.of(new CloudOutboxCommit(
                localDeviceId, shadowVersion, windowStart, windowEnd, properties, shadowCreatedAt, shadowLifecycleId));
    }

    /** 判断消息是否包含指定本地设备的单设备或聚合提交。 */
    public boolean containsLocalDevice(String localDeviceId) {
        if (localDeviceId == null || localDeviceId.isBlank()) {
            return false;
        }
        if (localDeviceId.equals(this.localDeviceId)) {
            return true;
        }
        return resolveCommits().stream()
                .anyMatch(commit -> commit != null && localDeviceId.equals(commit.getLocalDeviceId()));
    }

    /**
     * 单个本地设备的影子提交信息。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CloudOutboxCommit {
        private String localDeviceId;
        private long shadowVersion;
        private long windowStart;
        private long windowEnd;
        private Map<String, Object> properties = new LinkedHashMap<>();
        private long shadowCreatedAt;
        private String shadowLifecycleId;

        public CloudOutboxCommit(String localDeviceId, long shadowVersion, long windowStart,
                                 long windowEnd, Map<String, Object> properties, long shadowCreatedAt) {
            this(localDeviceId, shadowVersion, windowStart, windowEnd, properties, shadowCreatedAt, null);
        }

        /** 旧消息没有影子创建身份时保守提交。 */
        public CloudOutboxCommit(String localDeviceId, long shadowVersion, long windowStart,
                                 long windowEnd, Map<String, Object> properties) {
            this(localDeviceId, shadowVersion, windowStart, windowEnd, properties, 0L);
        }
    }

    /**
     * 可稳定序列化的上报数据快照。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReportDataSnapshot {

        private String deviceId;
        private String pointCode;
        private String pointId;
        private String pointName;
        private Object value;
        private long timestamp;
        private String method;
        private String quality;
        private Map<String, Object> metadata = new LinkedHashMap<>();
        private Map<String, Object> properties = new LinkedHashMap<>();
        private Map<String, String> propertyQuality = new LinkedHashMap<>();
        private Map<String, Long> propertyTs = new LinkedHashMap<>();
        private Map<String, Map<String, Object>> propertyMetadata = new LinkedHashMap<>();
        private Map<String, Object> events = new LinkedHashMap<>();

        /**
         * 创建并返回业务对象。
         */
        public static ReportDataSnapshot from(ReportData data) {
            ReportDataSnapshot snapshot = new ReportDataSnapshot();
            snapshot.deviceId = data.getDeviceId();
            snapshot.pointCode = data.getPointCode();
            snapshot.pointId = data.getPointId();
            snapshot.pointName = data.getPointName();
            snapshot.value = data.getValue();
            snapshot.timestamp = data.getTimestamp();
            snapshot.method = data.getMethod();
            snapshot.quality = data.getQuality();
            snapshot.metadata.putAll(data.getMetadata());
            snapshot.properties.putAll(data.getProperties());
            snapshot.propertyQuality.putAll(data.getPropertyQuality());
            snapshot.propertyTs.putAll(data.getPropertyTs());
            data.getPropertyMetadata().forEach((key, value) ->
                    snapshot.propertyMetadata.put(key, new LinkedHashMap<>(value)));
            snapshot.events.putAll(data.getEvents());
            return snapshot;
        }

        /**
         * 解析或转换业务数据。
         */
        public ReportData toReportData() {
            ReportData data = new ReportData();
            data.setDeviceId(deviceId);
            data.setPointCode(pointCode);
            data.setPointId(pointId);
            data.setPointName(pointName);
            data.setValue(value);
            data.setTimestamp(timestamp);
            data.setMethod(method);
            data.setQuality(quality);
            data.getMetadata().putAll(metadata);
            properties.forEach((field, fieldValue) -> data.addProperty(
                    field,
                    fieldValue,
                    propertyTs.getOrDefault(field, timestamp),
                    propertyQuality.get(field),
                    propertyMetadata.get(field)));
            events.forEach((identifier, eventValue) -> {
                if (eventValue instanceof Map<?, ?> event && event.containsKey(CommonMapKeys.VALUE)
                        && event.get("time") instanceof Number time) {
                    data.addEvent(identifier, event.get(CommonMapKeys.VALUE), time.longValue());
                } else {
                    data.addEvent(identifier, eventValue, timestamp);
                }
            });
            return data;
        }
    }
}
