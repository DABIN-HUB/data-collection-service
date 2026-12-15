package com.wangbin.collector.core.report.service;

import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.config.DistributedLock;
import com.wangbin.collector.core.cloud.aggregation.CloudAggregateSnapshot;
import com.wangbin.collector.core.cloud.aggregation.CloudAggregationService;
import com.wangbin.collector.core.cloud.aggregation.CloudBatchAccumulator;
import com.wangbin.collector.core.cloud.aggregation.CloudBatchAccumulator.CloudBatchReport;
import com.wangbin.collector.core.cloud.config.CloudBatchFlushPolicy;
import com.wangbin.collector.common.domain.cloud.CloudDeviceIdentity;
import com.wangbin.collector.core.cloud.service.CloudReportTargetContext;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.model.ReportConfig;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.outbox.CloudOutboxMetadataKeys;
import com.wangbin.collector.core.report.service.support.ReportConfigProvider;
import com.wangbin.collector.core.report.shadow.DeviceShadow;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import com.wangbin.collector.core.report.shadow.ValueMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** 管理刷新计划及设备会话，投递结果通过窄回调释放本轮会话，不推进可靠消息状态。 */
@Slf4j
@Service
class CloudFlushCoordinator {
    private static final String SNAPSHOT_POINT_CODE = "snapshot";
    private static final String FLUSH_LOCK_KEY_PREFIX = "collector:report:flush:";
    private static final long FLUSH_LOCK_EXPIRE_MS = 30000L;

    private final ReportProperties reportProperties;
    private final ShadowManager shadowManager;
    private final ReportConfigProvider reportConfigProvider;
    private final CloudReportIngress ingress;
    private final CloudDeliveryCoordinator delivery;
    @Nullable
    private final DistributedLock distributedLock;
    private final TaskScheduler taskScheduler;
    @Nullable
    private final CloudAggregationService cloudAggregationService;
    @Nullable
    private final CloudBatchAccumulator cloudBatchAccumulator;
    private final Set<String> flushingDevices = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, FlushTracker> flushTrackers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, FlushSession> flushSessions = new ConcurrentHashMap<>();
    private ScheduledFuture<?> flushTask;

    CloudFlushCoordinator(ReportProperties reportProperties, ShadowManager shadowManager,
                          ReportConfigProvider reportConfigProvider, CloudReportIngress ingress,
                          CloudDeliveryCoordinator delivery, @Nullable DistributedLock distributedLock,
                          @Qualifier("taskScheduler") TaskScheduler taskScheduler,
                          @Nullable CloudAggregationService cloudAggregationService,
                          @Nullable CloudBatchAccumulator cloudBatchAccumulator) {
        this.reportProperties = reportProperties;
        this.shadowManager = shadowManager;
        this.reportConfigProvider = reportConfigProvider;
        this.ingress = ingress;
        this.delivery = delivery;
        this.distributedLock = distributedLock;
        this.taskScheduler = taskScheduler;
        this.cloudAggregationService = cloudAggregationService;
        this.cloudBatchAccumulator = cloudBatchAccumulator;
    }

    void start() {
        if (!ingress.isMqttEnabled()) {
            return;
        }
        long interval = Math.max(1000L, reportProperties.getIntervalMs());
        flushTask = taskScheduler.scheduleAtFixedRate(this::flushDirtyDevices, Duration.ofMillis(interval));
    }

    void shutdown() {
        if (flushTask != null) {
            flushTask.cancel(false);
        }
        try {
            flushDirtyDevices();
        } catch (RuntimeException e) {
            log.warn("停机前刷新待上报设备失败", e);
        }
    }
    void triggerImmediateFlush(String deviceId) {
        DeviceShadow shadow = shadowManager.getShadow(deviceId);
        if (shadow == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - shadow.getLastReportAt() < reportProperties.getMinReportIntervalMs()) {
            return;
        }
        taskScheduler.schedule(() -> flushDevice(deviceId), Instant.now());
    }

