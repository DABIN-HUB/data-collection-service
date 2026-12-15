package com.wangbin.collector.api.application;

import com.wangbin.collector.core.report.outbox.CloudReportEvidence;
import com.wangbin.collector.core.report.outbox.CloudReportEvidence.Fact;
import com.wangbin.collector.core.report.outbox.CloudReportEvidence.Kind;
import com.wangbin.collector.core.report.outbox.CloudReportResult;
import com.wangbin.collector.core.report.outbox.CloudReportResultPage;
import com.wangbin.collector.core.report.outbox.CloudReportResultStatus;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 只读核对：[开始，结束) 内期初积压并新增，应等于期末未完成并去重终态。 */
public final class CloudReconciliation {
    /** 超过三次检查周期视为没有连续观察。 */
    private static final long MAX_DISTANCE = 45_000;
    private final Scope scope;
    private final Set<String> warnings = new LinkedHashSet<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, Fact> identities = new HashMap<>();
    private final Set<String> active = new LinkedHashSet<>();
    private boolean truncated;
    private boolean covered;
    private long first;
    private long last;

    public record Scope(String deviceId, String gatewayDeviceId, String cloudDeviceId, long startTs, long endTs) {
        private boolean matches(List<String> devices, String gateway, String cloud) {
            return (deviceId == null || devices.contains(deviceId))
                    && (gatewayDeviceId == null || gatewayDeviceId.equals(gateway))
                    && (cloudDeviceId == null || cloudDeviceId.equals(cloud));
        }
    }

    /** 每个业务身份只占一行；过滤和未成消息的决策引用不计入已入队数。 */
    public record Row(String messageId, List<String> devices, String gateway, String cloud,
                      boolean opening, boolean added, boolean closing, List<Kind> stages,
                      CloudReportResultStatus terminal, CloudReportResultStatus archived,
                      Long completedAt, List<String> differences) { }

    public record Report(Scope scope, long observedAt, CloudReportEvidence.State evidenceState,
                         CloudReportResultPage.ReadStatus readStatus, Long firstCheckpoint, Long lastCheckpoint,
                         boolean closed, boolean complete, boolean truncated, Long pendingCount, Long missingCount,
                         List<String> warnings, List<Row> items) { }

    CloudReconciliation(Scope scope) {
        this.scope = scope;
    }

    Report evaluate(CloudReportEvidence.Snapshot snapshot, CloudReportResultPage history) {
        if (snapshot.state() != CloudReportEvidence.State.READY) warnings.add("独立证据未启用、尚未就绪或不可用");
        List<Fact> facts = snapshot.facts();
        int begin = -1;
        int end = -1;
        long highWater = 0;
        for (int i = 0; i < facts.size(); i++) {
            Fact fact = facts.get(i);
            // 最近的期初检查点可能落在回拨之后；不能跳过已扫到的同一窗口或期后的倒灌。
            if (fact.at() < highWater && highWater >= scope.startTs() && fact.at() < scope.endTs()) {
                warnings.add("时钟回退或迟到事实穿过查询区间，无法确认完整性");
            }
            highWater = Math.max(highWater, fact.at());
            if (fact.messageId() != null && !fact.devices().isEmpty()) identities.putIfAbsent(fact.messageId(), fact);
            if (fact.kind() != Kind.CHECKPOINT) continue;
            if (fact.at() < scope.startTs()) begin = i;
            if (end < 0 && fact.at() >= scope.endTs()) end = i;
        }
        if (begin >= 0) first = facts.get(begin).at();
        if (end >= 0) last = facts.get(end).at();
        covered = begin >= 0 && end > begin && snapshot.state() == CloudReportEvidence.State.READY;
        if (first == 0) warnings.add("缺少期初检查点，不能回推旧数据");
        if (last == 0) warnings.add("尚无覆盖期末的持久检查点，请稍后重查");
        if (begin >= 0) loadCheckpoint(facts.get(begin));
        scan(facts, begin, end);
        boolean readable = history.readStatus() == CloudReportResultPage.ReadStatus.SUCCESS;
        if (!readable) warnings.add("终态历史未启用或读取失败，不推断缺失数量");
        boolean settled = Long.valueOf(0).equals(history.pendingCount()) && Long.valueOf(0).equals(history.missingCount());
        if (!settled) {
            warnings.add("全局补写或缺口未清零，或结果移交、暂存状态未知");
        }
        if (history.items().size() > CloudReportEvidence.WINDOW_LIMIT) truncated = true;
        for (CloudReportResult result : history.items()) {
            Entry row = row(result.messageId());
            if (row == null) continue;
            if (row.identity != null && !scope.matches(row.identity.devices(), row.identity.gateway(), row.identity.cloud())) {
                row.errors.add("同一消息归属冲突");
                row.identity = null;
            }
            if (row.archived != null) row.errors.add("重复归档");
            row.archived = result;
        }
        if (truncated) warnings.add("超过 500 个身份，展示部分证据；请缩小时间或设备范围");
        if (entries.values().stream().anyMatch(Entry::uncertain)) {
            warnings.add("存在入队、终态或历史移交缺口，不能证明区间封闭");
        }
        boolean closed = covered && !truncated && warnings.isEmpty();
        List<Row> rows = new ArrayList<>();
        for (Entry entry : entries.values()) rows.add(entry.finish(readable && settled && !truncated, closed));
        boolean complete = closed && rows.stream().allMatch(r -> r.differences().isEmpty());
        return new Report(scope, System.currentTimeMillis(), snapshot.state(), history.readStatus(),
                first == 0 ? null : first, last == 0 ? null : last, closed, complete, truncated,
                history.pendingCount(), history.missingCount(), List.copyOf(warnings), List.copyOf(rows));
    }

