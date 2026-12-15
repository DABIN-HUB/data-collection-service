package com.wangbin.collector.core.config.persistence;

import java.util.function.Function;

/**
 * SQLite 配置业务的唯一对外契约；复用现有读写及事务接口，不向调用方暴露 JDBC。
 * 所有设备、协议、网关和修订读写均经此服务及其事务 Writer 完成。
 */
public interface SqliteConfigService extends ConfigurationStore, ConfigurationArchives, OperationJournal, DeviceVersionHistory {
    /** 仅在实际运行切换后调用；条件不再满足时不写入，不推进配置修订。 */
    boolean recordPointActivation(Source source, long startedMs, java.util.function.BooleanSupplier generationCurrent);

    /** 目录变更与修订、审计共享事务；禁止跨回调缓存目录入口。 */
    <T> T catalog(boolean write, Function<ProjectCatalog, T> action);
    /** 同一只读数据库快照内读取；入口仅在回调期间有效，禁止嵌套事务或跨线程使用。 */
    <T> T readSnapshot(Function<ConfigurationReader, T> action);

    /** 只统计目标修订的持久配置，不读取点位、连接原文；启用数不等于应采数。 */
    record DiagnosticCounts(int pointCount, int enabledCount, boolean connectionPresent) { }
    java.util.Optional<DiagnosticCounts> diagnosticCounts(String deviceId, long revision);

    /** 按本地身份分页读取轻量恢复投影，不建立运行上下文。 */
    java.util.List<DeviceRecovery> recoveryDevices(String after, int limit);

    /** 读取一台当前设备及它最后一次显式意图。 */
    java.util.Optional<DeviceRecovery> recoveryDevice(String deviceId);

    /** 短事务复核冻结身份、修订和意图后预记；返回设备内单调序号。 */
    long beginRecoveryIntent(DeviceRecovery expected, DeviceRecovery.Intent intent);

    /** 仅当前实例的本次请求可以补记运行摘要。 */
    boolean finishRecoveryIntent(DeviceRecovery expected, long sequence, DeviceRecovery.Outcome outcome);
}
