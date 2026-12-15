package com.wangbin.collector.core.report.outbox;

import com.wangbin.collector.core.report.config.CloudOutboxRedisKeys;
import com.wangbin.collector.core.report.config.CloudReconciliationProperties;
import com.wangbin.collector.core.report.config.ReportProperties;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 被动记录上报边界。投递线程只向有界缓冲提交元数据；后台只落证据、读取现有 Outbox，绝不补发。
 * 重启或写入失败断开证明区间。仅已强制刷盘的检查点允许封闭窗口，不用内存尾部证明历史。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CloudReportEvidence {
    /** 对账接口单个窗口最多返回五百个身份，超限必须明确缩小范围。 */
    public static final int WINDOW_LIMIT = 500;
    /** 单次刷盘事件数上限，限制序列化分配。 */
    static final int BATCH = 64;
    /** 限制停盘或高峰时的在途元数据数量。 */
    private static final int QUEUE_LIMIT = 2048;
    /** 发件箱边界核验间隔，不影响投递轮询。 */
    private static final long CHECKPOINT_MS = 15_000L;
    private final CloudReconciliationProperties settings;
    private final ReportProperties report;
    private final CloudOutboxRepository repository;
    private final ArrayDeque<Fact> queue = new ArrayDeque<>();
    private final List<Fact> durable = new ArrayList<>();
    private CloudEvidenceFile file;
    private long lastCheckpoint;
    private long sequence;
    private boolean lost;
    private volatile boolean stopped;
    private volatile State state = State.STARTING;

    public enum State { DISABLED, STARTING, READY, UNAVAILABLE }
    public enum Kind {
        RESET, GAP, CHECKPOINT, FILTERED, NOT_STAGED, EXPECTED, AGGREGATED, STAGE_UNKNOWN, QUEUED, REPLAY,
        PUBLISHED, ACK, LATE_ACK, IGNORED_ACK, SHADOW_COMMITTED, ISOLATED,
        STAGING_FAILED, HISTORY_PENDING, HISTORY_MISSING, ARCHIVED, BACKFILLED,
        REPORT_REJECTED, PREPARATION_UNKNOWN
    }

    /** 只保存消息与作用域身份。检查点使用 activeIds，普通事实不保存快照、错误或点位值。 */
    public record Fact(long at, Kind kind, String messageId, List<String> devices, String gateway,
                       String cloud, long createdAt, CloudReportResultStatus outcome, Set<String> activeIds) {
        public Fact {
            devices = List.copyOf(devices);
            activeIds = Set.copyOf(activeIds);
        }
    }

    public record Snapshot(State state, List<Fact> facts) { }

    public Snapshot snapshot() {
        if (!enabled() && state == State.DISABLED) return new Snapshot(State.DISABLED, List.of());
        synchronized (durable) {
            return new Snapshot(stopped ? State.UNAVAILABLE : state, List.copyOf(durable));
        }
    }

    public void message(Kind kind, CloudOutboxMessage message) {
        if (!enabled()) return;
        try {
            offer(kind, message.getMessageId(), deviceIds(message), message.getGatewayDeviceId(), message.getDeviceName(),
                    message.getCreatedAt(), message.getCommitResult(), 0);
        } catch (RuntimeException ignored) {
            gap();
        }
    }

    /** 只取身份，不复制报文。先检查原始批次，禁止截断后去重掩盖超限。 */
    static List<String> deviceIds(CloudOutboxMessage message) {
        var commits = message.getCommits();
        if (commits == null || commits.isEmpty()) return List.of(message.getLocalDeviceId());
        if (commits.size() > 64) throw new IllegalArgumentException("云上报设备批次超限");
        var ids = new LinkedHashSet<String>();
        if (message.getLocalDeviceId() != null) ids.add(message.getLocalDeviceId());
        for (var commit : commits) ids.add(commit.getLocalDeviceId());
        return List.copyOf(ids);
    }

    public void result(Kind kind, CloudReportResult result) {
        if (!enabled()) return;
        if (result == null) {
            gap();
            return;
        }
        long terminalAt = kind == Kind.SHADOW_COMMITTED || kind == Kind.ISOLATED ? result.completedAt() : 0;
        offer(kind, result.messageId(), result.localDeviceIds(), result.gatewayDeviceId(), result.cloudDeviceId(),
                result.createdAt(), result.status(), terminalAt);
    }

    /** 业务身份尚未建立，仅记决策引用。不能用当前设备反查旧目标或创建待发送消息。 */
    public void beforeMessage(Kind kind, String device, String gateway) {
        if (!enabled()) return;
        try {
            if (!valid(device, 128)) {
                gap();
                return;
            }
            offer(kind, "decision:" + java.util.UUID.randomUUID(), List.of(device), gateway, null, 0, null, 0);
        } catch (RuntimeException unavailable) {
            gap();
        }
    }

    public void decision(Kind kind, String id, List<String> devices, String gateway, String cloud) {
        if (enabled()) offer(kind, id, devices, gateway, cloud, 0, null, 0);
    }

    public void reference(Kind kind, String id) {
        decision(kind, id, List.of(), null, null);
    }

    /** 未启用时连决策引用也不分配，避免增加高频上报开销。 */
    public boolean recording() {
        return enabled();
    }

    private boolean enabled() {
        if (stopped) return false;
        try {
            if (settings.isEnabled() && report.getOutbox().isEnabled() && report.mqttEnabled()) return true;
            if (state != State.DISABLED) {
                gap();
                state = State.DISABLED;
            }
        } catch (RuntimeException failure) {
            // 旁路开关读取失败既不能抛给业务回调，也不能沿用原来的就绪状态。
            gap();
            state = State.UNAVAILABLE;
        }
        return false;
    }

    private boolean valid(String value, int limit) {
        return value != null && value.length() <= limit && !value.isBlank()
                && value.chars().noneMatch(Character::isISOControl);
    }

    private void offer(Kind kind, String id, List<String> devices, String gateway, String cloud,
                       long createdAt, CloudReportResultStatus outcome, long terminalAt) {
        try {
            if (!valid(id, 128) || devices.size() > 64 || devices.stream().anyMatch(d -> !valid(d, 128))
                    || (gateway != null && !valid(gateway, 256)) || (cloud != null && !valid(cloud, 256))) {
                gap();
                return;
            }
            synchronized (queue) {
                if (stopped) return;
                if (queue.size() >= QUEUE_LIMIT) {
                    gap();
                    return;
                }
                sequence++;
                queue.addLast(new Fact(terminalAt > 0 ? terminalAt : System.currentTimeMillis(), kind, id,
                        devices, gateway, cloud, createdAt, outcome, Set.of()));
            }
        } catch (RuntimeException ignored) {
            gap();
        }
    }

    /** 缺少可归属的事实时打断证明区间；调用方不执行任何存储操作。 */
    public void gap() {
        synchronized (queue) {
            if (stopped) return;
            if (state == State.READY) state = State.STARTING;
            lost = true;
            sequence++;
        }
    }

    private Fact marker(Kind kind, Set<String> ids) {
        return new Fact(System.currentTimeMillis(), kind, null, List.of(), null, null, 0, null, ids);
    }

    /** 与已有 Spring 调度器共用生命周期；磁盘与 Redis 操作均在生产者锁外。 */
    @Scheduled(fixedDelay = 1000L)
    public synchronized void flushEvidence() {
        if (!enabled()) return;
        try {
            if (file == null) {
                file = new CloudEvidenceFile(settings, CloudOutboxRedisKeys.prefix(report));
                List<Fact> restored = file.restore();
                synchronized (durable) {
                    durable.addAll(restored);
                }
                persist(List.of(marker(Kind.RESET, Set.of())));
            }
            if (System.currentTimeMillis() - lastCheckpoint >= CHECKPOINT_MS) checkpoint();
            drain();
            synchronized (queue) {
                if (!lost && enabled()) state = State.READY;
            }
        } catch (IOException | RuntimeException failure) {
            state = State.UNAVAILABLE;
            stopped = true;
            log.warn("云结果对账证据不可写或校验失败，停止证明；请检查目录、目标和额度，异常类型={}",
                    failure.getClass().getSimpleName());
            closeFile();
        }
    }

    private void checkpoint() {
        long before;
        synchronized (queue) {
            before = sequence;
        }
        Set<String> ids;
        try {
            ids = repository.activeMessageIds(WINDOW_LIMIT);
            if (ids == null || ids.size() > WINDOW_LIMIT || ids.stream().anyMatch(id -> !valid(id, 128))) {
                throw new IllegalStateException("发件箱检查点超限或身份无效");
            }
        } catch (RuntimeException failure) {
            lastCheckpoint = System.currentTimeMillis();
            gap();
            return;
        }
        synchronized (queue) {
            // 观察期间发生投递状态变化则稍后重读，不将跨版本的集合写为检查点。
            if (sequence != before || lost || queue.size() >= QUEUE_LIMIT) return;
            Fact checkpoint = marker(Kind.CHECKPOINT, ids);
            queue.addLast(checkpoint);
            lastCheckpoint = checkpoint.at();
        }
    }

    private void drain() throws IOException {
        for (int remaining = QUEUE_LIMIT; remaining > 0; remaining -= BATCH) {
            List<Fact> batch = new ArrayList<>(BATCH);
            synchronized (queue) {
                while (batch.size() < BATCH && !queue.isEmpty()) batch.add(queue.removeFirst());
                if (lost && batch.size() < BATCH) {
                    batch.add(marker(Kind.GAP, Set.of()));
                    lost = false;
                }
            }
            if (batch.isEmpty()) return;
            persist(batch);
        }
    }

    private void persist(List<Fact> batch) throws IOException {
        file.append(batch);
        synchronized (durable) {
            durable.addAll(batch);
        }
    }

    @PreDestroy
    public synchronized void close() {
        if (stopped) return;
        stopped = true;
        state = State.UNAVAILABLE;
        try {
            // 仅保留尾部事实，停机时不再读 Redis 或生成封窗检查点。
            if (file != null) drain();
        } catch (IOException | RuntimeException failure) {
            log.warn("云结果证据尾部未能持久化，不能证明区间完整");
        } finally {
            closeFile();
        }
    }

    private void closeFile() {
        if (file == null) return;
        try {
            file.close();
        } catch (IOException failure) {
            log.warn("云结果证据文件关闭失败");
        }
    }
}
