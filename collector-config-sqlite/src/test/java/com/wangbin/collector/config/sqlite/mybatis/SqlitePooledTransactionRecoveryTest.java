package com.wangbin.collector.config.sqlite.mybatis;

import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.config.sqlite.database.SqliteDatabase;
import com.wangbin.collector.config.sqlite.runtime.WangbinSqliteLocalConfigurationPersistence;
import com.wangbin.collector.config.sqlite.service.impl.SqliteConfigServiceImpl;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.loader.RemoteConfigLoader;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import com.wangbin.collector.core.config.model.ConfigLoadResult;
import com.wangbin.collector.core.config.model.ConfigSnapshot;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.config.persistence.ConfigurationCommitUncertainException;
import com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 SQLite 和 Hikari 连接，仅在提交/只读结束语句边界注入确定性故障。 */
class SqlitePooledTransactionRecoveryTest {
    @TempDir Path directory;

    @Test
    void successfulCommitReusesPhysicalConnectionAndClosesPool() throws Exception {
        for (int cycle = 0; cycle < 5; cycle++) {
            Path path = directory.resolve("success-" + cycle + "/collector.db");
            SqliteDatabase database = SqliteDatabase.createNew(path, 500);
            FaultingConnections connections = new FaultingConnections(database);
            try (var runtime = SqlitePersistenceRuntime.open(database, 1, 1, 500, connections.dataSource())) {
                var service = new SqliteConfigServiceImpl(runtime);
                assertEquals(1, service.transaction(w -> w.saveGatewaySetting("first", "{}", 0)).revision());
                Connection first = connections.lastPhysical();
                assertEquals(1, service.currentRevision());
                assertEquals(2, service.transaction(w -> w.saveGatewaySetting("second", "{}", 0)).revision());
                assertSame(first, connections.lastPhysical());
                assertFalse(first.isClosed());
                var pool = runtime.dataSource().getHikariPoolMXBean();
                assertEquals(0, pool.getActiveConnections());
                assertEquals(1, pool.getIdleConnections());
                assertEquals(1, pool.getTotalConnections());
                assertEquals(0, pool.getThreadsAwaitingConnection());
            }
            assertClosed(connections, path);
        }
    }

    @Test
    void unknownCommitEvictsPhysicalConnectionAndSubsequentCrudBeginsAgain() throws Exception {
        Path path = directory.resolve("unknown/collector.db");
        SqliteDatabase database = SqliteDatabase.createNew(path, 500);
        FaultingConnections connections = new FaultingConnections(database);
        try (var runtime = SqlitePersistenceRuntime.open(database, 1, 0, 500, connections.dataSource())) {
            var service = new SqliteConfigServiceImpl(runtime);
            service.transaction(w -> w.saveGatewaySetting("before", "{}", 0));
            connections.commitFault.set(CommitFault.BEFORE);
            assertThrows(ConfigurationCommitUncertainException.class,
                    () -> service.transaction(w -> w.saveGatewaySetting("uncertain", "{}", 0)));
            Connection untrusted = connections.faultedPhysical.get();
            assertNotNull(untrusted);
            assertEquals(0, runtime.dataSource().getHikariPoolMXBean().getActiveConnections());
            assertEquals(0, runtime.dataSource().getHikariPoolMXBean().getIdleConnections());
            assertTrue(service.findGatewaySetting("uncertain").isEmpty(), "故障在执行 COMMIT 前注入，不得自动重试");
            assertEquals(1, service.currentRevision());
            assertEquals(2, service.transaction(w -> w.saveGatewaySetting("after", "{}", 0)).revision());
            assertEquals("{}", service.findGatewaySetting("after").orElseThrow().configJson());
            assertNotSame(untrusted, connections.lastPhysical());
        }
        assertClosed(connections, path);
    }

    @Test
    void failedReadEndIsNotReportedAsWriteCommitUnknownAndNextWriteWorks() throws Exception {
        Path path = directory.resolve("read/collector.db");
        SqliteDatabase database = SqliteDatabase.createNew(path, 500);
        FaultingConnections connections = new FaultingConnections(database);
        try (var runtime = SqlitePersistenceRuntime.open(database, 1, 0, 500, connections.dataSource())) {
            var service = new SqliteConfigServiceImpl(runtime);
            connections.failNextEnd.set(true);
            RuntimeException failure = assertThrows(RuntimeException.class, service::currentRevision);
            assertFalse(failure instanceof ConfigurationCommitUncertainException);
            Connection untrusted = connections.faultedPhysical.get();
            assertNotNull(untrusted);
            assertEquals(0, runtime.dataSource().getHikariPoolMXBean().getIdleConnections());
            assertEquals(1, service.transaction(w -> w.saveGatewaySetting("after-read", "{}", 0)).revision());
            assertNotSame(untrusted, connections.lastPhysical());
            assertEquals(1, service.currentRevision());
        }
        assertClosed(connections, path);
    }

    private static void assertClosed(FaultingConnections connections, Path path) throws Exception {
        assertTrue(connections.physical.stream().allMatch(connection -> {
            try { return connection.isClosed(); }
            catch (SQLException exception) { return false; }
        }), "关闭后物理连接不得残留");
        assertFalse(Files.exists(Path.of(path + "-wal")));
        assertFalse(Files.exists(Path.of(path + "-shm")));
        assertTrue(Thread.getAllStackTraces().keySet().stream()
                .noneMatch(thread -> thread.isAlive() && thread.getName().startsWith("wangbin-sqlite")));
    }

