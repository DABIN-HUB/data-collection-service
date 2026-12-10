package com.wangbin.collector.api.controller.dto;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 配置同步状态响应数据。
 */
@Data
@Builder
public class ConfigSyncStatusResponse {

    /**
     * 当前服务实例标识。
     */
    private String serviceId;

    /**
     * 最近一次同步时间戳。
     */
    private Long lastSyncTime;

    /**
     * 同步间隔，单位毫秒。
     */
    private Long syncInterval;

    /**
     * 配置变更监听器数量。
     */
    private Integer listenerCount;

    /**
     * 连续失败次数。
     */
    private Integer consecutiveFailures;

    /**
     * 最近一次失败时间戳。
     */
    private Long lastFailureTime;

    /**
     * 配置源版本。
     */
    private String sourceVersion;

    /**
     * 快照中的设备数量。
     */
    private Integer snapshotDeviceCount;

    /** 当前来源修订的读取/提交状态。 */
    private String syncState;

    /** 当前远端来源作用域。 */
    private String sourceScope;

    /** 当前来源修订号。 */
    private Long sourceRevision;

    /** 持久提交状态，不代表运行配置已经应用。 */
    private String commitStatus;

    /** 运行配置应用汇总状态。 */
    private String applicationStatus;

    /** 进入应用状态快照的来源修订号。 */
    private Long applicationRevision;

    /** 当前修订待应用设备数量。 */
    private Integer applicationTargetCount;

    /** 当前修订尚未达到终态的设备数量。 */
    private Integer applicationPendingCount;

    /** 当前修订已应用设备数量。 */
    private Integer applicationCompletedCount;

    /** 当前修订应用失败设备数量。 */
    private Integer applicationFailedCount;

    /** 当前修订因停止或代次失效而取消的设备数量。 */
    private Integer applicationCancelledCount;

    /** 当前修订逐设备应用结果。 */
    private List<ConfigSyncTargetStatusResponse> applicationTargets;
}
