package com.wangbin.collector.core.report.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.inbound.MqttAckReply;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportConfig;
import com.wangbin.collector.core.report.model.ReportResult;
import com.wangbin.collector.core.report.service.ReportManager;
import com.wangbin.collector.core.report.service.support.ReportConfigProvider;
import com.wangbin.collector.core.report.shadow.DeviceShadow;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import com.wangbin.collector.core.cloud.config.CloudAckOptions;
import com.wangbin.collector.core.cloud.protocol.CloudProtocolAdapter;
import com.wangbin.collector.core.cloud.service.CloudReportTargetContext;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 显式启用的隔离 Redis 回归，仅允许具有本次运行归属标记的环回实例。 */
class A01RedisIntegrationTest {
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private final ObjectMapper mapper = new ObjectMapper();
    private ReportProperties properties;
    private RedisCloudOutboxRepository repository;
    private ShadowManager shadow;
    private String prefix;

    @BeforeEach
    void setup() {
        String port = System.getProperty("a01.redis.port");
        String owner = System.getProperty("a01.redis.owner");
        Assumptions.assumeTrue(port != null && owner != null, "需要显式提供隔离 Redis 端口及归属标记");
        assertTrue(Integer.parseInt(port) > 1024 && Integer.parseInt(port) != 6379);
        connection = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", Integer.parseInt(port)));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        redis.afterPropertiesSet();
        assertEquals(owner, redis.opsForValue().get("a01:test-owner"), "不得接入非测试实例");
        prefix = "a01:" + UUID.randomUUID() + ":";
        properties = new ReportProperties();
        properties.getShadow().setKeyPrefix(prefix + "shadow:");
        properties.getShadow().setHistoryEnabled(false);
        properties.getOutbox().setKeyPrefix(prefix + "outbox:");
        properties.getOutbox().setLeaseMs(1000);
        repository = new RedisCloudOutboxRepository(redis, mapper, properties);
        shadow = manager();
    }

    @AfterEach
    void close() {
        if (connection != null) connection.destroy();
    }

    @Test
    void crossInstanceReadsObserveLatestAndRemoval() {
        sample(shadow, "d", "x", 1);
        ShadowManager other = manager();
        assertEquals(1, other.getShadow("d").snapshot().get("x").getValue());
        sample(shadow, "d", "x", 2);
        assertEquals(2, other.getShadow("d").snapshot().get("x").getValue());
        shadow.removeShadow("d");
        assertNull(other.getShadow("d"));
    }

    @Test
    void newerWindowSurvivesOutOfOrderCompletion() {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage old = stage("old", "d", 100);
        sample(shadow, "d", "x", 2);
        CloudOutboxMessage newer = stage("new", "d", 200);
        CloudOutboxCoordinator coordinator = coordinator(repository, shadow);
        publish(coordinator, newer);
        assertTrue(shadow.getDirtyDevices().contains("d"));
        publish(coordinator, old);
        assertEquals(200L, manager().getShadow("d").getLastWindowEnd());
        assertFalse(shadow.getDirtyDevices().contains("d"));
        assertEquals(0, repository.countPending());
    }

