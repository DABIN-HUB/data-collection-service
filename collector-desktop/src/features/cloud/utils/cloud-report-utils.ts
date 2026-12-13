import type { CloudReportResultPage } from "@/types/cloud";
import type { CloudReportMetricsResponse } from "@/types/monitor";

/** 归档统计只使用本轮可信证据；补写和缺口是独立的全局读数。 */
export function historyCounts(page: CloudReportResultPage | null) {
  const success = page?.readStatus === "SUCCESS" && Array.isArray(page.items);
  const hasDiagnostics = success || page?.readStatus === "UNAVAILABLE";
  const pendingCount = hasDiagnostics ? validCount(page?.pendingCount) : null;
  const missingCount = hasDiagnostics ? validCount(page?.missingCount) : null;
  const total = validCount(page?.total);
  const ackCount = validCount(page?.ackCount);
  const reliable = success && pendingCount === 0 && missingCount === 0
    && total !== null && total >= page.items.length && ackCount !== null && ackCount <= total;
  return {
    pendingCount, missingCount,
    hasGaps: (pendingCount !== null && pendingCount > 0) || (missingCount !== null && missingCount > 0),
    total: reliable ? total : null,
    ackCount: reliable ? ackCount : null,
    complete: reliable && page?.complete === true
  };
}

function validCount(value: unknown): number | null {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0 ? value : null;
}

export interface CloudMetricRow {
  label: string;
  value: string;
}

export interface ReportSummary {
  pending: number | null;
  pendingAck: number | null;
  isolated: number | null;
  processors: number | null;
  riskLevel: "LOW" | "MEDIUM" | "HIGH" | "UNKNOWN";
}

export type CloudOperationalStatus = "DISABLED" | "READY" | "DEGRADED" | "UNAVAILABLE";

export interface CloudOperationalState {
  status: CloudOperationalStatus;
  text: string;
  description: string;
  disabledEvidence: string;
}

export function cloudStatusText(status: unknown): string {
  const key = String(status || "").toUpperCase();
  return ({
    OK: "正常",
    UP: "正常",
    ONLINE: "正常",
    SUCCESS: "正常",
    WARN: "存在风险",
    WARNING: "存在风险",
    DEGRADED: "存在风险",
    ERROR: "异常",
    FAILED: "异常",
    DOWN: "异常",
    DISABLED: "未启用"
  } as Record<string, string>)[key] || "未知";
}

export function buildCloudEnabledText(report: CloudReportMetricsResponse | null | undefined): string {
  const enabled = asRecord(report).enabled;
  if (enabled === true) {
    return "云端上报已启用";
  }
  if (enabled === false) {
    return "云端上报未启用";
  }
  return "云端上报启用状态未知";
}

export function summarizeReportMetrics(report: CloudReportMetricsResponse | null | undefined): ReportSummary {
  const record = asRecord(report);
  const outbox = asRecord(record.outbox);
  const ackRuntime = asRecord(record.ackRuntime);
  const pending = validCount(outbox.pendingCount ?? outbox.pending ?? record.pendingCount);
  const pendingAck = validCount(outbox.pendingAckCount ?? ackRuntime.pendingCount ?? record.pendingAckCount);
  const isolated = validCount(outbox.isolatedCount ?? record.isolatedCount);
  const processors = Array.isArray(record.processors) ? record.processors.length : validCount(record.processorCount);
  const riskLevel = (isolated !== null && isolated > 0) || (pendingAck !== null && pendingAck > 100) ? "HIGH"
    : (pending !== null && pending > 0) || (pendingAck !== null && pendingAck > 0) ? "MEDIUM"
      : pending === null || pendingAck === null || isolated === null ? "UNKNOWN" : "LOW";
  return { pending, pendingAck, isolated, processors, riskLevel };
}

