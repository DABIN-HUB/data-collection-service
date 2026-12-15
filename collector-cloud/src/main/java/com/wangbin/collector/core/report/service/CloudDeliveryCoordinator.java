package com.wangbin.collector.core.report.service;

import com.wangbin.collector.core.report.outbox.CloudReportEvidence.Kind;
import com.wangbin.collector.core.report.outbox.CloudReportEvidence;
import org.springframework.beans.factory.annotation.Autowired;

import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.core.cloud.aggregation.CloudAggregateSnapshot;
import com.wangbin.collector.core.cloud.aggregation.CloudPackReportAssembler;
import com.wangbin.collector.common.domain.cloud.CloudDeviceIdentity;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.model.ReportConfig;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportResult;
import com.wangbin.collector.core.report.outbox.CloudOutboxMetadataKeys;
import com.wangbin.collector.core.report.outbox.CloudOutboxMessage;
import com.wangbin.collector.core.report.outbox.CloudOutboxService;
import com.wangbin.collector.core.report.service.support.GatewayRateLimiter;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/** 编排实际投递、限流与重试；可靠消息的持久状态推进统一委托给 A-01 Outbox。 */
@Slf4j
@Service
class CloudDeliveryCoordinator {
    private CloudReportEvidence evidence;

    /** 可选旁路观察，未装配时保留原投递与查询能力。 */
    @Autowired(required = false)
    void observeWith(CloudReportEvidence evidence) {
        this.evidence = evidence;
    }

    private final ReportManager reportManager;
    private final ReportProperties reportProperties;
    private final ShadowManager shadowManager;
    private final GatewayRateLimiter gatewayRateLimiter;
    private final CloudPackReportAssembler cloudPackReportAssembler;
    private final TaskScheduler taskScheduler;
    @Nullable
    private final CloudOutboxService cloudOutboxService;

    CloudDeliveryCoordinator(ReportManager reportManager, ReportProperties reportProperties,
                             ShadowManager shadowManager, GatewayRateLimiter gatewayRateLimiter,
                             CloudPackReportAssembler cloudPackReportAssembler,
                             @Qualifier("taskScheduler") TaskScheduler taskScheduler,
                             @Nullable CloudOutboxService cloudOutboxService) {
        this.reportManager = reportManager;
        this.reportProperties = reportProperties;
        this.shadowManager = shadowManager;
        this.gatewayRateLimiter = gatewayRateLimiter;
        this.cloudPackReportAssembler = cloudPackReportAssembler;
        this.taskScheduler = taskScheduler;
        this.cloudOutboxService = cloudOutboxService;
    }

    /** 未形成业务消息时只生成决策引用，不把它写入消息或作为重试身份。 */
    void observeDecision(String device, String gateway, boolean filtered) {
        if (evidence != null) evidence.beforeMessage(filtered ? Kind.FILTERED : Kind.NOT_STAGED, device, gateway);
    }

    /** 准备阶段可能已发生部分副作用，不能据异常断言未入队。 */
    void preparationUnknown(String device, String gateway) {
        if (evidence != null) evidence.beforeMessage(Kind.PREPARATION_UNKNOWN, device, gateway);
    }

    private void observeStageFailure(ReportData data, List<String> devices, String gateway) {
        if (evidence == null || !evidence.recording()) return;
        Object id = data.getMetadata().get(MessageConstant.FIELD_MESSAGE_ID);
        if (!(id instanceof String messageId) || messageId.isBlank()) {
            if (devices.isEmpty()) evidence.gap();
            else devices.forEach(device -> preparationUnknown(device, gateway));
        } else {
            evidence.decision(Kind.STAGE_UNKNOWN, messageId, devices, gateway, data.getDeviceId());
        }
    }

    /** 会话仍由刷新协调器持有，投递方只登记分片、查询窗口并通知结果。 */
    interface ChunkProgress {
        String deviceId();
        long windowStart();
        long windowEnd();
        String tryRegisterDispatch(ReportData data);
        boolean shouldRetry(String chunkKey);
        int getAttemptCount(String chunkKey);
        void markFailure();
        void completeIfIdle();
        void completeChunk(boolean scheduledRetry);
    }

