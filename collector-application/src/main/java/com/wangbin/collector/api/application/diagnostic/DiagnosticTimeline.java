package com.wangbin.collector.api.application.diagnostic;

import com.wangbin.collector.api.application.AlarmLifecycleApplicationService;
import com.wangbin.collector.api.application.CloudReportResultApplicationService;
import com.wangbin.collector.api.controller.dto.AlarmLifecycleResponse;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeState;
import com.wangbin.collector.core.collector.runtime.RuntimeStateCoordinator;
import com.wangbin.collector.core.collector.scheduler.CollectionScheduler;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Version;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import com.wangbin.collector.core.config.protocol.ProtocolCapabilityState;
import com.wangbin.collector.core.config.protocol.ProtocolDescriptorRegistry;
import com.wangbin.collector.core.report.outbox.CloudOutboxService;
import com.wangbin.collector.core.report.outbox.CloudOutboxMessage;
import com.wangbin.collector.core.report.outbox.CloudReportResultPage;
import com.wangbin.collector.core.report.outbox.CloudReportResultStatus;
import com.wangbin.collector.monitor.log.OperationLogger;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 单设备、有界的证据投影。不是新的运行状态仓库，也不从日志正文推断点位成功。 */
@Service
@RequiredArgsConstructor
public class DiagnosticTimeline {
    /** 单次调查最多一周，界面只在这一份结果中分页。 */
    private static final long MAX_WINDOW = TimeUnit.DAYS.toMillis(7);
    /** 不允许查询任意年代的快照；返回时可以重用原截止时间。 */
    private static final long MAX_AGE = TimeUnit.DAYS.toMillis(31);
    /** 各来源独立截断；总行数再受归档上限保护。 */
    private static final int ROW_LIMIT = 300;
    private final DiagnosticReads reads;
    private final ObjectProvider<SqliteConfigService> storage;
    private final ConfigManager configs;
    private final ProtocolDescriptorRegistry protocols;
    private final RuntimeStateCoordinator runtime;
    private final CollectionScheduler scheduler;
    private final AcquisitionRuntimeTracker tracker;
    private final AlarmLifecycleApplicationService alarms;
    private final OperationLogger logs;
    private final ObjectProvider<CloudOutboxService> outbox;
    private final CloudReportResultApplicationService results;

    public enum Source { CONFIG, OPERATION, RUNTIME, POINT, LOG, ALARM, OUTBOX, REPORT }
    public enum Basis { EVENT, SNAPSHOT, INFERENCE }
    public record Event(long at, Source source, String kind, Basis basis, String generation,
                        String pointId, String requestId, String revision, Long durationMs, boolean unresolved) { }
    public record Capability(String protocol, ProtocolCapabilityState implementation, ProtocolCapabilityState write,
                             ProtocolCapabilityState subscription, ProtocolCapabilityState browse) { }
    public record Quality(long at, String generation, String configVersion, DeviceRuntimeState.DeviceHealth health,
                          int participating, int good, int failed, int stale, int waiting) { }
    public record Timeline(String deviceId, String revision, long fromMs, long toMs, long generatedAt,
                           Long boundaryMs, Capability capability, Quality quality, List<Event> events,
                           List<String> notices) { }

    /** 仅允许可定位的本地设备。授权来自请求主体，绝不由查询参数指定。 */
    public Timeline query(String id, int hours, Long end, boolean auditAllowed, boolean auditGap) {
        long now = System.currentTimeMillis();
        long to = end == null ? now : end;
        long width = TimeUnit.HOURS.toMillis(hours);
        if (id == null || id.isBlank() || id.length() > 256 || !id.equals(id.strip())
                || id.chars().anyMatch(Character::isISOControl) || width <= 0 || width > MAX_WINDOW
                || to > now || to < now - MAX_AGE) throw new IllegalArgumentException("诊断条件无效");
        return reads.read(5500, () -> collect(id, to - width, to, auditAllowed, auditGap));
    }

