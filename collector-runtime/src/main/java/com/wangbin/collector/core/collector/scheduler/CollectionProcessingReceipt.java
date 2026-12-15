package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.common.domain.entity.DataPoint;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

/** 单次读取的核心处理回执；运行模块只依赖回执，不反向依赖遥测实现。 */
public final class CollectionProcessingReceipt {
    private final Map<String, CompletableFuture<PointCompletion>> points;
    private final Map<String, Long> readIntervals;
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();
    private volatile boolean cancelled;
    private final Long deadlineNanos;
    private boolean sealed;

    public CollectionProcessingReceipt(List<DataPoint> requestedPoints) {
        this(requestedPoints, null);
    }

    /** 单调截止时间直接约束核心提交，不能依赖超时通知已得到调度。 */
    CollectionProcessingReceipt(List<DataPoint> requestedPoints, Long deadlineNanos) {
        this(requestedPoints, deadlineNanos, null);
    }

    /** 按本轮计划冻结周期，不让读取后的自适应调整改变历史样本的依据。 */
    CollectionProcessingReceipt(List<DataPoint> requestedPoints, Long deadlineNanos,
                                ToLongFunction<DataPoint> intervalResolver) {
        this.deadlineNanos = deadlineNanos;
        Map<String, CompletableFuture<PointCompletion>> futures = new LinkedHashMap<>();
        Map<String, Long> periods = new LinkedHashMap<>();
        for (DataPoint point : requestedPoints) {
            if (point != null && point.getPointId() != null) {
                futures.putIfAbsent(point.getPointId(), new CompletableFuture<>());
                if (intervalResolver != null) {
                    long period = intervalResolver.applyAsLong(point);
                    if (period > 0) periods.putIfAbsent(point.getPointId(), period);
                }
            }
        }
        points = Map.copyOf(futures);
        readIntervals = Map.copyOf(periods);
    }

    public Long readIntervalMs(String pointId) {
        return pointId == null ? null : readIntervals.get(pointId);
    }

    /** 入口在异步切换之前声明所有权，读取返回后即可准确结算未返回点位。 */
    public synchronized boolean claim(String pointId) {
        return !sealed && !isCancelled() && points.containsKey(pointId) && claimed.add(pointId);
    }

    /** 由单一结论推导有效性，保留四参数入口以兼容旧调用方传入的 null 原因。 */
    public void complete(String pointId, CollectionProcessingReason reason, long sampleAt) {
        complete(pointId, reason == CollectionProcessingReason.VALID, reason.legacyCode(), sampleAt);
    }

    public void complete(String pointId, boolean valid, String reason, long sampleAt) {
        if (cancelled) return;
        CompletableFuture<PointCompletion> future = points.get(pointId);
        if (future != null) future.complete(new PointCompletion(valid, reason, sampleAt));
    }

    public void seal() {
        synchronized (this) {
            if (sealed || cancelled) return;
            sealed = true;
        }
        points.keySet().stream().filter(id -> !claimed.contains(id))
                .forEach(id -> complete(id, CollectionProcessingReason.NO_VALUE, 0L));
    }

    public void cancelWithReason(CollectionProcessingReason reason) {
        cancel(reason.legacyCode());
    }

    public void cancel(String reason) {
        synchronized (this) {
            if (cancelled) return;
            cancelled = true;
        }
        // 完成回调可能再次取得设备提交门，不能在回执锁内触发回调。
        PointCompletion cancellation = new PointCompletion(false, reason, 0L);
        points.values().forEach(future -> future.complete(cancellation));
    }

    /** 取消与最终实时副作用线性化；调用者先取得设备提交门，再进入此回执门。 */
    public synchronized boolean commitIfOpen(Runnable action) {
        if (isCancelled()) return false;
        action.run();
        return true;
    }

    public boolean isCancelled() {
        return cancelled || (deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0);
    }

    public CompletableFuture<Map<String, PointCompletion>> completion() {
        return CompletableFuture.allOf(points.values().toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            Map<String, PointCompletion> result = new LinkedHashMap<>();
            points.forEach((id, future) -> result.put(id, future.getNow(null)));
            return Map.copyOf(result);
        });
    }

    public record PointCompletion(boolean valid, String reason, long sampleAt) {
        /** 保持原记录构造器和字符串访问器不变，仅在回执边界解释旧原因码。 */
        public CollectionProcessingReason typedReason() {
            return CollectionProcessingReason.fromLegacy(valid, reason);
        }
    }
}