    private void flushDirtyDevices() {
        Set<String> dirtyDevices;
        try {
            dirtyDevices = shadowManager.getDirtyDevices();
        } catch (RuntimeException failure) {
            delivery.preparationUnknown(null, null);
            throw failure;
        }
        if (dirtyDevices.isEmpty()) {
            return;
        }
        Set<String> batchedDevices = tryFlushGatewayBatches(dirtyDevices);
        for (String deviceId : dirtyDevices) {
            if (batchedDevices.contains(deviceId)) {
                continue;
            }
            try {
                flushDevice(deviceId);
            } catch (Exception e) {
                log.error("Flush 脏数据 设备 失败:{}", deviceId, e);
            }
        }
    }

    private Set<String> tryFlushGatewayBatches(Set<String> dirtyDevices) {
        Set<String> batchedDevices = new java.util.LinkedHashSet<>();
        if (cloudBatchAccumulator == null || cloudAggregationService == null || dirtyDevices.size() < 2) {
            return batchedDevices;
        }
        Map<String, List<String>> devicesByGateway = new java.util.LinkedHashMap<>();
        for (String deviceId : dirtyDevices) {
            try {
                String gatewayDeviceId = ingress.restoreCloudContext(deviceId);
                if (gatewayDeviceId == null || gatewayDeviceId.isBlank()) continue;
                devicesByGateway.computeIfAbsent(gatewayDeviceId, key -> new ArrayList<>()).add(deviceId);
            } catch (RuntimeException exception) {
                delivery.preparationUnknown(deviceId, null);
                batchedDevices.add(deviceId);
                log.warn("设备云身份恢复失败，设备={}，异常类型={}", deviceId, exception.getClass().getSimpleName());
            }
        }
        for (Map.Entry<String, List<String>> entry : devicesByGateway.entrySet()) {
            if (entry.getValue().size() < 2) {
                continue;
            }
            try {
                batchedDevices.addAll(tryFlushGatewayBatch(entry.getKey(), entry.getValue()));
            } catch (RuntimeException exception) {
                entry.getValue().forEach(id -> delivery.preparationUnknown(id, entry.getKey()));
                batchedDevices.addAll(entry.getValue());
                log.warn("网关批量刷新准备失败，网关={}，异常类型={}", entry.getKey(), exception.getClass().getSimpleName());
            }
        }
        return batchedDevices;
    }

