package com.wangbin.collector.core.report.outbox;

/**
 * 发件箱与上报结果共享的元数据键。
 */
public final class CloudOutboxMetadataKeys {

    public static final String RAW_DEVICE_ID = "rawDeviceId";
    public static final String PRODUCT_KEY = "productKey";
    public static final String GATEWAY_DEVICE_ID = "gatewayDeviceId";
    /** 仅用于持久提交识别的内部影子创建时间，不进入云报文。 */
    public static final String SHADOW_CREATED_AT = "shadowCreatedAt";
    /** 内部生命周期身份，仅在影子快照和 Outbox 提交项之间传递。 */
    public static final String SHADOW_LIFECYCLE_ID = "shadowLifecycleId";
    public static final String SHADOW_VERSION = "shadowVersion";
    public static final String ACK_PENDING = "ackPending";
    public static final String ACK_TIMEOUT_MS = "ackTimeoutMs";
    public static final String ACK_COMMIT_ON = "ackCommitOn";
    /** 同步 ACK 已解析的业务状态码。 */
    public static final String ACK_CODE = "ackCode";

    /**
     * 创建当前组件实例。
     */
    private CloudOutboxMetadataKeys() {
    }
}