    private Timeline collect(String id, long from, long to, boolean auditAllowed, boolean auditGap) {
        SqliteConfigService store = storage.getObject();
        var current = store.findDeviceSummary(id).filter(s -> id.equals(s.deviceId())).orElseThrow();
        // 摘要只确认键和修订；版本读取的局部降级不能让非本地设备进入调查或预览。
        var device = configs.getConfigurationDevice(id);
        if (device == null || !id.equals(device.getDeviceId())
                || !ConfigManager.CONFIG_SOURCE_LOCAL.equalsIgnoreCase(device.getConfigSource())
                || !Boolean.TRUE.equals(device.getTemporaryConfig())) throw new IllegalStateException();
        Window window = new Window(id, current.revision(), from, to);
        var versions = window.read("设备修订", () -> store.versions(id, Long.MAX_VALUE, 50));
        if (versions != null && !versions.isEmpty()) window.bind(versions);
        Capability capability = window.read("协议能力", () -> {
            var descriptor = protocols.resolve(device.getProtocolType());
            if (descriptor == null || !descriptor.code().matches("[A-Z0-9_./-]{1,48}")) throw new IllegalStateException();
            return new Capability(descriptor.code(), descriptor.implementationState(), descriptor.writeCapability(),
                    descriptor.subscriptionCapability(), descriptor.browseCapability());
        });
        if (window.boundary == null) {
            window.notes.add("缺少当前实例修订锚点，已排除不能区分同名旧设备的历史、日志和下游记录。");
        } else {
            if (auditAllowed) {
                window.read("管理审计", () -> window.operations(store));
                if (auditGap) window.notes.add("当前进程存在未确认写入的管理审计，操作证据可能不完整。");
            } else window.notes.add("未授权读取管理审计，不关联操作请求。");
            window.revisions(versions);
            if (window.start() <= to) {
                window.read("运行日志", () -> window.logs(logs));
                window.read("告警", () -> window.alarms(reads.read(1100,
                        () -> alarms.query(id, null, null, null, null, null, window.start(), to, 30))));
                window.read("云端结果", () -> window.reports(reads.read(1100,
                        () -> results.query(id, window.start(), to, 1, 30))));
                window.read("上报积压", () -> {
                    var service = outbox.getIfAvailable();
                    if (service == null) throw new IllegalStateException();
                    if (!service.isEnabled()) return window.notes.add("发件箱未启用。");
                    // 指定设备的仓储过滤可能遍历整个索引，改取有界最新页，严格按提交成员二次过滤。
                    return window.backlog(reads.read(900, () -> service.list(null, null, 40)));
                });
            }
        }
        // 旧库没有版本记录时仍能检查当前运行窗口，但查询版本失败不得当作旧库。
        Quality quality = versions == null ? null : window.read("运行窗口", () -> runtimeEvidence(window));
        if (quality == null) window.notes.add("未取得可核实的当前采集质量快照。");
        requireRevision(id, window.revision);
        return window.finish(capability, quality);
    }

    /** 预览后以及多来源读取结束时复核持久修订，删除重建或并发编辑均要求重读。 */
    void requireRevision(String id, String expected) {
        if (storage.getObject().findDeviceSummary(id).filter(row -> id.equals(row.deviceId())
                && expected.equals(Long.toString(row.revision()))).isEmpty()) throw new IllegalStateException("设备修订已变化");
    }

    private Quality runtimeEvidence(Window window) {
        var state = runtime.snapshot(window.id);
        var current = state.runtime();
        if (!window.id.equals(state.deviceId()) || !window.id.equals(current.deviceId())) throw new IllegalStateException();
        if (!current.running()) {
            window.notes.add("当前没有已运行的采集任务，不能回填上一代点位事实。");
            return null;
        }
        long generation = state.generation();
        var facts = tracker.snapshot(window.id, generation);
        var evidence = state.acquisitionEvidence();
        if (evidence == null || facts.evidence() == null || evidence.openedAt() > window.to
                || current.startedAt() > window.to || generation != current.generation()
                || generation != evidence.generation() || !evidence.runtimeId().equals(facts.evidence().runtimeId())
                || evidence.openedAt() != facts.evidence().openedAt()
                || (window.boundary != null && evidence.openedAt() <= window.boundary)
                || current.configVersion() != scheduler.getAppliedConfigVersion(window.id)) throw new IllegalStateException();
        var stages = window.read("阶段监测", () -> tracker.diagnostics(window.id, generation, current.configVersion()));
        var after = scheduler.getDeviceRuntimeSnapshot(window.id);
        if (!after.running() || after.generation() != generation || after.configVersion() != current.configVersion()
                || after.startedAt() != current.startedAt()) throw new IllegalStateException();
        return DiagnosticRuntimeEvidence.append(window, state, facts, stages);
    }