    /** 聚合成员的提交快照及本轮会话通知，不向投递方暴露锁或会话索引。 */
    record BatchMember(String deviceId, ReportData snapshot, Runnable release, Runnable retry) {
    }

    /** 返回该批候选是否已经由本轮批量路径接管。 */
    boolean dispatchBatch(ReportData aggregatedData, ReportConfig reportConfig, String gatewayDeviceId,
                          List<BatchMember> members) {
        aggregatedData.addMetadata(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID, gatewayDeviceId);
        aggregatedData.attachSources(members.stream()
                .flatMap(member -> member.snapshot().acquisitionSources().stream()
                        .filter(source -> source.localDeviceId().equals(member.deviceId())))
                .distinct().toList());
        String outboxMessageId = null;
        if (outboxRequested()) {
            try {
                requireOutbox();
                List<CloudOutboxMessage.CloudOutboxCommit> commits =
                        new ArrayList<>(members.size());
                long now = System.currentTimeMillis();
                for (BatchMember candidate : members) {
                    CloudOutboxMessage.CloudOutboxCommit commit = new CloudOutboxMessage.CloudOutboxCommit(
                            candidate.deviceId(),
                            metadataLong(candidate.snapshot(), CloudOutboxMetadataKeys.SHADOW_VERSION),
                            now - reportProperties.getIntervalMs(),
                            now,
                            new LinkedHashMap<>(candidate.snapshot().getProperties()));
                    commit.setShadowCreatedAt(metadataLong(candidate.snapshot(), CloudOutboxMetadataKeys.SHADOW_CREATED_AT));
                    commit.setShadowLifecycleId((String) candidate.snapshot().getMetadata().get(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID));
                    commits.add(commit);
                }
                outboxMessageId = cloudOutboxService.stageBatch(commits, aggregatedData);
                if (outboxMessageId == null) {
                    throw new IllegalStateException("可靠上报未持久化，不允许直接发送");
                }
            } catch (RuntimeException exception) {
                observeStageFailure(aggregatedData, members.stream().map(BatchMember::deviceId).toList(), gatewayDeviceId);
                log.error("持久化多设备聚合上报失败，本次不发送，网关设备={}，异常类型={}",
                        gatewayDeviceId, exception.getClass().getSimpleName());
                members.forEach(candidate -> candidate.release().run());
                return true;
            }
        }
        if (!gatewayRateLimiter.tryAcquire(false)) {
            members.forEach(candidate -> candidate.release().run());
            return outboxMessageId != null;
        }

        CloudOutboxService.PublishingAttempt publishing;
        try {
            publishing = beginOutboxPublishing(outboxMessageId, reportConfig);
        } catch (RuntimeException exception) {
            members.forEach(candidate -> candidate.release().run());
            log.warn("聚合消息领取失败，等待持久恢复", exception);
            return true;
        }
        if (outboxMessageId != null && publishing == null) {
            members.forEach(candidate -> candidate.release().run());
            return true;
        }
        long publishAttempt = publishing == null ? 0L : publishing.token();
        CompletableFuture<ReportResult> future = reportSafely(aggregatedData, reportConfig, publishing);
        String stagedMessageId = outboxMessageId;
        future.whenComplete((result, throwable) ->
                handleBatchFlushResult(aggregatedData, members, result, throwable,
                        reportConfig, stagedMessageId, publishAttempt));
        return true;
    }

