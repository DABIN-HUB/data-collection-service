package com.wangbin.collector.core.collector.runtime;

import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Cadence;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** 仅跟踪当前轮询点；按实际发起时间计槽，不用接口响应时间或设备墙钟推算周期。 */
final class PollingCadence {
    /** 最多保留最近三十二个完整发起间隔及同一时间范围的有效值间隔。 */
    static final int LIMIT = 32;
    /** 至少两个完整间隔才给出达标率和分位。 */
    private static final int MIN_INTERVALS = 2;
    private final long configuredMs;
    private final long[] starts = new long[LIMIT + 1];
    private final long[] arrivals = new long[LIMIT + 1];
    private long effectiveMs;
    private int startCount;
    private int arrivalCount;
    private int nextStart;
    private int nextArrival;
    private int failuresBeforeWindow;

    PollingCadence(long configuredMs) {
        this.configuredMs = configuredMs;
        this.effectiveMs = configuredMs;
    }

    void started(long now, long targetMs) {
        started(now, targetMs, 0);
    }

    synchronized void started(long now, long targetMs, int failures) {
        if (startCount > 0 && now - starts[(nextStart + starts.length - 1) % starts.length] <= 0) return;
        if (targetMs <= 0) targetMs = configuredMs;
        if (targetMs != effectiveMs) {
            // 不把不同自适应目标下的样本拿来评价新周期。
            effectiveMs = targetMs;
            startCount = arrivalCount = nextStart = nextArrival = 0;
        }
        if (startCount == 0) failuresBeforeWindow = failures;
        starts[nextStart] = now;
        nextStart = (nextStart + 1) % starts.length;
        startCount = Math.min(starts.length, startCount + 1);
    }

    synchronized void arrived(long now) {
        if (startCount == 0) return;
        failuresBeforeWindow = 0;
        arrivals[nextArrival] = now;
        nextArrival = (nextArrival + 1) % arrivals.length;
        arrivalCount = Math.min(arrivals.length, arrivalCount + 1);
    }

    synchronized Cadence snapshot(String pointId, int failures, long now, long at) {
        long[] initiated = ordered(starts, nextStart, startCount);
        long[] received = ordered(arrivals, nextArrival, arrivalCount);
        // 查询遍历期间可能已经收到更新的观测，避免把未来间隔混入同一时间边界。
        if ((startCount > 0 && initiated[startCount - 1] - now > 0)
                || (arrivalCount > 0 && received[arrivalCount - 1] - now > 0)) {
            now = System.nanoTime();
            at = System.currentTimeMillis();
        }
        long first = startCount == 0 ? now : initiated[0];
        long[] gaps = intervals(initiated, first);
        long[] valid = intervals(received, first);
        long period = TimeUnit.MILLISECONDS.toNanos(effectiveMs);
        long pending = startCount == 0 ? 0 : Math.max(0, now - initiated[startCount - 1]);
        // 首次发起作为左锚点；整窗计算应执行数，保留各间隔不足一周期的累积漂移和尾段积压。
        // 过早的补读不能抵销后续已经到期却未发起的周期。
        long tail = pending / period;
        long expected = Math.max(gaps.length + tail, (now - first) / period);
        // 即使整窗还没有少发一轮，超出当前目标的间隔也不能算作按时发起。
        // 用应执行数减按时数，避免同一尾段既算漏发又重复算超期。
        int onTime = 0;
        for (long gap : gaps) {
            if (gap <= period) onTime++;
        }
        long over = expected - onTime;
        Double rate = gaps.length < MIN_INTERVALS ? null : 100D * onTime / expected;
        return new Cadence(pointId, configuredMs, effectiveMs,
                at - TimeUnit.NANOSECONDS.toMillis(now - first), expected, gaps.length, over,
                startCount == 0 ? 0 : Math.max(0, failures - failuresBeforeWindow),
                gaps.length, valid.length, p95(gaps), p95(valid),
                startCount == 0 ? null : pending / 1_000_000D,
                arrivalCount == 0 || received[arrivalCount - 1] - first < 0 ? null
                        : Math.max(0L, now - received[arrivalCount - 1]) / 1_000_000D, rate);
    }

    private static long[] ordered(long[] ring, int next, int size) {
        long[] values = new long[size];
        int offset = (next + ring.length - size) % ring.length;
        for (int i = 0; i < size; i++) values[i] = ring[(offset + i) % ring.length];
        return values;
    }

    private static long[] intervals(long[] values, long first) {
        int count = 0;
        long[] result = new long[Math.max(0, values.length - 1)];
        for (int i = 1; i < values.length; i++) {
            if (values[i - 1] - first >= 0) result[count++] = values[i] - values[i - 1];
        }
        return Arrays.copyOf(result, count);
    }

    private static Double p95(long[] gaps) {
        if (gaps.length < MIN_INTERVALS) return null;
        Arrays.sort(gaps);
        return AcquisitionStageWindow.percentile(gaps, 95);
    }
}
