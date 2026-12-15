package com.wangbin.collector.config.sqlite.service.impl;

import com.wangbin.collector.config.sqlite.codec.ConfigurationJsonCodec;
import com.wangbin.collector.config.sqlite.database.SqliteDatabase;
import com.wangbin.collector.config.sqlite.database.SqliteArchives;
import com.wangbin.collector.config.sqlite.mapper.SqliteConfigMapper;
import com.wangbin.collector.config.sqlite.mapper.DeviceRow;
import com.wangbin.collector.config.sqlite.mapper.PointOwner;
import com.wangbin.collector.config.sqlite.mybatis.SqlitePersistenceRuntime;
import com.wangbin.collector.core.config.persistence.*;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** SQLite 配置业务的唯一实现；负责事务、校验、修订冲突及保存编排。 */
public class SqliteConfigServiceImpl implements SqliteConfigService {
    private static final System.Logger LOGGER = System.getLogger(SqliteConfigServiceImpl.class.getName());
    private final SqlitePersistenceRuntime runtime;
    private final SqliteArchives archives;
    private final ConfigurationJsonCodec codec = new ConfigurationJsonCodec();
    private final PointActivationEvidence pointEvidence = new PointActivationEvidence(codec);
    private final ThreadLocal<Boolean> transactionActive = ThreadLocal.withInitial(() -> false);
    private volatile boolean closed;

    public SqliteConfigServiceImpl(SqliteDatabase database) {
        this(SqlitePersistenceRuntime.open(java.util.Objects.requireNonNull(database, "数据库不能为空")));
    }

