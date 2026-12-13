package com.wangbin.collector.core.collector.scheduler;

/** 单点核心处理结论。除有效值外，枚举名沿用原回执原因码，不依赖异常说明。 */
public enum CollectionProcessingReason {
    /** 核心处理已确认有效，旧回执的原因码为 null。 */
    VALID,
    /** 读取已有缓存，不代表本轮采集。 */
    CACHE_READ,
    /** 源采样时间早于已提交的点位事实。 */
    STALE_SAMPLE,
    /** 核心处理完成，但质量不合格。 */
    QUALITY_BAD,
    /** 核心处理出错、被拒绝或未在期限内完成。 */
    PROCESS_ERROR,
    /** 读取结束时点位未被后处理认领。 */
    NO_VALUE,
    /** 协议读取或通信失败。 */
    COMM_ERROR,
    /** 响应未匹配配置点位。 */
    MAPPING_ERROR,
    /** 未识别的旧原因，原始文本仍由回执保留。 */
    OTHER;

    public boolean countsAsAttempt() {
        return this != CACHE_READ && this != STALE_SAMPLE;
    }

    public String legacyCode() {
        return this == VALID ? null : name();
    }

    static CollectionProcessingReason fromLegacy(boolean valid, String reason) {
        if (reason == null) return valid ? VALID : OTHER;
        try {
            return valueOf(reason);
        } catch (IllegalArgumentException unknown) {
            return OTHER;
        }
    }
}