    private void handleBatchFlushResult(ReportData batchData,
                                        List<BatchMember> candidates,
                                        ReportResult result,
                                        Throwable throwable,
                                        ReportConfig config,
                                        String outboxMessageId,
                                        long publishAttempt) {
        if (outboxMessageId != null) {
            try {
                handleReliablePublishResult(outboxMessageId, publishAttempt, result, throwable);
            } finally {
                candidates.forEach(candidate -> candidate.release().run());
            }
            return;
        }
        boolean success = throwable == null && result != null && result.isSuccess();
        long now = System.currentTimeMillis();
        if (throwable != null) {
            log.error("发送网关属性包失败:{} -> {}", batchData.getPointCode(),
                    config.getTargetId(), throwable);
        } else if (!success) {
            log.warn("网关 属性包 被拒绝:{} -> {}, 错误={}",
                    batchData.getPointCode(), config.getTargetId(),
                    result != null ? result.getErrorMessage() : "unknown");
        }

        for (BatchMember candidate : candidates) {
            if (success) {
                shadowManager.markReportedValuesChunk(candidate.deviceId(), candidate.snapshot().getProperties());
                shadowManager.markReportedWindowCommitted(candidate.deviceId(), now - reportProperties.getIntervalMs(), now);
            } else {
                scheduleBatchFallbackRetry(candidate.retry());
            }
            candidate.release().run();
        }
    }
    private void scheduleBatchFallbackRetry(Runnable retry) {
        long delayMillis = computeRetryDelayMillis(0);
        taskScheduler.schedule(retry, Instant.now().plusMillis(delayMillis));
    }
    CloudDeviceIdentity resolveGatewayCloudIdentity(ReportConfig config, String gatewayDeviceId) {
        String productKey = config.getStringParam("gatewayProductKey");
        if (productKey == null || productKey.isBlank()) {
            productKey = gatewayProductKey();
        }
        String deviceName = config.getStringParam("gatewayDeviceName");
        if (deviceName == null || deviceName.isBlank()) {
            deviceName = gatewayDeviceId;
        }
        return CloudDeviceIdentity.of(productKey, deviceName);
    }
    private String gatewayProductKey() {
        ReportProperties.Mqtt mqtt = reportProperties.getMqtt();
        if (mqtt == null || mqtt.getGatewayProductKey() == null) {
            return "";
        }
        return mqtt.getGatewayProductKey();
    }
    boolean shouldUseGatewayTopicForSubDevice(ReportData snapshot,
                                                      ReportConfig reportConfig,
                                                      String gatewayDeviceId) {
        if (reportProperties.getCloud().isSubDeviceTopicProxyEnabled()) {
            return false;
        }
        CloudDeviceIdentity gatewayIdentity = resolveGatewayCloudIdentity(reportConfig, gatewayDeviceId);
        CloudDeviceIdentity reportIdentity = resolveReportIdentity(snapshot);
        return gatewayIdentity.valid()
                && reportIdentity.valid()
                && !gatewayIdentity.equals(reportIdentity);
    }

    ReportData buildSingleSubDevicePack(ReportData snapshot,
                                                ReportConfig reportConfig,
                                                String gatewayDeviceId) {
        CloudAggregateSnapshot aggregateSnapshot = snapshotToAggregateSnapshot(snapshot);
        if (aggregateSnapshot == null) {
            return null;
        }
        ReportData pack = cloudPackReportAssembler.assemble(
                resolveGatewayCloudIdentity(reportConfig, gatewayDeviceId),
                gatewayDeviceId,
                List.of(aggregateSnapshot)
        );
        if (pack != null) pack.attachSources(snapshot.acquisitionSources());
        return pack;
    }

    private CloudAggregateSnapshot snapshotToAggregateSnapshot(ReportData snapshot) {
        CloudDeviceIdentity identity = resolveReportIdentity(snapshot);
        if (!identity.valid() || (!snapshot.hasProperties() && !snapshot.hasEvents())) {
            return null;
        }
        String aggregateTargetId = Optional.ofNullable(snapshot.getMetadata().get("shadowKey"))
                .map(String::valueOf)
                .orElse(snapshot.getDeviceId());
        return new CloudAggregateSnapshot(
                aggregateTargetId,
                identity,
                MessageConstant.MESSAGE_TYPE_EVENT_POST.equals(snapshot.getMethod())
                        ? Map.of()
                        : snapshot.getProperties(),
                snapshot.getPropertyTs(),
                snapshot.getPropertyQuality(),
                snapshot.getPropertyMetadata(),
                snapshot.getEvents()
        );
    }