    /** 每次请求独占；对外只给出固定分类，原文、操作者和未匹配行留在来源内部。 */
    static final class Window {
        final String id;
        final String revision;
        final long from;
        final long to;
        final List<String> notes = new ArrayList<>();
        final List<Event> rows = new ArrayList<>();
        private final Map<String, String> requestByRevision = new HashMap<>();
        private Long boundary;

        Window(String id, long revision, long from, long to) {
            this.id = id;
            this.revision = Long.toString(revision);
            this.from = from;
            this.to = to;
        }

        <T> T read(String label, Supplier<T> supplier) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException();
            int before = rows.size();
            try {
                return supplier.get();
            } catch (RuntimeException unavailable) {
                rows.subList(before, rows.size()).clear();
                notes.add(label + "读取失败、超时或归属无法核实，未据此判断正常。");
                return null;
            }
        }

        void bind(List<Version> versions) {
            Version latest = versions.get(0);
            if (latest.incarnation() == null || latest.incarnation().isBlank()
                    || !revision.equals(Long.toString(latest.revision())) || versions.stream().anyMatch(v ->
                    !id.equals(v.deviceId()) || !latest.incarnation().equals(v.incarnation()) || v.createdMs() <= 0
                            || "DELETE".equals(v.operation()))) throw new IllegalStateException();
            Version oldest = versions.get(versions.size() - 1);
            if (oldest.createdMs() > to) throw new IllegalArgumentException("所选时间早于可核实的设备实例");
            boundary = oldest.createdMs();
            if (!"CREATE".equals(oldest.operation())) notes.add("仅能核实最近的同实例修订，较早证据已排除。");
        }

        long start() { return boundary == null ? from : Math.max(from, boundary + 1); }
        boolean includes(long at) { return at >= start() && at <= to; }

        void add(long at, Source source, String kind, Basis basis, String generation, String point,
                 String request, String version, Long duration, boolean unresolved) {
            if (at < from || at > to || (source != Source.CONFIG && !includes(at))) return;
            String safePoint = point != null && point.length() <= 256 && !point.isBlank()
                    && point.chars().noneMatch(Character::isISOControl) ? point : null;
            String safeRequest = request != null && request.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
                    ? request : null;
            rows.add(new Event(at, source, kind, basis, generation, safePoint, safeRequest, version, duration, unresolved));
        }

        void revisions(List<Version> versions) {
            for (var v : versions) {
                String rev = Long.toString(v.revision());
                add(v.createdMs(), Source.CONFIG, "CREATE".equals(v.operation()) ? "创建配置" : "更新配置",
                        Basis.EVENT, null, null, requestByRevision.get(rev), rev, null, false);
            }
        }

        boolean operations(SqliteConfigService store) {
            var page = store.operations(new OperationJournal.Query(null, id, null, null, null, from, to, null));
            notes.add("管理审计仅关联本设备修订和启停、控制请求；受理不等于完成，审计编号不是运行日志请求号。");
            if (page.before() != null || page.earlierRemoved()) notes.add("审计仅读取最近一页，存在更早记录或保留裁剪。");
            for (var e : page.events()) {
                if (!id.equals(e.deviceId())) continue;
                if (e.revision() != null && e.result() == OperationJournal.Result.COMMITTED) {
                    requestByRevision.put(Long.toString(e.revision()), e.requestId());
                    continue;
                }
                String operation = switch (e.action()) {
                    case "DeviceController.startDevice", "DeviceController.startLocalDevice" -> "启动请求";
                    case "DeviceController.stopDevice" -> "停止请求";
                    case "ControlController.writePoint", "ControlController.writePoints" -> "写入请求";
                    case "ControlController.executeCommand" -> "命令请求";
                    default -> null;
                };
                if (operation != null) add(e.occurredMs(), Source.OPERATION, operation + " · " + e.result().name(),
                        Basis.EVENT, null, null, e.requestId(), null, null, false);
            }
            return true;
        }

        boolean logs(OperationLogger logger) {
            int matched = 0;
            if (!logger.isStarted()) throw new IllegalStateException();
            for (var entry : logger.query(null, null, id, 100).stream().distinct().toList()) {
                if (!includes(entry.timestamp())) continue;
                var match = DiagnosticRuntimeEvidence.matchLog(entry, id);
                if (match == null) continue;
                add(entry.timestamp(), Source.LOG, match.kind(), Basis.EVENT, match.generation(), null,
                        entry.requestId(), null, null, false);
                matched++;
            }
            return notes.add(matched == 0 ? "近端缓冲未找到可精确归属的日志，不代表没有异常。"
                    : "日志仅在当前进程最近 100 个候选中匹配已知格式，重连受限日志有抑制，未读取日志文件。");
        }

