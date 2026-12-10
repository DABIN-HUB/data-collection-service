package com.wangbin.collector.config.sqlite.runtime;

import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.config.sqlite.codec.ConfigurationJsonCodec;
import com.wangbin.collector.config.sqlite.migration.LegacyJsonMigration;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.model.ConfigSnapshot;
import com.wangbin.collector.core.config.persistence.ConfigurationReader;
import com.wangbin.collector.core.config.persistence.ConfigurationRevision;
import com.wangbin.collector.core.config.persistence.ConfigurationStore;
import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import com.wangbin.collector.core.config.persistence.DeviceConfiguration;
import com.wangbin.collector.core.config.persistence.MigrationRecord;
import com.wangbin.collector.core.config.persistence.StoredDeviceConfiguration;
import com.wangbin.collector.core.config.persistence.StoredDeviceSummary;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence;
import com.wangbin.collector.core.config.persistence.RemoteSnapshot;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 本地 SQLite 权威源桥接。只复用 Phase 1 仓储，不创建库、不自动迁移，也不管理仓储生命周期。
 * 生产启动只从数据库恢复；显式来源构造仅保留旧迁移工具的严格校验兼容入口。
 */
public final class WangbinSqliteLocalConfigurationPersistence implements WangbinLocalConfigurationPersistence {
    private static final int AUDIT_PAGE_SIZE = 256;
    private static final int MAX_SOURCE_BYTES = 64 * 1024 * 1024;
    private final SqliteConfigService store;
    private final Path migrationSource;
    private final ConfigurationJsonCodec codec;

    /** 新配置从合法空库开始，不读取旧JSON，也不要求迁移记录。 */
    public WangbinSqliteLocalConfigurationPersistence(SqliteConfigService store) {
        this(store, java.time.ZoneId.of("Asia/Shanghai"));
    }

    public WangbinSqliteLocalConfigurationPersistence(SqliteConfigService store, java.time.ZoneId legacyTimeZone) {
        this.store = Objects.requireNonNull(store, "配置仓储不能为空");
        this.codec = new ConfigurationJsonCodec(legacyTimeZone);
        this.migrationSource = null;
    }

    public WangbinSqliteLocalConfigurationPersistence(SqliteConfigService store, Path migrationSource) {
        this(store, migrationSource, java.time.ZoneId.of("Asia/Shanghai"));
    }

    /** 保留两参数兼容入口；切换到其他旧JSON来源时可显式传入其写出时区。 */
    public WangbinSqliteLocalConfigurationPersistence(SqliteConfigService store, Path migrationSource, java.time.ZoneId legacyTimeZone) {
        this.codec = new ConfigurationJsonCodec(legacyTimeZone);
        this.store = Objects.requireNonNull(store, "配置仓储不能为空");
        this.migrationSource = Objects.requireNonNull(migrationSource, "显式迁移来源路径不能为空")
                .toAbsolutePath().normalize();
    }

    @Override
    public List<StoredDeviceConfiguration> restore() {
        return store.transaction(migrationSource == null ? this::restoreDatabase : this::verifiedRestore);
    }

    /** 聚合与持久修订在同一事务视图核对，空库无需伪造JSON迁移。 */
    private List<StoredDeviceConfiguration> restoreDatabase(ConfigurationStore.Writer reader) {
        AuditState audit = auditState(reader, null);
        List<StoredDeviceConfiguration> current = reader.listDevices();
        Set<String> deviceIds = new HashSet<>();
        Set<String> pointIds = new HashSet<>();
        for (StoredDeviceConfiguration stored : current) {
            DeviceConfiguration device = stored.configuration();
            if (!deviceIds.add(device.deviceId())
                    || !Objects.equals(audit.revisions().get(device.deviceId()), stored.revision())) {
                throw rejected("数据库设备身份或持久化修订与审计不一致");
            }
            for (var point : device.points()) {
                if (!pointIds.add(point.pointId())) throw rejected("数据库点位身份重复");
            }
            codec.toRuntime(device);
        }
        if (!deviceIds.equals(audit.revisions().keySet())) {
            throw rejected("数据库设备集合与持久化审计不一致");
        }
        return List.copyOf(current);
    }