    private CloudDeviceIdentity resolveReportIdentity(ReportData data) {
        if (data == null) {
            return CloudDeviceIdentity.of(null, null);
        }
        Object productKey = data.getMetadata().get("productKey");
        return CloudDeviceIdentity.of(productKey != null ? String.valueOf(productKey) : null, data.getDeviceId());
    }
    void prepareGatewayPack(ReportData snapshot, ReportData propertyPack) {
        // property pack 的 MQTT payload 来自 metadata.propertyPack；这里的 properties 仅用于本地影子提交。
        snapshot.getProperties().forEach((field, value) -> propertyPack.addProperty(
                field,
                value,
                snapshot.getPropertyTs().getOrDefault(field, snapshot.getTimestamp()),
                snapshot.getPropertyQuality().get(field),
                snapshot.getPropertyMetadata().get(field)
        ));
        if (outboxRequested()) {
            propertyPack.addMetadata(CloudOutboxMetadataKeys.SHADOW_VERSION,
                    metadataLong(snapshot, CloudOutboxMetadataKeys.SHADOW_VERSION));
            propertyPack.addMetadata(CloudOutboxMetadataKeys.SHADOW_CREATED_AT,
                    metadataLong(snapshot, CloudOutboxMetadataKeys.SHADOW_CREATED_AT));
            propertyPack.addMetadata(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID,
                    snapshot.getMetadata().get(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID));
        }
    }

    void dispatch(ReportData data,
                          ReportConfig config,
                          boolean highPriority,
                          ChunkProgress tracker,
                          int attempt) {
        String chunkKey = tracker != null ? tracker.tryRegisterDispatch(data) : null;
        if (tracker != null && chunkKey == null) {
            observeDecision(tracker.deviceId(), gatewayOf(data), false);
            tracker.markFailure();
            log.warn("跳过分片分发，原因=待处理数量达到上限, 设备={}, 点位={}",
                    data.getDeviceId(), data.getPointCode());
            tracker.completeIfIdle();
            return;
        }
        String outboxMessageId;
        try {
            outboxMessageId = stageOutbox(data, tracker);
        } catch (RuntimeException exception) {
            String localDevice = resolveLocalDeviceId(data, tracker);
            observeStageFailure(data, localDevice == null ? List.of() : List.of(localDevice), gatewayOf(data));
            log.error("持久化云端上报消息失败，本次不发送，设备={}，异常类型={}",
                    localDevice, exception.getClass().getSimpleName());
            if (tracker != null) {
                tracker.markFailure();
                tracker.completeChunk(false);
            }
            return;
        }
        if (!gatewayRateLimiter.tryAcquire(highPriority)) {
            log.warn("网关限流丢弃本次上报:{} -> {}", data.getPointCode(), config.getTargetId());
            if (outboxMessageId != null) {
                finishReliableChunk(tracker);
                return;
            }
            handleChunkResult(data, null, null, tracker, chunkKey, config, highPriority, attempt);
            return;
        }

        CloudOutboxService.PublishingAttempt publishing;
        try {
            publishing = beginOutboxPublishing(outboxMessageId, config);
        } catch (RuntimeException exception) {
            log.warn("持久消息领取失败，等待恢复", exception);
            finishReliableChunk(tracker);
            return;
        }
        if (outboxMessageId != null && publishing == null) {
            if (tracker != null) {
                tracker.markFailure();
                tracker.completeChunk(false);
            }
            return;
        }
        long publishAttempt = publishing == null ? 0L : publishing.token();
        CompletableFuture<ReportResult> future = reportSafely(data, config, publishing);
        future.whenComplete((result, throwable) ->
                handleChunkResult(data, result, throwable, tracker, chunkKey, config,
                        highPriority, attempt, outboxMessageId, publishAttempt));
    }

    private void handleChunkResult(ReportData data,
                                   ReportResult result,
                                   Throwable throwable,
                                   ChunkProgress tracker,
                                   String chunkKey,
                                   ReportConfig config,
                                   boolean highPriority,
                                   int attempt) {
        handleChunkResult(data, result, throwable, tracker, chunkKey, config,
                highPriority, attempt, null, 0L);
    }

