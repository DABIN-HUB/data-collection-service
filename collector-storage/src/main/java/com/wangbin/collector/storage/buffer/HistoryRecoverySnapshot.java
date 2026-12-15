package com.wangbin.collector.storage.buffer;

import java.util.List;

/** 只读补写事实。未知计数或时间用空值表达；各载体之间转存不等于新增样本。 */
public record HistoryRecoverySnapshot(boolean enabled, HistoryBufferProperties.Tier tier, long sampledAt,
                                      Queue memory, long memoryCharacters, long memoryCharacterLimit, Queue redis, Long processing, Long isolated, int isolationCapacity,
                                      long redisSampledAt, Disk disk, long pressurePauses, Double liveUtilization,
                                      List<Evidence> evidence) {
    /** 老检查点可能只有累计确认数，缺少对应补写事件；不能补造这些行的时间和设备。 */
    public Long getUntracedDiskRows() {
        if (disk == null || disk.confirmed() == null) return null;
        long traced = evidence.stream().filter(event -> HistoryRecoveryMetrics.Reason.DISK_REPLAY.name().equals(event.reason()))
                .mapToLong(Evidence::rows).sum();
        return disk.confirmed() - traced;
    }

    /** 速率取本进程最近观测窗口，出队含转存；耗尽只按正净流入估计。 */
    public record Queue(Long pending, long capacity, Long oldestAt, Long firstEvent, Long lastEvent,
                        double incoming, double outgoing, double recovered, Long exhaustionSeconds) { }

    /** 仅报告受控枚举和计数，不暴露目录、连接信息、目标摘要或样本。 */
    public record Disk(String state, long maxBytes, Long usedBytes, Long remainingBytes, Long pending,
                       Long oldestAt, Long firstEvent, Long lastEvent, Long confirmed, Long checkpoint,
                       Integer offset, Long unknownSince, Long unknownUntil, Long exhaustionSeconds, Queue flow) { }

    /** 仅按原始本地身份和事件时间定位，不包含样本值，也不代表区间内连续采集。 */
    public record Scope(String deviceId, String pointId, long rows, long firstEvent, long lastEvent) { }

    /** 统计行次而非去重样本。旧检查点、无法归属或超出留样额度的行次单列，不反推身份。 */
    public record Evidence(String kind, String reason, long rows, Long firstEvent, Long lastEvent, long lastSeen,
                           List<Scope> scopes, long unscopedRows) {
        public Evidence {
            if (scopes == null) {
                scopes = List.of();
                unscopedRows = rows;
            } else {
                scopes = List.copyOf(scopes);
            }
        }

        public Evidence(String kind, String reason, long rows, Long firstEvent, Long lastEvent, long lastSeen) {
            this(kind, reason, rows, firstEvent, lastEvent, lastSeen, List.of(), rows);
        }
    }
}