    private List<StoredDeviceConfiguration> verifiedRestore(ConfigurationStore.Writer reader) {
        MigrationRecord marker = reader.findMigration(LegacyJsonMigration.MIGRATION_ID)
                .orElseThrow(() -> rejected("缺少显式迁移成功记录，禁止自动迁移或回退 JSON"));
        verifyPath(marker);
        byte[] bytes = readSource();
        verifyDigest(marker, bytes);
        List<DeviceConfiguration> original = decodeSource(bytes);
        verifyCounts(marker, original);
        Map<String, DeviceConfiguration> originals = new LinkedHashMap<>();
        for (DeviceConfiguration device : original) {
            // 类型与告警格式也必须能恢复，不能把仅 JSON 语法合法当成来源完整。
            codec.toRuntime(device);
            originals.put(device.deviceId(), device);
        }
        AuditState audit = auditState(reader, originals.keySet());
        List<StoredDeviceConfiguration> current = reader.listDevices();
        Set<String> identities = new HashSet<>();
        Set<String> pointIds = new HashSet<>();
        for (StoredDeviceConfiguration stored : current) {
            DeviceConfiguration device = stored.configuration();
            if (!identities.add(device.deviceId()) || !Objects.equals(audit.revisions().get(device.deviceId()), stored.revision())) {
                throw rejected("当前设备身份或持久化修订与审计不一致");
            }
            for (var point : device.points()) {
                if (!pointIds.add(point.pointId())) throw rejected("当前设备点位身份重复");
            }
            codec.toRuntime(device);
            if (!audit.changed().contains(device.deviceId())) {
                DeviceConfiguration previous = originals.get(device.deviceId());
                if (previous == null || !codec.encodeLocalDevice(previous).equals(codec.encodeLocalDevice(device))) {
                    throw rejected("未经审计修改的设备与迁移来源白名单配置不一致");
                }
            }
        }
        if (!identities.equals(audit.revisions().keySet())) throw rejected("当前设备集合与迁移后审计不一致");
        // 覆盖预检期间外部修改来源的情况；源文件始终只读，不重写或清理。
        verifyDigest(marker, readSource());
        return List.copyOf(current);
    }

    private void verifyPath(MigrationRecord marker) {
        try {
            if (!migrationSource.equals(Path.of(marker.sourcePath()).toAbsolutePath().normalize())) {
                throw rejected("当前迁移来源规范路径与成功记录不匹配");
            }
        } catch (java.nio.file.InvalidPathException exception) {
            throw rejected("迁移记录中的来源路径不合法");
        }
    }

    private void verifyCounts(MigrationRecord marker, List<DeviceConfiguration> original) {
        long connections = original.stream().filter(device -> device.connection() != null).count();
        long points = original.stream().mapToLong(device -> device.points().size()).sum();
        if (marker.deviceCount() != original.size() || marker.connectionCount() != connections || marker.pointCount() != points) {
            throw rejected("迁移记录与来源的设备、连接或点位数量不一致");
        }
    }

