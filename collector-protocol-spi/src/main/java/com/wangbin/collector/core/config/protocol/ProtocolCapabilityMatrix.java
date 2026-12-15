package com.wangbin.collector.core.config.protocol;

import java.util.List;

import static com.wangbin.collector.core.config.protocol.ProtocolCapabilityState.UNSUPPORTED;

/** 只读能力投影。已实现与已在指定品牌、型号、固件上验证是两个独立结论。 */
public record ProtocolCapabilityMatrix(String collector, String driver, String driverVersion,
                                       String connectionType, ProtocolAddressingMode addressingMode,
                                       ProtocolBatchPolicy batchPolicy, Evidence evidence, List<Entry> entries) {

    public record Entry(String key, String label, ProtocolCapabilityState state, String detail) {
    }

    /** 未绑定具名设备和可复查记录时，只能公布源码级别，不得推断仿真或实机通过。 */
    public record Evidence(String level, String brand, String model, String firmware,
                           String simulation, String hardware) {
    }

    static ProtocolCapabilityMatrix from(ProtocolDescriptor descriptor) {
        ProtocolCapabilities profile = descriptor.capabilities();
        if (profile == null) {
            return null;
        }
        ProtocolCapabilityState state = descriptor.implementationState();
        PointAddressPlanner planner = descriptor.addressPlanner();
        boolean isolated = descriptor.implemented() && profile.supportsIsolatedRead();
        boolean browse = isolated && profile.isolatedBrowse() && descriptor.browseCapability().isAvailable();
        List<Entry> entries = List.of(
                new Entry("driver", "驱动", state, profile.driver() + " · " + profile.driverVersion()),
                new Entry("connection", "连接条件", state, profile.connection()),
                new Entry("address", "寻址示例", state, String.join("、", descriptor.pointAddressHints())),
                new Entry("dataTypes", "类型依据", state, descriptor.primaryTypeField()
                        + "；候选类型须与地址、驱动及目标设备匹配"),
                new Entry("read", "单点读取", state, profile.read()),
                new Entry("batchRead", "批量读取", state, profile.batchRead()),
                new Entry("write", "写入", descriptor.writeCapability(), profile.write()),
                new Entry("subscription", "订阅或推送", descriptor.subscriptionCapability(), profile.subscription()),
                new Entry("browse", "浏览", descriptor.browseCapability(), profile.browse()),
                new Entry("debug", "采集器命令", state, profile.debug()),
                new Entry("isolatedRead", "隔离试读", isolated ? ProtocolCapabilityState.RUNTIME_DEPENDENT : UNSUPPORTED,
                        isolated ? profile.isolatedRead() : "无独立试读适配器，不占用正式采集连接"),
                new Entry("isolatedBrowse", "隔离浏览", browse ? ProtocolCapabilityState.RUNTIME_DEPENDENT : UNSUPPORTED,
                        browse ? "仅限已授权起点下的一级节点" : "未提供隔离浏览"),
                new Entry("addressPlanning", "地址规划", planner == null ? UNSUPPORTED : state,
                        planner == null ? "未提供安全递增规则，请逐点填写" : planner.description()));
        return new ProtocolCapabilityMatrix(descriptor.collectorClass().getSimpleName(), profile.driver(),
                profile.driverVersion(), descriptor.connectionType(), descriptor.addressingMode(),
                descriptor.batchPolicy(), new Evidence("SOURCE_ONLY", null, null, null,
                "未绑定仿真记录", "未绑定实机记录"), entries);
    }
}
