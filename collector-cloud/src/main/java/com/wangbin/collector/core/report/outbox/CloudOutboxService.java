package com.wangbin.collector.core.report.outbox;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wangbin.collector.core.report.model.ReportData.AcquisitionSource;
import com.wangbin.collector.core.report.outbox.CloudReportEvidence.Kind;
import org.springframework.beans.factory.annotation.Autowired;

import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.core.cloud.config.CloudAckCommitMode;
import com.wangbin.collector.core.cloud.config.CloudAckOptions;
import com.wangbin.collector.core.cloud.service.CloudReportTargetContext;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.model.ReportConfig;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportResult;
import com.wangbin.collector.core.report.service.ReportManager;
import com.wangbin.collector.core.report.service.support.ReportConfigProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 云端上报持久化发件箱服务。
 */
@Slf4j
@Service
public class CloudOutboxService {

    /** 仅保留本进程近期已入队消息的设备归属。按成员而非按批计费，不缓存载荷或运行窗口。 */
    private static final int SOURCE_LIMIT = 4096;
    private record SourceKey(String messageId, long createdAt, String localDeviceId, long snapshotAt) {
        private static SourceKey of(CloudOutboxMessage message) {
            return new SourceKey(message.getMessageId(), message.getCreatedAt(), message.getLocalDeviceId(),
                    message.getReportData().getTimestamp());
        }
    }
    private final Cache<SourceKey, List<AcquisitionSource>> sources = Caffeine.newBuilder()
            .executor(Runnable::run).maximumWeight(SOURCE_LIMIT)
            .weigher((SourceKey key, List<AcquisitionSource> owners) -> owners.size()).build();

    private CloudReportEvidence evidence;

    /** 可选旁路观察，未装配时保留原投递与查询能力。 */
    @Autowired(required = false)
    void observeWith(CloudReportEvidence evidence) {
        this.evidence = evidence;
    }

    private final CloudOutboxRepository repository;
    private final CloudOutboxCoordinator coordinator;
    private final ReportManager reportManager;
    private final ReportConfigProvider reportConfigProvider;
    private final ReportProperties reportProperties;

    /**
     * 创建当前组件实例。
     */
    public CloudOutboxService(CloudOutboxRepository repository,
                              CloudOutboxCoordinator coordinator,
                              ReportManager reportManager,
                              ReportConfigProvider reportConfigProvider,
                              ReportProperties reportProperties) {
        this.repository = repository;
        this.coordinator = coordinator;
        this.reportManager = reportManager;
        this.reportConfigProvider = reportConfigProvider;
        this.reportProperties = reportProperties;
    }

    /**
     * 执行当前业务逻辑。
     */
    public String stage(String localDeviceId,
                        long shadowVersion,
                        long windowStart,
                        long windowEnd,
                        ReportData data) {
        long shadowCreatedAt = extractShadowCreatedAt(data);
        String shadowLifecycleId = extractShadowLifecycleId(data);
        if (!enabled()) {
            return null;
        }
        requireReliableCommit();
        validate(localDeviceId, data);
        String messageId = ensureMessageId(data);
        long now = System.currentTimeMillis();
        Map<String, Object> metadata = data.getMetadata();
        CloudOutboxMessage message = new CloudOutboxMessage(
                messageId,
                localDeviceId,
                String.valueOf(metadata.get(CloudOutboxMetadataKeys.PRODUCT_KEY)),
                data.getDeviceId(),
                String.valueOf(metadata.get(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID)),
                shadowVersion,
                windowStart,
                windowEnd,
                now,
                now + leaseMs(),
                0,
                CloudOutboxStatus.PENDING,
                null,
                CloudOutboxMessage.ReportDataSnapshot.from(data),
                null);
        message.setShadowCreatedAt(shadowCreatedAt);
        message.setShadowLifecycleId(shadowLifecycleId);
        return stageObserved(message, now + leaseMs(), data);
    }

