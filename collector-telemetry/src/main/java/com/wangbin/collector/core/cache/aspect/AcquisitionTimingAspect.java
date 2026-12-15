package com.wangbin.collector.core.cache.aspect;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Outcome;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Stage;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.PointRuntimeStateService;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.processor.ProcessResult;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 只观测已有的实际同步调用；不替换任务、不等待异步处理、不读取或记录点值。 */
@Aspect
@Component
@RequiredArgsConstructor
public class AcquisitionTimingAspect {
    private final AcquisitionRuntimeTracker tracker;
    private final CollectionTaskGuard guard;
    private final PointRuntimeStateService pointStates;
    private final CollectorProperties properties;

    /** 初次连接由调用参数明确传入代次；不以连接返回判断首采。 */
    @Around("execution(* com.wangbin.collector.core.collector.manager.CollectionManager.connectDevice(String,long))")
    public Object connect(ProceedingJoinPoint call) throws Throwable {
        if (!tracker.monitoringEnabled()) return call.proceed();
        Object[] args = call.getArgs();
        return measure(call, (String) args[0], (Long) args[1], Stage.CONNECT);
    }

    /** 批读包含协议转换和同步质量处理，嵌套阶段不可相加。 */
    @Around("execution(* com.wangbin.collector.core.collector.manager.CollectionManager.readPoints(..))")
    public Object read(ProceedingJoinPoint call) throws Throwable {
        var context = guard.captureCurrentContext();
        if (!tracker.monitoringEnabled() || context == null || context.receipt() == null
                || !java.util.Objects.equals(call.getArgs()[0], context.deviceId())) return call.proceed();
        // 周期指标不可用时跳过此次观测；实际调用在保护块之外且只执行一次。
        try {
            long now = System.nanoTime();
            if (call.getArgs()[1] instanceof List<?> points) {
                for (Object value : points) {
                    if (!(value instanceof DataPoint point)) continue;
                    Long scheduled = context.receipt().readIntervalMs(point.getPointId());
                    long target = scheduled != null ? scheduled : point.getCurrentCollectionInterval();
                    if (scheduled == null && properties.getAdaptiveCollection().isEnabled()) {
                        var state = pointStates.snapshot(context.deviceId(), point);
                        if (state != null && state.currentCollectionInterval() > 0) target = state.currentCollectionInterval();
                    }
                    tracker.recordReadStart(context.deviceId(), context.generation(), point, target, now);
                }
            }
        } catch (RuntimeException unavailable) {
            tracker.recordObservationGap(context.deviceId(), context.generation());
        }
        return measure(call, context.deviceId(), context.generation(), Stage.READ);
    }

    @Around("execution(* com.wangbin.collector.core.processor.AbstractDataProcessor.process(..))"
            + " && target(com.wangbin.collector.core.processor.DataQualityProcessor)"
            + " || execution(* com.wangbin.collector.core.processor.DataQualityProcessor.processWithSideEffectGuard(..))")
    public Object quality(ProceedingJoinPoint call) throws Throwable {
        var context = guard.captureCurrentContext();
        if (!tracker.monitoringEnabled() || context == null || context.receipt() == null) return call.proceed();
        return measure(call, context.deviceId(), context.generation(), Stage.QUALITY);
    }

    private Object measure(ProceedingJoinPoint call, String deviceId, long generation, Stage stage) throws Throwable {
        var observation = tracker.beginStage(deviceId, generation, stage);
        if (observation == null) return call.proceed();
        long start = System.nanoTime();
        Outcome outcome = Outcome.FAILED;
        try {
            Object result = call.proceed();
            boolean failed = switch (stage) {
                case READ -> !(result instanceof Map<?, ?> values) || values.isEmpty()
                        || values.values().stream().allMatch(java.util.Objects::isNull);
                case QUALITY -> !(result instanceof ProcessResult quality) || !quality.isSuccess()
                        || !quality.isQualityAcceptable();
                default -> false;
            };
            if (!failed) outcome = Outcome.COMPLETED;
            return result;
        } finally {
            observation.finish(outcome, System.nanoTime() - start, -1L);
        }
    }
}
