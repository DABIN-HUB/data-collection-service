package com.wangbin.collector.api.controller.dto;

import lombok.Builder;
import lombok.Data;

import java.util.Collections;
import java.util.List;

/**
 * 导出响应
 */
@Data
@Builder
public class ConfigExportResponse {

    /** 仅说明配置交换范围，不是用于恢复整个项目或证明设备状态的备份。 */
    private String transferScope;
    private String recoveryNotice;

    @Builder.Default
    private List<ConfigBundle> bundles = Collections.emptyList();
}
