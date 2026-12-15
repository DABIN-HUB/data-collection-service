package com.wangbin.collector.storage.buffer;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 历史数据失败缓冲配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "telemetry.tdengine.buffer")
public class HistoryBufferProperties {

    private boolean enabled = true;
    /** 重启应用生效；普通档（默认）不访问磁盘，重要档按整段恢复，严格档增加段内检查点。 */
    private Tier tier = Tier.NORMAL;
    /** 重启应用生效；默认关闭，关闭不读取、不删除历史暂存。 */
    private boolean diskEnabled;
    /** 开启磁盘时必填：本机受控父目录下的独占绝对目录，父目录须已存在，重启生效。 */
    private String diskDirectory;
    /** 含检查点、临时文件的逻辑字节上限，默认 256 MiB，允许 1 MiB 至 16 GiB，重启生效。 */
    private long diskMaxBytes = 256L * 1024 * 1024;
    /** 写入后最小可用空间，默认 64 MiB，非负，重启生效。 */
    private long diskReserveBytes = 64L * 1024 * 1024;
    /** 可选的非敏感站点/目标版本标记，默认空；在同地址换库前更换并重启。 */
    private String targetId = "";

    public enum Tier { NORMAL, IMPORTANT, STRICT }

    private String pendingKey = "collector:default:history:pending:v1";
    private String processingKey = "collector:default:history:processing:v1";
    private String deadLetterKey = "collector:default:history:dead:v1";
    private long replayIntervalMs = 500L;
    private int replayBatchSize = 500;
    private int replayMaxBatchesPerCycle = 2;
    private int replayLimitedBatchesPerCycle = 1;
    private int replayLiveQueueLimitedThresholdPercent = 30;
    private int replayLiveQueuePauseThresholdPercent = 70;
    private int localQueueCapacity = 10_000;
    /** Redis 待写与处理中消息的总容量；零仅用于显式兼容旧行为。 */
    private int redisQueueCapacity = 10_000;
    /** Redis 隔离队列的最大容量；满时保留原 processing 消息。 */
    private int deadLetterCapacity = 10_000;
}
