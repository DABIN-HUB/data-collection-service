package com.wangbin.collector.api.application.diagnostic;

import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Basis;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Quality;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Source;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Window;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeState;
import com.wangbin.collector.core.collector.runtime.PointAcquisitionSnapshot;
import com.wangbin.collector.monitor.log.OperationLogger.OperationLogEntry;

import java.util.Comparator;
import java.util.regex.Pattern;

/** 运行事件、点位快照与确定格式的日志。没有事件时刻的状态不伪造转换时间。 */
final class DiagnosticRuntimeEvidence {
    /** 只匹配实际生命周期记录器的结构字段，不能把相似设备号或异常正文当成本设备。 */
    private static final Pattern LIFECYCLE = Pattern.compile(
            "^(采集器注册|设备连接完成并注册任务) deviceId=([^\\s]+) generation=([0-9]{1,19}) .+$");
    /** 重连结束不等于已经恢复采集。 */
    private static final Pattern RECONNECT = Pattern.compile(
            "^(设备重连开始|设备重连完成) deviceId=([^\\s]+) action=RECONNECT source=RECONNECT generation=([0-9]{1,19}) .+$");
    /** 限流记录器追加的是整个日志窗口的计数，不能归给单台设备。 */
    private static final Pattern RECONNECT_FAILURE = Pattern.compile(
            "^设备重连受限，设备=([^，\\s]+)，代次=([0-9]{1,19})，原因=(重连队列拒绝|协议重连未确认|协议重连异常)"
                    + "，重试等待毫秒=[0-9]+，窗口事件数=[0-9]+，累计事件数=[0-9]+，累计抑制日志=[0-9]+$");
    /** 只识别生命周期协调器的完整失败格式，不按设备编号前缀匹配。 */
    private static final Pattern LIFECYCLE_FAILURE = Pattern.compile(
            "^(启动设备失败|保存后预留设备启动失败|停止设备失败|连接设备失败|连接设备被中断|连接设备超时|连接设备被拒绝)"
                    + ", 设备=([^,\\s]+)(?:, (?:超时毫秒|队列长度)=[0-9]+)?$");
    /** 点位只投影最近受影响项，避免为正常点位产生大量证据行。 */
    private static final int POINT_LIMIT = 40;

    private DiagnosticRuntimeEvidence() { }

    record Match(String kind, String generation) { }

    static Match matchLog(OperationLogEntry entry, String id) {
        Pattern format = switch (entry.logger()) {
            case "com.wangbin.collector.core.collector.scheduler.DeviceLifecycleCoordinator" -> LIFECYCLE;
            case "com.wangbin.collector.core.collector.scheduler.ReconnectCoordinator" -> RECONNECT;
            default -> null;
        };
        if (format == null || entry.message() == null) return null;
        var match = format.matcher(entry.message());
        if (match.matches() && id.equals(match.group(2))) return new Match(match.group(1), match.group(3));
        if (format == RECONNECT) {
            var failure = RECONNECT_FAILURE.matcher(entry.message());
            return failure.matches() && id.equals(failure.group(1)) ? new Match(failure.group(3), failure.group(2)) : null;
        }
        var failure = LIFECYCLE_FAILURE.matcher(entry.message());
        return failure.matches() && id.equals(failure.group(2)) ? new Match(failure.group(1), null) : null;
    }

