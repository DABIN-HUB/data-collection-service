package com.wangbin.collector.monitor.health;

import com.wangbin.collector.storage.buffer.HistoryBufferMetrics;
import com.wangbin.collector.storage.buffer.HistoryRecoverySnapshot;
import com.wangbin.collector.storage.buffer.HistoryWriteBuffer;
import com.wangbin.collector.storage.buffer.HistoryBufferProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Component;

/**
 * 历史数据失败缓冲健康指标。
 */
@Component("historyBuffer")
@ConditionalOnBean(HistoryWriteBuffer.class)
@RequiredArgsConstructor
public class HistoryBufferHealthIndicator implements HealthIndicator {

    private static final double LOCAL_QUEUE_WARNING_RATIO = 0.9D;
    private final HistoryWriteBuffer historyWriteBuffer;
    private final HistoryBufferProperties properties;

    /**
     * 输出历史缓冲队列健康状态和补偿计数。
     */
    @Override
    public Health health() {
        HistoryRecoverySnapshot snapshot = historyWriteBuffer.recoverySnapshot();
        if (snapshot == null || snapshot.disk() == null || snapshot.redis() == null || snapshot.evidence() == null) {
            return Health.down().withDetail("历史缓冲", "缺少恢复快照").build();
        }
        HistoryBufferMetrics metrics = historyWriteBuffer.sampledMetrics(snapshot);
        var disk = snapshot.disk();
        var alerts = snapshot.evidence().stream()
                .filter(event -> "DROPPED".equals(event.kind()) || "UNKNOWN".equals(event.kind())
                        || "DISK_FULL".equals(event.reason()) || "REDIS_FULL".equals(event.reason()))
                .map(HistoryRecoverySnapshot.Evidence::reason).toList();
        boolean diskRequired = snapshot.enabled() && snapshot.tier() != HistoryBufferProperties.Tier.NORMAL;
        boolean diskFault = diskRequired && (!"READY".equals(disk.state()) || disk.pending() == null
                || disk.remainingBytes() == null || disk.remainingBytes() <= 0 || disk.confirmed() == null);
        boolean capacityRisk = metrics.localCapacity() <= 0
                || metrics.localPending() >= metrics.localCapacity() * LOCAL_QUEUE_WARNING_RATIO
                || snapshot.memoryCharacters() >= snapshot.memoryCharacterLimit() * LOCAL_QUEUE_WARNING_RATIO
                || properties.getRedisQueueCapacity() <= 0 || properties.getDeadLetterCapacity() <= 0
                || metrics.redisPending() + metrics.redisProcessing() >= properties.getRedisQueueCapacity();
        boolean lost = metrics.writeFailureDropped() > 0 || metrics.rejectedDropped() > 0
                || metrics.writeFailureDisabled() > 0 || metrics.rejectedDisabled() > 0;
        Long untraced = snapshot.getUntracedDiskRows();
        boolean unavailable = !snapshot.enabled() || metrics.redisPending() < 0 || metrics.redisProcessing() < 0
                || metrics.redisDeadLetter() < 0;
        // 已知损失、目标错配或磁盘故障不能被 Redis 未知覆盖。健康端点不输出原始身份和载荷。
        boolean fault = diskFault || capacityRisk || lost || metrics.redisDeadLetter() > 0
                || disk.unknownSince() != null || (untraced != null && untraced != 0)
                || alerts.stream().anyMatch(reason -> !"REDIS_UNAVAILABLE".equals(reason));
        Health.Builder builder = fault ? Health.down() : unavailable || !alerts.isEmpty() ? Health.unknown() : Health.up();
        if (untraced != null) builder.withDetail("缺少回放事件的磁盘确认行数", untraced);
        return builder
                .withDetail("历史缓冲启用", snapshot.enabled())
                .withDetail("历史缓冲档位", snapshot.tier())
                .withDetail("磁盘暂存状态", disk.state())
                .withDetail("磁盘存在未知时段", disk.unknownSince() != null)
                .withDetail("待核对原因", alerts)
                .withDetail("本地编码字符数", snapshot.memoryCharacters())
                .withDetail("本地编码字符上限", snapshot.memoryCharacterLimit())
                .withDetail("Redis采样时间", snapshot.redisSampledAt())
                .withDetail("Redis待写数量", metrics.redisPending())
                .withDetail("Redis待写与处理中容量", properties.getRedisQueueCapacity())
                .withDetail("Redis处理中数量", metrics.redisProcessing())
                .withDetail("Redis隔离数量", metrics.redisDeadLetter())
                .withDetail("Redis隔离容量", properties.getDeadLetterCapacity())
                .withDetail("本地待写数量", metrics.localPending())
                .withDetail("本地队列容量", metrics.localCapacity())
                .withDetail("写失败Redis缓冲累计", metrics.writeFailureRedisBuffered())
                .withDetail("拒绝Redis缓冲累计", metrics.rejectedRedisBuffered())
                .withDetail("写失败本地缓冲累计", metrics.writeFailureLocalBuffered())
                .withDetail("拒绝本地缓冲累计", metrics.rejectedLocalBuffered())
                .withDetail("写失败丢弃累计", metrics.writeFailureDropped())
                .withDetail("拒绝丢弃累计", metrics.rejectedDropped())
                .withDetail("写失败缓冲关闭累计", metrics.writeFailureDisabled())
                .withDetail("拒绝缓冲关闭累计", metrics.rejectedDisabled())
                .build();
    }
}
