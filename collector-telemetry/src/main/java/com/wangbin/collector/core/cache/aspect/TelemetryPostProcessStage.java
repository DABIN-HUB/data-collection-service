package com.wangbin.collector.core.cache.aspect;

import java.util.concurrent.RejectedExecutionException;

/**
 * 定义当前模块的业务契约。
 */
public interface TelemetryPostProcessStage {

    /**
     * 执行当前业务逻辑。
     */
    TelemetryStageType type();

    /**
     * 执行当前业务逻辑。
     */
    String name();

    /**
     * 执行当前业务逻辑。
     */
    boolean enabled(TelemetryPostProcessContext context);

    /**
     * 处理当前业务流程。
     */
    void process(TelemetryPostProcessContext context);

    /** 仅供原入口队首回放。返回 false 要求隔离原件，处理异常仍由原队首在下一周期重试。 */
    default boolean recover(TelemetryPostProcessContext context) {
        process(context);
        return true;
    }

    /** 只旁路记下未确认的阶段入口；不做补偿、存储或网络操作，不改变原任务的执行结果。 */
    default void onUnconfirmed(TelemetryPostProcessContext context, boolean rejected) {
        // 默认没有需关联的独立决策证据。
    }

    /**
     * 处理阶段执行器拒绝后的补偿入口，默认保持原有只记录拒绝的行为。
     */
    default boolean onRejected(TelemetryPostProcessContext context, RejectedExecutionException exception) {
        return false;
    }
}
