package com.wangbin.collector.core.config.persistence;

/** 单台设备当前身份和最后一次显式启停回执。不含配置原文、凭据或采集值。 */
public record DeviceRecovery(String deviceId, String deviceName, String source, String scope,
                             String incarnation, long revision, long sequence, String intent,
                             String previousInstance, long previousRevision, String outcome,
                             long recordedMs, String origin, String confirmedSession) {
    /** 仅用于管理审计内关联本次启动回执；设备由审计的 device_id 关联，修订号全库唯一。 */
    public static final String START_PROOF = "DeviceRecovery.START:";

    /** 只允许控制台显式命令改变意图；刷新、配置重载、维护停机不是用户命令。 */
    public enum Intent { START, STOP }

    /** 启停返回时的观测，不将任务受理视为本代首采。 */
    public enum Outcome { PENDING, STARTING, RUNNING, WAITING_FIRST_SAMPLE, READY, STOPPED, FAILED, UNKNOWN }

    /** 旧库或远端设备没有版本快照时，只允许在原修订上证明实例连续性。 */
    public boolean sameInstance() {
        return incarnation != null && !incarnation.isBlank() && incarnation.equals(previousInstance);
    }
}