    public SqliteConfigServiceImpl(SqlitePersistenceRuntime runtime) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "SQLite 运行时不能为空");
        this.archives = new SqliteArchives(runtime.database());
    }

    private SqliteArchives archives() {
        checkOpen();
        if (transactionActive.get()) throw new IllegalStateException("备份不能嵌套在业务事务中");
        return archives;
    }

    @Override public Overview archiveOverview() { return archives().archiveOverview(); }
    @Override public Entry createArchive(String revision) { return archives().createArchive(revision); }
    @Override public Inspection inspectArchive(String id) { return archives().inspectArchive(id); }
    @Override public Inspection rehearseArchive(String id, String hash, String revision) {
        return archives().rehearseArchive(id, hash, revision);
    }

    /** 兼容旧构造入口也必须从统一实现取得数据库连接。 */
    protected SqliteConfigServiceImpl(Path path, int busyTimeoutMs, boolean create) {
        this(create ? SqliteDatabase.createNew(path, busyTimeoutMs)
                : SqliteDatabase.openExisting(path, busyTimeoutMs));
    }

    public static SqliteConfigServiceImpl createNew(Path path, int busyTimeoutMs) {
        return new SqliteConfigServiceImpl(SqliteDatabase.createNew(path, busyTimeoutMs));
    }

    public static SqliteConfigServiceImpl openExisting(Path path, int busyTimeoutMs) {
        return new SqliteConfigServiceImpl(SqliteDatabase.openExisting(path, busyTimeoutMs));
    }

    @Override public void close() {
        if (!closed) {
            closed = true;
            if (!transactionActive.get()) runtime.close();
        }
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("配置仓储已经关闭");
    }

    /** 目录、版本与审计共用同一事务入口，不允许调用方保留可写 Mapper。 */
    @Override public <T> T catalog(boolean write, Function<ProjectCatalog, T> action) {
        Function<ConfigurationReader, T> callback = reader -> {
            Session session = (Session) reader;
            return action.apply(session.projectCatalog());
        };
        return write ? transaction(callback::apply) : readSnapshot(callback);
    }

    @Override public void recordOperation(Identity identity, String deviceId, String action, Result result) {
        if (result == Result.COMMITTED || result == null || identity == null || action == null
                || !action.matches("[a-zA-Z0-9_.:]{1,128}")) throw new IllegalArgumentException("审计事件无效");
        transaction(writer -> {
            ((Session) writer).journal(identity, deviceId, action, result, null);
            return null;
        });
    }

    @Override public Page operations(Query query) {
        if (query == null) throw new IllegalArgumentException("缺少审计条件");
        return readSnapshot(reader -> {
            SqliteConfigMapper mapper = ((Session) reader).mapper;
            List<Event> events = mapper.auditPage(query, PAGE_SIZE + 1);
            boolean more = events.size() > PAGE_SIZE;
            return new Page(List.copyOf(events.subList(0, Math.min(PAGE_SIZE, events.size()))),
                    more ? events.get(PAGE_SIZE - 1).sequence() : null, RETAINED_EVENTS, mapper.firstAuditSequence() > 1);
        });
    }

    @Override public boolean recordPointActivation(Source source, long startedMs,
                                                   java.util.function.BooleanSupplier generationCurrent) {
        if (source == null || source.revision() <= 0 || source.incarnation() == null || source.incarnation().isBlank()
                || source.protocol() == null || source.protocol().isBlank() || startedMs <= 0
                || startedMs > System.currentTimeMillis() || !generationCurrent.getAsBoolean()) return false;
        identity(source.deviceId());
        // 解析、摘要计算不占写事务。已经记录的修订再次启动不重复划界。
        String snapshot = readSnapshot(reader -> {
            var mapper = ((Session) reader).mapper;
            return mapper.canActivate(source, startedMs) == 1
                    ? mapper.versionSnapshot(source.deviceId(), source.revision(), source.incarnation()) : null;
        });
        if (snapshot == null) return false;
        var chunks = pointEvidence.prepare(source, snapshot);
        if (chunks.isEmpty() || !generationCurrent.getAsBoolean()) return false;
        return transaction(writer -> {
            var mapper = ((Session) writer).mapper;
            if (!generationCurrent.getAsBoolean() || mapper.canActivate(source, startedMs) != 1) return false;
            mapper.recordRemovedPoints(source, startedMs, PointActivationEvidence.ABSENT);
            for (var chunk : chunks) {
                if (!generationCurrent.getAsBoolean()
                        || mapper.recordActivePoints(source, startedMs, chunk.json()) != chunk.size()) {
                    throw new ConfigurationConflictException();
                }
            }
            if (!generationCurrent.getAsBoolean()) throw new ConfigurationConflictException();
            return true;
        });
    }

    @Override public List<PointVersion> pointVersions(String id, String pointId, long baseRevision) {
        identity(pointId);
        return readSnapshot(reader -> {
            var current = reader.findDevice(id).orElseThrow(ConfigurationConflictException::new);
            if (current.revision() != baseRevision) throw new ConfigurationConflictException();
            codec.validateLocalDevice(current.configuration());
            var mapper = ((Session) reader).mapper;
            String incarnation = mapper.incarnation(id, baseRevision);
            if (incarnation == null || incarnation.isBlank()) return List.of();
            return pointEvidence.checked(mapper.pointVersions(id, pointId, incarnation), incarnation, baseRevision);
        });
    }

    @Override public List<String> conflictingPoints(String id, java.util.Collection<String> pointIds) {
        identity(id);
        return readSnapshot(reader -> ((Session) reader).findPointOwners(pointIds).entrySet().stream()
                .filter(owner -> !id.equals(owner.getValue())).map(Map.Entry::getKey).sorted().toList());
    }

    @Override public List<Version> versions(String id, long before, int limit) {
        if (before <= 0 || limit < 1 || limit > 50) throw new IllegalArgumentException("版本查询范围无效");
        return readSnapshot(reader -> {
            SqliteConfigMapper mapper = ((Session) reader).mapper;
            var current = reader.findDevice(id);
            if (current.isPresent()) {
                codec.validateLocalDevice(current.get().configuration());
                if (mapper.incarnation(id, current.get().revision()) == null) return List.of();
            }
            return List.copyOf(mapper.deviceVersions(id, before, limit));
        });
    }

    @Override public Optional<HistoricConfiguration> historicConfiguration(String id, long revision, long baseRevision) {
        if (revision < 1 || revision == Long.MAX_VALUE || baseRevision < 0) throw new IllegalArgumentException("修订无效");
        return readSnapshot(reader -> {
            SqliteConfigMapper mapper = ((Session) reader).mapper;
            var current = reader.findDevice(id);
            if (current.map(StoredDeviceConfiguration::revision).orElse(0L) != baseRevision) throw new ConfigurationConflictException();
            current.ifPresent(device -> codec.validateLocalDevice(device.configuration()));
            var matches = mapper.deviceVersions(id, revision + 1, 1);
            if (matches.isEmpty() || matches.get(0).revision() != revision) return Optional.empty();
            Version version = matches.get(0);
            if (baseRevision > 0 && !version.incarnation().equals(mapper.incarnation(id, baseRevision))) return Optional.empty();
            String json = mapper.versionSnapshot(id, revision, version.incarnation());
            DeviceConfiguration configuration = codec.decodeLocalDevice(json);
            if (!id.equals(configuration.deviceId())) throw new IllegalStateException("历史设备归属异常");
            return Optional.of(new HistoricConfiguration(version, configuration));
        });
    }

    @Override public <T> T transaction(Function<Writer, T> action) {
        checkOpen();
        if (action == null) throw new IllegalArgumentException("事务回调不能为空");
        if (transactionActive.get()) throw new IllegalStateException("不允许嵌套配置事务");
        transactionActive.set(true);
        try { return operate(action::apply, true); }
        finally {
            transactionActive.remove();
            if (closed) runtime.close();
        }
    }

    @Override public <T> T readSnapshot(Function<ConfigurationReader, T> action) {
        checkOpen();
        if (action == null) throw new IllegalArgumentException("只读回调不能为空");
        if (transactionActive.get()) throw new IllegalStateException("不允许嵌套配置事务");
        transactionActive.set(true);
        try { return read(action::apply); }
        finally {
            transactionActive.remove();
            if (closed) runtime.close();
        }
    }

    private <T> T read(Function<Session, T> action) { return operate(action, false); }

    private <T> T operate(Function<Session, T> action, boolean write) {
        checkOpen();
        try {
            var template = write ? runtime.writeTransaction() : runtime.readTransaction();
            return template.execute(status -> {
                Session session = new Session(runtime.mapper(), write);
                try {
                    T result = action.apply(session);
                    session.check();
                    if (session.rollbackOnly) throw new IllegalStateException("事务已因前序操作失败而失效");
                    if (write) runtime.database().secureFiles();
                    return result;
                } finally {
                    session.active = false;
                }
            });
        } catch (ConfigurationCommitUncertainException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw translate(exception);
        }
    }

    private RuntimeException translate(RuntimeException exception) {
        if (exception instanceof ConfigurationConflictException
                || exception instanceof IllegalArgumentException
                || exception instanceof IllegalStateException
                && exception.getCause() == null) return exception;
        SQLException sql = findSqlException(exception);
        return sql == null ? exception : SqliteDatabase.failure(sql);
    }

    private static SQLException findSqlException(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SQLException sql) return sql;
            current = current.getCause();
        }
        return null;
    }

    /** 提交语句执行成功后，即使 statement 关闭失败也不得报告回滚。 */
    public static void commit(Connection connection) throws SQLException {
        boolean executed = false;
        try (Statement statement = connection.createStatement()) {
            statement.execute("COMMIT");
            executed = true;
        } catch (SQLException exception) {
            if (!executed) throw exception;
            LOGGER.log(System.Logger.Level.WARNING, "配置事务已提交，但提交语句资源关闭失败");
        }
    }

    @Override public Optional<StoredDeviceConfiguration> findDevice(String id) { return read(s -> s.findDevice(id)); }
    @Override public List<StoredDeviceConfiguration> listDevices() { return read(Session::listDevices); }
    @Override public Optional<StoredDeviceSummary> findDeviceSummary(String id) { return read(s -> s.findDeviceSummary(id)); }
    @Override public Optional<DiagnosticCounts> diagnosticCounts(String deviceId, long revision) {
        identity(deviceId);
        if (revision < 0) throw new IllegalArgumentException("设备修订无效");
        return read(s -> Optional.ofNullable(s.mapper.diagnosticCounts(deviceId, revision)));
    }
    @Override public List<StoredDeviceSummary> listDeviceSummaries() { return read(Session::listDeviceSummaries); }
    @Override public Optional<ConnectionConfiguration> findDeviceConnection(String id) { return read(s -> s.findDeviceConnection(id)); }
    @Override public List<PointConfiguration> listDevicePoints(String id) { return read(s -> s.listDevicePoints(id)); }
    @Override public Optional<ProtocolProfile> findProtocolProfile(String id) { return read(s -> s.findProtocolProfile(id)); }
    @Override public List<ProtocolProfile> listProtocolProfiles() { return read(Session::listProtocolProfiles); }
    @Override public Optional<GatewaySetting> findGatewaySetting(String key) { return read(s -> s.findGatewaySetting(key)); }
    @Override public List<GatewaySetting> listGatewaySettings() { return read(Session::listGatewaySettings); }
    @Override public Optional<RemoteSnapshot> findRemoteSnapshot(String source, String id, String version) {
        return read(s -> s.findRemoteSnapshot(source, id, version));
    }
    @Override public List<RemoteSnapshot> listRemoteSnapshots(String source) { return read(s -> s.listRemoteSnapshots(source)); }
    @Override public long latestRemoteWriteRevision(String source, String id) {
        return read(s -> s.latestRemoteWriteRevision(source, id));
    }
    @Override public long currentRevision() { return read(Session::currentRevision); }
    @Override public List<ConfigurationRevision> listRevisions(long after, int limit) { return read(s -> s.listRevisions(after, limit)); }
    @Override public Optional<MigrationRecord> findMigration(String id) { return read(s -> s.findMigration(id)); }
    @Override public List<MigrationRecord> listMigrations() { return read(Session::listMigrations); }

    private static String identity(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("配置稳定身份不能为空");
        return value;
    }

    private final class Session implements Writer {
        private final Identity auditIdentity = OperationJournal.Context.current();
        private final SqliteConfigMapper mapper;
        private final Thread owner = Thread.currentThread();
        private final boolean writable;
        private boolean active = true;
        private boolean rollbackOnly;

        private Session(SqliteConfigMapper mapper, boolean writable) {
            this.mapper = mapper;
            this.writable = writable;
        }

        private void check() {
            checkOpen();
            if (!active || rollbackOnly || owner != Thread.currentThread()) {
                throw new IllegalStateException("事务入口已失效或被跨线程调用");
            }
        }

        private <T> T mutate(Function<Session, T> action) {
            check();
            if (!writable || rollbackOnly) throw new IllegalStateException("当前事务禁止继续写入");
            try { return action.apply(this); }
            catch (RuntimeException exception) {
                rollbackOnly = true;
                throw translate(exception);
            } catch (Error exception) {
                rollbackOnly = true;
                throw exception;
            }
        }

        private void cas(long actual, long expected, boolean deleting) {
            if (expected < 0 || (deleting && expected == 0)) throw new IllegalArgumentException("持久化修订参数不合法");
            if (actual != expected || (deleting && actual == 0)) throw new ConfigurationConflictException();
        }

        private void checkWritable() {
            check();
            if (!writable) throw new IllegalStateException("只读事务不能修改目录");
        }

        private void journal(Identity identity, String id, String action, Result result, Long revision) {
            checkWritable();
            String target = id != null && id.length() <= 256 && id.chars().noneMatch(Character::isISOControl) ? id : null;
            Event event = new Event(0, identity.requestId(), identity.actor(), identity.source(), target, action,
                    result, System.currentTimeMillis(), revision);
            if (mapper.appendAudit(event) != 1) throw new IllegalStateException("无法记录操作审计");
            mapper.trimAudit(RETAINED_EVENTS);
        }

        private long audit(String type, String id, String operation) {
            checkWritable();
            mapper.insertRevision(type, id, operation, Instant.now());
            long revision = mapper.lastInsertRevision();
            journal(auditIdentity, "DEVICE".equals(type) ? id : null, type + "." + operation, Result.COMMITTED, revision);
            return revision;
        }

        /** 配置原件仅在受限配置库保留，不能传到审计输出；旧库不补造从未记录的修订。 */
        private void remember(DeviceConfiguration configuration, long previous, long revision, String operation) {
            if (!"local".equals(codec.readJson(configuration.deviceJson()).path("configSource").asText())) return;
            String id = configuration.deviceId();
            String incarnation = previous == 0 ? null : mapper.incarnation(id, previous);
            if (incarnation == null) incarnation = UUID.randomUUID().toString();
            Version version = new Version(revision, id, incarnation, auditIdentity.actor(), auditIdentity.source(),
                    operation, System.currentTimeMillis(), null);
            if (mapper.appendVersion(version, codec.encodeLocalDevice(configuration).toString()) != 1) {
                throw new IllegalStateException("无法写入配置版本");
            }
            mapper.trimVersions(id);
        }

        private void validateStoredDevice(StoredDeviceConfiguration item) {
            try {
                codec.validatePersistedDevice(item.configuration());
            } catch (IllegalArgumentException | ClassCastException | NullPointerException
                     | java.time.DateTimeException exception) {
                throw new IllegalStateException("数据库配置记录不合法");
            }
        }

        private StoredDeviceConfiguration aggregate(DeviceRow row) {
            if (row == null) return null;
            return new StoredDeviceConfiguration(new DeviceConfiguration(row.deviceId(), row.deviceJson(),
                    mapper.findDeviceConnection(row.deviceId()), mapper.listDevicePoints(row.deviceId())), row.revision());
        }

        @Override public Optional<StoredDeviceConfiguration> findDevice(String id) {
            check(); identity(id);
            Optional<StoredDeviceConfiguration> result = Optional.ofNullable(aggregate(mapper.findDevice(id)));
            result.ifPresent(this::validateStoredDevice);
            return result;
        }

        @Override public List<StoredDeviceConfiguration> listDevices() {
            check();
            List<StoredDeviceConfiguration> result = mapper.listDevices().stream().map(this::aggregate).toList();
            result.forEach(this::validateStoredDevice);
            return List.copyOf(result);
        }

        @Override public Optional<StoredDeviceSummary> findDeviceSummary(String id) {
            check(); identity(id);
            return Optional.ofNullable(mapper.findDeviceSummary(id));
        }

        @Override public List<StoredDeviceSummary> listDeviceSummaries() {
            check();
            return List.copyOf(mapper.listDeviceSummaries());
        }

        @Override public Optional<ConnectionConfiguration> findDeviceConnection(String id) {
            check(); identity(id);
            return Optional.ofNullable(mapper.findDeviceConnection(id));
        }

        @Override public List<PointConfiguration> listDevicePoints(String id) {
            check(); identity(id);
            return List.copyOf(mapper.listDevicePoints(id));
        }

        private ProjectCatalog projectCatalog() {
            return new SqliteProjectCatalog(mapper, this::check, this::checkWritable, this::audit);
        }

        @Override public void requireFreeTemplateTarget(String catalogRevision, ProjectCatalog.Target target) {
            checkWritable();
            if (projectCatalog().targetOccupied(catalogRevision, target)) throw new ConfigurationConflictException();
        }

        @Override public Map<String, String> findPointOwners(Collection<String> pointIds) {
            check();
            if (pointIds == null) throw new IllegalArgumentException("点位身份列表不能为空");
            pointIds.forEach(SqliteConfigServiceImpl::identity);
            if (pointIds.isEmpty()) return Map.of();
            Map<String, String> owners = new HashMap<>();
            List<String> ids = List.copyOf(pointIds);
            for (int offset = 0; offset < ids.size(); offset += 500) {
                int end = Math.min(offset + 500, ids.size());
                mapper.findPointOwners(ids.subList(offset, end)).forEach(owner -> owners.put(owner.pointId(), owner.deviceId()));
            }
            return Map.copyOf(owners);
        }

        @Override public Optional<ProtocolProfile> findProtocolProfile(String id) {
            check(); identity(id);
            return Optional.ofNullable(mapper.findProtocolProfile(id));
        }
        @Override public List<ProtocolProfile> listProtocolProfiles() {
            check();
            return List.copyOf(mapper.listProtocolProfiles());
        }
        @Override public Optional<GatewaySetting> findGatewaySetting(String key) {
            check(); identity(key);
            return Optional.ofNullable(mapper.findGatewaySetting(key));
        }
        @Override public List<GatewaySetting> listGatewaySettings() {
            check();
            return List.copyOf(mapper.listGatewaySettings());
        }
        @Override public Optional<RemoteSnapshot> findRemoteSnapshot(String source, String id, String version) {
            check(); identity(source); identity(id); identity(version);
            return Optional.ofNullable(mapper.findRemoteSnapshot(source, id, version));
        }
        @Override public List<RemoteSnapshot> listRemoteSnapshots(String source) {
            check(); identity(source);
            return List.copyOf(mapper.listRemoteSnapshots(source));
        }
        @Override public long latestRemoteWriteRevision(String source, String id) {
            check(); identity(source); identity(id);
            return mapper.latestRemoteWriteRevision(source, id);
        }
        @Override public long currentRevision() { check(); return mapper.currentRevision(); }
        @Override public List<ConfigurationRevision> listRevisions(long after, int limit) {
            check();
            if (after < 0 || limit < 1) throw new IllegalArgumentException("修订查询游标或数量不合法");
            return List.copyOf(mapper.listRevisions(after, limit));
        }
        @Override public Optional<MigrationRecord> findMigration(String id) {
            check(); identity(id);
            return Optional.ofNullable(mapper.findMigration(id));
        }
        @Override public List<MigrationRecord> listMigrations() {
            check();
            return List.copyOf(mapper.listMigrations());
        }

        @Override public StoredDeviceConfiguration saveDevice(DeviceConfiguration config, long expected) {
            return mutate(session -> {
                codec.validatePersistedDevice(config);
                long actual = mapper.deviceRevision(config.deviceId());
                cas(actual, expected, false);
                long revision = audit("DEVICE", config.deviceId(), actual == 0 ? "CREATE" : "UPDATE");
                if (actual == 0) mapper.insertDevice(config, revision);
                else mapper.updateDevice(config, revision);
                mapper.deleteConnections(config.deviceId());
                mapper.deletePoints(config.deviceId());
                if (config.connection() != null) mapper.insertConnection(config.connection());
                for (PointConfiguration point : config.points()) {
                    var code = codec.readJson(point.configJson()).get("pointCode");
                    mapper.insertPoint(point, code != null && code.isTextual() ? code.textValue() : null);
                }
                remember(config, actual, revision, actual == 0 ? "CREATE" : "UPDATE");
                return new StoredDeviceConfiguration(config, revision);
            });
        }

        @Override public void deleteDevice(String id, long expected) {
            mutate(session -> {
                identity(id); cas(mapper.deviceRevision(id), expected, true);
                var previous = findDevice(id).orElseThrow(ConfigurationConflictException::new);
                long revision = audit("DEVICE", id, "DELETE");
                remember(previous.configuration(), previous.revision(), revision, "DELETE");
                mapper.deleteDevice(id);
                return null;
            });
        }

        @Override public ProtocolProfile saveProtocolProfile(String id, String protocol, String json, long expected) {
            return mutate(session -> {
                identity(id); identity(protocol);
                if (!codec.validateConfigurationPayload(json).isObject()) throw new IllegalArgumentException("协议模板连接配置必须为 JSON 对象");
                long actual = mapper.profileRevision(id); cas(actual, expected, false);
                long revision = audit("PROTOCOL_PROFILE", id, actual == 0 ? "CREATE" : "UPDATE");
                if (actual == 0) mapper.insertProtocolProfile(id, protocol, json, revision);
                else mapper.updateProtocolProfile(id, protocol, json, revision);
                return new ProtocolProfile(id, protocol, json, revision);
            });
        }

        @Override public void deleteProtocolProfile(String id, long expected) {
            mutate(session -> {
                identity(id); cas(mapper.profileRevision(id), expected, true);
                audit("PROTOCOL_PROFILE", id, "DELETE"); mapper.deleteProtocolProfile(id); return null;
            });
        }

        @Override public GatewaySetting saveGatewaySetting(String key, String json, long expected) {
            return mutate(session -> {
                identity(key); codec.validateConfigurationPayload(json);
                long actual = mapper.settingRevision(key); cas(actual, expected, false);
                long revision = audit("GATEWAY_SETTING", key, actual == 0 ? "CREATE" : "UPDATE");
                if (actual == 0) mapper.insertGatewaySetting(key, json, revision);
                else mapper.updateGatewaySetting(key, json, revision);
                return new GatewaySetting(key, json, revision);
            });
        }

        @Override public void deleteGatewaySetting(String key, long expected) {
            mutate(session -> {
                identity(key); cas(mapper.settingRevision(key), expected, true);
                audit("GATEWAY_SETTING", key, "DELETE"); mapper.deleteGatewaySetting(key); return null;
            });
        }

        @Override public RemoteSnapshot saveRemoteSnapshot(String source, String id, String version, String json, long expected) {
            return mutate(session -> {
                new RemoteSnapshot(source, id, version, json, 1); codec.validateConfigurationPayload(json);
                long actual = mapper.snapshotRevision(source, id, version);
                cas(actual, expected, false);
                // 联合键采用长度前缀编码，避免审计身份发生分隔符碰撞。
                String auditId = source.length() + ":" + source + id.length() + ":" + id + version.length() + ":" + version;
                long revision = audit("REMOTE_SNAPSHOT", auditId, actual == 0 ? "CREATE" : "UPDATE");
                if (actual == 0) mapper.insertRemoteSnapshot(source, id, version, json, revision);
                else mapper.updateRemoteSnapshot(source, id, version, json, revision);
                return new RemoteSnapshot(source, id, version, json, revision);
            });
        }

        @Override public void deleteRemoteSnapshot(String source, String id, String version, long expected) {
            mutate(session -> {
                identity(source); identity(id); identity(version);
                cas(mapper.snapshotRevision(source, id, version), expected, true);
                String auditId = source.length() + ":" + source + id.length() + ":" + id + version.length() + ":" + version;
                audit("REMOTE_SNAPSHOT", auditId, "DELETE");
                mapper.deleteRemoteSnapshot(source, id, version); return null;
            });
        }

        @Override public void recordMigration(MigrationRecord record) {
            mutate(session -> {
                if (record == null) throw new IllegalArgumentException("迁移记录不能为空");
                if (findMigration(record.migrationId()).isPresent()) throw new ConfigurationConflictException();
                audit("JSON_MIGRATION", record.migrationId(), "CREATE");
                mapper.insertMigration(record); return null;
            });
        }
    }

    /** 独立映射只注册到本实例的 SQLite 工厂，复用当前线程的事务会话。 */
    private com.wangbin.collector.config.sqlite.mapper.DeviceRecoveryMapper recoveryMapper() {
        var configuration = runtime.sqlSessionFactory().getConfiguration();
        var type = com.wangbin.collector.config.sqlite.mapper.DeviceRecoveryMapper.class;
        synchronized (configuration) {
            if (!configuration.hasMapper(type)) configuration.addMapper(type);
        }
        return runtime.sqlSessionTemplate().getMapper(type);
    }

    @Override public List<DeviceRecovery> recoveryDevices(String after, int limit) {
        if (after == null || after.length() > 256 || limit < 1 || limit > 201) {
            throw new IllegalArgumentException("恢复清单游标或条数无效");
        }
        return readSnapshot(reader -> List.copyOf(recoveryMapper().page(after, limit)));
    }

    @Override public Optional<DeviceRecovery> recoveryDevice(String deviceId) {
        return readSnapshot(reader -> Optional.ofNullable(recoveryMapper().current(identity(deviceId))));
    }

    @Override public long beginRecoveryIntent(DeviceRecovery expected, DeviceRecovery.Intent intent) {
        Identity user = OperationJournal.Context.current();
        if (expected == null || intent == null || "INTERNAL".equals(user.source()) || "UNKNOWN".equals(user.source())) {
            throw new IllegalArgumentException("缺少明确启停主体或目标");
        }
        return transaction(writer -> {
            var mapper = recoveryMapper();
            if (!expected.equals(mapper.current(identity(expected.deviceId())))) throw new ConfigurationConflictException();
            long sequence = Math.incrementExact(expected.sequence());
            if (mapper.begin(expected, intent, sequence, user, System.currentTimeMillis()) != 1) {
                throw new ConfigurationConflictException();
            }
            return sequence;
        });
    }

    @Override public boolean finishRecoveryIntent(DeviceRecovery expected, long sequence, DeviceRecovery.Outcome outcome) {
        if (expected == null || sequence != Math.incrementExact(expected.sequence())
                || outcome == null || outcome == DeviceRecovery.Outcome.PENDING) {
            throw new IllegalArgumentException("启停回执无效");
        }
        return transaction(writer -> recoveryMapper().finish(expected, sequence, outcome) == 1);
    }
}
