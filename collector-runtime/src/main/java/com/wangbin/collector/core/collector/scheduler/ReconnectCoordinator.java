package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.core.collector.manager.CollectionManager;
import com.wangbin.collector.core.collector.protocol.base.ProtocolCollector;
import com.wangbin.collector.core.config.CollectorProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.wangbin.collector.common.logging.RateLimitedLogReporter;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadLocalRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 协调设备异步重连、退避和旧代次隔离。
 */
@Slf4j
@Component
public class ReconnectCoordinator {

    private final RateLimitedLogReporter failures = new RateLimitedLogReporter(log);
    private final CollectionManager collectionManager;
    private final CollectorProperties collectorProperties;
    private final CollectionTaskGuard collectionTaskGuard;
    private final SchedulerRuntimeState runtimeState;
    private final ThreadPoolExecutor reconnectExecutor;
    private final ScheduledExecutorService timeSliceScheduler;
    private final Semaphore waitingSlots;
    private final java.util.concurrent.ConcurrentHashMap<String, ReconnectState> reconnectStates = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong reconnectAttemptCount = new AtomicLong(0);
    private final AtomicLong reconnectSuccessCount = new AtomicLong(0);
    private final AtomicLong reconnectFailureCount = new AtomicLong(0);

    /** 保留原有手工构造方式；没有定时器时仍由调用方驱动重试。 */
    public ReconnectCoordinator(CollectionManager collectionManager,
                                CollectorProperties collectorProperties,
                                CollectionTaskGuard collectionTaskGuard,
                                SchedulerRuntimeState runtimeState,
                                ThreadPoolExecutor reconnectExecutor) {
        this(collectionManager, collectorProperties, collectionTaskGuard, runtimeState, reconnectExecutor, null);
    }

    @Autowired
    public ReconnectCoordinator(CollectionManager collectionManager,
                                CollectorProperties collectorProperties,
                                CollectionTaskGuard collectionTaskGuard,
                                SchedulerRuntimeState runtimeState,
                                @Qualifier("deviceReconnectExecutor") ThreadPoolExecutor reconnectExecutor,
                                @Qualifier("timeSliceScheduler") ScheduledExecutorService timeSliceScheduler) {
        this.collectionManager = collectionManager;
        this.collectorProperties = collectorProperties;
        this.collectionTaskGuard = collectionTaskGuard;
        this.runtimeState = runtimeState;
        this.reconnectExecutor = reconnectExecutor;
        this.timeSliceScheduler = timeSliceScheduler;
        // 定时器只做短暂移交，等待名额以既有重连队列容量为界。
        this.waitingSlots = new Semaphore(timeSliceScheduler == null ? 0
                : Math.max(1, reconnectExecutor.getQueue().remainingCapacity()));
    }

