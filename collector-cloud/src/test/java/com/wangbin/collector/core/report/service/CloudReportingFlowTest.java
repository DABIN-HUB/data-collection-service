package com.wangbin.collector.core.report.service;

import com.wangbin.collector.common.config.DistributedLock;
import com.wangbin.collector.common.domain.alert.AlertNotification;
import com.wangbin.collector.common.domain.cloud.CloudTargetConfig;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.cloud.aggregation.CloudAggregationService;
import com.wangbin.collector.core.cloud.aggregation.CloudBatchAccumulator;
import com.wangbin.collector.core.cloud.aggregation.CloudPackReportAssembler;
import com.wangbin.collector.core.cloud.config.CloudBatchFlushPolicy;
import com.wangbin.collector.core.cloud.protocol.CloudProtocolAdapter;
import com.wangbin.collector.core.cloud.service.CloudDeviceIdentityService;
import com.wangbin.collector.core.cloud.service.CloudReportTargetContext;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.model.ReportConfig;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportResult;
import com.wangbin.collector.core.report.outbox.CloudOutboxMessage;
import com.wangbin.collector.core.report.outbox.CloudOutboxMetadataKeys;
import com.wangbin.collector.core.report.outbox.CloudOutboxService;
import com.wangbin.collector.core.report.service.support.GatewayRateLimiter;
import com.wangbin.collector.core.report.service.support.ReportConfigProvider;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 在隔离本地影子和可控发送回执下，覆盖门面到三个组件的实际调用链。 */
class CloudReportingFlowTest {
    @Test
    void synchronousChunksCommitWindowOnlyAfterLastDispatch() {
        Fixture f = new Fixture(false, false);
        f.props.setMaxPropertiesPerMessage(1);
        f.sample("d1", "a", 1);
        f.sample("d1", "b", 2);
        when(f.reportManager.reportAsync(any(), eq(f.config))).thenAnswer(call -> {
            assertTrue(f.shadow.getDirtyDevices().contains("d1"));
            verify(f.lockHandle, never()).unlock();
            ReportData data = call.getArgument(0);
            return CompletableFuture.completedFuture(ReportResult.success(data.getPointCode(), "target"));
        });

        f.tick();

        verify(f.reportManager, times(2)).reportAsync(any(), eq(f.config));
        assertEquals(Map.of("a", 1, "b", 2), f.shadow.getShadow("d1").snapshotLastReportedValues());
        assertFalse(f.shadow.getDirtyDevices().contains("d1"));
        verify(f.lockHandle).unlock();
    }

    @Test
    void reliableBatchPublishesPersistedPayloadAndReleasesBothSessionsEvenWhenCallbackFails() {
        Fixture f = new Fixture(true, true);
        f.sample("d1", "a", 1);
        f.sample("d2", "b", 2);
        ReportData persisted = new ReportData();
        CompletableFuture<ReportResult> gate = new CompletableFuture<>();
        when(f.outbox.stageBatch(anyList(), any())).thenReturn("batch-id");
        when(f.outbox.beginPublishing(eq("batch-id"), eq(f.config)))
                .thenReturn(Optional.of(new CloudOutboxService.PublishingAttempt(73L, persisted)));
        when(f.reportManager.reportAsync(same(persisted), eq(f.config))).thenReturn(gate);
        doThrow(new IllegalStateException("提交暂时不可用")).when(f.outbox)
                .handlePublishResult(eq("batch-id"), eq(73L), any(), isNull());

        f.tick();
        f.tick();

        ArgumentCaptor<List<CloudOutboxMessage.CloudOutboxCommit>> commits = ArgumentCaptor.captor();
        verify(f.outbox).stageBatch(commits.capture(), any());
        assertEquals(2, commits.getValue().size());
        for (CloudOutboxMessage.CloudOutboxCommit commit : commits.getValue()) {
            assertEquals(f.shadow.getShadow(commit.getLocalDeviceId()).getLifecycleId(), commit.getShadowLifecycleId());
            assertEquals(f.shadow.getShadow(commit.getLocalDeviceId()).currentVersion(), commit.getShadowVersion());
            assertEquals(f.shadow.getShadow(commit.getLocalDeviceId()).getCreatedAt(), commit.getShadowCreatedAt());
            assertEquals(f.props.getIntervalMs(), commit.getWindowEnd() - commit.getWindowStart());
        }
        verify(f.reportManager).reportAsync(same(persisted), eq(f.config));
        verify(f.lockHandle, never()).unlock();
        ReportResult result = ReportResult.success("batch", "target");
        gate.complete(result);
        verify(f.outbox).handlePublishResult("batch-id", 73L, result, null);
        verify(f.lockHandle, times(2)).unlock();
        assertEquals(Set.of("d1", "d2"), f.shadow.getDirtyDevices());
        assertTrue(f.shadow.getShadow("d1").snapshotLastReportedValues().isEmpty());
        assertTrue(f.shadow.getShadow("d2").snapshotLastReportedValues().isEmpty());
    }

