package com.wangbin.collector.core.alarm;

/**
 * 告警扩展配置键
 */
public final class AlarmConfigKeys {

    /** 阈值回差，仅适用于大小比较。 */
    public static final String HYSTERESIS = "hysteresis";
    /** 恢复条件须持续的秒数，缺省为零。 */
    public static final String RECOVERY_DURATION = "recoveryDuration";
    /** 允许的相邻有效样本最大间隔（秒），缺省为一分钟。 */
    public static final String MAX_GAP_SECONDS = "maxGapSeconds";
    /** 触发与恢复最少连续样本数，缺省均为一次。 */
    public static final String TRIGGER_COUNT = "triggerCount";
    /** 恢复的连续次数独立于触发计数。 */
    public static final String RECOVERY_COUNT = "recoveryCount";

    /**
     * 创建当前组件实例。
     */
    private AlarmConfigKeys() {
    }
}