    private void scan(List<Fact> facts, int begin, int end) {
        boolean opened = false;
        boolean ended = false;
        long previous = first;
        long checkpoint = first;
        for (int i = begin + 1; i < facts.size(); i++) {
            Fact fact = facts.get(i);
            if (end < 0 || i <= end) {
                if (fact.at() < previous || fact.kind() == Kind.RESET || fact.kind() == Kind.GAP) {
                    discontinuity("重启、时钟回退或证据中断");
                }
                previous = fact.at();
            }
            if (!opened && fact.at() >= scope.startTs()) {
                boundary(true);
                opened = true;
            }
            if (!ended && fact.at() >= scope.endTs()) {
                boundary(false);
                ended = true;
            }
            if (fact.kind() == Kind.CHECKPOINT) {
                if (end < 0 || i <= end) {
                    if (checkpoint > 0 && fact.at() - checkpoint > MAX_DISTANCE) discontinuity("检查点间隔过长");
                    if (checkpoint > 0 && !active.equals(fact.activeIds())) {
                        discontinuity("活动发件箱与检查点身份集合不同");
                        for (String id : active) if (!fact.activeIds().contains(id)) mismatch(id);
                        for (String id : fact.activeIds()) if (!active.contains(id)) mismatch(id);
                    }
                    loadCheckpoint(fact);
                    checkpoint = fact.at();
                }
                continue;
            }
            if (fact.messageId() == null) continue;
            if (end < 0 || i <= end) {
                switch (fact.kind()) {
                    case QUEUED, REPLAY -> active.add(fact.messageId());
                    case SHADOW_COMMITTED, ISOLATED -> active.remove(fact.messageId());
                    default -> { }
                }
            }
            if (fact.at() < scope.startTs()) continue;
            if (!ended && !fact.devices().isEmpty()) {
                Fact identity = identities.get(fact.messageId());
                if (identity != null && scope.matches(fact.devices(), fact.gateway(), fact.cloud())
                        != scope.matches(identity.devices(), identity.gateway(), identity.cloud())) {
                    discontinuity("同一消息的设备或目标归属变化");
                }
            }
            if (ended) {
                Entry row = entries.get(fact.messageId());
                if (row != null) row.after(fact);
            } else {
                Entry row = scoped(fact.messageId());
                if (row != null) row.accept(fact);
            }
        }
        if (!opened) boundary(true);
        if (!ended) boundary(false);
    }

    private void loadCheckpoint(Fact fact) {
        // 旧证据可能含超过当前窗口上限的集合，不能靠设备过滤消除超限。
        if (fact.activeIds().size() > CloudReportEvidence.WINDOW_LIMIT) truncated = true;
        active.clear();
        active.addAll(fact.activeIds());
    }

    private void discontinuity(String reason) {
        warnings.add(reason);
        covered = false;
    }

    private void mismatch(String id) {
        Entry row = scoped(id);
        if (row != null) row.errors.add("检查点差集");
    }

    private void boundary(boolean opening) {
        for (String id : active) {
            Entry row = scoped(id);
            if (row == null) continue;
            if (opening) row.opening = true;
            else row.closing = true;
        }
    }

    private Entry scoped(String id) {
        Fact identity = identities.get(id);
        if (identity == null || identity.gateway() == null || identity.cloud() == null) {
            if (identity == null || identity.kind() != Kind.FILTERED || scope.cloudDeviceId() != null) {
                warnings.add("部分消息无法确认设备或目标归属");
            }
        }
        if (identity == null) {
            if (scope.deviceId() != null || scope.gatewayDeviceId() != null || scope.cloudDeviceId() != null) return null;
        } else if (!scope.matches(identity.devices(), identity.gateway(), identity.cloud())) return null;
        return row(id);
    }

    private Entry row(String id) {
        if (entries.size() >= CloudReportEvidence.WINDOW_LIMIT && !entries.containsKey(id)) {
            truncated = true;
            return null;
        }
        return entries.computeIfAbsent(id, key -> new Entry(key, identities.get(key)));
    }

    private static final class Entry {
        private final String id;
        private Fact identity;
        private final Set<Kind> stages = EnumSet.noneOf(Kind.class);
        private final Set<String> errors = new LinkedHashSet<>();
        private boolean opening;
        private boolean added;
        private boolean closing;
        private Fact terminal;
        private CloudReportResult archived;

        Entry(String id, Fact identity) {
            this.id = id;
            this.identity = identity;
        }

