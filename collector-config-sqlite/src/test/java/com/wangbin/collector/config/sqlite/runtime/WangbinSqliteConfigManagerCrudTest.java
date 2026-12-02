package com.wangbin.collector.config.sqlite.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.config.sqlite.codec.ConfigurationJsonCodec;

import com.wangbin.collector.config.sqlite.store.SqliteConfigurationStore;
import com.wangbin.collector.core.collector.manager.CollectionManager;
import com.wangbin.collector.core.collector.runtime.PointRuntimeStateService;
import com.wangbin.collector.core.collector.scheduler.CollectionScheduler;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.collector.scheduler.ConfigRestartCoordinator;
import com.wangbin.collector.core.collector.scheduler.DeviceBatchExecutor;
import com.wangbin.collector.core.collector.scheduler.DeviceLifecycleCleanup;
import com.wangbin.collector.core.collector.scheduler.DeviceLifecycleCoordinator;
import com.wangbin.collector.core.collector.scheduler.DeviceStartPreparer;
import com.wangbin.collector.core.collector.scheduler.ReconnectCoordinator;
import com.wangbin.collector.core.collector.scheduler.SchedulerRuntimeState;
import com.wangbin.collector.core.collector.statistics.CollectionStatistics;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.loader.FileConfigLoader;
import com.wangbin.collector.core.config.loader.RemoteConfigLoader;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.manager.ConfigVersionConflictException;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.config.model.ConfigUpdateType;
import com.wangbin.collector.core.config.model.ConfigLoadResult;
import com.wangbin.collector.core.config.model.ConfigSnapshot;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence.RemoteReadStatus;
import com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException;
import com.wangbin.collector.core.config.store.LocalDeviceConfigStore;
import com.wangbin.collector.core.port.CollectionHealthReporter;
import com.wangbin.collector.core.report.validator.FieldUniquenessValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 真实仓储及管理器提交测试，不创建任何采集器或网络连接。 */
class WangbinSqliteConfigManagerCrudTest {
    @TempDir Path directory;
    final List<Object> events = new java.util.concurrent.CopyOnWriteArrayList<>();
    final ConfigurationJsonCodec codec = new ConfigurationJsonCodec();
    long nextExplicitStartGeneration = 1000L;

    @Test
    void explicitSyncAdoptsNewRevisionDespiteFailedApplicationAndIgnoresOldReceipts() throws Exception {
        var properties = new CollectorProperties();
        var candidate = new AtomicReference<>(ConfigLoadResult.success(remoteSnapshot(
                configuration("a", "point-a"), configuration("b", "point-b")), "v1", 1));
        try (var store = database()) {
            var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
            var sync = new ConfigSyncService(offlineCapableLoader(properties, candidate), Runnable::run,
                    properties, persistenceProvider(bridge));
            var pending = new ArrayList<ConfigUpdateEvent>();
            sync.registerConfigListener(event -> {
                sync.bindApplicationIntent(event, 5L, 11L);
                pending.add(event);
            });
            sync.syncAllConfig();
            var a1 = pending.stream().filter(e -> "a".equals(e.getDeviceId())).findFirst().orElseThrow();
            var b1 = pending.stream().filter(e -> "b".equals(e.getDeviceId())).findFirst().orElseThrow();
            assertEquals("COMMITTED", sync.getApplicationStatus().commitStatus());
            assertEquals("PENDING", sync.getApplicationStatus().applicationStatus());
            sync.recordApplicationResult(a1, "FAILED", 5L, 11L, "模拟运行故障");
            sync.recordApplicationResult(b1, "APPLIED", 5L, 11L, null);
            assertEquals("PARTIAL", sync.getApplicationStatus().applicationStatus());
            long committedRevision = store.currentRevision();
            candidate.set(ConfigLoadResult.failed("模拟离线"));
            pending.clear();
            sync.syncAllConfig();
            assertEquals(committedRevision, store.currentRevision());
            assertEquals(1, pending.size());
            var retry = pending.get(0);
            assertEquals("a", retry.getDeviceId());
            assertEquals(11L, retry.getExpectedApplicationIntent());
            assertNotEquals(a1.getEventId(), retry.getEventId());
            sync.recordApplicationResult(a1, "APPLIED", 5L, 11L, null);
            assertEquals("PENDING", sync.getApplicationStatus().applicationStatus());
            sync.recordApplicationResult(retry, "FAILED", 6L, 11L, "模拟补应用再次失败");

            candidate.set(ConfigLoadResult.success(remoteSnapshot(configuration("a", "point-a"),
                    configuration("b", "point-b-new")), "v2", 2));
            pending.clear();
            sync.syncAllConfig();
            assertEquals(2L, bridge.readRemoteCurrent(sync.getSourceScope()).orElseThrow().sourceRevision());
            assertTrue(store.currentRevision() > committedRevision);
            assertEquals(2L, sync.getApplicationStatus().applicationRevision());
            assertEquals(2, pending.size());
            var a2 = pending.stream().filter(e -> "a".equals(e.getDeviceId())).findFirst().orElseThrow();
            assertEquals(11L, a2.getExpectedApplicationIntent());
            sync.recordApplicationResult(retry, "APPLIED", 6L, 11L, null);
            assertEquals("PENDING", sync.getApplicationStatus().applicationStatus());
            pending.forEach(event -> sync.recordApplicationResult(event, "APPLIED", 7L, 11L, null));
            assertEquals("COMPLETED", sync.getApplicationStatus().applicationStatus());
        }
    }

    @Test
    void failedRemoteDeletionIsRetriedUntilRemovedButNotAppliedToRecreatedDevice() throws Exception {
        var properties = new CollectorProperties();
        var candidate = new AtomicReference<>(ConfigLoadResult.success(remoteSnapshot(
                configuration("a", "point-a")), "v1", 1));
        try (var store = database()) {
            var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
            var sync = new ConfigSyncService(offlineCapableLoader(properties, candidate), Runnable::run,
                    properties, persistenceProvider(bridge));
            var dispatched = new ArrayList<ConfigUpdateEvent>();
            sync.registerConfigListener(dispatched::add);

            sync.syncAllConfig();
            assertEquals(1, dispatched.size());
            ConfigUpdateEvent initial = dispatched.remove(0);
            sync.bindApplicationIntent(initial, 9L, 17L);
            sync.recordApplicationResult(initial, "APPLIED", 9L, 17L, null);

            candidate.set(ConfigLoadResult.success(ConfigSnapshot.empty(), "v2", 2));
            sync.syncAllConfig();
            assertEquals(1, dispatched.size());
            ConfigUpdateEvent deletion = dispatched.remove(0);
            assertEquals("local-delete", deletion.getConfigType());
            assertNull(deletion.getExpectedApplicationIntent(), "普通应用的 RUNNING 意图不是撤下令牌");
            sync.bindApplicationIntent(deletion, 9L, 18L);
            sync.recordApplicationResult(deletion, "FAILED", 9L, 18L, "模拟撤下失败");

            candidate.set(ConfigLoadResult.success(ConfigSnapshot.empty(), "v2", 2));
            sync.syncAllConfig();
            assertEquals(1, dispatched.size());
            ConfigUpdateEvent retry = dispatched.remove(0);
            assertEquals("local-delete", retry.getConfigType());
            assertEquals(18L, retry.getExpectedApplicationIntent());
            sync.recordApplicationResult(retry, "FAILED", 9L, 18L, "模拟再次失败");

            candidate.set(ConfigLoadResult.success(remoteSnapshot(configuration("b", "point-b")), "v3", 3));
            sync.syncAllConfig();
            assertEquals(2, dispatched.size());
            var continued = dispatched.stream().filter(event -> "a".equals(event.getDeviceId())).findFirst().orElseThrow();
            assertEquals("local-delete", continued.getConfigType());
            assertEquals(3L, continued.getSourceRevision());
            assertEquals(18L, continued.getExpectedApplicationIntent());
            assertNotEquals(retry.getEventId(), continued.getEventId());
            sync.recordApplicationResult(retry, "REMOVED", 9L, 18L, null);
            assertTrue(sync.isCurrentApplicationAttempt(continued));
            sync.recordApplicationResult(continued, "FAILED", 9L, 18L, null);
            dispatched.clear();

            candidate.set(ConfigLoadResult.success(remoteSnapshot(configuration("a", "point-a-new"),
                    configuration("b", "point-b")), "v4", 4));
            sync.syncAllConfig();
            assertEquals(1, dispatched.size());
            ConfigUpdateEvent recreated = dispatched.remove(0);
            assertNotEquals("local-delete", recreated.getConfigType());
            assertNull(recreated.getExpectedApplicationIntent());
        }
    }