        boolean alarms(AlarmLifecycleResponse response) {
            if ("disabled".equals(response.status())) return notes.add("告警历史未启用。");
            if (!"success".equals(response.status())) throw new IllegalStateException();
            Set<String> seen = new HashSet<>();
            for (var alarm : response.items()) {
                if (!id.equals(alarm.deviceId()) || !includes(alarm.occurredAt()) || alarm.startedAt() <= boundary
                        || alarm.alarmId() == null || alarm.alarmId().isBlank() || !seen.add(alarm.alarmId())) continue;
                Long end = alarm.recoveredAt();
                boolean recovered = end != null && end >= alarm.startedAt() && end <= to;
                long duration = (recovered ? end : to) - alarm.startedAt();
                add(alarm.occurredAt(), Source.ALARM, "告警触发", Basis.EVENT, null, alarm.pointId(), null,
                        null, duration >= 0 ? duration : null, !recovered);
                if (recovered) add(end, Source.ALARM, "告警恢复", Basis.EVENT, null, alarm.pointId(), null, null, duration, false);
            }
            return notes.add("告警仅覆盖窗内最近 30 次触发及其恢复；未见恢复不等于当前仍在告警。");
        }

        boolean reports(CloudReportResultPage page) {
            if (page.readStatus() == CloudReportResultPage.ReadStatus.DISABLED) return notes.add("云端结果历史未启用。");
            if (page.readStatus() != CloudReportResultPage.ReadStatus.SUCCESS) throw new IllegalStateException();
            Set<String> seen = new HashSet<>();
            for (var result : page.items()) {
                if (result.createdAt() <= boundary || !result.localDeviceIds().contains(id)
                        || !includes(result.completedAt()) || !seen.add(result.messageId())) continue;
                String kind = switch (result.status()) {
                    case ACK_CONFIRMED -> "业务确认并提交";
                    case PUBLISHED -> "已发布（非业务确认）";
                    case FAILED -> "投递失败隔离";
                };
                // attempts 是失败计数；成功前有一次失败已是重试，隔离时计数包含本次失败。
                boolean retried = result.attempts() > (result.status() == CloudReportResultStatus.FAILED ? 1 : 0);
                add(result.completedAt(), Source.REPORT, retried ? "重试后" + kind : kind,
                        Basis.EVENT, null, null, null, null, null, false);
            }
            return notes.add("云端仅取最近 30 条已记录终态，无法证明补写历史完整。");
        }

        boolean backlog(List<CloudOutboxMessage> messages) {
            Set<String> seen = new HashSet<>();
            for (var message : messages) {
                if (!includes(message.getCreatedAt()) || !message.containsLocalDevice(id)
                        || !seen.add(message.getMessageId())) continue;
                String kind = switch (message.getStatus()) {
                    case PENDING -> "等待发送";
                    case PUBLISHING -> "发布中";
                    case WAITING_ACK -> "等待业务确认";
                    case WAITING_CONFIG -> "等待配置";
                    case COMMITTING -> "等待本地提交";
                    case ISOLATED -> "已隔离";
                };
                add(message.getCreatedAt(), Source.OUTBOX, "入队 · 当前" + kind, Basis.SNAPSHOT, null, null,
                        null, null, null, false);
            }
            return notes.add("积压只检查发件箱最新 40 个候选中的设备成员；时间为入队时间，状态为查询时快照，不代表总量。");
        }

        Timeline finish(Capability capability, Quality quality) {
            // 在各来源脱敏前按真实身份去重；同毫秒的不同告警和消息可能投影为相同展示行。
            var sorted = rows.stream().sorted(Comparator.comparingLong(Event::at).reversed()
                    .thenComparing(Event::source).thenComparing(Event::kind)
                    .thenComparing(Event::pointId, Comparator.nullsLast(Comparator.naturalOrder()))).toList();
            if (sorted.size() > ROW_LIMIT) notes.add("仅保留最近 300 条可关联证据，请缩短时间窗。");
            return new Timeline(id, revision, from, to, System.currentTimeMillis(), boundary, capability, quality,
                    List.copyOf(sorted.subList(0, Math.min(ROW_LIMIT, sorted.size()))), List.copyOf(notes));
        }
    }
}
