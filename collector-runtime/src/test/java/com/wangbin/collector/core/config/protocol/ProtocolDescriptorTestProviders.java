package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.common.exception.CollectorException;
import com.wangbin.collector.core.collector.protocol.base.ProtocolCollector;

import java.util.List;
import java.util.Map;

/**
 * 为调度器和工厂单元测试提供轻量协议元数据。
 */
public final class ProtocolDescriptorTestProviders {

    private ProtocolDescriptorTestProviders() {
    }

    public static List<ProtocolDescriptorProvider> all() {
        return List.of(registry -> {
            registry.registerPrimary(new ProtocolBatchPolicy(125, 125, 125, 50), registry.descriptor("MODBUS_TCP", "Modbus TCP",
                    "测试 Modbus TCP", List.of(), TestCollector.class, "MODBUS_TCP", 502,
                    ProtocolAddressingMode.NUMERIC, true, true, false, List.of("40001"), List.of()));
            registry.registerPrimary(ProtocolBatchPolicy.DEFAULT, registry.descriptor("BACNET_IP", "BACnet/IP",
                    "测试 BACnet/IP", List.of("BACNET", "BACNETIP", "BACNET/IP"), TestCollector.class,
                    "BACNET_IP", 47808, ProtocolAddressingMode.MIXED, true, true, true,
                    List.of("analogInput:1.presentValue"), List.of()));
        });
    }

    public static ProtocolDescriptorRegistry registry() {
        return new ProtocolDescriptorRegistry(all());
    }

    /** 调度策略测试使用声明明确的轻量 Provider，实际协议 Provider 在 boot 模块回归。 */
    public static ProtocolDescriptorRegistry batchRegistry() {
        return new ProtocolDescriptorRegistry(List.of(registry -> {
            registerBatch(registry, "MODBUS_TCP", List.of(), new ProtocolBatchPolicy(125, 125, 125, 50));
            registerBatch(registry, "MODBUS_RTU", List.of("MODBUS_ASCII"), new ProtocolBatchPolicy(125, 125, 125, 50));
            registerBatch(registry, "SIEMENS_S7", List.of("S7"), new ProtocolBatchPolicy(200, 300, 100, 50));
            registerBatch(registry, "ETHERNET_IP", List.of("EIP"), new ProtocolBatchPolicy(64, 128, 128, 50));
            registerBatch(registry, "ADS", List.of("AMS"), new ProtocolBatchPolicy(64, 128, 128, 50));
            registerBatch(registry, "OPC_UA", List.of("OPCUA"), new ProtocolBatchPolicy(100, 200, 100, 50));
            registerBatch(registry, "OPC_UA_PLC4X", List.of("OPCUA_PLC4X"), new ProtocolBatchPolicy(100, 200, 100, 50));
            registerBatch(registry, "MQTT", List.of("MQTT_SSL"), new ProtocolBatchPolicy(30, 50, 50, 50));
            registerBatch(registry, "SNMP", List.of("SNMP_V3"), new ProtocolBatchPolicy(20, 30, 30, 50));
            registerBatch(registry, "COAP", List.of("COAP_SSL"), new ProtocolBatchPolicy(20, 20, 20, 50));
        }));
    }

    private static void registerBatch(ProtocolDescriptorRegistry registry, String code,
                                      List<String> aliases, ProtocolBatchPolicy policy) {
        registry.registerPrimary(policy, registry.descriptor(code, code, "测试批量策略", aliases,
                TestCollector.class, code, null, ProtocolAddressingMode.NUMERIC,
                true, true, false, List.of(), List.of()));
    }

    private static final class TestCollector implements ProtocolCollector {
        @Override public void init(DeviceInfo deviceInfo) throws CollectorException { }
        @Override public void connect() throws CollectorException { }
        @Override public void disconnect() throws CollectorException { }
        @Override public boolean isConnected() { return false; }
        @Override public String getConnectionStatus() { return "DISCONNECTED"; }
        @Override public String getLastError() { return null; }
        @Override public Map<String, Object> getStatistics() { return Map.of(); }
        @Override public void resetStatistics() { }
        @Override public void destroy() { }
        @Override public Map<String, Object> getDeviceStatus() throws CollectorException { return Map.of(); }
        @Override public String getCollectorType() { return "TEST"; }
        @Override public String getProtocolType() { return "TEST"; }
    }
}