    private void handleChunkResult(ReportData data,
                                   ReportResult result,
                                   Throwable throwable,
                                   ChunkProgress tracker,
                                   String chunkKey,
                                   ReportConfig config,
                                   boolean highPriority,
                                   int attempt,
                                   String outboxMessageId,
                                   long publishAttempt) {
        if (outboxMessageId != null) {
            try {
                handleReliablePublishResult(outboxMessageId, publishAttempt, result, throwable);
            } finally {
                finishReliableChunk(tracker);
            }
            return;
        }
        if (tracker == null) {
            return;
        }

        boolean success = throwable == null && result != null && result.isSuccess();
        boolean deferred = result != null && result.deferred();
        boolean retryable = isRetryableResult(result, throwable);
        boolean scheduledRetry = false;

        if (throwable != null) {
            log.error("发送遥测失败:{} -> {}", data.getPointCode(), config.getTargetId(), throwable);
        } else if (result != null && !result.isSuccess() && !deferred) {
            log.warn("上报被拒绝:{} -> {}, 错误={}",
                    data.getPointCode(), config.getTargetId(), result.getErrorMessage());
        }

        if (deferred) {
            if (chunkKey != null && tracker.shouldRetry(chunkKey)) {
                scheduledRetry = true;
                log.warn("延迟上报重试：设备={}, 键={}, 重试次数={} / {}",
                        tracker.deviceId(), chunkKey, tracker.getAttemptCount(chunkKey), reportProperties.getRetryTimes());
                scheduleDeferredRetry(data, config, highPriority, tracker, attempt);
            } else {
                tracker.markFailure();
                log.warn("延迟上报重试已耗尽：设备={}, 键={}, 最大重试次数={}",
                        tracker.deviceId(), chunkKey, reportProperties.getRetryTimes());
            }
        } else if (success) {
            shadowManager.markReportedValuesChunk(tracker.deviceId(), data.getProperties());
        } else if (chunkKey != null && retryable && tracker.shouldRetry(chunkKey)) {
            scheduledRetry = true;
            log.warn("分片重试：设备={}, 键={}, 重试次数={} / {}",
                    tracker.deviceId(), chunkKey, tracker.getAttemptCount(chunkKey), reportProperties.getRetryTimes());
            scheduleChunkRetry(data, config, highPriority, tracker, attempt + 1);
        } else {
            tracker.markFailure();
        }

        tracker.completeChunk(scheduledRetry);
    }

    private String stageOutbox(ReportData data, ChunkProgress tracker) {
        if (!outboxRequested()) {
            data.getMetadata().remove(CloudOutboxMetadataKeys.SHADOW_CREATED_AT);
            data.getMetadata().remove(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID);
            return null;
        }
        requireOutbox();
        String localDeviceId = resolveLocalDeviceId(data, tracker);
        long shadowVersion = metadataLong(data, CloudOutboxMetadataKeys.SHADOW_VERSION);
        long windowStart = tracker != null ? tracker.windowStart() : data.getTimestamp();
        long windowEnd = tracker != null ? tracker.windowEnd() : data.getTimestamp();
        String messageId = cloudOutboxService.stage(localDeviceId, shadowVersion, windowStart, windowEnd, data);
        if (messageId == null) {
            throw new IllegalStateException("可靠上报未持久化，不允许直接发送");
        }
        return messageId;
    }

    /**
     * 真实发送前先推进发件箱状态，使快速 ACK 有持久状态可以匹配。
     */
    private CloudOutboxService.PublishingAttempt beginOutboxPublishing(String outboxMessageId, ReportConfig config) {
        return outboxMessageId == null ? null : cloudOutboxService.beginPublishing(outboxMessageId, config).orElse(null);
    }

