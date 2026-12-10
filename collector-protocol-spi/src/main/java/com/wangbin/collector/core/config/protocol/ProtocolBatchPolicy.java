package com.wangbin.collector.core.config.protocol;

/**
 * 协议调度层的批次点数和地址间隔策略，不替代采集器的实际报文边界校验。
 */
public record ProtocolBatchPolicy(int defaultBatchSize,
                                  int maxBatchSize,
                                  int maxMergedBatchSize,
                                  int addressGapThreshold) {

    public static final ProtocolBatchPolicy DEFAULT = new ProtocolBatchPolicy(50, 200, 100, 50);

    public ProtocolBatchPolicy {
        if (defaultBatchSize <= 0 || maxBatchSize < defaultBatchSize
                || maxMergedBatchSize <= 0 || addressGapThreshold < 0) {
            throw new IllegalArgumentException("协议批量策略参数无效");
        }
    }
}
