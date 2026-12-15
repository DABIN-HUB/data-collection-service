package com.wangbin.collector.storage.constant;

/**
 * 遥测历史入库时 rawJson、processedJson 和 metadataJson 使用的字段常量。
 */
public final class TelemetryStorageJsonKeys {

    /**
     * 原始报文 JSON 扩展字段，来源于处理元数据。
     */
    public static final String RAW_JSON = "rawJson";

    /**
     * 处理后 JSON 扩展字段，来源于处理元数据。
     */
    public static final String PROCESSED_JSON = "processedJson";

    /**
     * 历史元数据 JSON 扩展字段，来源于处理元数据。
     */
    public static final String METADATA_JSON = "metadataJson";

    /** 历史元数据对外字段：样本采集时的本地设备实例。 */
    public static final String SOURCE_INCARNATION = "sourceIncarnation";
    /** 历史元数据对外字段：原配置的持久修订，不是进程配置版本。 */
    public static final String SOURCE_REVISION = "sourceRevision";
    /** 历史写入内部传递的源协议，避免迟到重放读取当前协议。 */
    public static final String SOURCE_PROTOCOL = "sourceProtocol";
    /** 仅供历史写入和补偿校验采集归属，与原进程和代次一起冻结，不作为对外字段。 */
    public static final String STORE_DEVICE_ID = "storeDeviceId";
    /** 入口重放仍由原队列负责重试，历史阶段必须等待写库回执；不写入历史表。 */
    public static final String REQUIRE_STORE_CONFIRMATION = "requireStoreConfirmation";
    /** 原遥测事件毫秒，用于采样时间缺失时保留原事件键，仅在历史写入链路内部传递。 */
    public static final String SOURCE_EVENT_TS = "sourceEventTs";
    /** 在遥测入口冻结的样本身份，重放沿用；没有此字段的旧记录仍使用原点位键。 */
    public static final String SAMPLE_ID = "historySampleId";
    /** 无采集时间且无原事件时间时的固定回退时刻，不当作采样时间。 */
    public static final String RECEIVED_AT = "historyReceivedAt";
    /** 对外采集模式，仅使用采集入口冻结的配置，不按回放时的设备推断。 */
    public static final String COLLECTION_MODE = "collectionMode";
    /** 对外行位置，联合事件毫秒作为新旧历史表的续读边界。 */
    public static final String HISTORY_POSITION = "historyPosition";
    /** 历史元数据对外字段：采集时间缺失时的事件时间来源与回退原因。 */
    public static final String EVENT_TIME_FALLBACK = "eventTimeFallback";

    /**
     * 点位平台数据类型字段。
     */
    public static final String DATA_TYPE = "dataType";

    /**
     * 原始采集值字段。
     */
    public static final String RAW_VALUE = "rawValue";

    /**
     * 原始字节数据字段。
     */
    public static final String RAW_BYTES = "rawBytes";

    /**
     * 协议站号或单元号字段。
     */
    public static final String UNIT_ID = "unitId";

    /**
     * 采集发生时间字段。
     */
    public static final String COLLECT_TIME = "collectTime";

    /**
     * 历史元数据中的协议类型字段。
     */
    public static final String PROTOCOL_TYPE = "protocolType";

    /**
     * 历史元数据中的采集周期字段。
     */
    public static final String COLLECTION_INTERVAL = "collectionInterval";

    /**
     * 历史元数据中的是否允许上报字段。
     */
    public static final String REPORT_ENABLED = "reportEnabled";

    /**
     * 历史元数据中的是否启用告警字段。
     */
    public static final String ALARM_ENABLED = "alarmEnabled";

    /**
     * 历史元数据中的处理器名称字段。
     */
    public static final String PROCESSOR_NAME = "processorName";

    /**
     * 工具类不允许实例化。
     */
    private TelemetryStorageJsonKeys() {
    }
}