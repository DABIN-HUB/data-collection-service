package com.wangbin.collector.core.report.outbox;

import com.wangbin.collector.core.report.outbox.CloudReportEvidence.Kind;

import com.wangbin.collector.core.cloud.config.CloudAckCommitMode;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.inbound.MqttAckReply;
import com.wangbin.collector.core.report.inbound.MqttAckReplyObserver;
import com.wangbin.collector.core.report.model.ReportResult;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 统一处理发布结果和平台业务确认，保证消息提交幂等。
 */
@Slf4j
@Component
public class CloudOutboxCoordinator implements MqttAckReplyObserver {

    private CloudReportEvidence evidence;

    /** 可选旁路观察，未装配时保留原投递与查询能力。 */
    @Autowired(required = false)
    void observeWith(CloudReportEvidence evidence) {
        this.evidence = evidence;
    }

    private final CloudOutboxRepository repository;
    private final ShadowManager shadowManager;
    private final ReportProperties reportProperties;
    @Nullable
    private final CloudReportResultRecorder resultRecorder;

    /**
     * 创建当前组件实例。
     */
    @Autowired
    public CloudOutboxCoordinator(CloudOutboxRepository repository,
                                  ShadowManager shadowManager,
                                  ReportProperties reportProperties,
                                  @Nullable CloudReportResultRecorder resultRecorder) {
        this.repository = repository;
        this.shadowManager = shadowManager;
        this.reportProperties = reportProperties;
        this.resultRecorder = resultRecorder;
    }

    /**
     * 保留无结果存储时的构造方式，兼容仅加载云模块的调用方。
     */
    CloudOutboxCoordinator(CloudOutboxRepository repository,
                           ShadowManager shadowManager,
                           ReportProperties reportProperties) {
        this(repository, shadowManager, reportProperties, null);
    }

    /** 发布回调只能推进其所属的尝试，重复或迟到结果不能覆盖新状态。 */
    public void handlePublishResult(String messageId, long publishAttempt, ReportResult result, Throwable throwable) {
        if (publishAttempt <= 0) return;
        while (true) {
            CloudOutboxMessage current = repository.find(messageId).orElse(null);
            if (current == null || current.getPublishAttempt() != publishAttempt
                    || current.getStatus() != CloudOutboxStatus.PUBLISHING) return;
            CloudOutboxMessage next = current.copyState();
            if (throwable == null && result != null && result.isSuccess()) {
                next.setPublishedAt(System.currentTimeMillis());
                boolean ackConfirmed = result.getMetadata() != null
                        && result.getMetadata().get(CloudOutboxMetadataKeys.ACK_CODE) instanceof Number code
                        && code.doubleValue() == 0.0;
                if (ackConfirmed) {
                    next.setAckReceivedAt(System.currentTimeMillis());
                    if (acceptCommit(current, next, CloudReportResultStatus.ACK_CONFIRMED)) return;
                } else if (current.getPublishCommitMode() == CloudAckCommitMode.ACK_SUCCESS
                        || (current.getPublishCommitMode() == null && isAwaitingAck(result))) {
                    long timeout = metadataLong(result.getMetadata(), CloudOutboxMetadataKeys.ACK_TIMEOUT_MS,
                            reportProperties.getCloud().getAck().getTimeoutMs());
                    next.setStatus(CloudOutboxStatus.WAITING_ACK);
                    next.setNextAttemptAt(System.currentTimeMillis() + Math.max(1000L, timeout));
                    next.setLastError(null);
                    if (repository.compareAndSet(current, next)) {
                        if (evidence != null) evidence.message(Kind.PUBLISHED, next);
                        return;
                    }
                } else if (acceptCommit(current, next, CloudReportResultStatus.PUBLISHED)) {
                    return;
                }
            } else if (throwable == null && result != null && result.deferred()) {
                // 离线时尚未发布。保留递增的发布令牌以隔离迟到回调，不消耗失败隔离预算。
                next.setStatus(CloudOutboxStatus.PENDING);
                next.setLastError(result.getErrorMessage());
                next.setNextAttemptAt(System.currentTimeMillis() + retryDelay(current.getAttempts() + 1));
                if (repository.compareAndSet(current, next)) return;
            } else {
                String error = throwable != null ? throwable.getMessage()
                        : result != null ? result.getErrorMessage() : "上报未返回结果";
                if (rescheduleFailure(current, error)) return;
            }
        }
    }

