package com.wangbin.collector.core.report.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 独立对账证据配置，均在重启后生效。非法配置仅停用证据，不影响投递。 */
@Data
@Component
@ConfigurationProperties(prefix = "collector.report.reconciliation")
public class CloudReconciliationProperties {
    /** 可选，默认关闭。只允许单写实例使用独占的发件箱前缀和证据目录。 */
    private boolean enabled;
    /** 启用时必填，预先创建的本机绝对路径；服务账户独占，不复用配置目录。 */
    private String directory;
    /** 启用时必填，1～96 位非秘密部署目标标识；切换集群或结果库须换标识和目录。 */
    private String targetId;
    /** 可选，硬额度 1～64 MiB。用尽时保留原文件并停止证明，禁止自动清理。 */
    private int maxMiB = 32;
}
