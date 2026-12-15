package com.wangbin.collector.core.cache.aspect;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** 每条通道只保留累计数和最近一个受影响身份，不保存原值、报文和异常文本。 */
public final class TelemetryPressure {
    public enum Lane {
        ENTRY(4), CACHE(0), STREAM(2), HISTORY(2), REPORT(2), REPLAY(2);

        /** 补偿在公共 I/O 池内的独立在途上限，零表示不允许同步兜底。 */
        private final int limit;

        Lane(int limit) {
            this.limit = limit;
        }
    }

    public record Impact(String deviceId, String pointId, Long generation, long sampleAt, long at, String reason) { }
    public record Snapshot(Lane stage, int queued, int active, int capacity, int compensating,
                           long rejected, long failed, long compensated, long uncompensated,
                           long paused, long shutdown, Impact latest) { }

    static final class Counter {
        private final Semaphore permits;
        final LongAdder rejected = new LongAdder();
        final LongAdder failed = new LongAdder();
        final LongAdder compensated = new LongAdder();
        final LongAdder uncompensated = new LongAdder();
        final LongAdder paused = new LongAdder();
        final LongAdder shutdown = new LongAdder();
        private volatile Impact latest;

        Counter(Lane lane) {
            permits = new Semaphore(lane.limit);
        }

        void impact(TelemetryPostProcessContext context, String reason) {
            latest = new Impact(context == null ? null : context.deviceId(),
                    context == null || context.point() == null ? null : context.point().getPointId(),
                    context == null ? null : context.generation(), context == null ? 0 : context.sampleAt(),
                    System.currentTimeMillis(), reason);
        }
    }

    private final EnumMap<Lane, Counter> counters = new EnumMap<>(Lane.class);
    private final Executor io;

    TelemetryPressure(Executor io) {
        this.io = io;
        for (Lane lane : Lane.values()) counters.put(lane, new Counter(lane));
    }

    Counter counter(Lane lane) {
        return counters.get(lane);
    }

    public void replayIssue(TelemetryPostProcessContext context, String reason, boolean paused) {
        Counter counter = counter(Lane.REPLAY);
        if (paused) counter.paused.increment();
        else counter.failed.increment();
        counter.impact(context, reason);
    }

    /** 在途额度包括仍在等待执行的任务；停机时不能仅检查队列长度。 */
    public int inFlight(Lane lane) {
        return lane.limit - counter(lane).permits.availablePermits();
    }

    /** 现有 I/O 池满载时会回调提交线程，关闭时还可能静默拒绝；两种情况均不能执行载荷。 */
    public boolean offload(Lane lane, Runnable work) {
        Semaphore permits = counter(lane).permits;
        if (!permits.tryAcquire()) return false;
        AtomicBoolean pending = new AtomicBoolean(true);
        // 同一线程稍后从队列取出下一个任务是合法情况，只有 execute 尚未返回时才属于同步回退。
        AtomicBoolean submitting = new AtomicBoolean(true);
        Thread caller = Thread.currentThread();
        try {
            io.execute(() -> {
                if (io instanceof ExecutorService && submitting.get() && Thread.currentThread() == caller) {
                    throw new RejectedExecutionException("禁止在调用线程执行补偿");
                }
                if (!pending.compareAndSet(true, false)) return;
                try {
                    work.run();
                } finally {
                    permits.release();
                }
            });
            if (io instanceof ExecutorService service && service.isShutdown() && pending.compareAndSet(true, false)) {
                permits.release();
                return false;
            }
            return true;
        } catch (RejectedExecutionException rejected) {
            if (pending.compareAndSet(true, false)) permits.release();
            return false;
        } finally {
            submitting.set(false);
        }
    }

    Snapshot snapshot(Lane lane, int queued, int active, int capacity) {
        Counter counter = counter(lane);
        return new Snapshot(lane, queued, active, capacity, lane.limit - counter.permits.availablePermits(),
                counter.rejected.sum(), counter.failed.sum(), counter.compensated.sum(), counter.uncompensated.sum(),
                counter.paused.sum(), counter.shutdown.sum(), counter.latest);
    }

    public List<Snapshot> counters() {
        return Arrays.stream(Lane.values()).map(lane -> snapshot(lane, -1, -1, -1)).toList();
    }
}