    public boolean isReliableCommitAvailable() {
        return shadowManager.isReliableCommitAvailable();
    }

    public void markWaitingConfig(CloudOutboxMessage message) {
        if (!canBegin(message)) return;
        CloudOutboxMessage next = message.copyState();
        next.setStatus(CloudOutboxStatus.WAITING_CONFIG);
        next.setLastError("上报配置暂不可用");
        next.setNextAttemptAt(System.currentTimeMillis()
                + Math.max(1000L, reportProperties.getOutbox().getWaitingConfigRetryMs()));
        repository.compareAndSet(message, next);
    }

    /** 直接分发使用 staging 后的消息，调度器则传入原子领取的准确修订。 */
    public long beginPublishing(String messageId, long leaseUntil) {
        if (messageId == null || messageId.isBlank()) return 0L;
        return repository.find(messageId).map(message -> beginPublishing(message, leaseUntil)).orElse(0L);
    }

    long beginPublishing(CloudOutboxMessage message, long leaseUntil) {
        return beginPublishing(message, leaseUntil, null);
    }

    long beginPublishing(CloudOutboxMessage message, long leaseUntil, CloudAckCommitMode commitMode) {
        if (!canBegin(message) || !isReliableCommitAvailable()) return 0L;
        CloudOutboxMessage next = message.copyState();
        next.setStatus(CloudOutboxStatus.PUBLISHING);
        next.setPublishAttempt(Math.addExact(message.getPublishAttempt(), 1L));
        next.setPublishCommitMode(commitMode);
        next.setPublishedAt(0L);
        next.setAckReceivedAt(0L);
        next.setNextAttemptAt(leaseUntil);
        next.setLastError(null);
        return repository.compareAndSet(message, next) ? next.getPublishAttempt() : 0L;
    }

    private boolean canBegin(CloudOutboxMessage message) {
        return message.getStatus() == CloudOutboxStatus.PENDING
                || message.getStatus() == CloudOutboxStatus.WAITING_CONFIG;
    }

    /** 超时由领取到期消息的调度器负责，计入重试而不是无条件重新发布。 */
    void recoverExpiredAttempt(CloudOutboxMessage message) {
        if (message.getStatus() == CloudOutboxStatus.PUBLISHING) {
            rescheduleFailure(message, "发布尝试租约超时");
        } else if (message.getStatus() == CloudOutboxStatus.WAITING_ACK) {
            rescheduleFailure(message, "等待平台业务确认超时");
        }
    }

    void failClaimed(CloudOutboxMessage message, String error) {
        if (canBegin(message)) rescheduleFailure(message, error);
    }

    public boolean isAwaitingAck(ReportResult result) {
        if (result == null || result.getMetadata() == null) {
            return false;
        }
        boolean pending = metadataBoolean(result.getMetadata(), CloudOutboxMetadataKeys.ACK_PENDING);
        Object commitMode = result.getMetadata().get(CloudOutboxMetadataKeys.ACK_COMMIT_ON);
        return pending && commitMode != null
                && CloudAckCommitMode.ACK_SUCCESS.name().equalsIgnoreCase(String.valueOf(commitMode));
    }