    private Set<String> tryFlushGatewayBatch(String gatewayDeviceId, List<String> deviceIds) {
        Set<String> handledDevices = new java.util.LinkedHashSet<>();
        ReportConfig reportConfig = reportConfigProvider.getConfig(gatewayDeviceId);
        if (reportConfig == null || !reportConfig.validate()) {
            return handledDevices;
        }
        Optional<CloudReportTargetContext> targetContext = resolveCloudTargetContext(reportConfig);
        if (targetContext.isEmpty()) {
            return handledDevices;
        }
        CloudBatchFlushPolicy policy = targetContext.get().batchPolicy();
        if (policy == null || !policy.enabled()) {
            return handledDevices;
        }

        List<BatchFlushCandidate> candidates = new ArrayList<>();
        Set<String> handedOff = new java.util.LinkedHashSet<>();
        try {
            collectBatchCandidates(gatewayDeviceId, deviceIds, candidates, handledDevices);
            if (candidates.size() < 2) return handledDevices;

            List<CloudAggregateSnapshot> snapshots = candidates.stream()
                    .map(candidate -> candidate.aggregateSnapshot).toList();
            Optional<CloudBatchReport> batchReport = cloudBatchAccumulator.tryAssemble(
                    delivery.resolveGatewayCloudIdentity(reportConfig, gatewayDeviceId),
                    gatewayDeviceId, snapshots, policy);
            if (batchReport.isEmpty()) return handledDevices;

            Set<String> selectedDeviceIds = new java.util.LinkedHashSet<>();
            for (CloudAggregateSnapshot snapshot : batchReport.get().snapshots()) {
                selectedDeviceIds.add(snapshot.aggregateTargetId());
            }
            List<BatchFlushCandidate> selectedCandidates = new ArrayList<>();
            for (BatchFlushCandidate candidate : candidates) {
                if (selectedDeviceIds.contains(candidate.deviceId)) {
                    selectedCandidates.add(candidate);
                } else {
                    abortFlush(candidate.session);
                }
            }
            if (selectedCandidates.size() < 2) return handledDevices;
            ReportData aggregatedData = batchReport.get().reportData();
            List<CloudDeliveryCoordinator.BatchMember> members = selectedCandidates.stream()
                    .map(candidate -> new CloudDeliveryCoordinator.BatchMember(candidate.deviceId, candidate.snapshot,
                            () -> closeFlushSession(candidate.session, false), () -> flushDevice(candidate.deviceId)))
                    .toList();
            if (delivery.dispatchBatch(aggregatedData, reportConfig, gatewayDeviceId, members)) {
                handedOff.addAll(selectedDeviceIds);
                handledDevices.addAll(selectedDeviceIds);
            }
        } catch (RuntimeException exception) {
            // 本轮异常保留脏数据，下轮再试；不能在持久化结果未知时立即改走单设备发送。
            candidates.forEach(candidate -> delivery.preparationUnknown(candidate.deviceId, gatewayDeviceId));
            candidates.forEach(candidate -> handledDevices.add(candidate.deviceId));
            log.warn("网关批量刷新失败，网关={}，异常类型={}", gatewayDeviceId, exception.getClass().getSimpleName());
        } finally {
            // 仅交由投递回调接管的会话留给回调释放。
            for (BatchFlushCandidate candidate : candidates) {
                if (!handedOff.contains(candidate.deviceId)) abortFlush(candidate.session);
            }
        }
        return handledDevices;
    }

    private void collectBatchCandidates(String gatewayDeviceId, List<String> deviceIds,
                                        List<BatchFlushCandidate> candidates, Set<String> handledDevices) {
        for (String deviceId : deviceIds) {
            FlushSession session = null;
            boolean retained = false;
            try {
                session = tryOpenFlushSession(deviceId);
                if (session == null) continue;
                String mappedGateway = ingress.restoreCloudContext(deviceId);
                if (!gatewayDeviceId.equals(mappedGateway)) continue;
                DeviceShadow shadow = shadowManager.getShadow(deviceId);
                if (shadow == null || shadow.isEmpty()) {
                    delivery.observeDecision(deviceId, gatewayDeviceId, true);
                    shadowManager.clearDirty(deviceId);
                    continue;
                }
                ReportData snapshot = buildSnapshot(shadow, gatewayDeviceId);
                if (!snapshot.hasProperties()) {
                    delivery.observeDecision(deviceId, gatewayDeviceId, true);
                    shadowManager.clearDirty(deviceId);
                    continue;
                }
                CloudAggregateSnapshot aggregateSnapshot = cloudAggregationService.snapshotOf(snapshot);
                if (aggregateSnapshot == null || aggregateSnapshot.identity() == null || !aggregateSnapshot.identity().valid()) {
                    continue;
                }
                candidates.add(new BatchFlushCandidate(deviceId, session, snapshot, aggregateSnapshot));
                retained = true;
            } catch (RuntimeException exception) {
                handledDevices.add(deviceId);
                delivery.observeDecision(deviceId, gatewayDeviceId, false);
                log.warn("设备批量刷新候选读取失败，设备={}，异常类型={}", deviceId, exception.getClass().getSimpleName());
            } finally {
                if (session != null && !retained) abortFlush(session);
            }
        }
    }