    @Test
    void reliableBatchStageFailureNeverFallsBackToSingleOrDirectSend() {
        Fixture f = new Fixture(true, true);
        f.sample("d1", "a", 1);
        f.sample("d2", "b", 2);
        when(f.outbox.stageBatch(anyList(), any())).thenThrow(new IllegalStateException("存储不可用"));

        f.tick();
        f.tick();

        verify(f.outbox, times(2)).stageBatch(anyList(), any());
        verify(f.outbox, never()).stage(any(), anyLong(), anyLong(), anyLong(), any());
        verifyNoInteractions(f.reportManager);
        verify(f.lockHandle, times(4)).unlock();
        assertEquals(Set.of("d1", "d2"), f.shadow.getDirtyDevices());
    }

    @Test
    void batchReadFailureReleasesSessionAndOtherDevicesContinue() {
        Fixture f = new Fixture(false, true);
        f.sample("d1", "a", 1);
        f.sample("d2", "b", 2);
        f.sample("d3", "c", 3);
        doThrow(new IllegalStateException("暂时读取失败")).when(f.shadow).getShadow("d2");
        when(f.reportManager.reportAsync(any(), eq(f.config))).thenReturn(
                CompletableFuture.completedFuture(ReportResult.success("batch", "target")));

        assertDoesNotThrow(f::tick);
        assertEquals(Set.of("d2"), f.shadow.getDirtyDevices());
        verify(f.lockHandle, times(3)).unlock();
        doCallRealMethod().when(f.shadow).getShadow("d2");
        f.tick();
        assertTrue(f.shadow.getDirtyDevices().isEmpty());
        verify(f.lockHandle, times(4)).unlock();
    }

    @Test
    void batchAssemblyFailureReleasesEveryCandidateForNextTick() {
        Fixture f = new Fixture(false, true);
        f.sample("d1", "a", 1);
        f.sample("d2", "b", 2);
        doThrow(new IllegalStateException("暂时组装失败")).doCallRealMethod().when(f.accumulator)
                .tryAssemble(any(), anyString(), anyList(), any());
        when(f.reportManager.reportAsync(any(), eq(f.config))).thenReturn(
                CompletableFuture.completedFuture(ReportResult.success("batch", "target")));

        assertDoesNotThrow(f::tick);
        assertEquals(Set.of("d1", "d2"), f.shadow.getDirtyDevices());
        verifyNoInteractions(f.reportManager);
        verify(f.lockHandle, times(2)).unlock();
        f.tick();
        assertTrue(f.shadow.getDirtyDevices().isEmpty());
        verify(f.lockHandle, times(4)).unlock();
    }