    /** ACK 没有发布令牌，仍按稳定业务 ID 匹配当前活动尝试。 */
    @Override
    public void onAck(MqttAckReply ackReply) {
        if (ackReply == null || ackReply.messageId() == null) return;
        CloudOutboxMessage current = repository.find(ackReply.messageId()).orElse(null);
        if (current == null) {
            if (evidence != null && ackReply.code() == 0) evidence.reference(Kind.IGNORED_ACK, ackReply.messageId());
            return;
        }
        long attempt = current.getPublishAttempt();
        while (current != null && current.getPublishAttempt() == attempt && acceptsAck(current, ackReply.code())) {
            if (ackReply.code() == 0) {
                CloudOutboxMessage next = current.copyState();
                long ackAt = System.currentTimeMillis();
                if (next.getPublishedAt() <= 0) next.setPublishedAt(ackAt);
                next.setAckReceivedAt(ackAt);
                if (acceptCommit(current, next, CloudReportResultStatus.ACK_CONFIRMED)) return;
            } else if (rescheduleFailure(current, "平台业务确认失败: " + ackReply.message())) {
                return;
            }
            current = repository.find(ackReply.messageId()).orElse(null);
        }
        if (evidence != null && ackReply.code() == 0) evidence.reference(Kind.IGNORED_ACK, ackReply.messageId());
    }

    private boolean acceptsAck(CloudOutboxMessage message, int code) {
        if (message.getStatus() == CloudOutboxStatus.WAITING_ACK) return true;
        // 成功业务 ACK 本身是更强的云端事实；发布即提交模式不以早到的失败 ACK 回滚发布。
        if (message.getStatus() == CloudOutboxStatus.PUBLISHING) {
            return code == 0 || message.getPublishCommitMode() != CloudAckCommitMode.PUBLISH_SUCCESS;
        }
        // 超时回到待发送时，成功 ACK 仍可确认同一稳定业务消息；失败 ACK 无法识别旧尝试。
        return code == 0 && message.getPublishAttempt() > 0
                && message.getPublishCommitMode() == CloudAckCommitMode.ACK_SUCCESS && canBegin(message);
    }

    /** 先持久化不可逆的云端提交事实，再执行可恢复的本地影子提交。 */
    private boolean acceptCommit(CloudOutboxMessage current, CloudOutboxMessage next,
                                 CloudReportResultStatus resultStatus) {
        long now = System.currentTimeMillis();
        next.setStatus(CloudOutboxStatus.COMMITTING);
        next.setCommitResult(resultStatus);
        next.setCommitAcceptedAt(now);
        next.setLastError(null);
        next.setNextAttemptAt(now + Math.max(1000L, reportProperties.getOutbox().getLeaseMs()));
        if (!repository.compareAndSet(current, next)) return false;
        if (evidence != null) {
            if (current.getPublishedAt() <= 0) evidence.message(Kind.PUBLISHED, next);
            if (resultStatus == CloudReportResultStatus.ACK_CONFIRMED) {
                boolean late = canBegin(current) || (current.getStatus() == CloudOutboxStatus.WAITING_ACK
                        && current.getNextAttemptAt() < now);
                evidence.message(late ? Kind.LATE_ACK : Kind.ACK, next);
            }
        }
        recoverCommit(next);
        return true;
    }

    /** 已接受的云端事实不可重发；全部设备及可提交窗口完成后才原子删除。 */
    public void recoverCommit(CloudOutboxMessage message) {
        if (message == null || message.getStatus() != CloudOutboxStatus.COMMITTING
                || message.getCommitResult() == null) return;
        if (!isReliableCommitAvailable()) {
            throw new IllegalStateException("可靠影子提交能力不可用");
        }
        // 并发完成导致最后一个设备索引变化时，立即有限次重查；仍冲突则由现有租约调度恢复。
        for (int attempt = 0; attempt < 2; attempt++) {
            Set<String> deferredDevices = new LinkedHashSet<>();
            for (CloudOutboxMessage.CloudOutboxCommit commit : message.resolveCommits()) {
                if (!isCurrentCommit(message)) return;
                boolean allowWindowCommit = !repository.hasOtherPendingForDevice(commit.getLocalDeviceId(),
                        message.getMessageId());
                if (!allowWindowCommit) deferredDevices.add(commit.getLocalDeviceId());
                shadowManager.commitOutbox(message.getMessageId(), message.getCreatedAt(), commit.getLocalDeviceId(),
                        commit.getShadowCreatedAt(), commit.getShadowVersion(), commit.getProperties(),
                        commit.getWindowStart(), commit.getWindowEnd(), allowWindowCommit, commit.getShadowLifecycleId());
            }
            if (repository.complete(message, deferredDevices)) {
                recordResult(message, message.getCommitResult(), System.currentTimeMillis());
                return;
            }
            if (deferredDevices.isEmpty() || !isCurrentCommit(message)) return;
        }
    }