    private Optional<CloudReportTargetContext> resolveCloudTargetContext(ReportConfig config) {
        if (config == null) {
            return Optional.empty();
        }
        Object raw = config.getParam("cloudTargetContext");
        if (raw instanceof CloudReportTargetContext context) {
            return Optional.of(context);
        }
        return Optional.empty();
    }
    private void flushDevice(String deviceId) {
        FlushSession session = null;
        try {
            session = tryOpenFlushSession(deviceId);
            if (session == null) return;
            flushDeviceInSession(deviceId, session);
        } catch (RuntimeException exception) {
            delivery.preparationUnknown(deviceId, null);
            if (session != null) abortFlush(session);
            throw exception;
        }
    }

    private void flushDeviceInSession(String deviceId, FlushSession session) {
        String gatewayDeviceId = ingress.restoreCloudContext(deviceId);
        DeviceShadow shadow = shadowManager.getShadow(deviceId);
        if (gatewayDeviceId == null) {
            delivery.observeDecision(deviceId, null, false);
            log.warn("保留待上报影子，设备云身份暂时无法恢复，设备={}", deviceId);
            abortFlush(session);
            return;
        }
        if (shadow == null || shadow.isEmpty()) {
            delivery.observeDecision(deviceId, gatewayDeviceId, true);
            shadowManager.clearDirty(deviceId);
            abortFlush(session);
            return;
        }

        ReportData snapshot = buildSnapshot(shadow, gatewayDeviceId);
        if (!snapshot.hasProperties()) {
            delivery.observeDecision(deviceId, gatewayDeviceId, true);
            shadowManager.clearDirty(deviceId);
            abortFlush(session);
            return;
        }

        ReportConfig reportConfig = ingress.resolveReportConfig(deviceId);
        if (reportConfig == null || !reportConfig.validate()) {
            delivery.observeDecision(deviceId, gatewayDeviceId, false);
            log.warn("跳过 刷新 because 上报 配置 is 无效, 设备={}", deviceId);
            abortFlush(session);
            return;
        }

        if (delivery.shouldUseGatewayTopicForSubDevice(snapshot, reportConfig, gatewayDeviceId)) {
            ReportData propertyPack = delivery.buildSingleSubDevicePack(snapshot, reportConfig, gatewayDeviceId);
            if (propertyPack == null) {
                delivery.observeDecision(deviceId, gatewayDeviceId, false);
                log.warn("跳过 刷新 because 网关 属性包 is 无效, 设备={}", deviceId);
                abortFlush(session);
                return;
            }
            dispatchGatewayPack(deviceId, session, snapshot, propertyPack, reportConfig);
            return;
        }

        List<ReportData> chunks = splitSnapshot(snapshot);
        if (chunks.isEmpty()) {
            delivery.observeDecision(deviceId, gatewayDeviceId, true);
            shadowManager.clearDirty(deviceId);
            abortFlush(session);
            return;
        }

        long now = System.currentTimeMillis();
        FlushTracker tracker = new FlushTracker(
                deviceId,
                now - reportProperties.getIntervalMs(),
                now,
                Math.max(0, reportProperties.getRetryTimes()),
                Math.max(1, reportProperties.getMaxPendingChunksPerDevice()), this::completeFlush
        );
        session.bind(tracker);
        flushTrackers.put(deviceId, tracker);
        tracker.submitting = true;
        try {
            for (ReportData chunk : chunks) {
                delivery.dispatch(chunk, reportConfig, false, tracker, 0);
            }
        } finally {
            tracker.submitting = false;
            if (!tracker.hasOutstandingWork()) completeFlush(tracker);
        }
    }
    private void dispatchGatewayPack(String deviceId, FlushSession session, ReportData snapshot,
                                     ReportData propertyPack, ReportConfig reportConfig) {
        delivery.prepareGatewayPack(snapshot, propertyPack);
        FlushTracker tracker = new FlushTracker(
                deviceId,
                System.currentTimeMillis() - reportProperties.getIntervalMs(),
                System.currentTimeMillis(),
                Math.max(0, reportProperties.getRetryTimes()),
                Math.max(1, reportProperties.getMaxPendingChunksPerDevice()), this::completeFlush
        );
        session.bind(tracker);
        flushTrackers.put(deviceId, tracker);
        delivery.dispatch(propertyPack, reportConfig, false, tracker, 0);
    }
    private @Nullable FlushSession tryOpenFlushSession(String deviceId) {
        if (!flushingDevices.add(deviceId)) return null;
        String lockKey = FLUSH_LOCK_KEY_PREFIX + deviceId;
        DistributedLock.LockHandle lockHandle = null;
        boolean opened = false;
        try {
            if (distributedLock != null) {
                Optional<DistributedLock.LockHandle> acquired = distributedLock.tryLock(
                        lockKey, FLUSH_LOCK_EXPIRE_MS, TimeUnit.MILLISECONDS);
                if (acquired.isEmpty()) return null;
                lockHandle = acquired.get();
            }
            FlushSession session = new FlushSession(deviceId, lockKey, lockHandle);
            if (flushSessions.putIfAbsent(deviceId, session) != null) return null;
            opened = true;
            return session;
        } finally {
            if (!opened) {
                flushingDevices.remove(deviceId);
                releaseLock(lockHandle, lockKey);
            }
        }
    }

