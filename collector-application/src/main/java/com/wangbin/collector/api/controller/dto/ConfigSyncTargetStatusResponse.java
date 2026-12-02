package com.wangbin.collector.api.controller.dto;

import com.wangbin.collector.core.config.manager.ConfigSyncService;
import lombok.Builder;
import lombok.Data;

/**
 * 单个设备的配置应用状态响应。
 */
@Data
@Builder
public class ConfigSyncTargetStatusResponse {

    /** 设备本地唯一标识。 */
    private String deviceId;

    /** 远端来源修订号。 */
    private Long sourceRevision;

    /** 远端来源内容版本。 */
    private String sourceVersion;

    /** 设备应用状态。 */
    private String status;

    /** 完成应用时使用的运行代次。 */
    private Long generation;

    /** 完成应用时使用的用户运行意图修订。 */
    private Long intentRevision;

    /** 脱敏后的状态说明。 */
    private String message;

    /** 状态更新时间戳。 */
    private Long updateTime;

    /** 将运行层状态映射为 API 响应，不携带配置正文。 */
    public static ConfigSyncTargetStatusResponse from(ConfigSyncService.ApplicationTargetStatus target) {
        return ConfigSyncTargetStatusResponse.builder()
                .deviceId(target.deviceId())
                .sourceRevision(target.sourceRevision())
                .sourceVersion(target.sourceVersion())
                .status(target.status())
                .generation(target.generation())
                .intentRevision(target.intentRevision())
                .message(target.message())
                .updateTime(target.updateTime())
                .build();
    }
}
