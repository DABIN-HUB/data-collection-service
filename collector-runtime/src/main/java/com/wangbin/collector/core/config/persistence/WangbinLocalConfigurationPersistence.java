package com.wangbin.collector.core.config.persistence;

import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.model.ConfigSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** 本地配置权威源桥接，仅依赖配置仓储契约，不泄露 JDBC 或设备生命周期。 */
public interface WangbinLocalConfigurationPersistence {
    /** 从同一数据库事务视图恢复全部本地配置及修订，支持无旧JSON或迁移记录的合法空库。 */
    List<StoredDeviceConfiguration> restore();

    /** 仅读取当前数据库中的单设备，不回退旧JSON。 */
    Optional<StoredDeviceConfiguration> findDevice(String deviceId);

    /** 在同一只读快照中枚举全部已提交本地配置及修订，不回放迁移或安装运行缓存。 */
    List<StoredDeviceConfiguration> listDeviceConfigurations();

    /** 设备管理列表只还原基础信息，不读取任何连接或点位负载。 */
    List<DeviceInfo> listDeviceSummaries();

    /**
     * 返回指定远端来源最近可信快照中的设备身份。
     *
     * <p>本地设备不属于远端来源；没有可信快照时返回空集合。</p>
     */
    default Set<String> remoteDeviceIds(String source) {
        return Set.of();
    }

    /** 指定远端来源是否存在可信快照，可信空快照也返回 true。 */
    default boolean hasRemoteSnapshot(String source) {
        return false;
    }

    /** 在一个只读权威快照中读取指定远端来源的 current，不安装运行缓存。 */
    default Optional<ConfigSnapshot> loadRemoteSnapshot(String source) {
        return readRemoteCurrent(source).map(RemoteCurrent::snapshot);
    }

    /** 在同一只读事务内核验来源版本及设备、连接和点位。 */
    default Optional<RemoteCurrent> readRemoteCurrent(String source) {
        return Optional.empty();
    }

    /** 比较已核验的权威快照与候选，不写入数据库。 */
    default boolean matchesRemoteCandidate(RemoteCurrent current, ConfigSnapshot candidate,
                                           String sourceVersion, long sourceRevision) {
        return false;
    }

    record RemoteCurrent(RemoteSnapshot row, long sourceRevision, ConfigSnapshot snapshot,
                         Map<String, Long> deviceRevisions) {
        public RemoteCurrent {
            deviceRevisions = Map.copyOf(deviceRevisions);
        }

        public RemoteAuthority authority() {
            return new RemoteAuthority(sourceRevision, row.revision(), deviceRevisions);
        }

        @Override public String toString() { return "RemoteCurrent[已隐藏配置]"; }
    }

    /** 已验证 current 的修订凭据，不保存设备配置。 */
    record RemoteAuthority(long sourceRevision, long storageRevision, Map<String, Long> deviceRevisions) { }

    /** 同步交给权威读取的选择依据；previous 仅在原提交尚未确认时使用。 */
    record RemoteRead(String source, RemoteAuthority authority, boolean committing, RemoteCurrent previous) { }

    enum RemoteReadStatus { AVAILABLE, COMMIT_PENDING, UNAVAILABLE }

    enum CurrentDetail { DEVICE, CONNECTION, POINTS, AGGREGATE, START }

    record CurrentDevice(DeviceContext context, long deviceRevision, long sourceRevision) {
        @Override public String toString() { return "CurrentDevice[已隐藏配置]"; }
    }

    record CurrentList(List<DeviceInfo> devices, RemoteReadStatus remoteStatus) {
        public CurrentList {
            devices = List.copyOf(devices);
        }
    }

    /** 读取来源一致的管理列表、按需设备配置或完整导出；不安装运行状态。 */
    CurrentList readCurrentList(RemoteRead remote);

    Optional<CurrentDevice> readCurrentDevice(RemoteRead remote, String deviceId, CurrentDetail detail);

    List<CurrentDevice> readCompleteCurrent(RemoteRead remote);

    /** 设备管理按 ID 定位的数据库配置；运行态仍通过 ConfigManager 缓存。 */
    Optional<DeviceInfo> findDeviceSummary(String deviceId);

    /** 设备存在性只读取基础设备行，禁止为判断来源加载连接和点位聚合。 */
    default boolean existsDevice(String deviceId) {
        return findDeviceSummary(deviceId).isPresent();
    }

    Optional<DeviceContext> findDeviceConnectionContext(String deviceId);
    Optional<DeviceContext> findDevicePointsContext(String deviceId);

    /** 按显式白名单还原独立配置快照，不恢复在线状态、采集值或统计。 */
    DeviceContext toRuntime(DeviceConfiguration configuration);

    /** 仅导出配置白名单，保留稳定身份、点位顺序及原始告警扩展。 */
    DeviceConfiguration fromRuntime(DeviceContext context);

    /** 仅比较配置语义；忽略创建/更新时间与 JSON 键序，但保留点位顺序。 */
    boolean equivalent(DeviceContext left, DeviceContext right);

    /** 复用现有仓储事务；禁止 Writer 逃逸、嵌套事务及事务内生命周期操作。 */
    <T> T transaction(Function<ConfigurationStore.Writer, T> action);

    /**
     * 在同一 SQLite 写事务内安装远端全量配置；默认实现保持 legacy/file 来源独立。
     *
     * @param snapshot 已完成结构、归属和凭据边界校验的远端快照
     * @param source 远端来源命名空间
     * @param sourceVersion 远端内容版本
     * @param sourceRevision 远端单调快照版本
     */
    default RemoteCurrent persistRemoteSnapshot(ConfigSnapshot snapshot, String source,
                                               String sourceVersion, long sourceRevision) {
        throw new UnsupportedOperationException("当前配置来源不支持远端快照持久化");
    }
}