    private void abortFlush(FlushSession session) {
        closeFlushSession(session, false);
    }

    void completeFlush(FlushTracker tracker) {
        if (tracker.submitting || !tracker.finished.compareAndSet(false, true)) return;
        FlushSession session = flushSessions.get(tracker.deviceId);
        try {
            if (!tracker.hasFailure()) {
                shadowManager.markReportedWindowCommitted(tracker.deviceId, tracker.windowStart, tracker.windowEnd);
            }
        } finally {
            if (session != null && session.tracker == tracker) {
                closeFlushSession(session, true);
            } else if (flushTrackers.remove(tracker.deviceId, tracker)) {
                flushingDevices.remove(tracker.deviceId);
            }
        }
    }

    private void closeFlushSession(FlushSession session, boolean clearTracker) {
        FlushTracker tracker = session.tracker;
        if (clearTracker && tracker != null) {
            flushTrackers.remove(session.deviceId, tracker);
        } else if (tracker != null && !tracker.hasOutstandingWork()) {
            flushTrackers.remove(session.deviceId, tracker);
        }
        if (!flushSessions.remove(session.deviceId, session)) return;
        flushingDevices.remove(session.deviceId);
        releaseLock(session.lockHandle, session.lockKey);
    }

    private void releaseLock(@Nullable DistributedLock.LockHandle lockHandle, String lockKey) {
        if (lockHandle == null) return;
        try {
            if (!lockHandle.unlock()) log.debug("分布式刷新锁已释放或过期，键={}", lockKey);
        } catch (RuntimeException exception) {
            log.warn("分布式刷新锁释放失败，等待租约过期，键={}，异常类型={}", lockKey, exception.getClass().getSimpleName());
        }
    }