    /**
     * 执行当前业务逻辑。
     */
    public String stageBatch(List<CloudOutboxMessage.CloudOutboxCommit> commits,
                             ReportData data) {
        extractShadowCreatedAt(data);
        extractShadowLifecycleId(data);
        if (!enabled()) {
            return null;
        }
        requireReliableCommit();
        if (commits == null || commits.size() < 2 || data == null) {
            throw new IllegalArgumentException("聚合发件箱消息至少需要两个设备提交项");
        }
        for (CloudOutboxMessage.CloudOutboxCommit commit : commits) {
            if (commit == null || commit.getLocalDeviceId() == null
                    || commit.getLocalDeviceId().isBlank()) {
                throw new IllegalArgumentException("聚合发件箱提交项缺少本地设备ID");
            }
        }
        Object productKey = data.getMetadata().get(CloudOutboxMetadataKeys.PRODUCT_KEY);
        Object gatewayDeviceId = data.getMetadata().get(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID);
        if (productKey == null || String.valueOf(productKey).isBlank()
                || gatewayDeviceId == null || String.valueOf(gatewayDeviceId).isBlank()) {
            throw new IllegalArgumentException("聚合发件箱消息缺少网关云身份");
        }
        String messageId = ensureMessageId(data);
        long now = System.currentTimeMillis();
        CloudOutboxMessage message = new CloudOutboxMessage(
                messageId,
                commits.get(0).getLocalDeviceId(),
                String.valueOf(productKey),
                data.getDeviceId(),
                String.valueOf(gatewayDeviceId),
                0L,
                0L,
                0L,
                now,
                now + leaseMs(),
                0,
                CloudOutboxStatus.PENDING,
                null,
                CloudOutboxMessage.ReportDataSnapshot.from(data),
                List.copyOf(commits));
        return stageObserved(message, now + leaseMs(), data);
    }

    /** 返回本次持久发布尝试的令牌，零表示不允许发布。 */
    public long beginPublishing(String messageId) {
        if (!enabled() || messageId == null) return 0L;
        return coordinator.beginPublishing(messageId, System.currentTimeMillis() + leaseMs());
    }

    /** 立即发布也使用原子推进时读取的持久报文，而非调用者的可变原始对象。 */
    public Optional<PublishingAttempt> beginPublishing(String messageId, ReportConfig config) {
        if (!enabled() || messageId == null) return Optional.empty();
        CloudOutboxMessage message = repository.find(messageId).orElse(null);
        if (message == null || message.getReportData() == null) return Optional.empty();
        ReportData data = restoreReport(message);
        long attempt = coordinator.beginPublishing(message, System.currentTimeMillis() + leaseMs(), commitMode(config));
        return attempt > 0 ? Optional.of(new PublishingAttempt(attempt, data)) : Optional.empty();
    }

    /** 首发与恢复投递只能使用已领取的尝试号和为该次投递单独恢复的快照。 */
    public record PublishingAttempt(long token, ReportData data) {
        public PublishingAttempt {
            if (token <= 0L || data == null) throw new IllegalArgumentException("缺少有效的发布尝试或上报快照");
            data.requireSingleAttempt();
        }
    }

    private CloudAckCommitMode commitMode(ReportConfig config) {
        Object raw = config == null ? null : config.getParam("cloudTargetContext");
        return raw instanceof CloudReportTargetContext context ? context.ackOptions().commitMode()
                : CloudAckOptions.defaults().commitMode();
    }

    public void handlePublishResult(String messageId, long publishAttempt, ReportResult result, Throwable throwable) {
        if (messageId != null && publishAttempt > 0) {
            coordinator.handlePublishResult(messageId, publishAttempt, result, throwable);
        }
    }

    public boolean isReliableCommitAvailable() {
        return enabled() && coordinator.isReliableCommitAvailable();
    }

    private String stageObserved(CloudOutboxMessage message, long leaseUntil, ReportData data) {
        if (evidence != null) evidence.message(message.getCommits() == null ? Kind.EXPECTED : Kind.AGGREGATED, message);
        try {
            CloudOutboxMessage stored = repository.saveIfAbsent(message, leaseUntil);
            if (evidence != null) evidence.message(Kind.QUEUED, stored);
            rememberSources(message, stored, data);
            return stored.getMessageId();
        } catch (RuntimeException failure) {
            // 超时不能证明 Redis 未执行。保留原身份和未确认状态，不另起投递。
            if (evidence != null) evidence.message(Kind.STAGE_UNKNOWN, message);
            throw failure;
        }
    }