    @Test
    void failedRemoteRemovalReachesLifecycleAgainAfterRuntimeConfigurationIsGone() throws Exception {
        var properties = new CollectorProperties();
        properties.getConfig().setLocalDeviceSnapshotFile(directory.resolve("never-write.json").toString());
        var candidate = new AtomicReference<>(ConfigLoadResult.success(remoteSnapshot(
                configuration("a", "point-a")), "v1", 1));
        var executor = Executors.newScheduledThreadPool(1);
        try (var store = database()) {
            var provider = persistenceProvider(new WangbinSqliteLocalConfigurationPersistence(store));
            var sync = new ConfigSyncService(offlineCapableLoader(properties, candidate), Runnable::run, properties, provider);
            var schedulerRef = new AtomicReference<CollectionScheduler>();
            var manager = new ConfigManager(sync, event -> {
                events.add(event);
                if (event instanceof ConfigUpdateEvent update) schedulerRef.get().handleConfigUpdate(update);
            }, new FieldUniquenessValidator(), new LocalDeviceConfigStore(new ObjectMapper(), properties), null, null, provider);
            var cleanups = new AtomicInteger();
            var collectors = new CollectionManager(null, null) {
                @Override public void cleanupDevice(String deviceId) {
                    assertEquals("a", deviceId);
                    if (cleanups.incrementAndGet() == 1) throw new IllegalStateException("模拟采集器释放失败");
                }
            };
            var runtime = new SchedulerRuntimeState();
            var guard = new CollectionTaskGuard();
            var statistics = new CollectionStatistics();
            var points = new PointRuntimeStateService();
            var reconnect = new ReconnectCoordinator(collectors, properties, guard, runtime, null);
            var batch = new DeviceBatchExecutor(collectors, manager, statistics, properties,
                    null, guard, runtime, null, reconnect, null, null, null);
            var health = new CollectionHealthReporter() {
                @Override public void markDeviceStarted(String deviceId) { fail("撤下不应启动设备"); }
                @Override public void markDeviceStopped(String deviceId) { }
            };
            var cleanup = new DeviceLifecycleCleanup(collectors, statistics, health, points, runtime, batch, reconnect, guard);
            var preparer = new DeviceStartPreparer(manager, properties, guard, points, runtime, reconnect);
            var lifecycle = new DeviceLifecycleCoordinator(collectors, statistics, health, null, null,
                    guard, runtime, null, preparer, cleanup, null);
            var restart = new ConfigRestartCoordinator(lifecycle, null, executor, manager, sync);
            var scheduler = new CollectionScheduler(collectors, statistics, runtime, null, lifecycle, batch,
                    reconnect, null, null, null, null, restart, null);
            schedulerRef.set(scheduler);
            manager.init();
            sync.syncAllConfig();
            installForExplicitStart(manager, "a");

            candidate.set(ConfigLoadResult.success(ConfigSnapshot.empty(), "v2", 2));
            sync.syncAllConfig();
            executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertTrue(store.findDevice("a").isEmpty());
            assertNull(manager.getDeviceContext("a"));
            assertEquals("FAILED", sync.getApplicationStatus().targets().get(0).status());
            long originalStop = runtime.getIntentRevision("a");
            assertTrue(originalStop > 0L);
            var firstRemoval = (ConfigUpdateEvent) events.get(events.size() - 1);
            long sqliteRevision = store.currentRevision();

            candidate.set(ConfigLoadResult.failed("模拟离线"));
            sync.syncAllConfig();
            executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertEquals("REMOVED", sync.getApplicationStatus().targets().get(0).status());
            assertEquals(originalStop, sync.getApplicationStatus().targets().get(0).intentRevision());
            assertEquals(2, cleanups.get());
            assertEquals(sqliteRevision, store.currentRevision());

            candidate.set(ConfigLoadResult.success(remoteSnapshot(configuration("a", "point-a-new")), "v3", 3));
            sync.syncAllConfig();
            assertNull(manager.getDeviceContext("a"));
            installForExplicitStart(manager, "a");
            scheduler.handleConfigUpdate(firstRemoval);
            assertNotNull(manager.getDeviceContext("a"));
            assertEquals(2, cleanups.get());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void remoteOpcUaWireAliasesSurviveReopenAndRejectedCandidatesNeverWrite() throws Exception {
        String alias = "opc.tcp://sample.invalid:4840/route-a";
        String primary = "opc.tcp://sample.invalid:4840/route-b";
        String typed = "\"endpointUrl\":\"" + alias + "\",\"trustAllServerCert\":false";
        String legacy = "\"extJson\": {" + typed + "}";
        Path database = directory.resolve("private/collector.db");
        Path wal = database.resolveSibling("collector.db-wal");
        var wire = new AtomicReference<>(opcUaWire(1, typed));
        var dispatched = new ArrayList<ConfigUpdateEvent>();
        var properties = new CollectorProperties();
        properties.getConfig().setServiceId("opc-wire");
        properties.getConfig().setTenantId("7");
        properties.getConfig().setApiToken("TEST_TOKEN_PLACEHOLDER");
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/iot/collector/config/snapshot/opc-wire", exchange -> {
            byte[] payload = wire.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (var body = exchange.getResponseBody()) { body.write(payload); }
        });
        upstream.start();
        properties.getConfig().setYunUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        try {
            try (var store = database()) {
                var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
                var provider = persistenceProvider(bridge);
                var sync = new ConfigSyncService(new RemoteConfigLoader(new RestTemplateBuilder(), properties),
                        Runnable::run, properties, provider);
                sync.registerConfigListener(dispatched::add);
                sync.syncAllConfig();
                var stored = store.findDevice("opc-sample").orElseThrow();
                var connection = codec.toRuntime(stored.configuration()).getConnectionConfig();
                assertNull(connection.getUrl());
                assertEquals(alias, connection.getStringConfig("endpointUrl", null));
                assertEquals(Boolean.FALSE, connection.getExtJson().get("trustAllServerCert"));

                // 旧扩展对象与新类型字段语义等价，同修订不得重写库或派发应用事件。
                byte[] beforeDb = Files.readAllBytes(database);
                byte[] beforeWal = Files.exists(wal) ? Files.readAllBytes(wal) : null;
                int eventsBefore = dispatched.size();
                wire.set(opcUaWire(1, legacy));
                sync.syncAllConfig();
                assertEquals("ONLINE", sync.getSyncState());
                for (String invalid : List.of("\"url\":\"" + primary + "\",\"endpointUrl\":42",
                        "\"url\":\"" + primary + "\",\"endpoint\":\"http://sample.invalid/\"",
                        "\"url\":\"" + primary + "\",\"unrecognizedSetting\":true",
                        "\"url\":\"" + primary + "\",\"extJson\":{\"unknownSetting\":true}")) {
                    wire.set(opcUaWire(2, invalid));
                    sync.syncAllConfig();
                    assertEquals(1L, sync.getSourceRevision());
                    assertEquals(stored.revision(), store.findDevice("opc-sample").orElseThrow().revision());
                    assertEquals(eventsBefore, dispatched.size());
                    assertArrayEquals(beforeDb, Files.readAllBytes(database));
                    assertTrue(Arrays.equals(beforeWal, Files.exists(wal) ? Files.readAllBytes(wal) : null));
                }
                wire.set(opcUaWire(2, "\"url\":\"" + primary + "\"," + typed));
                sync.syncAllConfig();
                assertEquals(2L, sync.getSourceRevision());
            }
            try (var reopened = SqliteConfigurationStore.openExisting(database, 100)) {
                var connection = codec.toRuntime(reopened.findDevice("opc-sample").orElseThrow().configuration())
                        .getConnectionConfig();
                assertEquals(primary, connection.getUrl());
                assertEquals(alias, connection.getStringConfig("endpointUrl", null));
                assertEquals(Boolean.FALSE, connection.getExtJson().get("trustAllServerCert"));
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void remoteNonOpcUaSafeFieldsSurviveWireSqliteReopenAndRejectUnknownTypes() throws Exception {
        String fields = "\"host\":\"127.0.0.1\",\"port\":502,\"byteOrder\":\"LITTLE_ENDIAN\","
                + "\"interFrameDelay\":9,\"localBindAddress\":\"127.0.0.1\",\"rts\":true,"
                + "\"dtr\":false,\"echo\":false";
        Path database = directory.resolve("private/non-opc-wire.db");
        Path wal = database.resolveSibling("non-opc-wire.db-wal");
        var wire = new AtomicReference<>(nonOpcWire(1, fields));
        var properties = new CollectorProperties();
        properties.getConfig().setServiceId("non-opc-wire");
        properties.getConfig().setTenantId("8");
        properties.getConfig().setApiToken("TEST_TOKEN_PLACEHOLDER");
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/iot/collector/config/snapshot/non-opc-wire", exchange -> {
            byte[] payload = wire.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (var body = exchange.getResponseBody()) { body.write(payload); }
        });
        upstream.start();
        properties.getConfig().setYunUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        try {
            try (var store = SqliteConfigurationStore.createNew(database, 1000)) {
                var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
                var sync = new ConfigSyncService(new RemoteConfigLoader(new RestTemplateBuilder(), properties),
                        Runnable::run, properties, persistenceProvider(bridge));
                sync.syncAllConfig();
                var connection = codec.toRuntime(store.findDevice("modbus-sample").orElseThrow().configuration())
                        .getConnectionConfig();
                assertEquals("LITTLE_ENDIAN", connection.getStringConfig("byteOrder", null));
                assertEquals(9, connection.getIntConfig("interFrameDelay", null));
                assertEquals("127.0.0.1", connection.getStringConfig("localBindAddress", null));
                assertEquals(Boolean.TRUE, connection.getBoolConfig("rts", null));
                assertEquals(Boolean.FALSE, connection.getBoolConfig("dtr", null));
                assertEquals(Boolean.FALSE, connection.getBoolConfig("echo", null));
                byte[] beforeDb = Files.readAllBytes(database);
                byte[] beforeWal = Files.exists(wal) ? Files.readAllBytes(wal) : null;

                for (String invalid : List.of("\"interFrameDelay\":1.5", "\"unknownSetting\":true")) {
                    wire.set(nonOpcWire(2, "\"host\":\"127.0.0.1\",\"port\":502," + invalid));
                    sync.syncAllConfig();
                    assertEquals(1L, sync.getSourceRevision());
                    assertArrayEquals(beforeDb, Files.readAllBytes(database));
                    assertTrue(Arrays.equals(beforeWal, Files.exists(wal) ? Files.readAllBytes(wal) : null));
                }
            }
            try (var reopened = SqliteConfigurationStore.openExisting(database, 1000)) {
                var connection = codec.toRuntime(reopened.findDevice("modbus-sample").orElseThrow().configuration())
                        .getConnectionConfig();
                assertEquals("LITTLE_ENDIAN", connection.getStringConfig("byteOrder", null));
                assertEquals(9, connection.getIntConfig("interFrameDelay", null));
            }
        } finally {
            upstream.stop(0);
        }
    }

    private String opcUaWire(int version, String connectionFields) {
        return """
                {"code":0,"data":{"serviceId":"opc-wire","sourceVersion":"wire-%d","snapshotVersion":%d,
                "devices":[{"deviceId":"opc-sample","deviceName":"示例","protocolType":"OPC_UA"}],
                "connections":[{"id":1,"deviceId":"opc-sample","connectionType":"OPC_UA",%s}],"points":[]}}
                """.formatted(version, version, connectionFields);
    }

    private String nonOpcWire(int version, String connectionFields) {
        return """
                {"code":0,"data":{"serviceId":"non-opc-wire","sourceVersion":"wire-%d","snapshotVersion":%d,
                "devices":[{"deviceId":"modbus-sample","deviceName":"示例","protocolType":"MODBUS_TCP"}],
                "connections":[{"id":1,"deviceId":"modbus-sample","connectionType":"MODBUS_TCP",%s}],"points":[]}}
                """.formatted(version, version, connectionFields);
    }

    @Test
    void managementKeepsTrustedRemoteUntilPublicationAndStartRechecksRevision() throws Exception {
        var committed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loaderResult = new AtomicReference<>(ConfigLoadResult.failed("模拟离线"));
        var properties = new CollectorProperties();
        var loader = offlineCapableLoader(properties, loaderResult);
        try (var store = database()) {
            var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
            var provider = persistenceProvider(bridge);
            var sync = new ConfigSyncService(loader, Runnable::run, properties, provider);
            sync.init();
            var manager = remoteManager(sync, properties, provider);
            save(manager, configuration("local", "p-local"));
            assertEquals(RemoteReadStatus.UNAVAILABLE, manager.getConfigurationDeviceList().remoteStatus());
            assertEquals(List.of("local"), configuredIds(manager));
            assertThrows(WangbinConfigurationPersistenceException.class, manager::getSqliteConfigurationExportSnapshots);

            var old = configuration("remote", "p-n");
            var sibling = configuration("sibling", "p-sibling");
            loaderResult.set(ConfigLoadResult.success(remoteSnapshot(old, sibling), "v1", 1));
            sync.syncAllConfig();
            assertEquals(1, sync.getSourceRevision());
            assertEquals(RemoteReadStatus.AVAILABLE, manager.getConfigurationDeviceList().remoteStatus());
            assertEquals(List.of("local", "remote", "sibling"), configuredIds(manager));

            // 只暂停把真实 SQLite 提交结果交回同步服务，不伪造 SQLite 的读写结果。
            var pausedStore = (SqliteConfigService) Proxy.newProxyInstance(SqliteConfigService.class.getClassLoader(),
                    new Class<?>[]{SqliteConfigService.class}, (proxy, method, args) -> {
                        Object result;
                        try {
                            result = method.invoke(store, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                        if ("transaction".equals(method.getName())) {
                            committed.countDown();
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                        }
                        return result;
                    });
            var pausedProvider = persistenceProvider(new WangbinSqliteLocalConfigurationPersistence(pausedStore));
            sync = new ConfigSyncService(loader, Runnable::run, properties, pausedProvider);
            sync.init();
            assertEquals("OFFLINE_CONFIG", sync.getSyncState());
            manager = remoteManager(sync, properties, pausedProvider);
            var target = manager;
            var oldStart = target.loadLocalStartConfiguration("remote");
            assertEquals(1, oldStart.sourceRevision());
            var next = configuration("remote", "p-n-plus-one");
            var device = next.getDeviceInfo();
            device.setDeviceName("新版本");
            var connection = next.copyConnectionConfig();
            connection.setPort(2502);
            loaderResult.set(ConfigLoadResult.success(remoteSnapshot(DeviceContext.of(device, connection, next.getDataPoints())), "v2", 2));

            var worker = Executors.newSingleThreadExecutor();
            try {
                ConfigSyncService applying = sync;
                var write = worker.submit(applying::syncAllConfig);
                assertTrue(committed.await(10, TimeUnit.SECONDS));
                long revision = store.currentRevision();
                events.clear();
                assertEquals(RemoteReadStatus.COMMIT_PENDING, target.getConfigurationDeviceList().remoteStatus());
                assertEquals(List.of("local", "remote", "sibling"), configuredIds(target));
                assertEquals("remote", target.getConfigurationDevice("remote").getDeviceName());
                assertEquals(1502, target.getConfigurationConnection("remote").getConnectionConfig().getPort());
                assertEquals("p-n", target.getConfigurationPoints("remote").getDataPoints().get(0).getPointId());
                assertEquals("p-n", target.getConfigurationDeviceSnapshot("remote").context().getDataPoints().get(0).getPointId());
                var export = target.getSqliteConfigurationExportSnapshots();
                assertEquals(List.of("local", "remote", "sibling"), export.stream().map(row -> row.context().getDeviceId()).sorted().toList());
                assertTrue(export.stream().anyMatch(row -> row.persistedRevision() == oldStart.persistedRevision()));
                assertThrows(WangbinConfigurationPersistenceException.class, () -> target.loadLocalStartConfiguration("remote"));
                assertThrows(WangbinConfigurationPersistenceException.class, () -> target.loadLocalStartConfiguration("sibling"));
                assertTrue(target.getAllDeviceIds().isEmpty());
                assertTrue(events.isEmpty());
                assertEquals(revision, store.currentRevision());
                var local = target.loadLocalStartConfiguration("local");
                assertTrue(target.installLocalStartConfiguration("local", 1L, local));
                assertEquals(List.of("local"), List.copyOf(target.getAllDeviceIds()));
                target.releaseLocalRuntimeConfiguration("local", 1L);
                assertTrue(store.findDevice("local").isPresent());
                release.countDown();
                write.get(10, TimeUnit.SECONDS);
                assertEquals(RemoteReadStatus.AVAILABLE, target.getConfigurationDeviceList().remoteStatus());
                assertEquals(List.of("local", "remote"), configuredIds(target));
                assertEquals("新版本", target.getConfigurationDevice("remote").getDeviceName());
                assertEquals(2502, target.getConfigurationConnection("remote").getConnectionConfig().getPort());
                assertEquals("p-n-plus-one", target.getConfigurationPoints("remote").getDataPoints().get(0).getPointId());
                assertFalse(target.installLocalStartConfiguration("remote", 2L, oldStart));
                var fresh = target.loadLocalStartConfiguration("remote");
                assertTrue(target.installLocalStartConfiguration("remote", 3L, fresh));
                assertEquals(List.of("remote"), List.copyOf(target.getAllDeviceIds()));
                target.releaseLocalRuntimeConfiguration("remote", 3L);
                assertFalse(target.installLocalStartConfiguration("remote", 3L, fresh));
                assertTrue(store.findDevice("remote").isPresent());
                assertEquals(revision, store.currentRevision());
            } finally {
                release.countDown();
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
        try (var reopened = SqliteConfigurationStore.openExisting(directory.resolve("private/collector.db"), 1000)) {
            var provider = persistenceProvider(new WangbinSqliteLocalConfigurationPersistence(reopened));
            loaderResult.set(ConfigLoadResult.failed("模拟离线"));
            var sync = new ConfigSyncService(loader, Runnable::run, properties, provider);
            sync.init();
            var manager = remoteManager(sync, properties, provider);
            assertEquals("OFFLINE_CONFIG", sync.getSyncState());
            assertEquals("新版本", manager.getConfigurationDevice("remote").getDeviceName());
            assertEquals(2, manager.getSqliteConfigurationExportSnapshots().size());
            assertTrue(manager.getAllDeviceIds().isEmpty());
            loaderResult.set(ConfigLoadResult.success(ConfigSnapshot.empty(), "v3", 3));
            sync.syncAllConfig();
            assertEquals(RemoteReadStatus.AVAILABLE, manager.getConfigurationDeviceList().remoteStatus());
            assertEquals(List.of("local"), configuredIds(manager));
            assertEquals(1, manager.getSqliteConfigurationExportSnapshots().size());
        }
    }

    @Test
    void existingOwnerInEitherRemoteScopeRejectsWholeCandidate() throws Exception {
        try (var store = database()) {
            var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
            var a = "remote:1:a";
            var b = "remote:1:b";
            bridge.persistRemoteSnapshot(remoteSnapshot(scopedDevice("a-device", a)), a, "a1", 1);
            bridge.persistRemoteSnapshot(remoteSnapshot(scopedDevice("b-device", b)), b, "b1", 1);
            long revision = store.currentRevision();
            assertThrows(ConfigurationConflictException.class, () -> bridge.persistRemoteSnapshot(
                    remoteSnapshot(scopedDevice("b-device", a)), a, "a2", 2));
            assertThrows(ConfigurationConflictException.class, () -> bridge.persistRemoteSnapshot(
                    remoteSnapshot(scopedDevice("a-device", b)), b, "b2", 2));
            assertEquals(revision, store.currentRevision());
            assertEquals(1, bridge.readRemoteCurrent(a).orElseThrow().sourceRevision());
            assertEquals(1, bridge.readRemoteCurrent(b).orElseThrow().sourceRevision());
            assertEquals(a, codec.toRuntime(store.findDevice("a-device").orElseThrow().configuration()).getDeviceInfo().getSourceScope());
            assertEquals(b, codec.toRuntime(store.findDevice("b-device").orElseThrow().configuration()).getDeviceInfo().getSourceScope());
        }
    }

    private DeviceContext scopedDevice(String id, String scope) {
        var base = configuration(id, "point-" + id);
        var device = base.getDeviceInfo();
        device.setConfigSource("remote");
        device.setTemporaryConfig(false);
        device.setSourceScope(scope);
        return DeviceContext.of(device, base.getConnectionConfig(), base.getDataPoints());
    }

    private ConfigSnapshot remoteSnapshot(DeviceContext... contexts) {
        Map<String, DeviceInfo> devices = new java.util.LinkedHashMap<>();
        Map<String, List<DataPoint>> points = new java.util.LinkedHashMap<>();
        Map<String, DeviceConnection> connections = new java.util.LinkedHashMap<>();
        for (var context : contexts) {
            String id = context.getDeviceId();
            devices.put(id, context.getDeviceInfo());
            points.put(id, context.getDataPoints());
            connections.put(id, context.getConnectionConfig());
        }
        return new ConfigSnapshot(devices, points, connections);
    }

    private RemoteConfigLoader offlineCapableLoader(CollectorProperties properties, AtomicReference<ConfigLoadResult> result) {
        return new RemoteConfigLoader(new RestTemplateBuilder(), properties) {
            @Override public ConfigLoadResult loadSnapshotResult() { return result.get(); }
        };
    }

    private org.springframework.beans.factory.ObjectProvider<WangbinLocalConfigurationPersistence> persistenceProvider(
            WangbinLocalConfigurationPersistence bridge) {
        return new StaticListableBeanFactory(Map.of("persistence", bridge)).getBeanProvider(WangbinLocalConfigurationPersistence.class);
    }

    private ConfigManager remoteManager(ConfigSyncService sync, CollectorProperties properties,
            org.springframework.beans.factory.ObjectProvider<WangbinLocalConfigurationPersistence> provider) {
        properties.getConfig().setLocalDeviceSnapshotFile(directory.resolve("never-write.json").toString());
        var manager = new ConfigManager(sync, events::add, new FieldUniquenessValidator(),
                new LocalDeviceConfigStore(new ObjectMapper(), properties), null, null, provider);
        manager.init();
        return manager;
    }

    private List<String> configuredIds(ConfigManager manager) {
        return manager.getConfigurationDevices().stream().map(DeviceInfo::getDeviceId).sorted().toList();
    }

    @Test
    void createCommitsAggregateAndRestartRestoresIt() throws Exception {
        try (var store = database()) {
            ConfigManager manager = manager(store);
            DeviceContext input = configuration("device-a", "point-a");
            var result = manager.saveLocalDeviceConfigWithResult(input.getDeviceInfo(), input.copyConnectionConfig(), input.copyDataPoints(), false);
            assertNotNull(result);
            assertEquals(1, store.listDevices().size());
            assertTrue(codec.equivalent(manager.getConfigurationDeviceSnapshot("device-a").context(),
                    codec.toRuntime(store.findDevice("device-a").orElseThrow().configuration())));
            assertNull(manager.getDeviceContext("device-a"));
            assertEquals(0L, result.configVersion());
            assertEquals(0L, manager.getDeviceConfigVersion("device-a"));
            assertNotEquals(store.findDevice("device-a").orElseThrow().revision(), result.configVersion());
            assertEquals(1, events.size());
            assertEquals(result.configVersion(), ((ConfigUpdateEvent) events.get(0)).getConfigVersion());
            events.clear();
            ConfigManager restarted = manager(store);
            // 阶段 05 新契约：重启不恢复运行缓存；配置事实仍通过 SQLite 定向查询可读。
            assertNull(restarted.getDeviceContext("device-a"));
            assertTrue(codec.equivalent(manager.getConfigurationDeviceSnapshot("device-a").context(),
                    restarted.getConfigurationDeviceSnapshot("device-a").context()));
            assertTrue(events.isEmpty());
        }
    }

    @Test
    void partialCrudBundleBatchAndCacheRefreshRemainDurable() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            events.clear();
            var device = manager.getDeviceConfigurationSnapshot("a").context().getDeviceInfo();
            device.setDeviceName("renamed");
            assertTrue(manager.updateDeviceConfig(device));
            assertState(store, manager, "a");
            var connection = manager.getDeviceConfigurationSnapshot("a").context().copyConnectionConfig();
            connection.setPort(2502);
            assertTrue(manager.updateConnectionConfig("a", connection));
            assertState(store, manager, "a");
            var points = new ArrayList<>(manager.getDeviceConfigurationSnapshot("a").context().copyDataPoints());
            points.get(0).setAddress("40002");
            var second = configuration("a", "p-a2").copyDataPoints().get(0);
            points.add(second);
            assertTrue(manager.updateDataPoints("a", points));
            assertState(store, manager, "a");
            java.util.Collections.reverse(points);
            long version = manager.getDeviceConfigVersion("a");
            assertTrue(manager.updateDataPoints("a", points));
            assertTrue(manager.getDeviceConfigVersion("a") > version);
            assertEquals(List.of("p-a2", "p-a"), store.findDevice("a").orElseThrow().configuration().points().stream().map(p -> p.pointId()).toList());
            assertTrue(((ConfigUpdateEvent) events.get(events.size() - 1)).getRetiredPointIds().isEmpty());
            var snapshot = manager.getDeviceConfigurationSnapshot("a");
            var candidate = snapshot.context();
            candidate.getDeviceInfo().setDeviceName("bundle");
            var result = manager.replaceDeviceContextAtomically("a", candidate.getDeviceInfo(), candidate.copyConnectionConfig(),
                    candidate.copyDataPoints(), snapshot.configVersion());
            assertEquals(result.configVersion(), manager.getDeviceConfigVersion("a"));
            assertState(store, manager, "a");
            assertTrue(manager.replaceDeviceContextsAtomically(List.of(configuration("c", "p-c"), configuration("d", "p-d"))));
            assertEquals(4, store.listDevices().size());
            assertTrue(manager.installLocalStartConfiguration("c", 1L, manager.loadLocalStartConfiguration("c")));
            assertState(store, manager, "c");
            assertTrue(manager.updateDataPoints("a", List.of()));
            assertTrue(store.findDevice("a").orElseThrow().configuration().points().isEmpty());
            assertTrue(manager.deleteLocalDeviceConfig("d"));
            assertTrue(store.findDevice("d").isEmpty());
            assertNull(manager.getDeviceContext("d"));
            assertTrue(manager.clearDeviceConfig("b"));
            assertTrue(manager.isLocalTemporaryDevice("b"));
            assertRefreshKeepsRuntimeEmpty(store, manager, "b");
            installForExplicitStart(manager, "b");
            assertState(store, manager, "b");
            manager.clearAllCache();
            assertEquals(3, store.listDevices().size());
            assertRefreshKeepsRuntimeEmpty(store, manager, "c");
            assertTrue(manager.getAllDeviceIds().isEmpty());
            installForExplicitStart(manager, "c");
            assertState(store, manager, "c");
            assertEquals(List.of("c"), manager.getAllDeviceIds().stream().toList());
            // clearAllCache 后新实例不再从 SQLite 全量安装运行缓存，配置列表仍保持完整。
            ConfigManager restarted = manager(store);
            assertEquals(3, restarted.getConfigurationDevices().size());
            assertTrue(restarted.getAllDeviceIds().isEmpty());
            assertFalse(Files.exists(directory.resolve("never-write.json")));
        }
    }

    void save(ConfigManager manager, DeviceContext input) {
        manager.saveLocalDeviceConfigWithResult(input.getDeviceInfo(), input.copyConnectionConfig(), input.copyDataPoints(), false);
        // 旧 CRUD 回归在后续断言中验证运行态；运行态必须由正式 START 显式建立，不能由 CRUD 隐式建立。
        installForExplicitStart(manager, input.getDeviceInfo().getDeviceId());
    }

    private void installForExplicitStart(ConfigManager manager, String id) {
        var candidate = manager.loadLocalStartConfiguration(id);
        assertNotNull(candidate);
        assertTrue(manager.installLocalStartConfiguration(id, nextExplicitStartGeneration++, candidate));
    }

    @Test
    void configurationReadsUseFreshSqliteWithoutReplacingRuntimeCache() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            assertTrue(manager.getConfigurationDevices().isEmpty());
            save(manager, configuration("a", "p-a"));
            assertEquals(1, manager.getConfigurationDevices().size());
            save(manager, configuration("b", "p-b"));
            var persisted = store.findDevice("a").orElseThrow();
            var changed = configuration("a", "p-a");
            changed.getDeviceInfo().setDeviceName("database-name");
            var connection = changed.copyConnectionConfig();
            connection.setPort(2503);
            var points = changed.copyDataPoints();
            points.get(0).setAddress("40003");
            store.transaction(w -> w.saveDevice(codec.fromRuntime(DeviceContext.of(changed.getDeviceInfo(), connection, points)), persisted.revision()));

            assertEquals("a", manager.getDevice("a").getDeviceName());
            assertEquals("database-name", manager.getConfigurationDevice("a").getDeviceName());
            assertEquals("database-name", manager.getConfigurationDevices().stream()
                    .filter(device -> device.getDeviceId().equals("a")).findFirst().orElseThrow().getDeviceName());
            assertEquals(2, manager.getConfigurationDevices().size());
            assertEquals(2503, manager.getConfigurationConnection("a").copyConnectionConfig().getPort());
            assertEquals("40003", manager.getConfigurationPoints("a").copyDataPoints().get(0).getAddress());
            long revision = store.currentRevision();
            try (var blocker = sqlConnection(); var sql = blocker.createStatement()) {
                sql.execute("BEGIN IMMEDIATE");
                assertEquals(2503, manager.getConfigurationConnection("a").copyConnectionConfig().getPort());
                assertEquals("40003", manager.getConfigurationPoints("a").copyDataPoints().get(0).getAddress());
                sql.execute("ROLLBACK");
            }
            assertEquals(revision, store.currentRevision());
            assertEquals("40003", manager.getConfigurationDeviceSnapshot("a").context().copyDataPoints().get(0).getAddress());
            assertEquals("40001", manager.getDataPoints("a").get(0).getAddress());
            assertNull(manager.getConfigurationDevice("unknown"));
            assertNull(manager.getConfigurationDeviceSnapshot("unknown").context());
            assertNull(manager.getConfigurationPoints("unknown"));
            assertNull(manager.getConfigurationConnection("unknown"));
            assertTrue(events.size() >= 2);
        }
    }

    @Test
    void listingAndSavingSingleDeviceNeverDeserializeOtherDevicesPoints() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            corruptJson("UPDATE dc_device_point SET point_json = '{broken' WHERE device_id = 'b'");
            corruptJson("UPDATE dc_device_connection SET connection_json = '{broken' WHERE device_id = 'b'");
            assertEquals(2, manager.getConfigurationDevices().size());
            save(manager, configuration("c", "p-c"));
            assertEquals(3, manager.getConfigurationDevices().size());
            assertEquals("c", store.findDevice("c").orElseThrow().configuration().deviceId());
            assertThrows(RuntimeException.class, store::listDevices);
            corruptJson("UPDATE dc_device SET device_json = '{broken' WHERE device_id = 'b'");
            assertThrows(RuntimeException.class, manager::getConfigurationDevices);
            assertThrows(RuntimeException.class, () -> manager.getConfigurationDevice("b"));
            assertThrows(RuntimeException.class, () -> manager.getConfigurationDeviceSnapshot("b"));
            assertThrows(RuntimeException.class, () -> manager.getConfigurationPoints("b"));
            executeSql("DROP TABLE dc_device");
            assertThrows(RuntimeException.class, manager::getConfigurationDevices);
        }
    }

    @Test
    void sqliteListKeepsRemoteDevicesAndLocalIdWinsCollision() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("local", "p-local"));
            Files.writeString(directory.resolve("remote.json"),
                    "[{\"deviceId\":\"remote\",\"deviceName\":\"remote-name\","
                            + "\"configSource\":\"remote\",\"protocolType\":\"MODBUS_TCP\"},"
                            + "{\"deviceId\":\"local\",\"deviceName\":\"wrong-owner\","
                            + "\"configSource\":\"remote\",\"protocolType\":\"MODBUS_TCP\"}]");
            var reload = ConfigManager.class.getDeclaredMethod("loadAllConfig");
            reload.setAccessible(true);
            reload.invoke(manager);
            assertEquals(List.of("local", "remote"), manager.getConfigurationDevices().stream()
                    .map(DeviceInfo::getDeviceId).sorted().toList());
            assertEquals("local", manager.getConfigurationDevice("local").getDeviceName());
            assertEquals("remote-name", manager.getConfigurationDevice("remote").getDeviceName());
            assertEquals("remote", manager.getConfigurationDeviceSnapshot("remote").context()
                    .getDeviceInfo().getDeviceId());
            assertEquals("remote", manager.getConfigurationDevice("remote").getConfigSource());
        }
    }

    void assertState(SqliteConfigurationStore store, ConfigManager manager, String id) {
        var stored = store.findDevice(id).orElseThrow();
        assertTrue(codec.equivalent(codec.toRuntime(stored.configuration()), manager.getDeviceConfigurationSnapshot(id).context()));
        assertTrue(manager.getDeviceConfigVersion(id) > 0);
        assertNotEquals(stored.revision(), manager.getDeviceConfigVersion(id));
    }

    private void assertRefreshKeepsRuntimeEmpty(SqliteConfigurationStore store, ConfigManager manager, String id) {
        var stored = store.findDevice(id).orElseThrow();
        long revisionBeforeRefresh = store.currentRevision();
        int eventsBeforeRefresh = events.size();
        assertNull(manager.getDeviceConfigurationSnapshot(id).context());
        assertTrue(manager.refreshDeviceConfig(id));
        assertNull(manager.getDeviceConfigurationSnapshot(id).context(), "刷新不得为设备重建运行上下文");
        var configuration = manager.getConfigurationDeviceSnapshot(id);
        assertEquals(stored.revision(), configuration.persistedRevision());
        assertTrue(codec.equivalent(codec.toRuntime(stored.configuration()), configuration.context()));
        assertEquals(stored, store.findDevice(id).orElseThrow());
        assertEquals(revisionBeforeRefresh, store.currentRevision());
        assertEquals(eventsBeforeRefresh, events.size());
    }

    @Test
    void noOpKeepsSqlJvmAndEventsAndStaleJvmCasStillConflicts() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var snapshot = manager.getDeviceConfigurationSnapshot("a");
            long sql = store.currentRevision();
            int count = events.size();
            var context = snapshot.context();
            assertTrue(manager.updateDeviceConfig(context.getDeviceInfo()));
            assertTrue(manager.updateConnectionConfig("a", context.copyConnectionConfig()));
            assertTrue(manager.updateDataPoints("a", context.copyDataPoints()));
            assertTrue(manager.replaceDeviceContextsAtomically(List.of(context)));
            manager.replaceDeviceContextAtomically("a", context.getDeviceInfo(), context.copyConnectionConfig(), context.copyDataPoints(), snapshot.configVersion());
            manager.saveLocalDeviceConfigWithResult(context.getDeviceInfo(), context.copyConnectionConfig(), context.copyDataPoints(), true);
            assertEquals(sql, store.currentRevision());
            assertEquals(snapshot.configVersion(), manager.getDeviceConfigVersion("a"));
            assertEquals(count, events.size());
            assertThrows(com.wangbin.collector.core.config.manager.ConfigVersionConflictException.class,
                    () -> manager.replaceDeviceContextAtomically("a", context.getDeviceInfo(), context.copyConnectionConfig(), context.copyDataPoints(), snapshot.configVersion() - 1));
            assertEquals(sql, store.currentRevision());
            assertState(store, manager, "a");
        }
    }

    @Test
    void rejectsGlobalPointCollisionIncludingClearedAndSameBatchAndMissingIdentity() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            assertTrue(manager.clearDeviceConfig("a"));
            long sql = store.currentRevision();
            int count = events.size();
            assertThrows(IllegalArgumentException.class, () -> save(manager, configuration("b", "p-a")));
            assertThrows(IllegalArgumentException.class, () -> manager.replaceDeviceContextsAtomically(
                    List.of(configuration("b", "p-x"), configuration("c", "p-x"))));
            var missing = configuration("b", "p-new");
            missing.getDataPoints().get(0).setPointId(null);
            assertThrows(IllegalArgumentException.class, () -> save(manager, missing));
            assertEquals(sql, store.currentRevision());
            assertEquals(count, events.size());
            assertEquals(1, store.listDevices().size());
            assertNull(manager.getDevice("b"));
            assertRefreshKeepsRuntimeEmpty(store, manager, "a");
            installForExplicitStart(manager, "a");
            assertState(store, manager, "a");
        }
    }

    @Test
    void fourProtocolNestedConfigurationRoundTripsAndJsonKeyOrderIsNoOp() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            for (String protocol : List.of("MODBUS_TCP", "OPC_UA", "IEC104", "MQTT")) {
                String id = "device-" + protocol;
                var candidate = configuration(id, "point-" + protocol);
                candidate.getDeviceInfo().setProtocolType(protocol);
                candidate.getDeviceInfo().setConnectionType(protocol);
                var connection = candidate.copyConnectionConfig();
                connection.setConnectionType(protocol);
                connection.setUrl(protocol.equals("OPC_UA") ? "opc.tcp://127.0.0.1:4840" : null);
                var nested = new java.util.LinkedHashMap<String, Object>();
                nested.put("values", java.util.Arrays.asList(new java.math.BigDecimal("12345678901234567890.123456789"), null, true));
                nested.put("flag", false);
                connection.setExtJson(Map.of("nested", nested));
                connection.setAuthParams(Map.of("privateExtension", new ObjectMapper().writeValueAsString(nested)));
                var point = candidate.copyDataPoints().get(0);
                point.setStatus(0);
                point.setAlarmRule("[{\"type\":\"threshold\",\"unknown\":{\"precise\":12345678901234567890.123456789,\"values\":[true,null]}}]");
                point.setAdditionalConfig(Map.of("historyEnabled", false, "nested", nested));
                var result = manager.saveLocalDeviceConfigWithResult(candidate.getDeviceInfo(), connection, List.of(point), false);
                assertTrue(manager.installLocalStartConfiguration(id, 1L, manager.loadLocalStartConfiguration(id)));
                assertState(store, manager, id);
                var snapshot = manager.getDeviceConfigurationSnapshot(id).context();
                var raw = DataPoint.class.getDeclaredField("alarmRule");
                raw.setAccessible(true);
                assertEquals(pointAlarm(point), raw.get(snapshot.getDataPoints().get(0)));
                long sql = store.currentRevision();
                var reordered = new java.util.LinkedHashMap<String, Object>();
                reordered.put("flag", false);
                reordered.put("values", nested.get("values"));
                var edited = snapshot.copyConnectionConfig();
                var ext = new java.util.LinkedHashMap<>(edited.getExtJson());
                ext.put("nested", reordered);
                edited.setExtJson(ext);
                long runtimeVersion = manager.getDeviceConfigVersion(id);
                assertTrue(manager.updateConnectionConfig(id, edited));
                assertEquals(sql, store.currentRevision());
                assertEquals(runtimeVersion, manager.getDeviceConfigVersion(id));
            }
            var restarted = manager(store);
            for (String id : restarted.getAllDeviceIds()) assertState(store, restarted, id);
            assertEquals(4, store.listDevices().size());
        }
    }

    String pointAlarm(DataPoint point) throws Exception {
        var field = DataPoint.class.getDeclaredField("alarmRule");
        field.setAccessible(true);
        return (String) field.get(point);
    }

    @Test
    void writeLockAndSqlTriggerFailuresPreserveAllPreCommitState() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var before = manager.getDeviceConfigurationSnapshot("a");
            long sql = store.currentRevision();
            var changed = manager.getDeviceConfigurationSnapshot("a").context().getDeviceInfo();
            changed.setDeviceName("not committed");
            int count = events.size();
            try (var blocker = sqlConnection(); var statement = blocker.createStatement()) {
                statement.execute("BEGIN IMMEDIATE");
                var error = assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                        () -> manager.updateDeviceConfig(changed));
                assertEquals(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.Outcome.WRITE_FAILED, error.getOutcome());
                assertFalse(error.isCommitted());
                assertNull(error.getCause());
                statement.execute("ROLLBACK");
            }
            assertUnchanged(store, manager, before, sql, count);
            executeSql("CREATE TRIGGER fail_write BEFORE UPDATE ON dc_device BEGIN SELECT RAISE(ABORT, 'private-test-failure'); END");
            assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.updateDeviceConfig(changed));
            assertUnchanged(store, manager, before, sql, count);
        }
    }

    @Test
    void secondBatchDeviceFailureRollsBackFirstAndKeepsOutsideDevice() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("outside", "p-outside"));
            long sql = store.currentRevision();
            long version = manager.getDeviceConfigVersion("outside");
            int count = events.size();
            executeSql("CREATE TRIGGER fail_second BEFORE INSERT ON dc_device WHEN NEW.device_id='b' BEGIN SELECT RAISE(ABORT, 'batch-failure'); END");
            var error = assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.replaceDeviceContextsAtomically(List.of(configuration("a", "p-a"), configuration("b", "p-b"))));
            assertFalse(error.isCommitted());
            assertEquals(List.of("a", "b"), error.getDeviceIds());
            assertEquals(sql, store.currentRevision());
            assertEquals(1, store.listDevices().size());
            assertNull(manager.getDevice("a"));
            assertNull(manager.getDevice("b"));
            assertEquals(0, manager.getDeviceConfigVersion("a"));
            assertEquals(version, manager.getDeviceConfigVersion("outside"));
            assertEquals(count, events.size());
            assertState(store, manager, "outside");
        }
    }

    @Test
    void externalCasWinnerIsReconciledWithoutRetryOrSqlVersionLeak() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var stale = manager.getDeviceConfigurationSnapshot("a");
            var winner = manager.getDeviceConfigurationSnapshot("a").context();
            winner.getDeviceInfo().setDeviceName("external-winner");
            var original = store.findDevice("a").orElseThrow();
            try (var other = SqliteConfigurationStore.openExisting(directory.resolve("private/collector.db"), 100)) {
                other.transaction(writer -> writer.saveDevice(codec.fromRuntime(winner), original.revision()));
            }
            long sql = store.currentRevision();
            stale.context().getDeviceInfo().setDeviceName("stale-loser");
            var error = assertThrows(ConfigVersionConflictException.class,
                    () -> manager.updateDeviceConfig(stale.context().getDeviceInfo()));
            assertTrue(error.isPersistedRevision());
            assertEquals(original.revision(), error.getExpectedVersion());
            assertEquals(sql, error.getCurrentVersion());
            assertEquals(sql, store.currentRevision());
            assertEquals("external-winner", manager.getDevice("a").getDeviceName());
            assertTrue(manager.getDeviceConfigVersion("a") > stale.configVersion());
            assertState(store, manager, "a");
            assertEquals(2, events.size());
            assertEquals(manager.getDeviceConfigVersion("a"), ((ConfigUpdateEvent) events.get(1)).getConfigVersion());
            var next = manager.getDeviceConfigurationSnapshot("a").context().getDeviceInfo();
            next.setDeviceName("explicit-next");
            assertTrue(manager.updateDeviceConfig(next));
            assertState(store, manager, "a");
        }
    }

    @Test
    void twoManagersWithSamePersistedRevisionAllowOnlyOneCommit() throws Exception {
        try (var firstStore = database();
             var secondStore = SqliteConfigurationStore.openExisting(directory.resolve("private/collector.db"), 1000)) {
            var first = manager(firstStore);
            save(first, configuration("a", "p-a"));
            var second = manager(secondStore);
            var firstSnapshot = first.getConfigurationDeviceSnapshot("a");
            var secondSnapshot = second.getConfigurationDeviceSnapshot("a");
            assertEquals(firstSnapshot.persistedRevision(), secondSnapshot.persistedRevision());

            var winner = firstSnapshot.context();
            winner.getDeviceInfo().setDeviceName("first-winner");
            var committed = first.replaceDeviceContextAtomically("a", winner.getDeviceInfo(),
                    winner.copyConnectionConfig(), winner.copyDataPoints(), firstSnapshot.configVersion(),
                    firstSnapshot.persistedRevision());
            assertEquals(firstSnapshot.persistedRevision() + 1, committed.persistedRevision());

            var loser = secondSnapshot.context();
            loser.getDeviceInfo().setDeviceName("second-loser");
            var conflict = assertThrows(ConfigVersionConflictException.class,
                    () -> second.replaceDeviceContextAtomically("a", loser.getDeviceInfo(),
                            loser.copyConnectionConfig(), loser.copyDataPoints(), secondSnapshot.configVersion(),
                            secondSnapshot.persistedRevision()));
            assertTrue(conflict.isPersistedRevision());
            assertEquals(firstSnapshot.persistedRevision(), conflict.getExpectedVersion());
            assertEquals(committed.persistedRevision(), conflict.getCurrentVersion());
            assertEquals("first-winner", second.getConfigurationDevice("a").getDeviceName());
            assertEquals(committed.persistedRevision(), second.getConfigurationDeviceSnapshot("a").persistedRevision());
            assertEquals(committed.persistedRevision(), secondStore.currentRevision());
        }
    }

    @Test
    void rawExternalSqliteUpdateInvalidatesStaleManagerEdit() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var old = manager.getConfigurationDeviceSnapshot("a");
            long newRevision;
            try (var external = sqlConnection()) {
                external.setAutoCommit(false);
                try (var audit = external.prepareStatement("INSERT INTO dc_config_revision(entity_type,entity_id,operation,created_at) VALUES ('DEVICE','a','UPDATE',?)")) {
                    audit.setString(1, "2026-10-29T00:00:00Z");
                    audit.executeUpdate();
                }
                try (var statement = external.createStatement(); var row = statement.executeQuery("SELECT last_insert_rowid()")) {
                    assertTrue(row.next());
                    newRevision = row.getLong(1);
                }
                try (var update = external.prepareStatement("UPDATE dc_device SET device_json=json_set(device_json,'$.deviceName',?),revision=? WHERE device_id='a'")) {
                    update.setString(1, "external-sql-winner");
                    update.setLong(2, newRevision);
                    assertEquals(1, update.executeUpdate());
                }
                external.commit();
            }
            var stale = old.context().getDeviceInfo();
            stale.setDeviceName("stale-client");
            var conflict = assertThrows(ConfigVersionConflictException.class,
                    () -> manager.updateDeviceConfig(stale, old.persistedRevision()));
            assertTrue(conflict.isPersistedRevision());
            assertEquals(old.persistedRevision(), conflict.getExpectedVersion());
            assertEquals(newRevision, conflict.getCurrentVersion());
            assertEquals(newRevision, store.currentRevision());
            assertEquals("external-sql-winner", manager.getConfigurationDevice("a").getDeviceName());
            assertEquals(newRevision, manager.getConfigurationDeviceSnapshot("a").persistedRevision());
        }
    }

    @Test
    void unchangedRequestWithStaleRevisionConflictsWithoutNewAudit() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var old = manager.getConfigurationDeviceSnapshot("a");
            var current = old.context();
            current.getDeviceInfo().setDeviceName("changed");
            var committed = manager.replaceDeviceContextAtomically("a", current.getDeviceInfo(),
                    current.copyConnectionConfig(), current.copyDataPoints(), old.configVersion(), old.persistedRevision());
            var unchanged = manager.getConfigurationDeviceSnapshot("a");
            int auditCount = store.listRevisions(0, 100).size();
            var conflict = assertThrows(ConfigVersionConflictException.class,
                    () -> manager.replaceDeviceContextAtomically("a", unchanged.context().getDeviceInfo(),
                            unchanged.context().copyConnectionConfig(), unchanged.context().copyDataPoints(),
                            unchanged.configVersion(), old.persistedRevision()));
            assertTrue(conflict.isPersistedRevision());
            assertEquals(committed.persistedRevision(), conflict.getCurrentVersion());
            assertEquals(auditCount, store.listRevisions(0, 100).size());
            assertEquals(unchanged.configVersion(), manager.getDeviceConfigVersion("a"));
            assertEquals(committed.persistedRevision(), manager.getConfigurationDeviceSnapshot("a").persistedRevision());
        }
    }

    @Test
    void batchRevisionConflictRollsBackEarlierDeviceAndPreservesOutsideWinner() throws Exception {
        try (var store = database();
             var external = SqliteConfigurationStore.openExisting(directory.resolve("private/collector.db"), 1000)) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            var oldA = manager.getConfigurationDeviceSnapshot("a");
            var oldB = manager.getConfigurationDeviceSnapshot("b");
            var winner = oldB.context();
            winner.getDeviceInfo().setDeviceName("external-b");
            long winningRevision = external.transaction(writer -> writer.saveDevice(codec.fromRuntime(winner), oldB.persistedRevision())).revision();
            var changedA = oldA.context();
            changedA.getDeviceInfo().setDeviceName("rolled-back-a");
            var changedB = oldB.context();
            changedB.getDeviceInfo().setDeviceName("stale-b");
            long auditBefore = store.currentRevision();
            var conflict = assertThrows(ConfigVersionConflictException.class,
                    () -> manager.replaceDeviceContextsAtomically(List.of(changedA, changedB),
                            Map.of("a", oldA.persistedRevision(), "b", oldB.persistedRevision())));
            assertTrue(conflict.isPersistedRevision());
            assertEquals("b", conflict.getDeviceId());
            assertEquals(winningRevision, conflict.getCurrentVersion());
            assertEquals(auditBefore, store.currentRevision());
            assertEquals("a", codec.toRuntime(store.findDevice("a").orElseThrow().configuration()).getDeviceInfo().getDeviceName());
            assertEquals("external-b", codec.toRuntime(store.findDevice("b").orElseThrow().configuration()).getDeviceInfo().getDeviceName());
            assertEquals("a", manager.getConfigurationDevice("a").getDeviceName());
            assertEquals("external-b", manager.getConfigurationDevice("b").getDeviceName());
        }
    }

    @Test
    void mixedBatchRetainsUnchangedDeviceVersionPointsAndRevision() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            var beforeA = manager.getConfigurationDeviceSnapshot("a");
            var beforeB = manager.getConfigurationDeviceSnapshot("b");
            var changedA = beforeA.context();
            changedA.getDeviceInfo().setDeviceName("changed-a");
            assertTrue(manager.replaceDeviceContextsAtomically(List.of(changedA, beforeB.context()),
                    Map.of("a", beforeA.persistedRevision(), "b", beforeB.persistedRevision())));
            var afterA = manager.getConfigurationDeviceSnapshot("a");
            var afterB = manager.getConfigurationDeviceSnapshot("b");
            assertTrue(afterA.persistedRevision() > beforeA.persistedRevision());
            assertEquals(beforeB.persistedRevision(), afterB.persistedRevision());
            assertEquals(beforeB.configVersion(), afterB.configVersion());
            assertEquals(1, afterB.context().copyDataPoints().size());

            var changedB = afterB.context();
            changedB.getDeviceInfo().setDeviceName("changed-b");
            assertTrue(manager.replaceDeviceContextsAtomically(List.of(afterA.context(), changedB),
                    Map.of("a", afterA.persistedRevision(), "b", afterB.persistedRevision())));
            var unchangedA = manager.getConfigurationDeviceSnapshot("a");
            var updatedB = manager.getConfigurationDeviceSnapshot("b");
            assertEquals(afterA.persistedRevision(), unchangedA.persistedRevision());
            assertEquals(afterA.configVersion(), unchangedA.configVersion());
            assertTrue(updatedB.persistedRevision() > afterB.persistedRevision());
            long audit = store.currentRevision();
            assertTrue(manager.replaceDeviceContextsAtomically(List.of(unchangedA.context(), updatedB.context()),
                    Map.of("a", unchangedA.persistedRevision(), "b", updatedB.persistedRevision())));
            assertEquals(audit, store.currentRevision());
            assertEquals(1, manager.getConfigurationDeviceSnapshot("a").context().copyDataPoints().size());
            var stale = assertThrows(ConfigVersionConflictException.class,
                    () -> manager.replaceDeviceContextsAtomically(List.of(unchangedA.context(), updatedB.context()),
                            Map.of("a", beforeA.persistedRevision(), "b", updatedB.persistedRevision())));
            assertEquals("a", stale.getDeviceId());
            assertEquals(audit, store.currentRevision());
        }
    }

    @Test
    void mixedBatchWithEvictedRuntimeVersionKeepsPersistentUnchangedDevice() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            var beforeA = manager.getConfigurationDeviceSnapshot("a");
            var beforeB = manager.getConfigurationDeviceSnapshot("b");
            manager.clearAllCache();
            assertEquals(0L, manager.getDeviceConfigVersion("b"));
            var changedA = beforeA.context();
            changedA.getDeviceInfo().setDeviceName("changed-a");
            assertTrue(manager.replaceDeviceContextsAtomically(List.of(changedA, beforeB.context()),
                    Map.of("a", beforeA.persistedRevision(), "b", beforeB.persistedRevision())));
            assertEquals(beforeB.persistedRevision(), store.findDevice("b").orElseThrow().revision());
            assertEquals(1, manager.getConfigurationDeviceSnapshot("b").context().copyDataPoints().size());
        }
    }

    @Test
    void mixedDeleteAndUnchangedAggregateRetainsOnlyUnchangedRevision() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            var beforeA = manager.getConfigurationDeviceSnapshot("a");
            var beforeB = manager.getConfigurationDeviceSnapshot("b");
            var requested = new java.util.LinkedHashMap<String, DeviceContext>();
            requested.put("a", null);
            requested.put("b", beforeB.context());
            // 公共删除入口只接收单设备；直接验证现有批量提交器的删除与未变更分支。
            var commit = ConfigManager.class.getDeclaredMethod("commitLocalAggregates",
                    java.util.function.Supplier.class, ConfigUpdateType.class, String.class, Map.class);
            commit.setAccessible(true);
            Map<?, ?> results = (Map<?, ?>) commit.invoke(manager,
                    (java.util.function.Supplier<Map<String, DeviceContext>>) () -> requested,
                    ConfigUpdateType.LOCAL_DELETE, "mixed-delete",
                    Map.of("a", beforeA.persistedRevision(), "b", beforeB.persistedRevision()));
            var deleted = (ConfigManager.DeviceConfigCommitResult) results.get("a");
            var unchanged = (ConfigManager.DeviceConfigCommitResult) results.get("b");
            assertEquals(0, deleted.pointCount());
            assertEquals(0L, deleted.persistedRevision());
            assertEquals(1, unchanged.pointCount());
            assertEquals(beforeB.configVersion(), unchanged.configVersion());
            assertEquals(beforeB.persistedRevision(), unchanged.persistedRevision());
            assertTrue(store.findDevice("a").isEmpty());
            assertEquals(beforeB.persistedRevision(), store.findDevice("b").orElseThrow().revision());
        }
    }

    @Test
    void partialCrudUsesFreshRevisionAndReopenedManagerKeepsLastRevision() throws Exception {
        long lastRevision;
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var initial = manager.getConfigurationDeviceSnapshot("a");
            var renamed = initial.context().getDeviceInfo();
            renamed.setDeviceName("renamed");
            assertTrue(manager.updateDeviceConfig(renamed, initial.persistedRevision()));
            var afterDevice = manager.getConfigurationDeviceSnapshot("a");
            assertEquals(initial.persistedRevision() + 1, afterDevice.persistedRevision());
            var connection = afterDevice.context().copyConnectionConfig();
            connection.setPort(2502);
            assertTrue(manager.updateConnectionConfig("a", connection, afterDevice.persistedRevision()));
            var afterConnection = manager.getConfigurationDeviceSnapshot("a");
            assertEquals(afterDevice.persistedRevision() + 1, afterConnection.persistedRevision());
            var points = afterConnection.context().copyDataPoints();
            points.get(0).setAddress("40002");
            assertTrue(manager.updateDataPoints("a", points, afterConnection.persistedRevision()));
            var afterPoints = manager.getConfigurationDeviceSnapshot("a");
            assertEquals(afterConnection.persistedRevision() + 1, afterPoints.persistedRevision());
            assertEquals("renamed", afterPoints.context().getDeviceInfo().getDeviceName());
            assertEquals(2502, afterPoints.context().copyConnectionConfig().getPort());
            assertEquals("40002", afterPoints.context().copyDataPoints().get(0).getAddress());
            var stale = assertThrows(ConfigVersionConflictException.class,
                    () -> manager.updateDataPoints("a", points, afterConnection.persistedRevision()));
            assertTrue(stale.isPersistedRevision());
            assertEquals(afterPoints.persistedRevision(), stale.getCurrentVersion());
            lastRevision = afterPoints.persistedRevision();
            assertEquals(lastRevision, store.currentRevision());
        }
        try (var reopened = SqliteConfigurationStore.openExisting(directory.resolve("private/collector.db"), 1000)) {
            var restarted = manager(reopened);
            var restored = restarted.getConfigurationDeviceSnapshot("a");
            assertEquals(lastRevision, restored.persistedRevision());
            assertEquals("renamed", restored.context().getDeviceInfo().getDeviceName());
            assertEquals(2502, restored.context().copyConnectionConfig().getPort());
            assertEquals("40002", restored.context().copyDataPoints().get(0).getAddress());
        }
    }

    @Test
    void eventFailureDoesNotUndoCommittedStateAndDeleteTombstoneCannotTargetRecreatedDevice() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            long originalVersion = manager.getDeviceConfigVersion("a");
            long originalRevision = store.currentRevision();
            var field = ConfigManager.class.getDeclaredField("eventPublisher");
            field.setAccessible(true);
            final Runnable[] release = new Runnable[1];
            final long[] deleted = new long[1];
            field.set(manager, (org.springframework.context.ApplicationEventPublisher) event -> {
                ConfigUpdateEvent update = (ConfigUpdateEvent) event;
                events.add(event);
                if (update.getConfigType().equals("local-delete")) {
                    deleted[0] = update.getConfigVersion();
                    release[0] = manager.retainDeletedConfigurationVersion("a", deleted[0]);
                    throw new IllegalStateException("listener-failure");
                }
            });
            var failure = assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.deleteLocalDeviceConfig("a"));
            assertTrue(failure.isCommitted());
            assertFalse(failure.isReconciled());
            assertEquals(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.Outcome.COMMITTED_APPLY_FAILED,
                    failure.getOutcome());
            assertEquals(List.of("a"), failure.getDeviceIds());
            assertTrue(store.findDevice("a").isEmpty());
            assertEquals(originalRevision + 1, store.currentRevision());
            var contextsField = ConfigManager.class.getDeclaredField("deviceContextCache");
            contextsField.setAccessible(true);
            assertFalse(((Map<?, ?>) contextsField.get(manager)).containsKey("a"));
            var unavailable = assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.getDeviceContext("a"));
            assertEquals(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.Outcome.CONFIGURATION_UNAVAILABLE,
                    unavailable.getOutcome());
            assertFalse(manager.runIfConfigurationCurrent("a", originalVersion, () -> fail("已删除设备的旧任务不得执行")));
            assertNotNull(release[0]);
            assertFalse(manager.runIfConfigurationCurrent("a", deleted[0], () -> fail("事件失败后封闭设备不得执行副作用")));
            field.set(manager, (org.springframework.context.ApplicationEventPublisher) events::add);
            assertFalse(manager.refreshDeviceConfig("a"));
            assertNull(manager.getDeviceContext("a"));
            assertEquals(originalRevision + 1, store.currentRevision());
            save(manager, configuration("a", "p-new"));
            assertFalse(manager.runIfConfigurationCurrent("a", deleted[0], () -> fail("旧异步START/删除回调不得执行")));
            assertNull(manager.retainDeletedConfigurationVersion("a", deleted[0]));
            release[0].run();
            assertState(store, manager, "a");
        }
    }

    @Test
    void cachePublicationFailureReconcilesCommittedAggregateAndReportsTruth() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var before = manager.getDeviceConfigurationSnapshot("a");
            var field = ConfigManager.class.getDeclaredField("deviceContextCache");
            field.setAccessible(true);
            var failing = new FailingContextMap(1);
            failing.putAll((Map<String, DeviceContext>) field.get(manager));
            field.set(manager, failing);
            var device = before.context().getDeviceInfo();
            device.setDeviceName("committed-after-cache-failure");
            var error = assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.updateDeviceConfig(device));
            assertTrue(error.isCommitted());
            assertTrue(error.isReconciled());
            assertEquals(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.Outcome.COMMITTED_RECONCILED, error.getOutcome());
            assertTrue(manager.getDeviceConfigVersion("a") > before.configVersion());
            assertEquals("committed-after-cache-failure", manager.getDevice("a").getDeviceName());
            assertState(store, manager, "a");
            assertEquals(2, events.size());
        }
    }

    @Test
    void repeatedCacheFailureFailsClosedOnlyTargetUntilExplicitRefresh() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            save(manager, configuration("c", "p-c"));
            var before = manager.getDeviceConfigurationSnapshot("a");
            var field = ConfigManager.class.getDeclaredField("deviceContextCache");
            field.setAccessible(true);
            var failing = new FailingContextMap(2);
            failing.putAll((Map<String, DeviceContext>) field.get(manager));
            field.set(manager, failing);
            var device = before.context().getDeviceInfo();
            device.setDeviceName("committed-unavailable");
            var error = assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.updateDeviceConfig(device));
            assertTrue(error.isCommitted());
            assertFalse(error.isReconciled());
            assertEquals(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.Outcome.COMMITTED_RECOVERY_REQUIRED, error.getOutcome());
            assertEquals("committed-unavailable", codec.toRuntime(store.findDevice("a").orElseThrow().configuration()).getDeviceInfo().getDeviceName());
            assertEquals(List.of("b", "c"), manager.getConfigurationDevices().stream()
                    .map(DeviceInfo::getDeviceId).sorted().toList());
            assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.getConfigurationDevice("a"));
            assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class,
                    () -> manager.getConfigurationDeviceSnapshot("a"));
            assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class, () -> manager.getDeviceConfigurationSnapshot("a"));
            assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class, () -> manager.getDevice("a"));
            assertThrows(com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.class, () -> manager.updateDeviceConfig(device));
            assertFalse(manager.runIfConfigurationCurrent("a", before.configVersion(), () -> fail("不一致配置不可用于START")));
            assertState(store, manager, "b");
            assertTrue(manager.refreshDeviceConfig("a"));
            assertState(store, manager, "a");
            assertTrue(manager.getDeviceConfigVersion("a") > before.configVersion());
        }
    }

    @Test
    void concurrentBundlesWithOneBaseVersionHaveExactlyOneWinner() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            long base = manager.getDeviceConfigVersion("a");
            long revision = store.currentRevision();
            events.clear();
            var ready = new java.util.concurrent.CountDownLatch(2);
            var start = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var tasks = new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (String name : List.of("first", "second")) {
                    tasks.add(pool.submit(() -> {
                        var candidate = manager.getDeviceConfigurationSnapshot("a").context();
                        candidate.getDeviceInfo().setDeviceName(name);
                        ready.countDown();
                        assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        try {
                            manager.replaceDeviceContextAtomically("a", candidate.getDeviceInfo(),
                                    candidate.copyConnectionConfig(), candidate.copyDataPoints(), base);
                            return true;
                        } catch (ConfigVersionConflictException conflict) {
                            assertEquals(base, conflict.getExpectedVersion());
                            return false;
                        }
                    }));
                }
                assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
                start.countDown();
                int winners = 0;
                for (var task : tasks) if (task.get(10, java.util.concurrent.TimeUnit.SECONDS)) winners++;
                assertEquals(1, winners);
                assertEquals(revision + 1, store.currentRevision());
                assertEquals(1, events.size());
                assertEquals(manager.getDeviceConfigVersion("a"), ((ConfigUpdateEvent) events.get(0)).getConfigVersion());
                assertState(store, manager, "a");
            } finally {
                start.countDown();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void concurrentDifferentDevicesKeepIndependentAggregatesAndVersions() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            save(manager, configuration("b", "p-b"));
            long revision = store.currentRevision();
            events.clear();
            var start = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var tasks = new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (String id : List.of("a", "b")) {
                    tasks.add(pool.submit(() -> {
                        var snapshot = manager.getDeviceConfigurationSnapshot(id);
                        snapshot.context().getDeviceInfo().setDeviceName(id + "-changed");
                        assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        manager.replaceDeviceContextAtomically(id, snapshot.context().getDeviceInfo(),
                                snapshot.context().copyConnectionConfig(), snapshot.context().copyDataPoints(), snapshot.configVersion());
                        return true;
                    }));
                }
                start.countDown();
                for (var task : tasks) assertTrue(task.get(10, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(revision + 2, store.currentRevision());
                assertEquals(2, events.size());
                for (String id : List.of("a", "b")) {
                    assertEquals(id + "-changed", manager.getDevice(id).getDeviceName());
                    assertEquals("p-" + id, manager.getDataPoints(id).get(0).getPointId());
                    assertState(store, manager, id);
                }
            } finally {
                start.countDown();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void deleteRacingUpdateCannotResurrectTheAggregate() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            var candidate = manager.getDeviceConfigurationSnapshot("a").context().getDeviceInfo();
            candidate.setDeviceName("racing-update");
            long revision = store.currentRevision();
            events.clear();
            var start = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var update = pool.submit(() -> {
                    assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    try {
                        return manager.updateDeviceConfig(candidate);
                    } catch (IllegalArgumentException missingAfterDelete) {
                        return false;
                    }
                });
                var delete = pool.submit(() -> {
                    assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    return manager.deleteLocalDeviceConfig("a");
                });
                start.countDown();
                boolean updated = update.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(delete.get(10, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(revision + (updated ? 2 : 1), store.currentRevision());
                assertEquals(updated ? 2 : 1, events.size());
                assertTrue(store.findDevice("a").isEmpty());
                assertNull(manager.getDeviceContext("a"));
                assertEquals(0, manager.getDeviceConfigVersion("a"));
                assertNull(manager(store).getDeviceContext("a"));
            } finally {
                start.countDown();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void pendingAsynchronousStartIsRejectedAfterCommittedDelete() throws Exception {
        try (var store = database()) {
            var manager = manager(store);
            save(manager, configuration("a", "p-a"));
            long capturedVersion = manager.getDeviceConfigVersion("a");
            long revision = store.currentRevision();
            events.clear();
            var captured = new java.util.concurrent.CountDownLatch(1);
            var continueStart = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var pending = pool.submit(() -> {
                    captured.countDown();
                    assertTrue(continueStart.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    return manager.runIfConfigurationCurrent("a", capturedVersion,
                            () -> fail("已删除配置的旧异步START不得执行"));
                });
                assertTrue(captured.await(5, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(manager.deleteLocalDeviceConfig("a"));
                continueStart.countDown();
                assertFalse(pending.get(10, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(revision + 1, store.currentRevision());
                assertTrue(store.findDevice("a").isEmpty());
                assertNull(manager.getDeviceContext("a"));
                assertEquals(1, events.size());
                assertEquals("local-delete", ((ConfigUpdateEvent) events.get(0)).getConfigType());
            } finally {
                continueStart.countDown();
                pool.shutdownNow();
            }
        }
    }

    static class FailingContextMap extends java.util.concurrent.ConcurrentHashMap<String, DeviceContext> {
        int remaining;
        FailingContextMap(int remaining) { this.remaining = remaining; }
        @Override public DeviceContext put(String key, DeviceContext value) {
            if (key.equals("a") && remaining-- > 0) throw new IllegalStateException("cache-install-failure");
            return super.put(key, value);
        }
    }

    java.sql.Connection sqlConnection() throws Exception {
        return java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("private/collector.db"));
    }

    void executeSql(String sql) throws Exception {
        try (var connection = sqlConnection(); var statement = connection.createStatement()) { statement.execute(sql); }
    }

    void corruptJson(String sql) throws Exception {
        try (var connection = sqlConnection(); var statement = connection.createStatement()) {
            statement.execute("PRAGMA ignore_check_constraints=ON");
            statement.execute(sql);
        }
    }

    void assertUnchanged(SqliteConfigurationStore store, ConfigManager manager,
                         ConfigManager.DeviceConfigurationSnapshot before, long sql, int eventCount) {
        assertEquals(sql, store.currentRevision());
        assertEquals(before.configVersion(), manager.getDeviceConfigVersion("a"));
        assertTrue(codec.equivalent(before.context(), manager.getDeviceConfigurationSnapshot("a").context()));
        assertEquals(eventCount, events.size());
        assertState(store, manager, "a");
    }

    SqliteConfigurationStore database() throws Exception {
        return SqliteConfigurationStore.createNew(directory.resolve("private/collector.db"), 100);
    }

    ConfigManager manager(SqliteConfigurationStore store) throws Exception {
        Path remote = directory.resolve("remote.json");
        Files.writeString(remote, "[]");
        var properties = new CollectorProperties();
        properties.getConfig().getFile().setDevices(remote.toString());
        properties.getConfig().setLocalDeviceSnapshotFile(directory.resolve("never-write.json").toString());
        var sync = new ConfigSyncService(new FileConfigLoader(properties), Runnable::run, properties);
        var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
        var beans = new StaticListableBeanFactory(Map.of("persistence", bridge));
        var manager = new ConfigManager(sync, events::add, new FieldUniquenessValidator(),
                new LocalDeviceConfigStore(new ObjectMapper(), properties), null, null,
                beans.getBeanProvider(WangbinLocalConfigurationPersistence.class));
        manager.init();
        return manager;
    }

    DeviceContext configuration(String deviceId, String pointId) {
        DeviceInfo device = new DeviceInfo();
        device.setDeviceId(deviceId);
        device.setDeviceName(deviceId);
        device.setProtocolType("MODBUS_TCP");
        device.setConnectionType("MODBUS_TCP");
        device.setConfigSource("local");
        device.setTemporaryConfig(true);
        DeviceConnection connection = new DeviceConnection();
        connection.setDeviceId(deviceId);
        connection.setConnectionType("MODBUS_TCP");
        connection.setHost("127.0.0.1");
        connection.setPort(1502);
        DataPoint point = new DataPoint();
        point.setDeviceId(deviceId);
        point.setPointId(pointId);
        point.setPointCode(pointId);
        point.setAddress("40001");
        point.setDataType("FLOAT");
        point.setStatus(1);
        return DeviceContext.of(device, connection, List.of(point));
    }
}