    private List<DeviceConfiguration> decodeSource(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            return codec.decodeLocalDevices(codec.readJson(text));
        } catch (CharacterCodingException | IllegalArgumentException exception) {
            throw rejected("迁移来源必须是完整合法的 UTF-8 本地配置数组");
        }
    }

    /** 审计按页读取并推演身份，既覆盖初始完整校验，也允许合法的后续增改删。 */
    private AuditState auditState(ConfigurationReader reader, Set<String> originalIds) {
        Map<String, Long> current = new HashMap<>();
        Set<String> changed = new HashSet<>();
        long cursor = 0;
        long lastRevision = reader.currentRevision();
        boolean migrated = originalIds == null;
        while (cursor < lastRevision) {
            List<ConfigurationRevision> page = reader.listRevisions(cursor, AUDIT_PAGE_SIZE);
            if (page.isEmpty()) throw rejected("迁移审计记录不完整");
            for (ConfigurationRevision revision : page) {
                if (revision.revision() <= cursor || revision.revision() > lastRevision) throw rejected("迁移审计游标不合法");
                cursor = revision.revision();
                if (originalIds != null && "JSON_MIGRATION".equals(revision.entityType())
                        && LegacyJsonMigration.MIGRATION_ID.equals(revision.entityId())) {
                    if (migrated || !"CREATE".equals(revision.operation()) || !current.keySet().equals(originalIds)) {
                        throw rejected("迁移成功审计与原始设备集合不一致");
                    }
                    migrated = true;
                } else if ("DEVICE".equals(revision.entityType())) {
                    String id = revision.entityId();
                    if (!migrated && (!originalIds.contains(id) || !"CREATE".equals(revision.operation()))) {
                        throw rejected("迁移成功前设备审计不符合显式迁移规则");
                    }
                    switch (revision.operation()) {
                        case "CREATE" -> {
                            if (current.putIfAbsent(id, cursor) != null) throw rejected("设备创建审计身份冲突");
                        }
                        case "UPDATE" -> {
                            if (!current.containsKey(id)) throw rejected("设备更新审计身份缺失");
                            current.put(id, cursor);
                        }
                        case "DELETE" -> {
                            if (current.remove(id) == null) throw rejected("设备删除审计身份缺失");
                        }
                        default -> throw rejected("设备审计操作不合法");
                    }
                    if (migrated) changed.add(id);
                }
            }
        }
        if (!migrated) throw rejected("缺少迁移成功审计");
        return new AuditState(current, changed);
    }

    private byte[] readSource() {
        try {
            if (!Files.isRegularFile(migrationSource, LinkOption.NOFOLLOW_LINKS)) {
                throw rejected("迁移来源缺失、不是普通文件或为符号链接");
            }
            if (Files.size(migrationSource) > MAX_SOURCE_BYTES) throw rejected("迁移来源超过 64 MiB 安全读取上限");
            try (var stream = Files.newInputStream(migrationSource)) {
                byte[] bytes = stream.readNBytes(MAX_SOURCE_BYTES + 1);
                if (bytes.length > MAX_SOURCE_BYTES) throw rejected("迁移来源超过 64 MiB 安全读取上限");
                return bytes;
            }
        } catch (IOException | SecurityException exception) {
            throw rejected("迁移来源无法读取，请检查路径与权限");
        }
    }

    private void verifyDigest(MigrationRecord marker, byte[] bytes) {
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!digest.equalsIgnoreCase(marker.sourceSha256())) throw rejected("迁移来源 SHA-256 与成功记录不同，拒绝切源");
        } catch (NoSuchAlgorithmException exception) {
            throw rejected("当前 Java 环境缺少 SHA-256");
        }
    }

    private IllegalStateException rejected(String message) { return new IllegalStateException(message); }

    @Override public Optional<StoredDeviceConfiguration> findDevice(String deviceId) { return store.findDevice(deviceId); }
    @Override public List<StoredDeviceConfiguration> listDeviceConfigurations() {
        return store.readSnapshot(ConfigurationReader::listDevices);
    }
    @Override public List<DeviceInfo> listDeviceSummaries() {
        return store.listDeviceSummaries().stream().map(codec::toDeviceInfo).toList();
    }

    @Override public CurrentList readCurrentList(RemoteRead remote) {
        return store.readSnapshot(reader -> {
            Map<String, DeviceInfo> local = new LinkedHashMap<>();
            Map<String, DeviceInfo> scoped = new LinkedHashMap<>();
            Map<String, Long> revisions = new HashMap<>();
            for (StoredDeviceSummary row : reader.listDeviceSummaries()) {
                DeviceInfo device = codec.toDeviceInfo(row);
                if (isLocal(device)) {
                    local.put(row.deviceId(), device);
                } else if (isRemote(device, remote)) {
                    scoped.put(row.deviceId(), device);
                    revisions.put(row.deviceId(), row.revision());
                }
            }
            RemoteReadStatus status = null;
            if (remote != null) {
                status = remoteReadStatus(reader, remote);
                if (status == RemoteReadStatus.AVAILABLE && !revisions.equals(remote.authority().deviceRevisions())) {
                    status = RemoteReadStatus.UNAVAILABLE;
                }
                if (status == RemoteReadStatus.COMMIT_PENDING) {
                    scoped = new LinkedHashMap<>();
                    for (String id : remote.previous().deviceRevisions().keySet()) {
                        scoped.put(id, previousDevice(remote.previous(), id, CurrentDetail.DEVICE).context().getDeviceInfo());
                    }
                    if (scoped.keySet().stream().anyMatch(local::containsKey)) status = RemoteReadStatus.UNAVAILABLE;
                }
                if (status != RemoteReadStatus.UNAVAILABLE) local.putAll(scoped);
            }
            return new CurrentList(new ArrayList<>(local.values()), status);
        });
    }

    @Override public Optional<CurrentDevice> readCurrentDevice(RemoteRead remote, String deviceId, CurrentDetail detail) {
        return store.readSnapshot(reader -> {
            StoredDeviceSummary row = reader.findDeviceSummary(deviceId).orElse(null);
            DeviceInfo device = row == null ? null : codec.toDeviceInfo(row);
            if (isLocal(device)) return Optional.of(readDevice(reader, row, device, detail, 0));
            if (remote == null) return Optional.empty();

            RemoteReadStatus status = remoteReadStatus(reader, remote);
            if (status == RemoteReadStatus.COMMIT_PENDING && detail != CurrentDetail.START) {
                return Optional.ofNullable(previousDevice(remote.previous(), deviceId, detail));
            }
            if (status != RemoteReadStatus.AVAILABLE) throw new ConfigurationConflictException();
            Long expected = remote.authority().deviceRevisions().get(deviceId);
            if (!isRemote(device, remote) && expected == null) return Optional.empty();
            if (!isRemote(device, remote) || expected == null || row.revision() != expected.longValue()) {
                throw new ConfigurationConflictException();
            }
            return Optional.of(readDevice(reader, row, device, detail, remote.authority().sourceRevision()));
        });
    }

    @Override public List<CurrentDevice> readCompleteCurrent(RemoteRead remote) {
        return store.readSnapshot(reader -> {
            Map<String, CurrentDevice> devices = new LinkedHashMap<>();
            for (StoredDeviceSummary row : reader.listDeviceSummaries()) {
                DeviceInfo device = codec.toDeviceInfo(row);
                if (isLocal(device)) {
                    devices.put(row.deviceId(), readDevice(reader, row, device, CurrentDetail.AGGREGATE, 0));
                }
            }
            if (remote != null) {
                RemoteCurrent current = switch (remoteReadStatus(reader, remote)) {
                    case AVAILABLE -> readRemoteCurrent(reader, remote.source()).orElseThrow(ConfigurationConflictException::new);
                    case COMMIT_PENDING -> remote.previous();
                    case UNAVAILABLE -> throw new ConfigurationConflictException();
                };
                if (!remote.committing() && !current.authority().equals(remote.authority())) {
                    throw new ConfigurationConflictException();
                }
                for (String id : current.deviceRevisions().keySet()) {
                    if (devices.putIfAbsent(id, previousDevice(current, id, CurrentDetail.AGGREGATE)) != null) {
                        throw new ConfigurationConflictException();
                    }
                }
            }
            return List.copyOf(devices.values());
        });
    }

    private RemoteReadStatus remoteReadStatus(ConfigurationReader reader, RemoteRead remote) {
        if (remote.committing()) {
            return remote.previous() == null ? RemoteReadStatus.UNAVAILABLE : RemoteReadStatus.COMMIT_PENDING;
        }
        return remote.authority() != null && remote.authority().storageRevision()
                == reader.latestRemoteWriteRevision(remote.source(), CURRENT_SNAPSHOT_ID)
                ? RemoteReadStatus.AVAILABLE : RemoteReadStatus.UNAVAILABLE;
    }

    private CurrentDevice readDevice(ConfigurationReader reader, StoredDeviceSummary row, DeviceInfo device,
                                     CurrentDetail detail, long sourceRevision) {
        DeviceContext context = switch (detail) {
            case DEVICE -> DeviceContext.of(device, null, List.of());
            case CONNECTION -> codec.toRuntime(new DeviceConfiguration(row.deviceId(), row.deviceJson(),
                    reader.findDeviceConnection(row.deviceId()).orElse(null), List.of()));
            case POINTS -> codec.toRuntime(new DeviceConfiguration(row.deviceId(), row.deviceJson(), null,
                    reader.listDevicePoints(row.deviceId())));
            case AGGREGATE, START -> codec.toRuntime(reader.findDevice(row.deviceId())
                    .orElseThrow(ConfigurationConflictException::new).configuration());
        };
        return new CurrentDevice(context, row.revision(), sourceRevision);
    }

    private CurrentDevice previousDevice(RemoteCurrent current, String id, CurrentDetail detail) {
        Long revision = current.deviceRevisions().get(id);
        if (revision == null) return null;
        ConfigSnapshot snapshot = current.snapshot();
        DeviceContext context = DeviceContext.of(snapshot.device(id),
                detail == CurrentDetail.CONNECTION || detail == CurrentDetail.AGGREGATE ? snapshot.connection(id) : null,
                detail == CurrentDetail.POINTS || detail == CurrentDetail.AGGREGATE ? snapshot.points(id) : List.of());
        return new CurrentDevice(context, revision, current.sourceRevision());
    }

    private boolean isLocal(DeviceInfo device) {
        return device != null && "local".equalsIgnoreCase(device.getConfigSource())
                && Boolean.TRUE.equals(device.getTemporaryConfig())
                && (!hasText(device.getSourceScope()) || "local:default".equals(device.getSourceScope()));
    }

    private boolean isRemote(DeviceInfo device, RemoteRead remote) {
        return device != null && remote != null && "remote".equalsIgnoreCase(device.getConfigSource())
                && Boolean.FALSE.equals(device.getTemporaryConfig()) && remote.source().equals(device.getSourceScope());
    }
    @Override public Set<String> remoteDeviceIds(String source) {
        return readRemoteCurrent(source).map(current -> Set.copyOf(current.snapshot().deviceIds())).orElseGet(Set::of);
    }
    @Override public boolean hasRemoteSnapshot(String source) {
        return readRemoteCurrent(source).isPresent();
    }
    @Override public Optional<RemoteCurrent> readRemoteCurrent(String source) {
        if (!hasText(source) || "local".equals(source)) return Optional.empty();
        return store.readSnapshot(reader -> readRemoteCurrent(reader, source));
    }

    private Optional<RemoteCurrent> readRemoteCurrent(ConfigurationReader reader, String source) {
        RemoteSnapshot latest = latestRemoteSnapshot(reader.listRemoteSnapshots(source));
        ConfigSnapshot snapshot = latest == null ? ConfigSnapshot.empty() : codec.decodePersistedSnapshot(latest.configJson());
        Set<String> ownedIds = new LinkedHashSet<>();
        reader.listDeviceSummaries().forEach(summary -> {
            DeviceInfo device = codec.toDeviceInfo(summary);
            if (source.equals(device.getSourceScope())) ownedIds.add(summary.deviceId());
        });
        if (!ownedIds.equals(snapshot.deviceIds())) throw new ConfigurationConflictException();
        if (latest == null) return Optional.empty();
        if (!source.equals(latest.source()) || !latest.sourceVersion().equals(codec.persistedSnapshotVersion(latest.configJson()))) {
            throw new ConfigurationConflictException();
        }
        Map<String, Long> revisions = new LinkedHashMap<>();
        for (String id : ownedIds) {
            DeviceConfiguration expected = codec.fromPersistedRuntime(snapshot.device(id), snapshot.connection(id), snapshot.points(id));
            StoredDeviceConfiguration actual = reader.findDevice(id).orElseThrow(ConfigurationConflictException::new);
            if (!isRemoteConfiguration(expected, source)
                    || !codec.encodePersistedDevice(expected).equals(codec.encodePersistedDevice(actual.configuration()))) {
                throw new ConfigurationConflictException();
            }
            revisions.put(id, actual.revision());
        }
        return Optional.of(new RemoteCurrent(latest, codec.persistedSnapshotRevision(latest.configJson()), snapshot, revisions));
    }

    @Override public boolean matchesRemoteCandidate(RemoteCurrent current, ConfigSnapshot candidate,
                                                    String sourceVersion, long sourceRevision) {
        return current.sourceRevision() == sourceRevision && current.row().sourceVersion().equals(sourceVersion)
                && codec.readJson(current.row().configJson())
                .equals(codec.readJson(codec.encodePersistedSnapshot(candidate, sourceVersion, sourceRevision)));
    }
    @Override public Optional<DeviceInfo> findDeviceSummary(String deviceId) {
        return store.findDeviceSummary(deviceId).map(codec::toDeviceInfo);
    }
    @Override public boolean existsDevice(String deviceId) {
        return store.findDeviceSummary(deviceId).isPresent();
    }
    @Override public Optional<DeviceContext> findDeviceConnectionContext(String deviceId) {
        return store.readSnapshot(reader -> reader.findDeviceSummary(deviceId).map(summary ->
                codec.toRuntime(new DeviceConfiguration(summary.deviceId(), summary.deviceJson(),
                        reader.findDeviceConnection(deviceId).orElse(null), List.of()))));
    }
    @Override public Optional<DeviceContext> findDevicePointsContext(String deviceId) {
        return store.readSnapshot(reader -> reader.findDeviceSummary(deviceId).map(summary ->
                codec.toRuntime(new DeviceConfiguration(summary.deviceId(), summary.deviceJson(),
                        null, reader.listDevicePoints(deviceId)))));
    }
    @Override public DeviceContext toRuntime(DeviceConfiguration configuration) { return codec.toRuntime(configuration); }
    @Override public DeviceConfiguration fromRuntime(DeviceContext context) { return codec.fromRuntime(context); }
    @Override public boolean equivalent(DeviceContext left, DeviceContext right) { return codec.equivalent(left, right); }
    @Override public <T> T transaction(Function<ConfigurationStore.Writer, T> action) { return store.transaction(action); }

    /**
     * 在同一 SQLite 写事务内替换当前远端来源的完整配置。
     * 旧版本、来源冲突和本地同 ID 冲突均在运行投影切换前拒绝，可信空快照会清理该来源旧设备。
     */
    @Override
    public RemoteCurrent persistRemoteSnapshot(ConfigSnapshot snapshot, String source,
                                               String sourceVersion, long sourceRevision) {
        if (snapshot == null || source == null || source.isBlank() || "local".equals(source)
                || sourceVersion == null || sourceVersion.isBlank() || sourceRevision < 1) {
            throw new IllegalArgumentException("远端快照持久化参数不合法");
        }
        return store.transaction(writer -> {
            RemoteCurrent previous = readRemoteCurrent(writer, source).orElse(null);
            RemoteSnapshot latest = previous == null ? null : previous.row();
            String configJson = codec.encodePersistedSnapshot(snapshot, sourceVersion, sourceRevision);
            if (latest != null) {
                long latestSourceRevision = previous.sourceRevision();
                if (sourceRevision < latestSourceRevision) throw new ConfigurationConflictException();
                if (sourceRevision == latestSourceRevision) {
                    if (!sourceVersion.equals(codec.persistedSnapshotVersion(latest.configJson()))
                            || !codec.readJson(latest.configJson()).equals(codec.readJson(configJson))) {
                        throw new ConfigurationConflictException();
                    }
                    return previous;
                }
            }

            Set<String> previousIds = previous == null ? Set.of() : previous.snapshot().deviceIds();
            ConfigSnapshot persisted = codec.decodePersistedSnapshot(configJson);
            Map<String, DeviceConfiguration> incoming = new LinkedHashMap<>();
            for (String deviceId : persisted.deviceIds()) {
                DeviceConfiguration configuration = codec.fromPersistedRuntime(
                        persisted.device(deviceId), persisted.connection(deviceId), persisted.points(deviceId));
                if (!isRemoteConfiguration(configuration, source)) {
                    throw new ConfigurationConflictException();
                }
                incoming.put(deviceId, configuration);
            }

            List<StoredDeviceConfiguration> current = writer.listDevices();
            Map<String, StoredDeviceConfiguration> currentById = new LinkedHashMap<>();
            for (StoredDeviceConfiguration stored : current) currentById.put(stored.configuration().deviceId(), stored);
            for (String deviceId : previousIds) {
                StoredDeviceConfiguration stored = currentById.get(deviceId);
                if (stored != null) {
                    if (!isRemoteConfiguration(stored.configuration(), source)) {
                        throw new ConfigurationConflictException();
                    }
                    if (!incoming.containsKey(deviceId)) {
                        writer.deleteDevice(deviceId, stored.revision());
                    }
                }
            }
            Map<String, Long> revisions = new LinkedHashMap<>();
            for (Map.Entry<String, DeviceConfiguration> entry : incoming.entrySet()) {
                StoredDeviceConfiguration existing = currentById.get(entry.getKey());
                if (existing != null && !previousIds.contains(entry.getKey())) {
                    throw new ConfigurationConflictException();
                }
                if (existing != null && !isRemoteConfiguration(existing.configuration(), source)) {
                    throw new ConfigurationConflictException();
                }
                StoredDeviceConfiguration saved = writer.saveDevice(entry.getValue(), existing == null ? 0L : existing.revision());
                revisions.put(entry.getKey(), saved.revision());
            }

            RemoteSnapshot sameVersion = writer.findRemoteSnapshot(source, CURRENT_SNAPSHOT_ID, sourceVersion).orElse(null);
            RemoteSnapshot saved = writer.saveRemoteSnapshot(source, CURRENT_SNAPSHOT_ID, sourceVersion, configJson,
                    sameVersion == null ? 0L : sameVersion.revision());
            return new RemoteCurrent(saved, sourceRevision, persisted, revisions);
        });
    }

    private static final String CURRENT_SNAPSHOT_ID = "current";

    private RemoteSnapshot latestRemoteSnapshot(List<RemoteSnapshot> snapshots) {
        RemoteSnapshot latest = null;
        long latestRevision = 0L;
        Set<Long> revisions = new HashSet<>();
        for (RemoteSnapshot snapshot : snapshots) {
            if (!CURRENT_SNAPSHOT_ID.equals(snapshot.snapshotId())) continue;
            long revision = codec.persistedSnapshotRevision(snapshot.configJson());
            if (!revisions.add(revision)) throw new ConfigurationConflictException();
            if (revision > latestRevision) {
                latest = snapshot;
                latestRevision = revision;
            }
        }
        return latest;
    }


    private boolean isRemoteConfiguration(DeviceConfiguration configuration, String source) {
        try {
            DeviceContext context = codec.toRuntime(configuration);
            DeviceInfo device = context == null ? null : context.getDeviceInfo();
            return device != null && "remote".equalsIgnoreCase(device.getConfigSource())
                    && Boolean.FALSE.equals(device.getTemporaryConfig())
                    && source.equals(device.getSourceScope());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** 只保存无负载审计状态，禁止记录源文件或完整配置。 */
    private record AuditState(Map<String, Long> revisions, Set<String> changed) {
        @Override public String toString() { return "AuditState[REDACTED]"; }
    }
}