    private void rememberSources(CloudOutboxMessage proposed, CloudOutboxMessage stored, ReportData data) {
        try {
            List<AcquisitionSource> owners = data.acquisitionSources();
            if (owners.isEmpty() || !SourceKey.of(proposed).equals(SourceKey.of(stored)) || stored.getRevision() != 0
                    || stored.getStatus() != CloudOutboxStatus.PENDING || stored.getPublishAttempt() != 0) return;
            sources.asMap().putIfAbsent(SourceKey.of(stored), owners);
        } catch (RuntimeException unavailable) {
            // 入队已完成，观测失败不能向调用方返回持久化失败。
        }
    }

    /** 首发和恢复使用同一份原始归属；进程重启、淘汰或历史消息一律不反查当前设备。 */
    private ReportData restoreReport(CloudOutboxMessage message) {
        ReportData data = message.toReportData();
        if (data == null) return null;
        try {
            List<AcquisitionSource> owners = sources.getIfPresent(SourceKey.of(message));
            if (owners != null) data.attachSources(owners);
        } catch (RuntimeException unavailable) {
            // 只缺少本次诊断，不改变原始快照或领取行为。
        }
        return data;
    }

    private void requireReliableCommit() {
        if (!coordinator.isReliableCommitAvailable()) {
            throw new IllegalStateException("可靠发件箱已启用，但持久影子提交能力不可用");
        }
    }

    private long extractShadowCreatedAt(ReportData data) {
        if (data == null) return 0L;
        Object identity = data.getMetadata().remove(CloudOutboxMetadataKeys.SHADOW_CREATED_AT);
        return identity instanceof Number number ? number.longValue() : 0L;
    }

    private String extractShadowLifecycleId(ReportData data) {
        if (data == null) return null;
        Object identity = data.getMetadata().remove(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID);
        return identity instanceof String text && !text.isBlank() ? text : null;
    }

    public boolean isAwaitingAck(ReportResult result) {
        return enabled() && coordinator.isAwaitingAck(result);
    }

    public long getPendingCount() {
        if (!enabled()) {
            return 0L;
        }
        try {
            return repository.countPending();
        } catch (RuntimeException exception) {
            log.debug("读取云端发件箱待发送数量失败", exception);
            return -1L;
        }
    }

    public long getOldestMessageAgeMillis() {
        if (!enabled()) {
            return 0L;
        }
        long createdAt;
        try {
            createdAt = repository.oldestCreatedAt();
        } catch (RuntimeException exception) {
            log.debug("读取云端发件箱最老消息时间失败", exception);
            return -1L;
        }
        return createdAt <= 0L ? 0L : Math.max(0L, System.currentTimeMillis() - createdAt);
    }

    public long getIsolatedCount() {
        if (!enabled()) {
            return 0L;
        }
        try {
            return repository.countIsolated();
        } catch (RuntimeException exception) {
            log.debug("读取云端发件箱隔离数量失败", exception);
            return -1L;
        }
    }

    public boolean isEnabled() {
        return enabled();
    }

    public Optional<CloudOutboxMessage> find(String messageId) {
        return !enabled() ? Optional.empty() : repository.find(messageId);
    }

    public List<CloudOutboxMessage> list(CloudOutboxStatus status, String localDeviceId, int limit) {
        return !enabled() ? List.of() : repository.list(status, localDeviceId, Math.min(200, Math.max(1, limit)));
    }

    public boolean replay(String messageId) {
        if (!enabled()) return false;
        CloudOutboxMessage current = repository.find(messageId).orElse(null);
        if (current == null || current.getStatus() != CloudOutboxStatus.ISOLATED) return false;
        CloudOutboxMessage pending = current.copyState();
        pending.setStatus(CloudOutboxStatus.PENDING);
        pending.setNextAttemptAt(System.currentTimeMillis());
        pending.setLastError(null);
        boolean changed = repository.compareAndSet(current, pending);
        if (changed && evidence != null) evidence.message(Kind.REPLAY, pending);
        return changed;
    }

    public void flush() {
        dispatchDueMessages();
    }


