package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.core.collector.protocol.iec.Iec61850Collector;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * IEC 61850 协议元数据提供者。
 */
@Component
@Order(170)
public class Iec61850ProtocolDescriptorProvider implements ProtocolDescriptorProvider {

    @Override
    public void register(ProtocolDescriptorRegistry registry) {
        registry.registerPrimary(new ProtocolBatchPolicy(50, 100, 100, 50), registry.descriptor("IEC61850", "IEC 61850",
                "IEC61850 MMS collection.",
                List.of("IEC_61850"), Iec61850Collector.class, "IEC61850", 102,
                ProtocolAddressingMode.SYMBOLIC,
                ProtocolCapabilityState.SUPPORTED,
                ProtocolCapabilityState.SUPPORTED,
                ProtocolCapabilityState.RUNTIME_DEPENDENT,
                ProtocolCapabilityState.RUNTIME_DEPENDENT,
                List.of("LD0/MMXU1.A.phsA.cVal.mag.f"),
                registry.fields(
                        registry.field("host", "string", "Device host", true, "127.0.0.1", null, "connection"),
                        registry.field("port", "number", "MMS port", true, "102", null, "connection"),
                        registry.field("timeout", "number", "Protocol timeout (ms)", true, "10000", null, "advanced"),
                        registry.field("readTimeout", "number", "Read timeout (ms)", false, "10000", null, "advanced")))
                .withCapabilities(new ProtocolCapabilities(
                        "Beanit IEC 61850", "1.9.0",
                        "MMS 关联成功并加载服务器模型",
                        "以对象引用和功能约束定位基础数据属性",
                        "遍历属性逐项读取，不保证单个 MMS 请求",
                        "受属性类型和控制模型限制",
                        "报告依赖目标数据集和报告控制块配置",
                        "可加载和刷新模型，不提供任意节点的通用浏览命令",
                        "刷新模型、读写、选择与操作",
                        null)));
    }
}
