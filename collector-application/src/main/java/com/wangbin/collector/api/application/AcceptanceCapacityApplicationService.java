package com.wangbin.collector.api.application;

import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.ToLongFunction;

/** 补齐容量验收所需的进程边界及累计量。不采集设备数据，不启动监控任务。 */
@Service
@RequiredArgsConstructor
public class AcceptanceCapacityApplicationService {
    private final CollectionTaskGuard guard;

    /** 仅返回进程和资源数值；工作目录所在文件系统不一定是历史库所在卷。 */
    public record Host(String runtimeId, long startedAt, long uptimeMs, long generatedAt,
                       int processors, String architecture, Long gcCount, Long gcTimeMs, Long usableBytes) { }

    /** 起止快照的时长以同一进程的运行时间求差，不用客户端墙钟。 */
    public Host snapshot() {
        var runtime = ManagementFactory.getRuntimeMXBean();
        var system = ManagementFactory.getOperatingSystemMXBean();
        var collectors = ManagementFactory.getGarbageCollectorMXBeans();
        return new Host(guard.runtimeId(), runtime.getStartTime(), runtime.getUptime(), System.currentTimeMillis(),
                system.getAvailableProcessors(), system.getArch(),
                sum(collectors, GarbageCollectorMXBean::getCollectionCount),
                sum(collectors, GarbageCollectorMXBean::getCollectionTime), usableBytes());
    }

    private Long sum(List<GarbageCollectorMXBean> collectors, ToLongFunction<GarbageCollectorMXBean> metric) {
        if (collectors.isEmpty()) return null;
        long total = 0L;
        for (var collector : collectors) {
            long value = metric.applyAsLong(collector);
            if (value < 0 || !collector.isValid() || Long.MAX_VALUE - total < value) return null;
            total += value;
        }
        return total;
    }

    private Long usableBytes() {
        try {
            return Files.getFileStore(Path.of(".").toAbsolutePath()).getUsableSpace();
        } catch (IOException | SecurityException | UnsupportedOperationException unavailable) {
            // 卷不可读时保留其他指标；缺失不能报告为剩余空间为零。
            return null;
        }
    }
}
