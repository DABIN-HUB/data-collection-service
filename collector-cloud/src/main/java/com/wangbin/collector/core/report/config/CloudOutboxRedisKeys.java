package com.wangbin.collector.core.report.config;

/** 发件箱和影子提交共同使用的设备索引键规则。 */
public final class CloudOutboxRedisKeys {
    private CloudOutboxRedisKeys() { }

    public static String prefix(ReportProperties properties) {
        String configured = properties.getOutbox().getKeyPrefix();
        return configured.endsWith(":") ? configured : configured + ":";
    }

    public static String device(ReportProperties properties, String localDeviceId) {
        return prefix(properties) + "device:" + localDeviceId;
    }
}