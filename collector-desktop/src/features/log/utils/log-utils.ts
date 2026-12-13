import type { ExceptionSummary, LogRow } from "@/types/monitor";
import type { OpsLogQuery } from "@/types/ops";

import type { LogServerQueryContext, LogVisibleQueryContext } from "./log-request-lifecycle";

export interface LogFilterInput {
  level?: string;
  logger?: string;
  keyword?: string;
  deviceId?: string;
  thread?: string;
  limit?: number;
}

export interface LogSummary {
  total: number;
  error: number;
  warn: number;
  loggerCount: number;
  threadCount: number;
}

export function buildLogQueryParams(input: LogFilterInput): OpsLogQuery {
  return {
    level: normalizeOptional(input.level)?.toUpperCase(),
    logger: normalizeOptional(input.logger),
    keyword: normalizeOptional(input.keyword),
    limit: normalizeLimit(input.limit)
  };
}

export function filterLogRows(rows: LogRow[], input: LogFilterInput): LogRow[] {
  const level = normalizeOptional(input.level)?.toUpperCase();
  const logger = normalizeOptional(input.logger)?.toLowerCase();
  const keyword = normalizeOptional(input.keyword)?.toLowerCase();
  const deviceId = normalizeOptional(input.deviceId);
  const thread = normalizeOptional(input.thread)?.toLowerCase();
  return rows.filter((row) => {
    const rowLevel = String(row.level || "").toUpperCase();
    const rowLogger = String(row.logger || "").toLowerCase();
    const rowThread = String(row.thread || "").toLowerCase();
    return (!level || rowLevel === level)
      && (!logger || rowLogger.includes(logger))
      && (!thread || rowThread.includes(thread))
      && (!deviceId || logDeviceIdentity(row) === deviceId)
      && (!keyword || logSearchText(row).toLowerCase().includes(keyword));
  });
}

export function exportLogRowsAsJson(rows: LogRow[]): string {
  return JSON.stringify(rows, null, 2);
}

export function exportLogRowsAsText(rows: LogRow[]): string {
  return rows.map((row) => [
    formatTime(row.timestamp || row.time),
    row.level || "INFO",
    row.logger || row.deviceName || row.deviceId || "-",
    row.thread || "-",
    row.message || row.content || ""
  ].map((value) => String(value ?? "")).join("\t")).join("\n");
}

export function summarizeLogRows(rows: LogRow[]): LogSummary {
  const loggers = new Set<string>();
  const threads = new Set<string>();
  return rows.reduce<LogSummary>((summary, row) => {
    const level = String(row.level || "").toUpperCase();
    if (level === "ERROR") {
      summary.error += 1;
    }
    if (level === "WARN" || level === "WARNING") {
      summary.warn += 1;
    }
    if (row.logger) {
      loggers.add(String(row.logger));
    }
    if (row.thread) {
      threads.add(String(row.thread));
    }
    summary.total += 1;
    summary.loggerCount = loggers.size;
    summary.threadCount = threads.size;
    return summary;
  }, { total: 0, error: 0, warn: 0, loggerCount: 0, threadCount: 0 });
}

// 运行日志没有独立设备列时，仅识别明确标注的完整设备标识；多设备消息不作单设备归属。
export function logDeviceIdentity(row: LogRow): string {
  if (typeof row.deviceId === "string" && row.deviceId.trim()) return row.deviceId.trim();
  const message = String(row.message || row.content || "");
  const labels = /(?:^|[\s,，;；(（[])(?:device_?id\s*[:=：]\s*|设备(?:ID|标识)?(?:\s*[:=：]\s*|\s+))([^\s,，;；)）\]。]+)/gi;
  const ids = new Set(Array.from(message.matchAll(labels), match => match[1]));
  return ids.size === 1 ? [...ids][0] : "";
}

export function describeLogQuery(context: LogServerQueryContext): string {
  const level = ({ ERROR: "错误", WARN: "警告", INFO: "信息", DEBUG: "调试" } as Record<string, string>)[context.level];
  return `${level || context.level || "全部级别"} · 记录器 ${context.logger || "不限"} · 关键字 ${context.keyword ? `“${context.keyword}”` : "不限"} · 上限 ${context.limit ?? "默认"} 条`;
}

export function describeLogFilters(context: LogVisibleQueryContext): string {
  return `${context.deviceId || "全部设备"} · 线程 ${context.thread || "不限"}`;
}

// 异常监控从队尾追加，返回的 recent 是从旧到新的有界摘要。不能按消息、设备名或局部 ID 猜归属。
export function latestExceptionInScope(recent: ExceptionSummary[], deviceId: string): ExceptionSummary | undefined {
  for (let index = recent.length - 1; index >= 0; index--) {
    const item = recent[index];
    if (!item || typeof item !== "object" || Array.isArray(item)) continue;
    if (!deviceId || (typeof item.deviceId === "string" && item.deviceId.trim() === deviceId)) return item;
  }
  return undefined;
}

// 摘要仅用于展示，不能把整句送入日志接口的连续子串检索。
export function buildLogSearchFromException(exception: Record<string, unknown>): string {
  return [exception.deviceId, exception.pointId, exception.category, exception.message]
    .map((value) => String(value || "").trim())
    .filter(Boolean)
    .join(" ");
}

export function exceptionLogKeyword(exception: ExceptionSummary): string {
  // 请求标识本身就是后端检索字段；否则选一段消息或点位等特征，而非拼接多个条件。
  const message = exception.message?.trim() || "";
  const tokens = message.match(/[\p{L}\p{N}_-]{2,}/gu) || [];
  const feature = tokens.find(token => /超时|失败|异常|断开|拒绝|timeout|failed|refused/i.test(token))
    || tokens.find(token => token !== exception.deviceId && !["设备", "点位", "deviceId", "pointId"].includes(token));
  return [exception.requestId, exception.pointId, feature, exception.exceptionType, exception.category]
    .find(value => typeof value === "string" && value.trim() && !/\s|\*|^unknown$/i.test(value.trim()))?.trim() || "";
}

export function buildLogExportFilename(type: "json" | "txt", now: number = Date.now()): string {
  const stamp = new Date(now).toISOString().replace(/[:.]/g, "-");
  return `collector-logs-${stamp}.${type}`;
}

function logSearchText(row: LogRow): string {
  return [
    row.requestId,
    row.timestamp,
    row.time,
    row.level,
    row.logger,
    row.thread,
    row.deviceId,
    row.deviceName,
    row.message,
    row.content
  ].map((value) => String(value || "")).join(" ");
}

function normalizeOptional(value: unknown): string | undefined {
  const text = String(value || "").trim();
  return text || undefined;
}

function normalizeLimit(value: unknown): number | undefined {
  const number = Number(value);
  if (!Number.isFinite(number)) {
    return undefined;
  }
  return Math.max(1, Math.min(2000, Math.trunc(number)));
}

function formatTime(value: unknown): string {
  if (typeof value === "number") {
    return new Date(value).toISOString();
  }
  return value ? String(value) : "-";
}
