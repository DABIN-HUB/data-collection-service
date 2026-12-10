package com.wangbin.collector.core.collector.scheduler;

import com.wangbin.collector.core.config.protocol.ProtocolBatchPolicy;
import com.wangbin.collector.core.config.protocol.ProtocolDescriptorRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 调度批量策略查询，具体协议参数由所属 Provider 维护。 */
@Component
@RequiredArgsConstructor
class ProtocolBatchStrategy {

    private final ProtocolDescriptorRegistry registry;

    ProtocolBatchPolicy resolve(String protocol) {
        return registry.resolveBatchPolicy(protocol);
    }

    int defaultBatchSize(String protocol) {
        return resolve(protocol).defaultBatchSize();
    }

    int maxBatchSize(String protocol) {
        return resolve(protocol).maxBatchSize();
    }

    int maxMergedBatchSize(String protocol) {
        return resolve(protocol).maxMergedBatchSize();
    }

    int addressGapThreshold(String protocol) {
        return resolve(protocol).addressGapThreshold();
    }
}
