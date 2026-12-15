package com.wangbin.collector.core.config.persistence;

import java.util.List;
import java.util.Optional;

/** 版本按设备实例隔离；历史原件只在配置服务内保管，不作为网页响应序列化。 */
public interface DeviceVersionHistory {
    record Version(long revision, String deviceId, String incarnation, String actor, String source,
                   String operation, long createdMs, String changeSummary) { }

    /** 启动前冻结的本地实例身份；不是运行意图、JVM 版本或启动成功回执。 */
    record Source(String deviceId, String incarnation, long revision, String protocol) { }
    record HistoricConfiguration(Version version, DeviceConfiguration configuration) {
        @Override public String toString() { return "HistoricConfiguration[已隐藏配置]"; }
    }
    /** 预览只返回冲突的候选身份，不向调用方透露其他设备配置。 */
    List<String> conflictingPoints(String deviceId, java.util.Collection<String> pointIds);
    /** 单点历史证据只作内部比较，生效时间必须由真实运行证据提供。 */
    record PointVersion(long revision, String incarnation, long savedAt, String operation,
                        String protocol, String pointJson, Long effectiveAt, String semanticHash, String recordedUnit) {
        @Override public String toString() { return "PointVersion[已隐藏点位]"; }
    }
    List<PointVersion> pointVersions(String deviceId, String pointId, long baseRevision);
    List<Version> versions(String deviceId, long before, int limit);
    Optional<HistoricConfiguration> historicConfiguration(String deviceId, long revision, long baseRevision);
}