    private boolean isCurrentCommit(CloudOutboxMessage expected) {
        return repository.find(expected.getMessageId())
                .filter(current -> current.getStatus() == CloudOutboxStatus.COMMITTING
                        && current.getRevision() == expected.getRevision())
                .isPresent();
    }

    private boolean rescheduleFailure(CloudOutboxMessage message, String error) {
        if (message.getStatus() == CloudOutboxStatus.COMMITTING || message.getStatus() == CloudOutboxStatus.ISOLATED) {
            return false;
        }
        CloudOutboxMessage next = message.copyState();
        int attempts = message.getAttempts() + 1;
        next.setAttempts(attempts);
        next.setLastError(error);
        if (attempts >= Math.max(1, reportProperties.getOutbox().getMaxRetryTimes())) {
            next.setStatus(CloudOutboxStatus.ISOLATED);
            if (!repository.compareAndSet(message, next)) return false;
            log.error("云端上报消息已进入隔离区，消息={}，设备={}，尝试次数={}",
                    message.getMessageId(), message.getLocalDeviceId(), attempts);
            recordResult(next, CloudReportResultStatus.FAILED, System.currentTimeMillis());
            return true;
        }
        next.setStatus(CloudOutboxStatus.PENDING);
        next.setNextAttemptAt(System.currentTimeMillis() + retryDelay(attempts));
        return repository.compareAndSet(message, next);
    }

    /**
     * 执行当前业务逻辑。
     */
    private long retryDelay(int attempts) {
        long base = Math.max(100L, reportProperties.getRetryBackoffMs());
        long max = Math.max(base, reportProperties.getMaxRetryBackoffMs());
        return Math.min(max, base * (1L << Math.min(Math.max(0, attempts - 1), 10)));
    }

    /**
     * 向可选的结果存储端口提交终态元数据；记录失败不得影响既有提交状态机。
     */
    private void recordResult(CloudOutboxMessage message,
                              CloudReportResultStatus status,
                              long completedAt) {
        try {
            if (resultRecorder == null && (evidence == null || !evidence.recording())) return;
            if (message == null || message.getMessageId() == null) throw new IllegalArgumentException("缺少消息身份");
            CloudReportResult result = new CloudReportResult(
                    message.getMessageId(),
                    CloudReportEvidence.deviceIds(message),
                    message.getDeviceName(),
                    message.getGatewayDeviceId(),
                    status,
                    message.getPublishedAt(),
                    message.getAckReceivedAt(),
                    message.getCreatedAt(),
                    completedAt,
                    message.getAttempts(),
                    status == CloudReportResultStatus.FAILED ? "已达到重试上限" : null);
            if (evidence != null) {
                evidence.result(status == CloudReportResultStatus.FAILED ? Kind.ISOLATED : Kind.SHADOW_COMMITTED, result);
            }
            if (resultRecorder != null) resultRecorder.record(result);
            else if (evidence != null) evidence.result(Kind.HISTORY_MISSING, result);
        } catch (RuntimeException exception) {
            // 准备失败时不能再遍历同一份异常元数据，也不能把缺失的终态当作空窗。
            if (evidence != null) evidence.gap();
            log.warn("云上报终态记录失败，异常类型={}，记录缺口不影响已完成的上报状态",
                    exception.getClass().getSimpleName());
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean metadataBoolean(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        return value instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(value));
    }

    /**
     * 执行当前业务逻辑。
     */
    private long metadataLong(Map<String, Object> metadata, String key, long defaultValue) {
        Object value = metadata.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? defaultValue : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }
}
