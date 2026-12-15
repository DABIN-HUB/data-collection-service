package com.wangbin.collector.core.collector.runtime;

import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Outcome;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Stage;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Timing;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 每设备、每代次、每阶段一个定长环；阶段完成不代表历史持久化或云端确认。 */
final class AcquisitionStageWindow {
    /** 最近实际完成或抛错的调用上限；不随采集时长及点位数增长。 */
    static final int CAPACITY = 128;
    private final Map<Stage, Series> series = new EnumMap<>(Stage.class);

    synchronized AcquisitionRuntimeTracker.StageObservation begin(Stage stage) {
        Series values = series.computeIfAbsent(stage, ignored -> new Series());
        values.begin();
        return values::finish;
    }

    synchronized List<Timing> snapshot() {
        return Arrays.stream(Stage.values()).map(stage -> {
            Series values = series.get(stage);
            return values == null ? new Timing(stage, 0, 0, 0, 0, 0, 0, 0,
                    null, null, null, null, null, null) : values.snapshot(stage);
        }).toList();
    }

    private static final class Series {
        private final long[] durations = new long[CAPACITY];
        private final long[] waits = new long[CAPACITY];
        private long requests;
        private long completed;
        private long failed;
        private long rejected;
        private long cancelled;
        private Outcome latestOutcome;
        private Long latestAt;
        private Double latestMs;

        private synchronized void begin() {
            requests++;
        }

        private synchronized void finish(Outcome outcome, long elapsedNanos, long queueNanos) {
            latestAt = System.currentTimeMillis();
            latestOutcome = outcome;
            latestMs = null;
            if (outcome == Outcome.REJECTED) {
                rejected++;
            } else if (outcome == Outcome.CANCELLED) {
                cancelled++;
            } else {
                int index = (int) ((completed + failed) % CAPACITY);
                if (outcome == Outcome.COMPLETED) completed++;
                else failed++;
                durations[index] = Math.max(0L, elapsedNanos);
                waits[index] = queueNanos;
                latestMs = durations[index] / 1_000_000D;
            }
        }

        private synchronized Timing snapshot(Stage stage) {
            int count = (int) Math.min(CAPACITY, completed + failed);
            long[] times = Arrays.copyOf(durations, count);
            Arrays.sort(times);
            long[] queues = Arrays.stream(waits, 0, count).filter(value -> value >= 0L).sorted().toArray();
            return new Timing(stage, requests, requests - completed - failed - rejected - cancelled,
                    completed, failed, rejected, cancelled, count, percentile(times, 50), percentile(times, 95),
                    percentile(queues, 95), latestMs, latestAt, latestOutcome);
        }
    }

    static Double percentile(long[] sorted, int percent) {
        if (sorted.length == 0) return null;
        return sorted[(sorted.length * percent - 1) / 100] / 1_000_000D;
    }
}