    /**
     * 返回发件箱轻量监控快照，一次调用内完成 enabled/backlog/isolation/oldest 读取。
     */
    public CloudOutboxSnapshot snapshot() {
        boolean currentEnabled = enabled();
        if (!currentEnabled) {
            return new CloudOutboxSnapshot(false, 0L, 0L, 0L);
        }
        return new CloudOutboxSnapshot(true, getPendingCount(), getIsolatedCount(), getOldestMessageAgeMillis(),
                isReliableCommitAvailable());
    }

    @Scheduled(fixedDelayString = "${collector.report.outbox.poll-interval-ms:1000}",
            initialDelayString = "${collector.report.outbox.poll-interval-ms:1000}")
    /**
     * 处理当前业务流程。
     */
    public void dispatchDueMessages() {
        if (!isReliableCommitAvailable()) return;
        long now = System.currentTimeMillis();
        List<CloudOutboxMessage> messages = repository.claimDue(now,
                Math.max(1, reportProperties.getOutbox().getClaimBatchSize()), now + leaseMs());
        for (CloudOutboxMessage message : messages) {
            try {
                dispatch(message);
            } catch (RuntimeException exception) {
                log.warn("发件箱消息调度失败，保留持久状态等待恢复，消息={}，异常类型={}",
                        message.getMessageId(), exception.getClass().getSimpleName());
            }
        }
    }

    private void dispatch(CloudOutboxMessage message) {
        if (message.getStatus() == CloudOutboxStatus.COMMITTING) {
            coordinator.recoverCommit(message);
            return;
        }
        if (message.getStatus() == CloudOutboxStatus.PUBLISHING || message.getStatus() == CloudOutboxStatus.WAITING_ACK) {
            coordinator.recoverExpiredAttempt(message);
            return;
        }
        ReportConfig config = reportConfigProvider.getConfig(message.getGatewayDeviceId());
        if (config == null || !config.validate()) {
            coordinator.markWaitingConfig(message);
            return;
        }
        ReportData data = restoreReport(message);
        if (data == null) {
            coordinator.failClaimed(message, "发件箱消息缺少上报快照");
            return;
        }
        long attempt = coordinator.beginPublishing(message, System.currentTimeMillis() + leaseMs(), commitMode(config));
        if (attempt <= 0L) return;
        try {
            PublishingAttempt publishing = new PublishingAttempt(attempt, data);
            reportManager.reportAsync(publishing.data(), config).whenComplete((result, throwable) ->
                    coordinator.handlePublishResult(message.getMessageId(), attempt, result, throwable));
        } catch (RuntimeException exception) {
            coordinator.handlePublishResult(message.getMessageId(), attempt, null, exception);
        }
    }

    /**
     * 校验业务条件和参数边界。
     */
    private String ensureMessageId(ReportData data) {
        Object existing = data.getMetadata().get(MessageConstant.FIELD_MESSAGE_ID);
        if (existing != null && !String.valueOf(existing).isBlank()) {
            return String.valueOf(existing);
        }
        String messageId = UUID.randomUUID().toString();
        data.addMetadata(MessageConstant.FIELD_MESSAGE_ID, messageId);
        return messageId;
    }

    /**
     * 校验业务条件和参数边界。
     */
    private void validate(String localDeviceId, ReportData data) {
        if (localDeviceId == null || localDeviceId.isBlank() || data == null) {
            throw new IllegalArgumentException("发件箱消息的本地设备ID和上报数据不能为空");
        }
        Object productKey = data.getMetadata().get(CloudOutboxMetadataKeys.PRODUCT_KEY);
        Object gatewayDeviceId = data.getMetadata().get(CloudOutboxMetadataKeys.GATEWAY_DEVICE_ID);
        if (productKey == null || String.valueOf(productKey).isBlank()
                || data.getDeviceId() == null || data.getDeviceId().isBlank()
                || gatewayDeviceId == null || String.valueOf(gatewayDeviceId).isBlank()) {
            throw new IllegalArgumentException("发件箱消息缺少固定云身份或网关标识");
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private long leaseMs() {
        return Math.max(1000L, reportProperties.getOutbox().getLeaseMs());
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean enabled() {
        return reportProperties.getOutbox().isEnabled() && reportProperties.mqttEnabled();
    }
}
