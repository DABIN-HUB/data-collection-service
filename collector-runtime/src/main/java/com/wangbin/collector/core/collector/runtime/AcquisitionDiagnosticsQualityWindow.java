package com.wangbin.collector.core.collector.runtime;

import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Quality;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.QualityReport;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 只在显式读取诊断时抽样；按单调时间回看真实快照，不补齐无人观测的时间。 */
final class AcquisitionDiagnosticsQualityWindow {
    /** 最长回看十五分钟，每五秒最多保留一次，不缓存原始点值。 */
    private static final long STEP = TimeUnit.SECONDS.toNanos(5);
    /** 可选的回看窗口，单位为分钟。 */
    private static final List<Integer> MINUTES = List.of(1, 5, 15);
    private final ArrayDeque<Observation> history = new ArrayDeque<>();

    synchronized QualityReport observe(DeviceRuntimeState state) {
        long now = System.nanoTime();
        Quality current = summarize(state);
        long longest = TimeUnit.MINUTES.toNanos(MINUTES.get(MINUTES.size() - 1));
        while (!history.isEmpty() && now - history.getFirst().tick() >= longest) history.removeFirst();
        // 每次回看只含早于本次的留样；首次查询不能用当前快照冒充历史。
        List<Quality> windows = MINUTES.stream().map(minutes -> aggregate(minutes, now)).toList();
        if (history.isEmpty() || now - history.getLast().tick() >= STEP) {
            history.addLast(new Observation(now, current));
        }
        return new QualityReport(state.generation(), state.runtime().configVersion(), current, windows);
    }

    /** 设备运行列表和诊断复用同一统计，列表读取不产生历史留样。 */
    static Quality summarize(DeviceRuntimeState state) {
        long expected = 0, valid = 0, failed = 0, stale = 0, read = 0, process = 0, unknown = 0;
        for (var point : state.points().values()) {
            if (!point.participating()) continue;
            expected++;
            boolean old = point.lastValueAt() > 0 && (point.stale() || !state.runtime().connected()
                    || state.runtime().reconnecting());
            if (old) stale++;
            switch (point.outcome()) {
                case OBSERVED -> {
                    if (!old) valid++;
                }
                case FAILED -> {
                    failed++;
                    switch (point.failureReason() == null ? "" : point.failureReason()) {
                        case "COMM_ERROR", "COLLECT_ERROR", "MAPPING_ERROR", "NO_VALUE" -> read++;
                        case "PROCESS_ERROR", "DECODE_ERROR", "CACHE_ERROR", "QUALITY_BAD" -> process++;
                        default -> { /* 配置和其他故障只进入失败总量。 */ }
                    }
                }
                case WAITING -> unknown++;
                case STALE -> { /* 按保留的旧值单独统计。 */ }
            }
        }
        return new Quality(0, 1, state.generatedAt(), state.generatedAt(), expected, valid, failed, stale,
                read, process, unknown, state.lastValueAt() > 0 ? state.lastValueAt() : null);
    }

    private Quality aggregate(int minutes, long now) {
        long span = TimeUnit.MINUTES.toNanos(minutes);
        long expected = 0, valid = 0, failed = 0, stale = 0, read = 0, process = 0, unknown = 0;
        int samples = 0;
        Long first = null, last = null, latest = null;
        for (Observation item : history) {
            if (now - item.tick() >= span) continue;
            Quality value = item.quality();
            if (samples++ == 0) first = value.fromAt();
            last = value.throughAt();
            expected += value.expected();
            valid += value.valid();
            failed += value.failed();
            stale += value.stale();
            read += value.readFailed();
            process += value.processFailed();
            unknown += value.unassessed();
            if (value.lastValidAt() != null && (latest == null || value.lastValidAt() > latest)) {
                latest = value.lastValidAt();
            }
        }
        return new Quality(minutes, samples, first, last, expected, valid, failed, stale, read, process, unknown, latest);
    }

    private record Observation(long tick, Quality quality) {}
}