    @Test
    void remoteCommitAcknowledgementIsReconciledWithoutReplayingSqlOrFetchingAnotherCandidate() throws Exception {
        for (CommitFault fault : CommitFault.values()) {
            Path path = directory.resolve(fault.name()).resolve("collector.db");
            var database = SqliteDatabase.createNew(path, 500);
            var connections = new FaultingConnections(database);
            try (var runtime = SqlitePersistenceRuntime.open(database, 1, 0, 500, connections.dataSource())) {
                var store = new SqliteConfigServiceImpl(runtime);
                var bridge = new WangbinSqliteLocalConfigurationPersistence(store);
                var beans = new StaticListableBeanFactory(Map.of("persistence", bridge));
                var properties = new CollectorProperties();
                var offered = new AtomicInteger(1);
                var fetches = new AtomicInteger();
                var loader = new RemoteConfigLoader(new RestTemplateBuilder(), properties) {
                    @Override public ConfigLoadResult loadSnapshotResult() {
                        fetches.incrementAndGet();
                        int revision = offered.get();
                        var device = new DeviceInfo();
                        device.setDeviceId("remote-device");
                        device.setDeviceName("sample-" + revision);
                        device.setProtocolType("MODBUS_TCP");
                        var connection = new DeviceConnection();
                        connection.setDeviceId(device.getDeviceId());
                        connection.setConnectionType("MODBUS_TCP");
                        connection.setHost("127.0.0.1");
                        connection.setPort(1502);
                        var snapshot = new ConfigSnapshot(Map.of(device.getDeviceId(), device), Map.of(),
                                Map.of(device.getDeviceId(), connection));
                        return ConfigLoadResult.success(snapshot, "v" + revision, revision);
                    }
                };
                var sync = new ConfigSyncService(loader, Runnable::run, properties,
                        beans.getBeanProvider(WangbinLocalConfigurationPersistence.class));
                var events = new ArrayList<ConfigUpdateEvent>();
                sync.registerConfigListener(events::add);
                sync.syncAllConfig();
                assertEquals(1L, sync.getSourceRevision());
                long base = store.currentRevision();
                int commits = connections.commitAttempts.get();
                events.clear();
                offered.set(2);
                connections.commitFault.set(fault);
                sync.syncAllConfig();
                long durable = bridge.readRemoteCurrent(sync.getSourceScope()).orElseThrow().sourceRevision();

                if (fault == CommitFault.BEFORE) {
                    assertEquals(1L, durable);
                    assertEquals(base, store.currentRevision());
                    assertEquals("NOT_APPLIED", sync.getApplicationStatus().commitStatus());
                    assertTrue(events.isEmpty());
                } else {
                    assertEquals(2L, durable);
                    long committed = store.currentRevision();
                    assertTrue(committed > base);
                    if (fault == CommitFault.AFTER_WITH_UNREADABLE_RECEIPT) {
                        assertEquals("PENDING_CONFIRMATION", sync.getApplicationStatus().commitStatus());
                        assertEquals(1L, sync.getSourceRevision());
                        assertTrue(events.isEmpty());
                        offered.set(3);
                        sync.syncAllConfig();
                        assertEquals(committed, store.currentRevision());
                    }
                    assertEquals("COMMITTED", sync.getApplicationStatus().commitStatus());
                    assertEquals(2L, sync.getSourceRevision());
                    assertEquals(1, events.size());
                    assertEquals(2L, events.get(0).getSourceRevision());
                }
                assertEquals(2, fetches.get());
                assertEquals(commits + 1, connections.commitAttempts.get());
            }
            assertClosed(connections, path);
        }
    }

    private enum CommitFault { BEFORE, AFTER, AFTER_WITH_UNREADABLE_RECEIPT }

    private static final class FaultingConnections {
        private final SqliteConnectionDataSource delegate;
        private final List<Connection> physical = new CopyOnWriteArrayList<>();
        private final AtomicBoolean failNextEnd = new AtomicBoolean();
        private final AtomicInteger commitAttempts = new AtomicInteger();
        private final AtomicReference<CommitFault> commitFault = new AtomicReference<>();
        private final AtomicReference<Connection> faultedPhysical = new AtomicReference<>();

        private FaultingConnections(SqliteDatabase database) {
            delegate = new SqliteConnectionDataSource(database);
        }

        private Connection lastPhysical() { return physical.get(physical.size() - 1); }

        private DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                        if (!method.getName().equals("getConnection")) return invoke(delegate, method, args);
                        Connection actual = (Connection) invoke(delegate, method, args);
                        physical.add(actual);
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                new Class<?>[]{Connection.class}, (p, m, a) -> {
                                    Object result = invoke(actual, m, a);
                                    if (!m.getName().equals("createStatement")) return result;
                                    Statement statement = (Statement) result;
                                    return Proxy.newProxyInstance(Statement.class.getClassLoader(),
                                            new Class<?>[]{Statement.class}, (s, operation, values) -> {
                                                if (operation.getName().equals("execute") && values != null
                                                        && values.length > 0 && values[0] instanceof String sql) {
                                                    if (sql.equals("COMMIT")) {
                                                        commitAttempts.incrementAndGet();
                                                        CommitFault fault = commitFault.getAndSet(null);
                                                        if (fault != null) {
                                                            if (fault != CommitFault.BEFORE) invoke(statement, operation, values);
                                                            if (fault == CommitFault.AFTER_WITH_UNREADABLE_RECEIPT) failNextEnd.set(true);
                                                            faultedPhysical.set(actual);
                                                            throw new SQLException("受控提交回执异常");
                                                        }
                                                    } else if (sql.equals("END") && failNextEnd.compareAndSet(true, false)) {
                                                        faultedPhysical.set(actual);
                                                        throw new SQLException("受控只读结束异常");
                                                    }
                                                }
                                                return invoke(statement, operation, values);
                                            });
                                });
                    });
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try { return method.invoke(target, args); }
            catch (InvocationTargetException exception) { throw exception.getCause(); }
        }
    }
}
