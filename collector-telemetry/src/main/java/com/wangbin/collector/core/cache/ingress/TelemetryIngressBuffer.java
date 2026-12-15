package com.wangbin.collector.core.cache.ingress;

import com.wangbin.collector.core.cache.aspect.TelemetryPostProcessContext;

import java.util.List;

/**
 * 遥测后处理入口过载缓冲。
 */
public interface TelemetryIngressBuffer {

    /**
     * 将尚未进入后处理流水线的遥测上下文转入可靠缓冲。
     */
    TelemetryIngressBufferResult defer(List<TelemetryPostProcessContext> contexts, RuntimeException cause);

    /**
     * 记录入口补偿自身异常导致的显式丢弃，避免调用方只写日志后形成未知丢失。
     */
    default void recordDropped(int itemCount, RuntimeException cause) {
    }

    /** 仅可尝试有界内存队列，不允许在拒绝线程访问外部存储。 */
    default TelemetryIngressBufferResult offerLocal(List<TelemetryPostProcessContext> contexts, RuntimeException cause) {
        recordDropped(contexts.size(), cause);
        return new TelemetryIngressBufferResult(contexts.size(), 0, 0, contexts.size());
    }

    /**
     * 返回入口过载缓冲指标快照。
     */
    TelemetryIngressBufferMetrics metrics();

    /** 不访问外部存储，仅展示本进程内存风险、移交和隔离回执。 */
    record LocalPressure(boolean enabled, int queued, int capacity, int redisLimit, long dropped,
                         long isolated, long retained, long unconfirmed, boolean stopping) { }

    default LocalPressure localPressure() {
        return null;
    }

    /** 在执行器销毁前关闭回放并限时移交；无持久能力的实现不承诺保存成功。 */
    default void shutdown() {
    }

    /**
     * 测试和禁用场景使用的空实现，所有输入都会被明确计为丢弃。
     */
    static TelemetryIngressBuffer noop() {
        return new TelemetryIngressBuffer() {
            @Override
            public TelemetryIngressBufferResult defer(List<TelemetryPostProcessContext> contexts, RuntimeException cause) {
                int items = contexts == null ? 0 : contexts.size();
                return new TelemetryIngressBufferResult(items, 0, 0, items);
            }

            @Override
            public TelemetryIngressBufferMetrics metrics() {
                return TelemetryIngressBufferMetrics.empty();
            }
        };
    }
}