export function classifyCloudOperationalState(
  report: CloudReportMetricsResponse | null | undefined,
  unavailable = false
): CloudOperationalState {
  if (unavailable) {
    return {
      status: "UNAVAILABLE",
      text: "状态不可用",
      description: "云上报状态接口暂不可用，当前显示最后一次成功数据。",
      disabledEvidence: ""
    };
  }
  if (!report) {
    return {
      status: "UNAVAILABLE",
      text: "状态未知",
      description: "尚未获取云上报状态。",
      disabledEvidence: ""
    };
  }
  const record = asRecord(report);
  if (record.enabled === false) {
    return {
      status: "DISABLED",
      text: "功能已禁用",
      description: "后端指标明确返回 enabled=false，云端上报功能未启用。",
      disabledEvidence: "enabled=false"
    };
  }
  const explicitStatus = String(record.status ?? record.state ?? "").toUpperCase();
  if (explicitStatus === "DISABLED") {
    return {
      status: "DISABLED",
      text: "功能已禁用",
      description: "后端指标明确返回 DISABLED 状态，云端上报功能未启用。",
      disabledEvidence: "status=DISABLED"
    };
  }
  if (record.enabled !== true && !explicitStatus) {
    return {
      status: "UNAVAILABLE",
      text: "状态未知",
      description: "现有响应缺少 enabled 或 status/state 证据，无法可靠判断云上报是否启用。",
      disabledEvidence: ""
    };
  }
  const summary = summarizeReportMetrics(report);
  if (["WARN", "WARNING", "DEGRADED", "ERROR", "FAILED", "DOWN"].includes(explicitStatus) || ["HIGH", "MEDIUM"].includes(summary.riskLevel) || buildCloudRisks(report).some((risk) => risk !== "未发现已知上报风险")) {
    return {
      status: "DEGRADED",
      text: "链路降级",
      description: "云上报指标可读取，但 outbox / ACK / 风险项显示部分链路需要关注。",
      disabledEvidence: ""
    };
  }
  return {
    status: "READY",
    text: "链路就绪",
    description: "云上报指标已加载，核心 reporting 链路未发现已知风险。",
    disabledEvidence: ""
  };
}

export function buildCloudSummaryCards(report: CloudReportMetricsResponse | null | undefined): CloudMetricRow[] {
  const record = asRecord(report);
  const outbox = asRecord(record.outbox);
  const ackRuntime = asRecord(record.ackRuntime);
  return [
    { label: "待发送", value: String(validCount(outbox.pendingCount) ?? "-") },
    { label: "待 ACK", value: String(validCount(outbox.pendingAckCount ?? ackRuntime.pendingCount) ?? "-") },
    { label: "隔离消息", value: String(validCount(outbox.isolatedCount) ?? "-") }
  ];
}

export function buildCloudStrategyRows(report: CloudReportMetricsResponse | null | undefined): CloudMetricRow[] {
  const record = asRecord(report);
  const configured = asRecord(record.configured);
  const batch = asRecord(record.batch);
  const ack = asRecord(record.ack);
  const outbox = asRecord(record.outbox);
  return [
    { label: "总开关", value: record.enabled ? "已启用" : "未启用" },
    { label: "上报模式", value: String(valueOf(record, ["mode"], "-")) },
    { label: "云服务商", value: String(valueOf(record, ["cloudProvider", "provider"], "-")) },
    { label: "可上报点位", value: `${validCount(configured.reportablePointCount) ?? "未知"} / ${validCount(configured.pointCount) ?? "未知"}` },
    { label: "批量聚合", value: batch.enabled ? `最多 ${valueOf(batch, ["maxPropertiesPerPack"], "-")} 属性` : "未启用" },
    { label: "ACK 提交点", value: String(valueOf(ack, ["commitOn"], "-")) },
    { label: "ACK 超时", value: valueOf(ack, ["timeoutMs"], null) === null ? "-" : `${valueOf(ack, ["timeoutMs"], "-")} ms` },
    { label: "可靠发件箱", value: outbox.enabled ? "已启用" : "未启用" }
  ];
}

export function buildCloudOperationalRows(report: CloudReportMetricsResponse | null | undefined): CloudMetricRow[] {
  const record = asRecord(report);
  const ack = asRecord(record.ack);
  const ackRuntime = asRecord(record.ackRuntime);
  return [
    ...buildCloudSummaryCards(report),
    { label: "ACK 成功", value: String(validCount(ackRuntime.successCount) ?? "-") },
    { label: "ACK 失败", value: String(validCount(ackRuntime.failureCount) ?? "-") },
    { label: "ACK 提交点", value: String(valueOf(ack, ["commitOn"], "-")) },
    { label: "ACK 超时", value: valueOf(ack, ["timeoutMs"], null) === null ? "-" : `${valueOf(ack, ["timeoutMs"], "-")} ms` }
  ];
}

export function buildCloudRisks(report: CloudReportMetricsResponse | null | undefined): string[] {
  const risks = asRecord(report).risks;
  return Array.isArray(risks) && risks.length ? risks.map((risk) => String(risk)) : ["未发现已知上报风险"];
}

function asRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value) ? value as Record<string, unknown> : {};
}

function valueOf(value: unknown, keys: string[], fallback: unknown): unknown {
  const record = asRecord(value);
  for (const key of keys) {
    if (record[key] !== undefined && record[key] !== null) {
      return record[key];
    }
  }
  return fallback;
}
