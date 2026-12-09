package com.wangbin.collector.core.report.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.inbound.MqttAckReply;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportResult;
import com.wangbin.collector.core.report.service.ReportManager;
import com.wangbin.collector.core.report.service.support.ReportConfigProvider;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CloudOutboxServiceTest {

    private InMemoryRepository repository;
    private ShadowManager shadowManager;
    private ReportProperties properties;
    private CloudOutboxCoordinator coordinator;

    @BeforeEach
    void setUp() {
        repository = new InMemoryRepository();
        shadowManager = mock(ShadowManager.class);
        when(shadowManager.isReliableCommitAvailable()).thenReturn(true);
        properties = new ReportProperties();
        properties.getOutbox().setMaxRetryTimes(2);
        properties.getOutbox().setLeaseMs(1000L);
        properties.getOutbox().setWaitingConfigRetryMs(1000L);
        coordinator = new CloudOutboxCoordinator(repository, shadowManager, properties);
    }

    @Test
    void shouldKeepMessageUntilBusinessAckAndCommitIdempotently() {
        CloudOutboxMessage message = message("msg-1", "dev-1");
        repository.saveIfAbsent(message, System.currentTimeMillis() + 1000L);

        ReportResult publishResult = ReportResult.success("p1", "gateway");
        publishResult.addMetadata(CloudOutboxMetadataKeys.ACK_PENDING, true);
        publishResult.addMetadata(CloudOutboxMetadataKeys.ACK_TIMEOUT_MS, 5000L);
        publishResult.addMetadata(CloudOutboxMetadataKeys.ACK_COMMIT_ON, "ACK_SUCCESS");
        long attempt = coordinator.beginPublishing("msg-1", System.currentTimeMillis() + 1000L);
        coordinator.handlePublishResult("msg-1", attempt, publishResult, null);

        CloudOutboxMessage waiting = repository.find("msg-1").orElseThrow();
        assertEquals(CloudOutboxStatus.WAITING_ACK, waiting.getStatus());

        coordinator.onAck(new MqttAckReply("msg-1", 0, "成功"));
        coordinator.onAck(new MqttAckReply("msg-1", 0, "重复确认"));

        assertTrue(repository.find("msg-1").isEmpty());
        verify(shadowManager).commitOutbox(eq("msg-1"), anyLong(), eq("dev-1"), anyLong(), eq(1L),
                anyMap(), anyLong(), anyLong(), eq(true), eq(null));
    }

    @Test
    void shouldIsolateMessageAfterRetryLimit() {
        CloudOutboxMessage message = message("msg-2", "dev-2");
        repository.saveIfAbsent(message, System.currentTimeMillis());

        long first = coordinator.beginPublishing("msg-2", System.currentTimeMillis() + 1000L);
        coordinator.handlePublishResult("msg-2", first, null, new IllegalStateException("第一次失败"));
        repository.forceDue("msg-2");
        long second = coordinator.beginPublishing("msg-2", System.currentTimeMillis() + 1000L);
        coordinator.handlePublishResult("msg-2", second, null, new IllegalStateException("第二次失败"));

        CloudOutboxMessage isolated = repository.find("msg-2").orElseThrow();
        assertEquals(CloudOutboxStatus.ISOLATED, isolated.getStatus());
        assertEquals(2, isolated.getAttempts());
        assertEquals(1L, repository.countIsolated());
    }

    @Test
    void shouldPersistFixedIdentityAndWaitWhenConfigMissing() {
        ReportManager reportManager = mock(ReportManager.class);
        ReportConfigProvider configProvider = mock(ReportConfigProvider.class);
        when(configProvider.getConfig("gateway-1")).thenReturn(null);
        CloudOutboxService service = new CloudOutboxService(
                repository, coordinator, reportManager, configProvider, properties);

        ReportData data = reportData("dev-cloud-1");
        String messageId = service.stage("dev-local-1", 7L, 10L, 20L, data);
        CloudOutboxMessage stored = repository.find(messageId).orElseThrow();
        assertEquals("dev-local-1", stored.getLocalDeviceId());
        assertEquals("pk-1", stored.getProductKey());
        assertEquals("dev-cloud-1", stored.getDeviceName());
        assertEquals(7L, stored.getShadowVersion());
        assertEquals(messageId,
                stored.toReportData().getMetadata().get(MessageConstant.FIELD_MESSAGE_ID));

        repository.forceDue(messageId);
        service.dispatchDueMessages();

        CloudOutboxMessage waiting = repository.find(messageId).orElseThrow();
        assertEquals(CloudOutboxStatus.WAITING_CONFIG, waiting.getStatus());
        assertFalse(waiting.getLastError().isBlank());
    }

    @Test
    void shouldCommitEveryDeviceInAggregatedMessage() {
        CloudOutboxService service = new CloudOutboxService(
                repository,
                coordinator,
                mock(ReportManager.class),
                mock(ReportConfigProvider.class),
                properties);
        ReportData data = reportData("gateway-cloud");
        List<CloudOutboxMessage.CloudOutboxCommit> commits = List.of(
                new CloudOutboxMessage.CloudOutboxCommit(
                        "dev-a", 3L, 10L, 20L, Map.of("a", 1)),
                new CloudOutboxMessage.CloudOutboxCommit(
                        "dev-b", 5L, 10L, 20L, Map.of("b", 2)));

        String messageId = service.stageBatch(commits, data);
        long attempt = coordinator.beginPublishing(messageId, System.currentTimeMillis() + 1000L);
        coordinator.handlePublishResult(
                messageId, attempt, ReportResult.success("property-pack", "gateway-1"), null);

        assertTrue(repository.find(messageId).isEmpty());
        verify(shadowManager).commitOutbox(eq(messageId), anyLong(), eq("dev-a"), eq(0L), eq(3L),
                eq(Map.of("a", 1)), eq(10L), eq(20L), eq(true), eq(null));
        verify(shadowManager).commitOutbox(eq(messageId), anyLong(), eq("dev-b"), eq(0L), eq(5L),
                eq(Map.of("b", 2)), eq(10L), eq(20L), eq(true), eq(null));
    }

    @Test
    void publishingStatusShouldRoundTripAsJsonName() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        CloudOutboxMessage message = message("msg-json", "dev-json");
        message.setStatus(CloudOutboxStatus.PUBLISHING);

        String json = objectMapper.writeValueAsString(message);
        CloudOutboxMessage restored = objectMapper.readValue(json, CloudOutboxMessage.class);

        assertTrue(json.contains("\"PUBLISHING\""));
        assertEquals(CloudOutboxStatus.PUBLISHING, restored.getStatus());
    }

    @Test
    void replayOnlyIsolatedAndRestoreDuePendingWithoutChangingAttempts() {
        CloudOutboxService service = new CloudOutboxService(repository, coordinator,
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        CloudOutboxMessage isolated = message("isolated", "dev-a");
        isolated.setStatus(CloudOutboxStatus.ISOLATED);
        isolated.setAttempts(2);
        isolated.setLastError("cloud unavailable");
        repository.saveIfAbsent(isolated, Long.MAX_VALUE);

        assertTrue(service.replay("isolated"));
        CloudOutboxMessage replayed = repository.find("isolated").orElseThrow();
        assertEquals(CloudOutboxStatus.PENDING, replayed.getStatus());
        assertEquals(2, replayed.getAttempts());
        assertEquals(null, replayed.getLastError());
        assertTrue(replayed.getNextAttemptAt() <= System.currentTimeMillis());
        assertFalse(service.replay("isolated"));
        assertFalse(service.replay("missing"));
    }

    @Test
    void replayRejectsEveryNonIsolatedStatus() {
        CloudOutboxService service = new CloudOutboxService(repository, coordinator,
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        for (CloudOutboxStatus status : CloudOutboxStatus.values()) {
            if (status == CloudOutboxStatus.ISOLATED) continue;
            CloudOutboxMessage message = message(status.name(), "dev-a");
            message.setStatus(status);
            repository.saveIfAbsent(message, Long.MAX_VALUE);
            assertFalse(service.replay(message.getMessageId()), status.name());
            assertEquals(status, repository.find(message.getMessageId()).orElseThrow().getStatus());
        }
    }

    @Test
    void replayReturnsConflictWhenIsolationChangesAfterRead() {
        CloudOutboxRepository backend = mock(CloudOutboxRepository.class);
        CloudOutboxMessage stale = message("stale", "dev-a");
        stale.setStatus(CloudOutboxStatus.ISOLATED);
        when(backend.find("stale")).thenReturn(Optional.of(stale));
        when(backend.compareAndSet(eq(stale), org.mockito.ArgumentMatchers.any())).thenReturn(false);
        CloudOutboxService service = new CloudOutboxService(backend, coordinator,
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);

        assertFalse(service.replay("stale"));
        verify(backend).compareAndSet(eq(stale), org.mockito.ArgumentMatchers.argThat(
                next -> next.getStatus() == CloudOutboxStatus.PENDING));
    }

    @Test
    void stalePublishCallbackCannotModifyNewAttempt() {
        CloudOutboxService service = new CloudOutboxService(repository, coordinator,
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        String id = service.stage("dev-attempt", 1L, 10L, 20L, reportData("cloud"));
        long first = service.beginPublishing(id);
        assertTrue(first > 0);
        service.handlePublishResult(id, first, null, new IllegalStateException("first failure"));
        repository.forceDue(id);
        long second = service.beginPublishing(id);
        assertTrue(second > first);
        service.handlePublishResult(id, first, ReportResult.success("p1", "gateway"), null);
        service.handlePublishResult(id, first, null, new IllegalStateException("late failure"));
        CloudOutboxMessage current = repository.find(id).orElseThrow();
        assertEquals(CloudOutboxStatus.PUBLISHING, current.getStatus());
        assertEquals(second, current.getPublishAttempt());
        assertEquals(1, current.getAttempts());
        service.handlePublishResult(id, second, ReportResult.success("p1", "gateway"), null);
        assertTrue(repository.find(id).isEmpty());
    }

    @Test
    void configuredOutboxMustRejectStagingWithoutReliableShadowCapability() {
        when(shadowManager.isReliableCommitAvailable()).thenReturn(false);
        CloudOutboxService service = new CloudOutboxService(repository, coordinator,
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        assertTrue(service.isEnabled());
        assertFalse(service.isReliableCommitAvailable());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> service.stage("dev", 1L, 10L, 20L, reportData("cloud")));
        assertEquals(0, repository.countPending());
    }

    @Test
    void shadowCreationTimeIsStoredInternallyAndRemovedFromOutboundMetadata() {
        CloudOutboxService service = new CloudOutboxService(repository, coordinator,
                mock(ReportManager.class), mock(ReportConfigProvider.class), properties);
        ReportData data = reportData("cloud");
        data.addMetadata(CloudOutboxMetadataKeys.SHADOW_CREATED_AT, 123L);
        String id = service.stage("dev", 1L, 10L, 20L, data);
        CloudOutboxMessage stored = repository.find(id).orElseThrow();
        assertEquals(123L, stored.resolveCommits().get(0).getShadowCreatedAt());
        assertFalse(data.getMetadata().containsKey(CloudOutboxMetadataKeys.SHADOW_CREATED_AT));
        assertFalse(stored.toReportData().getMetadata().containsKey(CloudOutboxMetadataKeys.SHADOW_CREATED_AT));
    }

    @Test
    void partialCommitFailureLeavesAcceptedFactAndRecoveryOnlyCommitsLocally() {
        ReportManager reportManager = mock(ReportManager.class);
        CloudOutboxService service = new CloudOutboxService(repository, coordinator, reportManager,
                mock(ReportConfigProvider.class), properties);
        List<CloudOutboxMessage.CloudOutboxCommit> commits = List.of(
                new CloudOutboxMessage.CloudOutboxCommit("dev-a", 3L, 10L, 20L, Map.of("a", 1), 111L),
                new CloudOutboxMessage.CloudOutboxCommit("dev-b", 5L, 10L, 20L, Map.of("b", 2), 222L));
        String id = service.stageBatch(commits, reportData("gateway-cloud"));
        org.mockito.Mockito.doThrow(new IllegalStateException("shadow unavailable")).doNothing()
                .when(shadowManager).commitOutbox(eq(id), anyLong(), eq("dev-b"), eq(222L), eq(5L),
                        eq(Map.of("b", 2)), eq(10L), eq(20L), eq(true), eq(null));
        long attempt = service.beginPublishing(id);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> service.handlePublishResult(id, attempt, ReportResult.success("p1", "gateway"), null));
        CloudOutboxMessage accepted = repository.find(id).orElseThrow();
        assertEquals(CloudOutboxStatus.COMMITTING, accepted.getStatus());
        assertEquals(CloudReportResultStatus.PUBLISHED, accepted.getCommitResult());
        assertTrue(accepted.getCommitAcceptedAt() > 0L);
        service.handlePublishResult(id, attempt, null, new IllegalStateException("late callback"));
        assertEquals(accepted.getRevision(), repository.find(id).orElseThrow().getRevision());
        assertFalse(service.replay(id));
        repository.forceDue(id);
        service.dispatchDueMessages();
        assertTrue(repository.find(id).isEmpty());
        verify(reportManager, never()).reportAsync(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void otherDeviceMessageIncludingIsolationPreventsWindowCommit() {
        CloudOutboxMessage first = message("first", "dev-a");
        CloudOutboxMessage other = message("isolated", "dev-a");
        other.setStatus(CloudOutboxStatus.ISOLATED);
        repository.saveIfAbsent(first, System.currentTimeMillis());
        repository.saveIfAbsent(other, Long.MAX_VALUE);
        long token = coordinator.beginPublishing("first", System.currentTimeMillis() + 1000L);
        coordinator.handlePublishResult("first", token, ReportResult.success("p1", "gateway"), null);
        verify(shadowManager).commitOutbox(eq("first"), anyLong(), eq("dev-a"), eq(0L), eq(1L),
                anyMap(), eq(10L), eq(20L), eq(false), eq(null));
        assertTrue(repository.find("first").isEmpty());
        assertEquals(CloudOutboxStatus.ISOLATED, repository.find("isolated").orElseThrow().getStatus());
    }

    @Test
    void duplicateBeginPublishingCannotReplaceActiveAttemptAndStaleClaimCannotStart() {
        CloudOutboxMessage message = message("race", "dev-a");
        repository.saveIfAbsent(message, 0L);
        CloudOutboxMessage claim = repository.claimDue(System.currentTimeMillis(), 1, 1000L).get(0);
        long token = coordinator.beginPublishing("race", System.currentTimeMillis() + 1000L);
        assertTrue(token > 0L);
        assertEquals(0L, coordinator.beginPublishing(claim, System.currentTimeMillis() + 1000L));
        assertEquals(0L, coordinator.beginPublishing("race", System.currentTimeMillis() + 1000L));
        assertEquals(token, repository.find("race").orElseThrow().getPublishAttempt());
    }

    private CloudOutboxMessage message(String messageId, String localDeviceId) {
        ReportData data = reportData("cloud-" + localDeviceId);
        data.addMetadata(MessageConstant.FIELD_MESSAGE_ID, messageId);
        return new CloudOutboxMessage(
                messageId,
                localDeviceId,
                "pk-1",
                data.getDeviceId(),
                "gateway-1",
                1L,
                10L,
                20L,
                System.currentTimeMillis(),
                System.currentTimeMillis(),
                0,
                CloudOutboxStatus.PENDING,
                null,
                CloudOutboxMessage.ReportDataSnapshot.from(data),
                null);
    }

    private ReportData reportData(String cloudDeviceName) {
        ReportData data = new ReportData();
        data.setDeviceId(cloudDeviceName);
        data.setPointCode("p1");
        data.setTimestamp(System.currentTimeMillis());
        data.addMetadata(CloudOutboxMetadataKeys.PRODUCT_KEY, "pk-1");
        data.addMetadata(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID, "gateway-1");
        data.addProperty("temperature", 20, data.getTimestamp(), "GOOD");
        return data;
    }

    private static final class InMemoryRepository implements CloudOutboxRepository {

        private final Map<String, CloudOutboxMessage> messages = new ConcurrentHashMap<>();

        @Override
        public synchronized CloudOutboxMessage saveIfAbsent(CloudOutboxMessage message, long leaseUntil) {
            message.setNextAttemptAt(leaseUntil);
            return messages.computeIfAbsent(message.getMessageId(), key -> message.copyState()).copyState();
        }

        @Override
        public synchronized Optional<CloudOutboxMessage> find(String messageId) {
            return Optional.ofNullable(messages.get(messageId)).map(CloudOutboxMessage::copyState);
        }

        @Override
        public synchronized List<CloudOutboxMessage> claimDue(long now, int limit, long leaseUntil) {
            List<CloudOutboxMessage> due = new ArrayList<>();
            messages.values().stream()
                    .filter(message -> message.getStatus() != CloudOutboxStatus.ISOLATED)
                    .filter(message -> message.getNextAttemptAt() <= now)
                    .sorted(Comparator.comparingLong(CloudOutboxMessage::getCreatedAt))
                    .limit(limit)
                    .forEach(message -> {
                        message.setNextAttemptAt(leaseUntil);
                        message.setRevision(message.getRevision() + 1);
                        due.add(message.copyState());
                    });
            return due;
        }

        @Override
        public synchronized boolean compareAndSet(CloudOutboxMessage expected, CloudOutboxMessage next) {
            CloudOutboxMessage current = messages.get(expected.getMessageId());
            if (current == null || current.getStatus() != expected.getStatus()
                    || current.getRevision() != expected.getRevision()) return false;
            next.setRevision(expected.getRevision() + 1);
            messages.put(next.getMessageId(), next.copyState());
            return true;
        }

        @Override
        public synchronized boolean complete(CloudOutboxMessage expected, java.util.Set<String> deferredDevices) {
            if (deferredDevices.stream().anyMatch(device -> !hasOtherPendingForDevice(device, expected.getMessageId()))) return false;
            CloudOutboxMessage current = messages.get(expected.getMessageId());
            if (current == null || current.getStatus() != CloudOutboxStatus.COMMITTING
                    || expected.getStatus() != current.getStatus()
                    || current.getRevision() != expected.getRevision()) return false;
            messages.remove(expected.getMessageId());
            return true;
        }

        private synchronized void forceDue(String messageId) {
            messages.get(messageId).setNextAttemptAt(0L);
        }

        @Override
        public long countPending() {
            return messages.values().stream()
                    .filter(message -> message.getStatus() != CloudOutboxStatus.ISOLATED)
                    .count();
        }

        @Override
        public long countIsolated() {
            return messages.values().stream()
                    .filter(message -> message.getStatus() == CloudOutboxStatus.ISOLATED)
                    .count();
        }

        @Override
        public long oldestCreatedAt() {
            return messages.values().stream()
                    .mapToLong(CloudOutboxMessage::getCreatedAt)
                    .min()
                    .orElse(0L);
        }

        @Override
        public boolean hasPendingForDevice(String localDeviceId) {
            return messages.values().stream()
                    .flatMap(message -> message.resolveCommits().stream())
                    .anyMatch(commit -> localDeviceId.equals(commit.getLocalDeviceId()));
        }

        @Override
        public synchronized boolean hasOtherPendingForDevice(String localDeviceId, String messageId) {
            return messages.values().stream()
                    .filter(message -> !messageId.equals(message.getMessageId()))
                    .anyMatch(message -> message.containsLocalDevice(localDeviceId));
        }
    }
}