    @Test
    void simultaneousCommittersCannotBothSkipFinalWindow() throws Exception {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage first = stage("first", "d", 100);
        sample(shadow, "d", "x", 2);
        CloudOutboxMessage second = stage("second", "d", 200);
        CyclicBarrier barrier = new CyclicBarrier(2);
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        RedisCloudOutboxRepository racing = new RedisCloudOutboxRepository(redis, mapper, properties) {
            @Override
            public boolean hasOtherPendingForDevice(String device, String id) {
                boolean others = super.hasOtherPendingForDevice(device, id);
                if (reads.incrementAndGet() <= 2) {
                    try { barrier.await(10, TimeUnit.SECONDS); }
                    catch (Exception e) { throw new IllegalStateException(e); }
                }
                return others;
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(() -> publish(coordinator(racing, manager()), first));
            Future<?> b = pool.submit(() -> publish(coordinator(racing, manager()), second));
            a.get(20, TimeUnit.SECONDS);
            b.get(20, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        recoverDue();
        assertEquals(0, repository.countPending());
        assertFalse(shadow.getDirtyDevices().contains("d"));
        assertEquals(200L, manager().getShadow("d").getLastWindowEnd());
        assertFalse(repository.hasPendingForDevice("d"));
    }

    @Test
    void acceptedCommitSurvivesShadowFailureAndRestartsWithoutPublishing() throws Exception {
        sample(shadow, "d", "x", 42);
        CloudOutboxMessage message = stage("ack", "d", 100);
        CloudOutboxCoordinator coordinator = coordinator(repository, shadow);
        long token = coordinator.beginPublishing(message.getMessageId(), System.currentTimeMillis() + 1000);
        ReportResult result = ReportResult.success("x", "gw");
        result.addMetadata(CloudOutboxMetadataKeys.ACK_PENDING, true);
        result.addMetadata(CloudOutboxMetadataKeys.ACK_COMMIT_ON, "ACK_SUCCESS");
        coordinator.handlePublishResult(message.getMessageId(), token, result, null);
        assertEquals(CloudOutboxStatus.WAITING_ACK, repository.find(message.getMessageId()).orElseThrow().getStatus());
        String dirtyKey = prefix + "shadow:dirty";
        redis.delete(dirtyKey);
        redis.opsForValue().set(dirtyKey, "测试类型故障");
        assertThrows(RuntimeException.class, () -> coordinator.onAck(new MqttAckReply(message.getMessageId(), 0, "ok")));
        CloudOutboxMessage accepted = repository.find(message.getMessageId()).orElseThrow();
        assertEquals(CloudOutboxStatus.COMMITTING, accepted.getStatus());
        assertEquals(CloudReportResultStatus.ACK_CONFIRMED, accepted.getCommitResult());
        assertTrue(manager().getShadow("d").snapshotLastReportedValues().isEmpty());
        redis.delete(dirtyKey);
        redis.opsForSet().add(dirtyKey, "d");
        ReportManager transport = mock(ReportManager.class);
        CloudOutboxService restarted = new CloudOutboxService(new RedisCloudOutboxRepository(redis, mapper, properties),
                coordinator(repository, manager()), transport, mock(ReportConfigProvider.class), properties);
        Thread.sleep(1100);
        restarted.dispatchDueMessages();
        verifyNoInteractions(transport);
        assertTrue(repository.find(message.getMessageId()).isEmpty());
        assertEquals(42, manager().getShadow("d").getLastReportedValue("x"));
        assertFalse(shadow.getDirtyDevices().contains("d"));
        assertEquals(0, redis.opsForZSet().zCard(prefix + "outbox:created"));
        assertFalse(repository.hasPendingForDevice("d"));
    }

    @Test
    void configuredAckCommitCannotFallBackToPublishWhenRegistrationMissing() {
        properties.getCloud().getAck().setCommitOn("ack-success");
        sample(shadow, "d", "x", 42);
        CloudOutboxMessage message = stage("ack-configured", "d", 100);
        makeDue(message);
        ReportManager transport = mock(ReportManager.class);
        ReportConfigProvider provider = mock(ReportConfigProvider.class);
        when(provider.getConfig("gw")).thenReturn(config());
        when(transport.reportAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(ReportResult.success("x", "gw")));
        CloudOutboxCoordinator coordinator = coordinator(repository, manager());
        CloudOutboxService service = new CloudOutboxService(repository, coordinator, transport, provider, properties);
        service.dispatchDueMessages();
        assertEquals(CloudOutboxStatus.WAITING_ACK, repository.find(message.getMessageId()).orElseThrow().getStatus());
        assertTrue(shadow.getDirtyDevices().contains("d"));
        coordinator.onAck(new MqttAckReply(message.getMessageId(), 0, "ok"));
        assertTrue(repository.find(message.getMessageId()).isEmpty());
        assertFalse(shadow.getDirtyDevices().contains("d"));
    }

    @Test
    void publishCommitIgnoresEarlyBusinessRejection() {
        sample(shadow, "d", "x", 42);
        CloudOutboxMessage message = stage("publish-configured", "d", 100);
        makeDue(message);
        ReportManager transport = mock(ReportManager.class);
        ReportConfigProvider provider = mock(ReportConfigProvider.class);
        when(provider.getConfig("gw")).thenReturn(config());
        CloudOutboxCoordinator coordinator = coordinator(repository, manager());
        when(transport.reportAsync(any(), any())).thenAnswer(invocation -> {
            coordinator.onAck(new MqttAckReply(message.getMessageId(), 500, "rejected"));
            return CompletableFuture.completedFuture(ReportResult.success("x", "gw"));
        });
        new CloudOutboxService(repository, coordinator, transport, provider, properties).dispatchDueMessages();
        assertTrue(repository.find(message.getMessageId()).isEmpty());
        assertFalse(shadow.getDirtyDevices().contains("d"));
    }

    @Test
    void eventSnapshotPreservesOriginalEventValueAndTime() {
        ReportData data = new ReportData();
        data.setTimestamp(100);
        data.addEvent("e", Map.of("x", 3), 99);
        CloudOutboxMessage.ReportDataSnapshot snapshot = CloudOutboxMessage.ReportDataSnapshot.from(data);
        assertEquals(data.getEvents(), snapshot.toReportData().getEvents());
    }

    @Test
    void sameMillisecondRecreatedShadowRejectsOldLifecycleCommit() throws Exception {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage original = stage("old-generation", "d", 100);
        shadow.removeShadow("d");
        sample(manager(), "d", "x", 1);
        String key = prefix + "shadow:d";
        var replacement = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(redis.opsForValue().get(key));
        replacement.put("createdAt", original.getShadowCreatedAt());
        redis.opsForValue().set(key, mapper.writeValueAsString(replacement));
        assertNotEquals(original.getShadowLifecycleId(), manager().getShadow("d").getLifecycleId());
        publish(coordinator(repository, manager()), original);
        assertTrue(repository.find(original.getMessageId()).isEmpty());
        assertTrue(manager().getShadow("d").snapshotLastReportedValues().isEmpty());
        assertTrue(shadow.getDirtyDevices().contains("d"));
    }

    @Test
    void newStageBetweenIndexReadAndShadowCasCannotClearDirty() throws Exception {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage first = stage("first", "d", 100);
        java.util.concurrent.atomic.AtomicBoolean added = new java.util.concurrent.atomic.AtomicBoolean();
        RedisCloudOutboxRepository racing = new RedisCloudOutboxRepository(redis, mapper, properties) {
            @Override
            public boolean hasOtherPendingForDevice(String device, String id) {
                boolean other = super.hasOtherPendingForDevice(device, id);
                if (added.compareAndSet(false, true)) stage("second", "d", 200);
                return other;
            }
        };
        assertThrows(RuntimeException.class, () -> publish(coordinator(racing, manager()), first));
        assertEquals(CloudOutboxStatus.COMMITTING, repository.find("first").orElseThrow().getStatus());
        assertTrue(shadow.getDirtyDevices().contains("d"));
        publish(coordinator(repository, manager()), repository.find("second").orElseThrow());
        recoverDue();
        assertFalse(shadow.getDirtyDevices().contains("d"));
        assertEquals(200L, manager().getShadow("d").getLastWindowEnd());
        assertEquals(0, repository.countPending());
    }

    @Test
    void lateAckAfterTimeoutCanFinishWithoutRepublishing() {
        properties.getCloud().getAck().setCommitOn("ack-success");
        sample(shadow, "d", "x", 42);
        CloudOutboxMessage message = stage("late-ack", "d", 100);
        makeDue(message);
        ReportManager transport = mock(ReportManager.class);
        ReportConfigProvider provider = mock(ReportConfigProvider.class);
        when(provider.getConfig("gw")).thenReturn(config());
        when(transport.reportAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(ReportResult.success("x", "gw")));
        CloudOutboxCoordinator coordinator = coordinator(repository, manager());
        CloudOutboxService service = new CloudOutboxService(repository, coordinator, transport, provider, properties);
        service.dispatchDueMessages();
        makeDue(repository.find(message.getMessageId()).orElseThrow());
        service.dispatchDueMessages();
        assertEquals(CloudOutboxStatus.PENDING, repository.find(message.getMessageId()).orElseThrow().getStatus());
        coordinator(repository, manager()).onAck(new MqttAckReply(message.getMessageId(), 0, "late ok"));
        assertTrue(repository.find(message.getMessageId()).isEmpty());
        assertFalse(shadow.getDirtyDevices().contains("d"));
        verify(transport, times(1)).reportAsync(any(), any());
    }

    @Test
    void batchCommitsEveryDeviceAndRemovesAllIndexes() {
        sample(shadow, "a", "x", 1);
        sample(shadow, "b", "y", 2);
        DeviceShadow a = manager().getShadow("a"), b = manager().getShadow("b");
        ReportData data = new ReportData();
        data.setDeviceId("gw");
        data.addMetadata(CloudOutboxMetadataKeys.PRODUCT_KEY, "pk");
        data.addMetadata(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID, "gw");
        List<CloudOutboxMessage.CloudOutboxCommit> commits = List.of(
                new CloudOutboxMessage.CloudOutboxCommit("a", a.currentVersion(), 90, 100, Map.of("x", 1), a.getCreatedAt(), a.getLifecycleId()),
                new CloudOutboxMessage.CloudOutboxCommit("b", b.currentVersion(), 90, 100, Map.of("y", 2), b.getCreatedAt(), b.getLifecycleId()));
        CloudOutboxService service = new CloudOutboxService(repository, coordinator(repository, manager()),
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        String id = service.stageBatch(commits, data);
        assertTrue(repository.hasPendingForDevice("a"));
        assertTrue(repository.hasPendingForDevice("b"));
        assertEquals(id, repository.list(null, "b", 10).get(0).getMessageId());
        publish(coordinator(repository, manager()), repository.find(id).orElseThrow());
        assertFalse(repository.hasPendingForDevice("a"));
        assertFalse(repository.hasPendingForDevice("b"));
        assertEquals(1, manager().getShadow("a").getLastReportedValue("x"));
        assertEquals(2, manager().getShadow("b").getLastReportedValue("y"));
        assertTrue(shadow.getDirtyDevices().isEmpty());
        assertEquals(0, repository.countPending());
    }

    @Test
    void staleDueIndexesDoNotBlockValidMessages() {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage valid = stage("valid", "d", 100);
        CloudOutboxMessage isolated = stage("isolated", "d", 100);
        CloudOutboxMessage next = isolated.copyState();
        next.setStatus(CloudOutboxStatus.ISOLATED);
        assertTrue(repository.compareAndSet(isolated, next));
        String due = prefix + "outbox:due";
        String created = prefix + "outbox:created";
        redis.opsForZSet().add(due, "missing", -2);
        redis.opsForZSet().add(created, "missing", -2);
        redis.opsForSet().add(prefix + "outbox:isolated", "missing");
        redis.opsForZSet().add(due, "isolated", -1);
        makeDue(valid);
        long now = System.currentTimeMillis();
        repository.claimDue(now, 1, now + 1000);
        assertNull(redis.opsForZSet().score(due, "missing"));
        assertNull(redis.opsForZSet().score(created, "missing"));
        assertFalse(redis.opsForSet().isMember(prefix + "outbox:isolated", "missing"));
        repository.claimDue(now, 1, now + 1000);
        assertNull(redis.opsForZSet().score(due, "isolated"));
        assertEquals(CloudOutboxStatus.ISOLATED, repository.find("isolated").orElseThrow().getStatus());
        assertTrue(redis.opsForSet().isMember(prefix + "outbox:isolated", "isolated"));
        assertEquals("valid", repository.claimDue(now, 1, now + 1000).get(0).getMessageId());
        assertEquals(CloudOutboxStatus.PENDING, repository.find("valid").orElseThrow().getStatus());
    }

    @Test
    void dueRepairPreservesMessageCreatedOrReplayedAfterRead() {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage isolated = stage("isolated-race", "d", 100);
        CloudOutboxMessage next = isolated.copyState();
        next.setStatus(CloudOutboxStatus.ISOLATED);
        assertTrue(repository.compareAndSet(isolated, next));
        String due = prefix + "outbox:due";
        redis.opsForZSet().add(due, "created-race", -2);
        redis.opsForZSet().add(due, "isolated-race", -1);
        RedisCloudOutboxRepository racing = new RedisCloudOutboxRepository(redis, mapper, properties) {
            @Override
            public Optional<CloudOutboxMessage> find(String id) {
                Optional<CloudOutboxMessage> read = super.find(id);
                if (id.equals("created-race") && read.isEmpty()) {
                    makeDue(stage(id, "d", 200));
                } else if (read.isPresent() && read.get().getStatus() == CloudOutboxStatus.ISOLATED) {
                    CloudOutboxMessage pending = read.get().copyState();
                    pending.setStatus(CloudOutboxStatus.PENDING);
                    pending.setNextAttemptAt(0);
                    assertTrue(repository.compareAndSet(read.get(), pending));
                }
                return read;
            }
        };
        long now = System.currentTimeMillis();
        assertTrue(racing.claimDue(now, 2, now + 1000).isEmpty());
        assertEquals(0.0, redis.opsForZSet().score(due, "created-race"));
        assertEquals(0.0, redis.opsForZSet().score(due, "isolated-race"));
        assertEquals(Set.of("created-race", "isolated-race"), repository.claimDue(now, 2, now + 1000)
                .stream().map(CloudOutboxMessage::getMessageId).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void finalEventUsesPersistedPropertyWindowWithoutAcceptingEventWindow() {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage property = stage("property", "d", 100);
        CloudOutboxMessage event = stageEvent("event", "d");
        publish(coordinator(repository, manager()), property);
        assertTrue(shadow.getDirtyDevices().contains("d"));
        assertEquals(0, manager().getShadow("d").getLastWindowEnd());
        publish(coordinator(repository, manager()), event);
        assertFalse(shadow.getDirtyDevices().contains("d"));
        assertEquals(100, manager().getShadow("d").getLastWindowEnd());
        assertEquals(1, manager().getShadow("d").getLastReportedValue("x"));
        assertEquals(0, repository.countPending());
    }

    @Test
    void finalEventCannotConfirmNewSampleOrRecreatedShadow() {
        sample(shadow, "d", "x", 1);
        CloudOutboxMessage property = stage("property", "d", 100);
        CloudOutboxMessage event = stageEvent("event", "d");
        publish(coordinator(repository, manager()), property);
        RedisCloudOutboxRepository racing = new RedisCloudOutboxRepository(redis, mapper, properties) {
            @Override
            public boolean hasOtherPendingForDevice(String device, String id) {
                boolean other = super.hasOtherPendingForDevice(device, id);
                sample(manager(), "d", "x", 1);
                return other;
            }
        };
        publish(coordinator(racing, manager()), event);
        assertTrue(shadow.getDirtyDevices().contains("d"));
        assertEquals(0, manager().getShadow("d").getLastWindowEnd());
        CloudOutboxMessage oldEvent = stageEvent("old-event", "d");
        shadow.removeShadow("d");
        sample(manager(), "d", "x", 1);
        publish(coordinator(repository, manager()), oldEvent);
        assertTrue(shadow.getDirtyDevices().contains("d"));
        assertTrue(manager().getShadow("d").snapshotLastReportedValues().isEmpty());
        assertEquals(0, manager().getShadow("d").getLastWindowEnd());
        assertEquals(0, repository.countPending());
    }

    private CloudOutboxMessage stageEvent(String id, String device) {
        ReportData data = new ReportData();
        data.setDeviceId("cloud-" + device);
        data.addMetadata(CloudOutboxMetadataKeys.PRODUCT_KEY, "pk");
        data.addMetadata(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID, "gw");
        data.addMetadata(com.wangbin.collector.common.constant.MessageConstant.FIELD_MESSAGE_ID, id);
        data.addEvent("alarm", Map.of("value", 1), 1000);
        CloudOutboxService service = new CloudOutboxService(repository, coordinator(repository, manager()),
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        return repository.find(service.stage(device, 0, 1000, 1000, data)).orElseThrow();
    }

    private ReportConfig config() {
        ReportConfig config = new ReportConfig();
        config.setHost("127.0.0.1");
        config.setPort(1883);
        config.setProtocol("MQTT");
        config.setTargetId("gw");
        config.setParams(Map.of("cloudTargetContext", new CloudReportTargetContext("gw", "test",
                mock(CloudProtocolAdapter.class), null, null, CloudAckOptions.from(properties.getCloud().getAck()))));
        return config;
    }

    private void makeDue(CloudOutboxMessage message) {
        CloudOutboxMessage next = message.copyState();
        next.setNextAttemptAt(0);
        assertTrue(repository.compareAndSet(message, next));
    }

    private void recoverDue() throws InterruptedException {
        Thread.sleep(1100);
        CloudOutboxCoordinator coordinator = coordinator(repository, manager());
        for (CloudOutboxMessage message : repository.claimDue(System.currentTimeMillis(), 100, System.currentTimeMillis() + 1000)) {
            assertEquals(CloudOutboxStatus.COMMITTING, message.getStatus());
            coordinator.recoverCommit(message);
        }
    }

    private ShadowManager manager() { return new ShadowManager(properties, null, redis, mapper); }
    private CloudOutboxCoordinator coordinator(CloudOutboxRepository repo, ShadowManager manager) {
        return new CloudOutboxCoordinator(repo, manager, properties);
    }
    private CloudOutboxMessage stage(String id, String device, long end) {
        DeviceShadow snapshot = manager().getShadow(device);
        ReportData data = new ReportData();
        data.setDeviceId("cloud-" + device);
        data.addMetadata(CloudOutboxMetadataKeys.PRODUCT_KEY, "pk");
        data.addMetadata(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID, "gw");
        data.addMetadata(CloudOutboxMetadataKeys.SHADOW_CREATED_AT, snapshot.getCreatedAt());
        data.addMetadata(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID, snapshot.getLifecycleId());
        data.addMetadata(com.wangbin.collector.common.constant.MessageConstant.FIELD_MESSAGE_ID, id);
        snapshot.snapshot().forEach((field, meta) -> data.addProperty(field, meta.getValue(), meta.getTimestamp(), meta.getQuality()));
        CloudOutboxService service = new CloudOutboxService(repository, coordinator(repository, manager()),
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        return repository.find(service.stage(device, snapshot.currentVersion(), end - 10, end, data)).orElseThrow();
    }
    private void publish(CloudOutboxCoordinator coordinator, CloudOutboxMessage message) {
        long token = coordinator.beginPublishing(message.getMessageId(), System.currentTimeMillis() + 1000);
        assertTrue(token > 0);
        coordinator.handlePublishResult(message.getMessageId(), token, ReportResult.success("x", "gw"), null);
    }
    private static void sample(ShadowManager manager, String device, String field, int value) {
        DataPoint point = new DataPoint();
        point.setDeviceId(device);
        point.setPointId(field);
        point.setPointCode(field);
        point.setAdditionalConfig(new HashMap<>(Map.of("reportEnabled", true, "reportField", field)));
        ProcessResult result = new ProcessResult();
        result.setSuccess(true);
        result.setQuality(QualityEnum.GOOD.getCode());
        result.setProcessedValue(value);
        manager.apply(device, point, result);
    }
}
