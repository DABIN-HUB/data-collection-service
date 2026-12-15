package com.wangbin.collector.core.alarm;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 可持久化的告警生命周期快照。
 */
@Data
@lombok.Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class AlarmStateSnapshot {

    private String stateKey;
    private AlarmLifecycleState lifecycleState;
    private long pendingSince;
    private long activeSince;
    private String alarmId;
    private long updatedAt;
    private long lastOccurredAt;
    private String ackedBy;
    private long ackedAt;
    private String ackNote;
    private String ackIdempotencyKey;
    private String deviceId;
    private String pointId;
    private String ruleId;
    private String ruleName;
    private long recoveredAt;
    /** 样本水位独立于确认时间；旧版快照缺失字段按未知处理。 */
    private long lastSampleAt;
    private boolean qualityKnown;
    private long recoverySince;
    private int consecutive;
    private long maxGapMillis;
    private String ruleSignature;
    private String level;
    private long generation;
    private String runtimeId;
    /** 由原始采集代次冻结的实例分区；旧快照为空，不得认领当前设备。 */
    private String instanceKey;
    /** 只用于校验当前运行来源，不参与跨重启的事件身份。 */
    private long configVersion;

    /** 兼容原有完整快照构造调用。 */
    public AlarmStateSnapshot(String stateKey, AlarmLifecycleState lifecycleState, long pendingSince,
                              long activeSince, String alarmId, long updatedAt, long lastOccurredAt,
                              String ackedBy, long ackedAt, String ackNote, String ackIdempotencyKey,
                              String deviceId, String pointId, String ruleId, String ruleName, long recoveredAt) {
        this(stateKey, lifecycleState, pendingSince, activeSince, alarmId, updatedAt);
        this.lastOccurredAt = lastOccurredAt;
        this.ackedBy = ackedBy;
        this.ackedAt = ackedAt;
        this.ackNote = ackNote;
        this.ackIdempotencyKey = ackIdempotencyKey;
        this.deviceId = deviceId;
        this.pointId = pointId;
        this.ruleId = ruleId;
        this.ruleName = ruleName;
        this.recoveredAt = recoveredAt;
    }

    public AlarmStateSnapshot(String stateKey, AlarmLifecycleState lifecycleState,
                              long pendingSince, long activeSince, String alarmId, long updatedAt) {
        this.stateKey = stateKey;
        this.lifecycleState = lifecycleState;
        this.pendingSince = pendingSince;
        this.activeSince = activeSince;
        this.alarmId = alarmId;
        this.updatedAt = updatedAt;
    }
}
