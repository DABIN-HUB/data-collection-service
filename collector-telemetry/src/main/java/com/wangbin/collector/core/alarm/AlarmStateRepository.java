package com.wangbin.collector.core.alarm;

import java.util.Optional;

/**
 * 告警生命周期状态仓库。
 */
public interface AlarmStateRepository {

    /**
     * 查询并返回业务数据。
     */
    Optional<AlarmStateSnapshot> find(String stateKey);

    /** 按告警标识查询当前规则的快照；旧事件不得匹配到新事件。 */
    Optional<AlarmStateSnapshot> findByAlarmId(String alarmId);

    /**
     * 写入或持久化业务数据。
     */
    void save(AlarmStateSnapshot snapshot);

    /** 只报告当前事件可证明的待写风险，不据队列为空推断历史完整。 */
    enum WriteRisk { MEMORY_ONLY, PENDING, UNKNOWN }

    default Optional<WriteRisk> writeRisk(String alarmId) {
        return Optional.of(WriteRisk.UNKNOWN);
    }
}