    static Quality append(Window window, DeviceRuntimeState state, AcquisitionRuntimeTracker.WindowSnapshot facts,
                          AcquisitionDiagnostics.Device stages) {
        long protocolAt = facts.protocolReadyAt();
        var runtime = state.runtime();
        String generation = Long.toString(state.generation());
        var evidence = state.acquisitionEvidence();
        window.add(runtime.startedAt(), Source.RUNTIME, "采集任务启动", Basis.EVENT, generation, null, null, null, null, false);
        if (protocolAt >= evidence.openedAt() && protocolAt <= state.generatedAt()) {
            window.add(protocolAt, Source.RUNTIME, "当前会话协议就绪", Basis.EVENT, generation, null, null, null, null, false);
        }
        if (runtime.reconnecting()) window.notes.add("查询时正在重连；下次重试计划不是已发生的连接事件。");
        if (evidence.first() != null) {
            window.add(evidence.first().committedAt(), Source.POINT, "本代首次有效提交", Basis.EVENT, generation,
                    evidence.first().pointId(), null, null, null, false);
        }
        if (evidence.clockIssueAt() != null && evidence.clockIssue() != null) {
            window.add(evidence.clockIssueAt(), Source.POINT, "时间异常 · " + evidence.clockIssue().name(), Basis.EVENT,
                    generation, null, null, null, null, false);
        }
        if (stages == null) window.notes.add("阶段监测未启用或读取窗口已失效。");
        else for (var stage : stages.stages()) {
            if (stage.latestAt() == null || stage.latestOutcome() == null) continue;
            String label = switch (stage.latestOutcome()) {
                case COMPLETED -> stage.stage() == AcquisitionDiagnostics.Stage.CONNECT ? "连接阶段完成" : null;
                case FAILED -> "阶段失败";
                case REJECTED -> "阶段拒绝";
                case CANCELLED -> "阶段取消";
            };
            if (label != null) window.add(stage.latestAt(), Source.RUNTIME, label + " · " + stage.stage().name(),
                    Basis.EVENT, generation, null, null, null, null, false);
        }
        var affected = state.points().values().stream().filter(PointAcquisitionSnapshot::participating)
                .map(point -> incident(point, facts.points().get(point.pointId()), window, evidence.openedAt()))
                .filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparingLong(Incident::latest).reversed().thenComparing(Incident::pointId))
                .limit(POINT_LIMIT + 1L).toList();
        if (affected.size() > POINT_LIMIT) window.notes.add("仅显示最近 40 个故障点位。");
        affected.stream().limit(POINT_LIMIT).forEach(row -> {
            boolean closed = row.recoveredAt() > 0 && row.recoveredAt() <= window.to;
            Long duration = closed ? row.durationMs() : Long.valueOf(window.to - row.at());
            if (!closed && row.at() < window.start()) {
                // 故障贯穿整个窗口时，两端都不在窗内。只标记窗末推断，不补造窗内触发事件。
                window.add(window.to, Source.POINT, "窗前已发生 · " + row.kind(), Basis.INFERENCE, generation,
                        row.pointId(), null, null, duration, true);
            } else {
                window.add(row.at(), Source.POINT, row.kind(), row.basis(), generation, row.pointId(), null, null,
                        duration, !closed);
            }
            if (closed) window.add(row.recoveredAt(), Source.POINT, "故障后首次有效核心提交", Basis.EVENT, generation,
                    row.pointId(), null, null, duration, false);
        });
        window.notes.add("仅覆盖当前代次每点最近一次连续故障。已恢复耗时从首次检测至首次有效提交；未恢复时长估至窗末。首采超时按点位期限推断。");
        return new Quality(state.generatedAt(), generation, Long.toString(runtime.configVersion()), state.health(),
                state.participatingPointCount(), state.goodPointCount(), state.failedPointCount(), state.stalePointCount(),
                state.waitingPointCount());
    }

    private record Incident(String pointId, String kind, Basis basis, long at, long recoveredAt, Long durationMs) {
        long latest() { return Math.max(at, recoveredAt); }
    }

    private static Incident incident(PointAcquisitionSnapshot point, AcquisitionRuntimeTracker.PointFactSnapshot fact,
                                     Window window, long openedAt) {
        long failure = point.lastFailureAt();
        if (failure >= openedAt && point.consecutiveFailures() == 0 && "NO_VALUE".equals(point.failureReason())
                && window.includes(failure)) {
            return new Incident(point.pointId(), "首个有效样本超时", Basis.INFERENCE, failure, 0L, null);
        }
        var interruption = fact == null ? null : fact.interruption();
        if (interruption == null || interruption.detectedAt() < openedAt || interruption.detectedAt() > window.to) return null;
        long start = interruption.detectedAt();
        long end = interruption.recoveredAt();
        if (end != 0L && end < start) {
            String warning = "运行时钟回拨，故障和恢复顺序无法用展示时间核实。";
            if (!window.notes.contains(warning)) window.notes.add(warning);
            return null;
        }
        if (end != 0L && end < window.start()) return null;
        return new Incident(point.pointId(), classify(interruption.reason()), Basis.EVENT, start,
                end <= window.to ? end : 0L, interruption.durationMs());
    }

    private static String classify(String reason) {
        if (reason == null) return "点位失败";
        return switch (reason) {
            case "CONFIG_ERROR" -> "点位配置异常";
            case "COMM_ERROR" -> "通信失败";
            case "DECODE_ERROR", "MAPPING_ERROR" -> "转换或映射失败";
            case "QUALITY_BAD" -> "质量不合格";
            case "CACHE_ERROR", "PROCESS_ERROR" -> "处理或缓存失败";
            case "NO_VALUE" -> "未取得有效值";
            default -> "点位失败";
        };
    }
}
