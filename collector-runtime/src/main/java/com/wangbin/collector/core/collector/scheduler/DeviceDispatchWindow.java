package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Outcome;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker.StageObservation;

import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;

/** 每个运行代次一扇窗口。只排当前计划内的批次引用，不排采样载荷；轮到后仍必须按原节奏认领。 */
final class DeviceDispatchWindow {
    private final LinkedHashSet<DeviceBatchTask> waiting = new LinkedHashSet<>();
    private long revision = Long.MIN_VALUE;
    private Permit active;
    private boolean retired;
    private long yields;
    private long timeouts;
    // 新代次尚无读取耗时依据；只有真正返回的快速读取才能切换到普通通道。
    private boolean needsProbe = true;
    private long lastDurationMs = -1;
    private long lastLimitAt;
    private String reason;

    synchronized Permit reserve(DeviceBatchTask task) {
        if (retired || task.timeSliceRevision < revision) return null;
        if (revision != task.timeSliceRevision) {
            waiting.clear();
            revision = task.timeSliceRevision;
        }
        // 不把已退役的队首带到下一轮；没有到期点的任务在认领时立即让出。
        while (!waiting.isEmpty() && waiting.iterator().next().shouldSkip()) {
            waiting.remove(waiting.iterator().next());
        }
        if (active != null || (!waiting.isEmpty() && waiting.iterator().next() != task)) {
            waiting.add(task);
            yields++;
            return null;
        }
        waiting.remove(task);
        active = new Permit();
        return active;
    }

    /** 卡住的驱动仍持有本窗口，只保留它的在途所有权，不再牵住整个旧点表。 */
    synchronized void retire() {
        retired = true;
        waiting.clear();
    }

    synchronized void limit(String detail) {
        reason = detail;
        lastLimitAt = System.currentTimeMillis();
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(active != null, active == null ? 0 : active.elapsedMs(), waiting.size(),
                yields, timeouts, lastDurationMs, lastLimitAt, reason);
    }

    record Snapshot(boolean busy, long elapsedMs, int waiting, long yields, long timeouts,
                    long lastDurationMs, long lastLimitAt, String reason) { }

    /** 分发、底层调用与核心回执各自交还所有权。取消 Future 不等于驱动已退出。 */
    final class Permit {
        private final long started = System.nanoTime();
        private int owners = 1;
        private boolean timedOut;
        private boolean sampled;
        private boolean deferred;
        private StageObservation dispatch;
        private long submittedAt;

        /** 在任务发布到分发池前绑定原代次观测；只由第一个实际出队、拒绝或取消事件结算。 */
        synchronized void observeDispatch(StageObservation observation) {
            dispatch = observation;
            submittedAt = System.nanoTime();
        }

        synchronized void finishDispatch(Outcome outcome) {
            if (dispatch == null) return;
            long elapsed = System.nanoTime() - submittedAt;
            dispatch.finish(outcome, elapsed, elapsed);
            dispatch = null;
        }

        void markSampled() {
            synchronized (DeviceDispatchWindow.this) {
                sampled = true;
            }
        }

        long elapsedMs() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        }

        long deadlineNanos(long timeoutMs) {
            return started + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        }

        boolean slowLane(long timeoutMs) {
            synchronized (DeviceDispatchWindow.this) {
                return needsProbe || lastDurationMs >= timeoutMs / 2;
            }
        }

        /** 没有进入协议池的批次只让出本轮，不用排队耗时覆盖真实读取耗时。 */
        void deferRead() {
            synchronized (DeviceDispatchWindow.this) {
                deferred = true;
                yields++;
                limit("首读或慢读准入已满，等待下轮分发");
            }
        }

        boolean isDeferred() {
            synchronized (DeviceDispatchWindow.this) {
                return deferred;
            }
        }

        long remainingNanos(long timeoutMs) {
            return TimeUnit.MILLISECONDS.toNanos(timeoutMs) - (System.nanoTime() - started);
        }

        void timeout(String detail) {
            synchronized (DeviceDispatchWindow.this) {
                if (active != this || timedOut) return;
                timedOut = true;
                timeouts++;
                limit(detail);
            }
        }

        void retain() {
            synchronized (DeviceDispatchWindow.this) {
                owners++;
            }
        }

        void release(boolean dispatched) {
            synchronized (DeviceDispatchWindow.this) {
                if (--owners != 0 || active != this) return;
                if (dispatched && !deferred) {
                    lastDurationMs = elapsedMs();
                    needsProbe = timedOut || !sampled;
                }
                active = null;
            }
        }
    }
}
