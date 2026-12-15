package com.wangbin.collector.core.config.protocol;

/**
 * 由所属协议声明的实现边界。调试指采集器命令入口，不代表调用方已获操作权限。
 * 规划策略只在服务端使用，不能把对象或任意配置序列化给控制台。
 */
public record ProtocolCapabilities(String driver, String driverVersion, String connection,
                                   String read, String batchRead, String write, String subscription,
                                   String browse, String debug, PointAddressPlanner planner,
                                   String isolatedRead, boolean isolatedBrowse) {
    /** 没有声明独立会话的驱动默认禁止隔离试读，不借用正式采集通道。 */
    public ProtocolCapabilities(String driver, String driverVersion, String connection,
                                String read, String batchRead, String write, String subscription,
                                String browse, String debug, PointAddressPlanner planner) {
        this(driver, driverVersion, connection, read, batchRead, write, subscription, browse, debug, planner, null, false);
    }

    public boolean supportsIsolatedRead() {
        return isolatedRead != null && !isolatedRead.isBlank();
    }
}