    private ReportData buildSnapshot(DeviceShadow shadow, String gatewayDeviceId) {
        ReportData data = new ReportData();
        String localDeviceId = shadow.getDeviceId();
        CloudDeviceIdentity identity = ingress.resolveShadowIdentity(localDeviceId);
        data.setDeviceId(identity != null && identity.valid() ? identity.deviceName() : localDeviceId);
        data.setTimestamp(System.currentTimeMillis());
        data.addMetadata("schemaVersion", reportProperties.getSchemaVersion());
        if (localDeviceId != null) {
            data.addMetadata(CommonMapKeys.RAW_DEVICE_ID, localDeviceId);
        }
        if (gatewayDeviceId != null) {
            data.addMetadata("gatewayDeviceId", gatewayDeviceId);
        }
        if (identity != null && identity.valid()) {
            data.addMetadata("productKey", identity.productKey());
            data.addMetadata("cloudDeviceName", identity.deviceName());
            data.addMetadata("shadowKey", localDeviceId);
        }
        // 影子生命周期、版本和本轮实际属性必须从同一快照捕获。
        synchronized (shadow) {
            data.addMetadata("seq", shadow.nextSeq());
            data.addMetadata(CloudOutboxMetadataKeys.SHADOW_VERSION, shadow.currentVersion());
            if (delivery.outboxRequested()) {
                data.addMetadata(CloudOutboxMetadataKeys.SHADOW_CREATED_AT, shadow.getCreatedAt());
                data.addMetadata(CloudOutboxMetadataKeys.SHADOW_LIFECYCLE_ID, shadow.getLifecycleId());
            }
            Map<String, ValueMeta> latest = shadow.snapshot();
            data.attachSources(shadow.snapshotSources());
            DeviceShadow.PointInfo primaryPoint = resolvePrimaryPointInfo(shadow, latest);
            if (primaryPoint != null) {
                ReportData.applyPointInfo(data, primaryPoint.pointId(), primaryPoint.pointCode(), primaryPoint.pointName());
            } else {
                ReportData.applyPointInfo(data, SNAPSHOT_POINT_CODE, SNAPSHOT_POINT_CODE, "snapshot");
            }
            latest.forEach((field, meta) -> data.addProperty(field,
                    meta.getValue(), meta.getTimestamp(), meta.getQuality(), meta.getMetadata()));
        }
        return data;
    }

    List<ReportData> splitSnapshot(ReportData snapshot) {
        int maxFields = Math.max(1, reportProperties.getMaxPropertiesPerMessage());
        int maxBytes = reportProperties.getMaxPayloadBytes();
        List<ReportData> result = new ArrayList<>();
        if (snapshot.size() <= maxFields && (maxBytes <= 0 || snapshot.estimatePayloadSize() <= maxBytes)) {
            result.add(snapshot);
        } else {
            List<String> fields = new ArrayList<>(snapshot.getProperties().keySet());
            int index = 0;
            while (index < fields.size()) {
                ReportData chunk = snapshot.shallowCopy();
                int added = 0;
                while (index < fields.size() && added < maxFields) {
                    String field = fields.get(index);
                    chunk.addProperty(field,
                            snapshot.getProperties().get(field),
                            snapshot.getPropertyTs().getOrDefault(field, snapshot.getTimestamp()),
                            snapshot.getPropertyQuality().get(field),
                            snapshot.getPropertyMetadata().get(field));
                    index++;
                    added++;
                    if (maxBytes > 0 && chunk.estimatePayloadSize() >= maxBytes) {
                        break;
                    }
                }
                result.add(chunk);
            }
        }

        String batchId = UUID.randomUUID().toString();
        for (int i = 0; i < result.size(); i++) {
            ReportData chunk = result.get(i);
            if (result.size() > 1) {
                String base = snapshot.getPointCode() != null ? snapshot.getPointCode() : SNAPSHOT_POINT_CODE;
                chunk.setPointCode(base + "-" + i);
            }
            chunk.applyChunkMetadata(batchId, i, result.size());
        }
        return result;
    }

    private DeviceShadow.PointInfo resolvePrimaryPointInfo(DeviceShadow shadow, Map<String, ValueMeta> latest) {
        if (shadow == null) {
            return null;
        }
        if (latest != null) {
            for (String field : latest.keySet()) {
                DeviceShadow.PointInfo info = shadow.getPointInfo(field);
                if (info != null) {
                    return info;
                }
            }
        }
        return shadow.snapshotPointInfos().values().stream().findFirst().orElse(null);
    }
    private static class BatchFlushCandidate {
        private final String deviceId;
        private final FlushSession session;
        private final ReportData snapshot;
        private final CloudAggregateSnapshot aggregateSnapshot;

