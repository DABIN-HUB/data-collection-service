package com.wangbin.collector.api.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence.RemoteReadStatus;
import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 配置中心设备列表响应数据。
 */
@Data
@Builder
public class ConfigDeviceListResponse {

    /**
     * 设备配置列表。
     */
    private List<DeviceInfo> devices;

    /**
     * 设备数量。
     */
    private Integer count;

    /** SQLite 远端来源的可信读取状态；非 SQLite 远端模式不返回。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private RemoteReadStatus remoteStatus;
}
