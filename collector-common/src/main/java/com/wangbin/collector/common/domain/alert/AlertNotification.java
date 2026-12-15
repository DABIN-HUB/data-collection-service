package com.wangbin.collector.common.domain.alert;

import lombok.Builder;
import lombok.Value;
import lombok.extern.jackson.Jacksonized;

/**
 * 告警通知数据，供质量处理、告警监控、历史存储和云端上报共享。
 */
@Value
@Builder
@Jacksonized
public class AlertNotification {
    String deviceId;
    String deviceName;
    String pointId;
    String pointCode;
    String ruleId;
    String ruleName;
    String level;
    String message;
    String eventType;
    String eventId;
    String relatedEventId;
    long startedAt;
    long lastOccurredAt;
    long durationMillis;
    Object value;
    String unit;
    long timestamp;
    /** 原始事件先送历史，通知渠道再按此决定单发、折叠或抑制。旧记录为空即单发。 */
    Delivery delivery;
    /** 该设备当前风暴窗口内已接收的原始事件数。 */
    long windowCount;
    /** 本地规则分区，只用于历史子表选取，不进入对外事件载荷。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    String rulePartition;

    /** 只影响通知，不影响原始事件和生命周期。 */
    public enum Delivery { DIRECT, SUPPRESSED, AGGREGATED, SUMMARY }
}