    private CompletableFuture<ReportResult> reportSafely(ReportData data, ReportConfig config,
                                                          CloudOutboxService.PublishingAttempt publishing) {
        try {
            // 聚合和单条首发必须与发件箱恢复投递使用相同的单次语义及持久快照。
            return reportManager.reportAsync(publishing == null ? data : publishing.data(), config);
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    boolean outboxRequested() {
        return reportProperties != null && reportProperties.mqttEnabled() && reportProperties.getOutbox().isEnabled();
    }

    private void requireOutbox() {
        if (cloudOutboxService == null || !cloudOutboxService.isEnabled()) {
            throw new IllegalStateException("可靠发件箱不可用，不允许降级直接上报");
        }
    }

    /** 可靠消息的重试和影子提交只归 Outbox；本地跟踪器只负责释放本轮会话。 */
    private void finishReliableChunk(ChunkProgress tracker) {
        if (tracker != null) {
            tracker.markFailure();
            tracker.completeChunk(false);
        }
    }

    private String gatewayOf(ReportData data) {
        Object value = data.getMetadata().get(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID);
        return value instanceof String id ? id : null;
    }

    private String resolveLocalDeviceId(ReportData data, ChunkProgress tracker) {
        if (tracker != null) {
            return tracker.deviceId();
        }
        Object value = data.getMetadata().get(CloudOutboxMetadataKeys.RAW_DEVICE_ID);
        return value == null ? null : String.valueOf(value);
    }

    private long metadataLong(ReportData data, String key) {
        Object value = data.getMetadata().get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? 0L : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private void scheduleDeferredRetry(ReportData data,
                                       ReportConfig config,
                                       boolean highPriority,
                                       ChunkProgress tracker,
                                       int attempt) {
        long delayMillis = Math.max(2000L, computeRetryDelayMillis(attempt + 1));
        taskScheduler.schedule(() -> dispatch(data, config, highPriority, tracker, attempt + 1),
                Instant.now().plusMillis(delayMillis));
        log.debug("延迟 重试 已调度 设备={} 点位={} 延迟={}ms",
                data.getDeviceId(), data.getPointCode(), delayMillis);
    }

    private void scheduleChunkRetry(ReportData data,
                                    ReportConfig config,
                                    boolean highPriority,
                                    ChunkProgress tracker,
                                    int attempt) {
        long delayMillis = computeRetryDelayMillis(attempt);
        taskScheduler.schedule(() -> dispatch(data, config, highPriority, tracker, attempt),
                Instant.now().plusMillis(delayMillis));
    }

    private boolean isRetryableResult(ReportResult result, Throwable throwable) {
        if (throwable != null || result == null || result.deferred()) {
            return true;
        }
        Map<String, Object> metadata = result.getMetadata();
        if (metadata == null || metadata.isEmpty()) {
            return false;
        }
        Object retryable = metadata.get("retryable");
        if (retryable instanceof Boolean bool) {
            return bool;
        }
        if (retryable instanceof String text) {
            return Boolean.parseBoolean(text);
        }
        return false;
    }

    private long computeRetryDelayMillis(int attempt) {
        long base = Math.max(100L, reportProperties.getRetryBackoffMs());
        long max = Math.max(base, reportProperties.getMaxRetryBackoffMs());
        int normalizedAttempt = Math.max(0, attempt);
        long multiplier = 1L << Math.min(normalizedAttempt, 10);
        long delay = Math.min(max, base * multiplier);
        if (reportProperties.isRetryJitterEnabled() && delay > 1) {
            long jitter = Math.max(1L, delay / 10L);
            delay = Math.min(max, delay - jitter + ThreadLocalRandom.current().nextLong(jitter * 2L));
        }
        return delay;
    }

    void dispatchEvent(ReportData data, ReportConfig config, String gatewayDeviceId) {
        if (shouldUseGatewayTopicForSubDevice(data, config, gatewayDeviceId)) {
            ReportData propertyPack = buildSingleSubDevicePack(data, config, gatewayDeviceId);
            if (propertyPack != null) {
                dispatch(propertyPack, config, true, null, 0);
                return;
            }
        }
        dispatch(data, config, true, null, 0);
    }

    private void handleReliablePublishResult(String messageId, long attempt, ReportResult result, Throwable throwable) {
        try {
            cloudOutboxService.handlePublishResult(messageId, attempt, result, throwable);
        } catch (RuntimeException exception) {
            log.error("上报本地状态推进失败，消息保留待恢复，消息={}", messageId, exception);
        }
    }
}