    @Test
    void singleLockAcquisitionFailureDoesNotPinLocalSession() {
        Fixture f = new Fixture(false, false);
        f.sample("d1", "a", 1);
        when(f.lock.tryLock(anyString(), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenThrow(new IllegalStateException("暂时获取锁失败")).thenReturn(Optional.of(f.lockHandle));
        when(f.reportManager.reportAsync(any(), eq(f.config))).thenReturn(
                CompletableFuture.completedFuture(ReportResult.success("a", "target")));

        f.tick();
        assertTrue(f.shadow.getDirtyDevices().contains("d1"));
        verifyNoInteractions(f.reportManager);
        f.tick();
        assertTrue(f.shadow.getDirtyDevices().isEmpty());
        verify(f.lockHandle).unlock();
    }

    @Test
    void strictGatewayReliablePackRetainsLocalCommitSnapshot() {
        Fixture f = new Fixture(true, false);
        f.props.getCloud().setSubDeviceTopicProxyEnabled(false);
        f.sample("d1", "a", 1);
        when(f.outbox.stage(eq("d1"), anyLong(), anyLong(), anyLong(), any())).thenReturn("pack-id");
        when(f.outbox.beginPublishing(eq("pack-id"), eq(f.config))).thenReturn(Optional.empty());

        f.tick();

        ArgumentCaptor<ReportData> data = ArgumentCaptor.forClass(ReportData.class);
        long version = f.shadow.getShadow("d1").currentVersion();
        verify(f.outbox).stage(eq("d1"), eq(version), anyLong(), anyLong(), data.capture());
        assertEquals("gw", data.getValue().getDeviceId());
        assertEquals(Map.of("a", 1), data.getValue().getProperties());
        assertNotNull(data.getValue().getMetadata().get("propertyPack"));
        assertEquals(f.shadow.getShadow("d1").getLifecycleId(), data.getValue().getMetadata().get(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID));
        verifyNoInteractions(f.reportManager);
        verify(f.lockHandle).unlock();
        assertTrue(f.shadow.getDirtyDevices().contains("d1"));
    }

    @Test
    void alarmKeepsHighPriorityAndLocalIdentityAndDoesNotBypassOutboxWhenLimited() {
        Fixture f = new Fixture(true, false);
        when(f.limiter.tryAcquire(true)).thenReturn(false);
        when(f.outbox.stage(eq("d1"), anyLong(), anyLong(), anyLong(), any())).thenReturn("event-id");

        f.facade.reportAlert(AlertNotification.builder().deviceId("d1").pointId("p1")
                .pointCode("temperature").value(42).timestamp(1000L).build());

        ArgumentCaptor<ReportData> data = ArgumentCaptor.forClass(ReportData.class);
        verify(f.outbox).stage(eq("d1"), eq(0L), eq(1000L), eq(1000L), data.capture());
        assertEquals("cloud-d1", data.getValue().getDeviceId());
        assertTrue(data.getValue().getEvents().containsKey("ALARM"));
        verify(f.limiter).tryAcquire(true);
        verify(f.outbox, never()).beginPublishing(any(), any());
        verifyNoInteractions(f.reportManager);
    }

    @Test
    void configDeleteEvictsGatewayAndRemovesOnlyRequestedShadow() {
        Fixture f = new Fixture(false, false);
        f.sample("d1", "a", 1);
        f.sample("d2", "b", 2);
        f.facade.handleConfigUpdate(ConfigUpdateEvent.builder().deviceId("d1").configType("local-delete").build());
        verify(f.configs).evict("d1");
        verify(f.configs).evict("gw");
        assertNull(f.shadow.getShadow("d1"));
        assertNotNull(f.shadow.getShadow("d2"));
        assertEquals(Set.of("d2"), f.shadow.getDirtyDevices());
    }

    @Test
    void shutdownCancelsPeriodicTaskAndFlushesPendingShadow() {
        Fixture f = new Fixture(false, false);
        f.sample("d1", "a", 1);
        when(f.reportManager.reportAsync(any(), eq(f.config))).thenReturn(
                CompletableFuture.completedFuture(ReportResult.success("a", "target")));
        f.facade.shutdown();
        verify(f.periodic).cancel(false);
        verify(f.scheduler).scheduleAtFixedRate(any(Runnable.class), eq(Duration.ofMillis(1000)));
        verify(f.reportManager).reportAsync(any(), eq(f.config));
        assertFalse(f.shadow.getDirtyDevices().contains("d1"));
        verify(f.lockHandle).unlock();
    }

    private static final class Fixture {
        final ReportProperties props = new ReportProperties();
        final ReportManager reportManager = mock(ReportManager.class);
        final TaskScheduler scheduler = mock(TaskScheduler.class);
        final ScheduledFuture<?> periodic = mock(ScheduledFuture.class);
        final DistributedLock lock = mock(DistributedLock.class);
        final DistributedLock.LockHandle lockHandle = mock(DistributedLock.LockHandle.class);
        final ReportConfigProvider configs = mock(ReportConfigProvider.class);
        final GatewayRateLimiter limiter = mock(GatewayRateLimiter.class);
        final CloudOutboxService outbox = mock(CloudOutboxService.class);
        final ReportConfig config = new ReportConfig();
        final ShadowManager shadow;
        final CloudBatchAccumulator accumulator;
        final CacheReportService facade;
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();

        Fixture(boolean reliable, boolean batch) {
            props.getMqtt().setEnabled(true);
            props.getMqtt().setGatewayProductKey("pk-gw");
            props.getMqtt().setGatewayDeviceName("gw");
            props.getCloud().setSubDeviceTopicProxyEnabled(true);
            props.getShadow().setPersistenceEnabled(false);
            props.getOutbox().setEnabled(reliable);
            props.setIntervalMs(1000);
            props.setMaxPropertiesPerMessage(10);
            props.setMaxPayloadBytes(65536);
            shadow = spy(new ShadowManager(props, null, null, null));
            when(outbox.isEnabled()).thenReturn(true);
            when(lock.tryLock(anyString(), anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(Optional.of(lockHandle));
            when(lockHandle.unlock()).thenReturn(true);
            when(limiter.tryAcquire(anyBoolean())).thenReturn(true);
            when(scheduler.scheduleAtFixedRate(any(Runnable.class), any(Duration.class))).thenAnswer(call -> {
                scheduled.set(call.getArgument(0));
                return periodic;
            });
            CloudDeviceIdentityService identities = mock(CloudDeviceIdentityService.class);
            when(identities.resolveTarget(anyString())).thenAnswer(call -> {
                CloudTargetConfig target = new CloudTargetConfig();
                target.setEnabled(true);
                target.setProductKey("pk-sub");
                target.setDeviceName("cloud-" + call.getArgument(0));
                return target;
            });
            config.setProtocol("MQTT");
            config.setTargetId("target");
            config.setHost("localhost");
            config.setPort(1883);
            config.setParams(new HashMap<>());
            config.getParams().put("cloudTargetContext", new CloudReportTargetContext("target", "test",
                    mock(CloudProtocolAdapter.class), null,
                    batch ? CloudBatchFlushPolicy.defaults() : CloudBatchFlushPolicy.disabled(), null));
            when(configs.getConfig("gw")).thenReturn(config);
            CloudPackReportAssembler assembler = new CloudPackReportAssembler();
            CloudDeliveryCoordinator delivery = new CloudDeliveryCoordinator(reportManager, props, shadow, limiter,
                    assembler, scheduler, outbox);
            CloudReportIngress ingress = new CloudReportIngress(props, shadow, identities, configs, delivery);
            accumulator = spy(new CloudBatchAccumulator(assembler));
            CloudFlushCoordinator flush = new CloudFlushCoordinator(props, shadow, configs, ingress, delivery,
                    lock, scheduler, new CloudAggregationService(), accumulator);
            facade = new CacheReportService(ingress, flush);
            facade.start();
        }

        void sample(String device, String field, int value) {
            DataPoint point = new DataPoint();
            point.setDeviceId(device);
            point.setPointId(field);
            point.setPointCode(field);
            point.setStatus(1);
            point.setAdditionalConfig(new HashMap<>(Map.of("reportEnabled", true, "reportField", field)));
            facade.reportPoint(device, "thing.property.post", point, value);
        }

        void tick() {
            scheduled.get().run();
        }
    }
}
