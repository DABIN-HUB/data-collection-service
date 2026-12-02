package com.wangbin.collector.core.config.model;

/**
 * 配置加载结果
 *
 * @param status 配置加载状态
 * @param snapshot 配置快照
 * @param sourceVersion 配置来源版本
 * @param sourceRevision 配置来源单调修订号
 * @param loadedAt 加载完成时间
 * @param errorMessage 错误信息
 */
public record ConfigLoadResult(
        ConfigLoadStatus status,
        ConfigSnapshot snapshot,
        String sourceVersion,
        long sourceRevision,
        long loadedAt,
        String errorMessage) {

    /** 兼容未提供来源修订号的本地加载器。 */
    public ConfigLoadResult(ConfigLoadStatus status,
                            ConfigSnapshot snapshot,
                            String sourceVersion,
                            long loadedAt,
                            String errorMessage) {
        this(status, snapshot, sourceVersion, 0L, loadedAt, errorMessage);
    }

    /**
     * 构造标准业务结果。
     */
    public static ConfigLoadResult success(ConfigSnapshot snapshot) {
        String version = snapshot == null ? null
                : Integer.toUnsignedString(snapshot.hashCode(), 16);
        return new ConfigLoadResult(ConfigLoadStatus.SUCCESS, snapshot, version, 0L,
                System.currentTimeMillis(), null);
    }

    /** 构造携带远端版本的成功结果。 */
    public static ConfigLoadResult success(ConfigSnapshot snapshot, String sourceVersion, long sourceRevision) {
        return new ConfigLoadResult(ConfigLoadStatus.SUCCESS, snapshot, sourceVersion, sourceRevision,
                System.currentTimeMillis(), null);
    }

    /**
     * 执行当前业务逻辑。
     */
    public static ConfigLoadResult notModified(String sourceVersion) {
        return new ConfigLoadResult(ConfigLoadStatus.NOT_MODIFIED, null, sourceVersion, 0L,
                System.currentTimeMillis(), null);
    }

    /**
     * 构造标准业务结果。
     */
    public static ConfigLoadResult failed(String errorMessage) {
        return new ConfigLoadResult(ConfigLoadStatus.FAILED, null, null, 0L,
                System.currentTimeMillis(), errorMessage);
    }

    /** 将不可信响应与离线加载失败分开，不触发补应用。 */
    public static ConfigLoadResult rejected(String errorMessage) {
        return new ConfigLoadResult(ConfigLoadStatus.REJECTED, null, null, 0L,
                System.currentTimeMillis(), errorMessage);
    }
}