        private BatchFlushCandidate(String deviceId,
                                    FlushSession session,
                                    ReportData snapshot,
                                    CloudAggregateSnapshot aggregateSnapshot) {
            this.deviceId = deviceId;
            this.session = session;
            this.snapshot = snapshot;
            this.aggregateSnapshot = aggregateSnapshot;
        }
    }
    private static class FlushSession {
        private final String deviceId;
        private final String lockKey;
        private final DistributedLock.LockHandle lockHandle;
        private volatile FlushTracker tracker;

        private FlushSession(String deviceId,
                             String lockKey,
                             @Nullable DistributedLock.LockHandle lockHandle) {
            this.deviceId = deviceId;
            this.lockKey = lockKey;
            this.lockHandle = lockHandle;
        }

        private void bind(FlushTracker tracker) {
            this.tracker = tracker;
        }
    }

    static final class FlushTracker implements CloudDeliveryCoordinator.ChunkProgress {
        private final String deviceId;
        private final AtomicInteger inFlight = new AtomicInteger(0);
        private final AtomicBoolean failure = new AtomicBoolean(false);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private volatile boolean submitting;
        private final long windowStart;
        private final long windowEnd;
        private final int maxRetries;
        private final int maxPendingChunks;
        private final ConcurrentMap<String, Integer> attempts = new ConcurrentHashMap<>();
        private final java.util.function.Consumer<FlushTracker> onComplete;

        FlushTracker(String deviceId, long windowStart, long windowEnd, int maxRetries, int maxPendingChunks,
                     java.util.function.Consumer<FlushTracker> onComplete) {
            this.onComplete = onComplete;
            this.deviceId = deviceId;
            this.windowStart = windowStart;
            this.windowEnd = windowEnd;
            this.maxRetries = Math.max(0, maxRetries);
            this.maxPendingChunks = Math.max(1, maxPendingChunks);
        }

        @Override
        public String tryRegisterDispatch(ReportData data) {
            while (true) {
                int current = inFlight.get();
                if (current >= maxPendingChunks) {
                    return null;
                }
                if (inFlight.compareAndSet(current, current + 1)) {
                    break;
                }
            }
            String chunkKey = buildChunkKey(data);
            attempts.merge(chunkKey, 1, Integer::sum);
            return chunkKey;
        }

        private String buildChunkKey(ReportData data) {
            Object batchId = data.getMetadata().getOrDefault("batchId", data.getDeviceId());
            Object chunkIndex = data.getMetadata().getOrDefault("chunkIndex", data.getPointCode());
            Object seq = data.getMetadata().getOrDefault("seq", data.getTimestamp());
            return batchId + ":" + chunkIndex + ":" + seq;
        }

        @Override
        public boolean shouldRetry(String chunkKey) {
            if (chunkKey == null) {
                return false;
            }
            return attempts.getOrDefault(chunkKey, 0) <= maxRetries;
        }

        @Override
        public int getAttemptCount(String chunkKey) {
            return attempts.getOrDefault(chunkKey, 0);
        }

        @Override
        public void markFailure() {
            failure.set(true);
        }

        boolean hasFailure() {
            return failure.get();
        }

        private boolean markCompleted() {
            return inFlight.decrementAndGet() == 0;
        }

        @Override
        public String deviceId() {
            return deviceId;
        }

        @Override
        public long windowStart() {
            return windowStart;
        }

        @Override
        public long windowEnd() {
            return windowEnd;
        }

        @Override
        public void completeChunk(boolean scheduledRetry) {
            boolean allCompleted = markCompleted();
            if (!scheduledRetry && allCompleted) {
                onComplete.accept(this);
            }
        }

        @Override
        public void completeIfIdle() {
            if (!hasOutstandingWork()) {
                onComplete.accept(this);
            }
        }

        boolean hasOutstandingWork() {
            return inFlight.get() > 0;
        }
    }
}