        private void accept(Fact fact) {
            boolean repeated = !stages.add(fact.kind());
            if (identity != null && !fact.devices().isEmpty() && (!identity.devices().equals(fact.devices())
                    || !Objects.equals(identity.gateway(), fact.gateway()) || !Objects.equals(identity.cloud(), fact.cloud())
                    || (identity.createdAt() > 0 && fact.createdAt() > 0 && identity.createdAt() != fact.createdAt()))) {
                errors.add("同一消息身份冲突");
            }
            switch (fact.kind()) {
                case EXPECTED, AGGREGATED -> { if (repeated) errors.add("重复应报"); }
                case QUEUED, REPLAY -> {
                    if (added || opening) errors.add("重复入队或重放");
                    added = true;
                }
                case SHADOW_COMMITTED, ISOLATED -> {
                    if (terminal != null) errors.add("重复终态");
                    terminal = fact;
                }
                case REPORT_REJECTED -> errors.add("上报入口拒绝，未形成应报决策");
                case PREPARATION_UNKNOWN -> errors.add("上报准备异常，无法确认是否已入队");
                case NOT_STAGED -> errors.add("未入队");
                case STAGE_UNKNOWN -> errors.add("入队结果不明");
                case IGNORED_ACK -> errors.add("重复、乱序或迟到确认未采纳");
                case LATE_ACK -> errors.add("迟到确认");
                case STAGING_FAILED -> errors.add("结果暂存失败");
                case HISTORY_MISSING -> errors.add("结果记录缺口");
                default -> { }
            }
        }

        private void after(Fact fact) {
            switch (fact.kind()) {
                case BACKFILLED, ARCHIVED -> { if (terminal != null) stages.add(fact.kind()); }
                case HISTORY_PENDING, HISTORY_MISSING, STAGING_FAILED -> { if (terminal != null) accept(fact); }
                case IGNORED_ACK, LATE_ACK -> errors.add("期后确认");
                case SHADOW_COMMITTED, ISOLATED -> { if (closing) errors.add("期后才完成"); }
                default -> { }
            }
        }

        private boolean uncertain() {
            return stages.contains(Kind.NOT_STAGED) || stages.contains(Kind.STAGE_UNKNOWN)
                    || stages.contains(Kind.REPORT_REJECTED) || stages.contains(Kind.PREPARATION_UNKNOWN)
                    || stages.contains(Kind.STAGING_FAILED) || stages.contains(Kind.HISTORY_MISSING)
                    || (terminal == null) != (archived == null) || pendingHistory()
                    || ((stages.contains(Kind.EXPECTED) || stages.contains(Kind.AGGREGATED)) && !added)
                    || (added && !stages.contains(Kind.EXPECTED) && !stages.contains(Kind.AGGREGATED)
                    && !stages.contains(Kind.REPLAY));
        }

        private boolean pendingHistory() {
            return stages.contains(Kind.HISTORY_PENDING) && !stages.contains(Kind.BACKFILLED)
                    && !stages.contains(Kind.ARCHIVED);
        }

        private Row finish(boolean readable, boolean closed) {
            if (identity == null && archived == null) errors.add("身份归属未知");
            if (terminal == null && !closing && (stages.contains(Kind.ACK) || stages.contains(Kind.PUBLISHED))) {
                errors.add("未确认提交去向");
            }
            if ((stages.contains(Kind.EXPECTED) || stages.contains(Kind.AGGREGATED)) && !added) errors.add("未见入队凭据");
            if (added && !stages.contains(Kind.EXPECTED) && !stages.contains(Kind.AGGREGATED)
                    && !stages.contains(Kind.REPLAY)) errors.add("缺少应报决策");
            if ((opening || added) != (closing || terminal != null) || (closing && terminal != null)) errors.add("收支身份不符");
            if (closing) errors.add(closed ? "期末未完成" : "待投递或提交，期末未确认");
            if (terminal != null && archived == null) errors.add(readable ? "缺少归档" : "归档未知");
            if (terminal == null && archived != null) errors.add(closed ? "仅有归档" : "终态证据未确认");
            if (terminal != null && archived != null && (terminal.outcome() != archived.status()
                    || terminal.at() != archived.completedAt() || terminal.createdAt() != archived.createdAt()
                    || !terminal.devices().equals(archived.localDeviceIds())
                    || !Objects.equals(terminal.gateway(), archived.gatewayDeviceId())
                    || !Objects.equals(terminal.cloud(), archived.cloudDeviceId())
                    || (archived.status() == CloudReportResultStatus.ACK_CONFIRMED && archived.ackAt() <= 0))) {
                errors.add("终态或归档身份冲突");
            }
            if (pendingHistory()) errors.add("待历史补写");
            return new Row(id, identity != null ? identity.devices() : archived == null ? List.of() : archived.localDeviceIds(),
                    identity != null ? identity.gateway() : archived == null ? null : archived.gatewayDeviceId(),
                    identity != null ? identity.cloud() : archived == null ? null : archived.cloudDeviceId(),
                    opening, added, closing, List.copyOf(stages), terminal == null ? null : terminal.outcome(),
                    archived == null ? null : archived.status(), terminal == null ? null : terminal.at(), List.copyOf(errors));
        }
    }
}