    public void scheduleIfNeeded(String deviceId, long generation) {
        if (!collectionTaskGuard.isCurrent(deviceId, generation)) {
            return;
        }
        ProtocolCollector expected = collectionManager.getCollector(deviceId);
        if (expected == null || !expected.isAutomaticReconnectAllowed()) return;
        long intent = runtimeState.getIntentRevision(deviceId);
        ReconnectState state = reconnectStates.compute(deviceId, (id, existing) -> {
            if (!isReconnectEligible(id, generation) || collectionManager.getCollector(id) != expected
                    || !runtimeState.isRunningIntent(id, intent)) return existing;
            if (existing != null && existing.generation == generation && existing.collector == expected
                    && existing.intent == intent) return existing;
            cancel(existing);
            return new ReconnectState(generation, expected, intent);
        });
        if (state == null || state.intent != intent || state.generation != generation || state.collector != expected
                || !state.reconnecting.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        if (!owns(deviceId, state) || !expected.isAutomaticReconnectAllowed()) {
            reconnectStates.remove(deviceId, state);
            return;
        }
        if (now < state.nextRetryAt.get()) {
            state.reconnecting.set(false);
            return;
        }
        FutureTask<Void> work = new FutureTask<>(() -> executeReconnect(deviceId, generation, state), null);
        state.work = work;
        if (timeSliceScheduler == null) {
            submitReconnect(deviceId, state, work);
            return;
        }
        // 仅在退避时间戳上加抖动仍会被一次轮询合并。首次断线和重试均在实际投递前散布。
        long spread = computeReconnectDelayMs(1) / 4;
        if (state.consecutiveFailures.get() > 0) spread = Math.min(spread, state.retrySlackMs);
        long delay = ThreadLocalRandom.current().nextLong(spread + 1);
        synchronized (state) {
            if (work.isCancelled() || reconnectStates.get(deviceId) != state) return;
            if (waitingSlots.tryAcquire()) {
                try {
                    state.nextRetryAt.set(now + Math.min(delay, Long.MAX_VALUE - now));
                    state.timer = timeSliceScheduler.schedule(() -> {
                        synchronized (state) {
                            if (state.timer == null || state.work != work) return;
                            state.timer = null;
                            waitingSlots.release();
                        }
                        submitReconnect(deviceId, state, work);
                    }, delay, TimeUnit.MILLISECONDS);
                    return;
                } catch (RejectedExecutionException rejected) {
                    waitingSlots.release();
                }
            }
        }
        rejectReconnect(deviceId, state, "重连等待队列拒绝");
    }

    private void submitReconnect(String deviceId, ReconnectState state, FutureTask<Void> work) {
        if (work.isCancelled() || !owns(deviceId, state)) {
            work.cancel(false);
            reconnectStates.remove(deviceId, state);
            return;
        }
        reconnectAttemptCount.incrementAndGet();
        state.lastAttemptAt.set(System.currentTimeMillis());
        try {
            reconnectExecutor.execute(work);
            // 撤销可能发生在句柄登记和实际入队之间。
            if (work.isCancelled() || !owns(deviceId, state)) {
                work.cancel(true);
                reconnectExecutor.remove(work);
                reconnectStates.remove(deviceId, state);
            }
        } catch (RejectedExecutionException e) {
            rejectReconnect(deviceId, state, "重连队列拒绝");
        }
    }

    private void rejectReconnect(String deviceId, ReconnectState state, String reason) {
        if (owns(deviceId, state)) recordFailure(deviceId, state, reason);
        else reconnectStates.remove(deviceId, state);
        state.work = null;
        state.reconnecting.set(false);
    }

    private boolean owns(String id, ReconnectState state) {
        return reconnectStates.get(id) == state && runtimeState.isRunningIntent(id, state.intent)
                && isLifecycleEligible(id, state.generation) && collectionManager.getCollector(id) == state.collector;
    }

    private void recordFailure(String id, ReconnectState state, String reason) {
        long delayMs = scheduleNextReconnectRetry(state);
        state.reason = reason;
        reconnectFailureCount.incrementAndGet();
        failures.warn("reconnect", "设备重连受限，设备={}，代次={}，原因={}，重试等待毫秒={}",
                id, state.generation, reason, delayMs);
    }

    void executeReconnect(String deviceId, long generation, ReconnectState state) {
        long startTime = System.currentTimeMillis();
        boolean success = false;
        try {
            if (!owns(deviceId, state) || !isReconnectEligible(deviceId, generation)
                    || state.collector == null || !state.collector.isAutomaticReconnectAllowed()) {
                return;
            }
            log.info("设备重连开始 deviceId={} action=RECONNECT source=RECONNECT generation={} desiredState={}",
                    deviceId, generation, runtimeState.getDesiredState(deviceId));
            if (state.collector.isConnected()) {
                state.nextRetryAt.set(0L);
                state.consecutiveFailures.set(0);
                state.reason = null;
                return;
            }
            if (!owns(deviceId, state)) return;
            if (!collectionManager.reconnectDeviceAutomatically(deviceId, generation, state.collector)) {
                if (owns(deviceId, state) && state.collector.isAutomaticReconnectAllowed()) {
                    recordFailure(deviceId, state, "协议重连未确认");
                }
                return;
            }
            if (collectionManager.getCollector(deviceId) != state.collector) return;
            if (!isLifecycleEligible(deviceId, generation)) {
                collectionManager.cleanupDeviceIfGeneration(deviceId, generation);
                return;
            }
            if (!owns(deviceId, state)) return;
            state.reason = null;
            state.consecutiveFailures.set(0);
            state.nextRetryAt.set(0L);
            success = true;
            reconnectSuccessCount.incrementAndGet();
            log.info("设备重连完成 deviceId={} action=RECONNECT source=RECONNECT generation={} desiredState={}",
                    deviceId, generation, runtimeState.getDesiredState(deviceId));
        } catch (Exception e) {
            if (owns(deviceId, state)) recordFailure(deviceId, state, "协议重连异常");
        } finally {
            state.lastDurationMs.set(System.currentTimeMillis() - startTime);
            if (success) state.lastSuccessAt.set(System.currentTimeMillis());
            state.work = null;
            if (!owns(deviceId, state) || !state.collector.isAutomaticReconnectAllowed()) {
                reconnectStates.remove(deviceId, state);
            }
            state.reconnecting.set(false);
        }
    }

    boolean isReconnectEligible(String deviceId, long generation) {
        ProtocolCollector collector = collectionManager.getCollector(deviceId);
        return isLifecycleEligible(deviceId, generation) && collector != null && collector.isAutomaticReconnectAllowed();
    }

    private boolean isLifecycleEligible(String deviceId, long generation) {
        DeviceScheduleInfo scheduleInfo = runtimeState.getScheduleInfo(deviceId);
        return !runtimeState.isClosed()
                && runtimeState.getDesiredState(deviceId) == SchedulerRuntimeState.DesiredState.RUNNING
                && scheduleInfo != null
                && scheduleInfo.isRunning()
                && scheduleInfo.getGeneration() == generation
                && collectionTaskGuard.isCurrent(deviceId, generation)
                && !runtimeState.isStarting(deviceId);
    }

    long scheduleNextReconnectRetry(ReconnectState state) {
        int failureCount = Math.max(1, state.consecutiveFailures.incrementAndGet());
        long ceiling = computeReconnectDelayMs(failureCount);
        // 保持配置上限，到达上限后仍打散重试。
        long delayMs = ceiling - ThreadLocalRandom.current().nextLong(ceiling / 4 + 1);
        // 下一轮移交只用退避上限内尚未使用的余量。
        state.retrySlackMs = ceiling - delayMs;
        long now = System.currentTimeMillis();
        state.nextRetryAt.set(now + Math.min(delayMs, Long.MAX_VALUE - now));
        return delayMs;
    }

    long computeReconnectDelayMs(int failureCount) {
        long baseDelayMs = Math.max(100L, collectorProperties.getScheduler().getReconnectBaseDelayMs());
        long maxDelayMs = Math.max(baseDelayMs, collectorProperties.getScheduler().getReconnectMaxDelayMs());
        long delayMs = baseDelayMs;
        for (int i = 1; i < failureCount; i++) {
            if (delayMs >= maxDelayMs) {
                break;
            }
            delayMs = delayMs >= maxDelayMs / 2 + maxDelayMs % 2 ? maxDelayMs : delayMs * 2;
        }
        return delayMs;
    }

    public void clear(String deviceId) {
        cancel(reconnectStates.remove(deviceId));
    }

    void clearIfGeneration(String deviceId, long generation) {
        ReconnectState state = reconnectStates.get(deviceId);
        if (state != null && state.generation == generation && reconnectStates.remove(deviceId, state)) {
            cancel(state);
        }
    }

    void clearAll() {
        reconnectStates.forEach((id, state) -> {
            if (reconnectStates.remove(id, state)) cancel(state);
        });
    }

    private void cancel(ReconnectState state) {
        if (state == null) return;
        synchronized (state) {
            if (state.timer != null) {
                state.timer.cancel(false);
                state.timer = null;
                waitingSlots.release();
            }
        }
        FutureTask<Void> work = state.work;
        if (work != null) {
            work.cancel(true);
            reconnectExecutor.remove(work);
        }
    }

    public record Progress(boolean active, int failures, long nextRetryAt, long attemptedAt,
                           long lastDurationMs, long connectedAt, String reason) { }

    Progress progress(String deviceId, long generation) {
        ReconnectState state = reconnectStates.get(deviceId);
        if (state == null || state.generation != generation || !owns(deviceId, state)) return null;
        return new Progress(state.reconnecting.get(), state.consecutiveFailures.get(), state.nextRetryAt.get(),
                state.lastAttemptAt.get(), state.lastDurationMs.get(), state.lastSuccessAt.get(), state.reason);
    }

    public boolean isReconnecting(String deviceId) {
        ReconnectState state = reconnectStates.get(deviceId);
        return state != null && state.reconnecting.get() && owns(deviceId, state);
    }

    public long getNextRetryAt(String deviceId) {
        ReconnectState state = reconnectStates.get(deviceId);
        return state != null && owns(deviceId, state) ? state.nextRetryAt.get() : 0L;
    }

    public int getReconnectingDeviceCount() {
        int count = 0;
        for (var entry : reconnectStates.entrySet()) {
            ReconnectState state = entry.getValue();
            if (state.reconnecting.get() && owns(entry.getKey(), state)) {
                count++;
            }
        }
        return count;
    }

    public long getAttemptCount() {
        return reconnectAttemptCount.get();
    }

    public long getSuccessCount() {
        return reconnectSuccessCount.get();
    }

    public long getFailureCount() {
        return reconnectFailureCount.get();
    }

    Set<String> getKnownDeviceIds() {
        return new HashSet<>(reconnectStates.keySet());
    }

    static final class ReconnectState {
        private final long generation;
        private final ProtocolCollector collector;

        private final long intent;
        private volatile FutureTask<Void> work;
        private ScheduledFuture<?> timer;
        private volatile long retrySlackMs;
        private volatile String reason;

        private ReconnectState(long generation, ProtocolCollector collector, long intent) {
            this.intent = intent;
            this.generation = generation;
            this.collector = collector;
        }

        private final AtomicBoolean reconnecting = new AtomicBoolean(false);
        private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        private final AtomicLong nextRetryAt = new AtomicLong(0);
        private final AtomicLong lastAttemptAt = new AtomicLong(0);
        private final AtomicLong lastSuccessAt = new AtomicLong(0);
        private final AtomicLong lastDurationMs = new AtomicLong(0);
    }
}
