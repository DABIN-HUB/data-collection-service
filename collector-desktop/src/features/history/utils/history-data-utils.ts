import type { SemanticInterval } from "./history-semantics";
import type { AlarmRow } from "@/types/monitor";

export interface HistoryRow {
  event_ts?: number | string;
  ts?: number | string;
  value_text?: unknown;
  timestamp?: number | string;
  time?: number | string;
  value?: unknown;
  [key: string]: unknown;
}

/** 兼容旧列表的显示时间，不能作为分页边界或源修订证据。 */
export function historyEventTime(row: HistoryRow): number | null {
  return timestampOf(row.event_ts ?? row.eventTs ?? row.ts ?? row.timestamp ?? row.time);
}

/** 持久化查询键只认事件毫秒，不能借用存储主键或其他时间补证。 */
export function storedEventTime(row: HistoryRow): number | null {
  const time = timestampOf(row.event_ts ?? row.eventTs);
  return row.eventTs != null && timestampOf(row.eventTs) !== time ? null : time;
}

/** 告警列表、标线和游标都取原事件时刻，不以写入时间或最近重复时间平移告警。 */
export function historyAlarmTime(row: AlarmRow): number | null {
  // 通用告警归一化可能将存储 ts 回填到 timestamp，不能用它补造时间轴标记。
  return timestampOf(row.event_ts ?? row.eventTs);
}

export function timestampOf(raw: unknown): number | null {
  const text = typeof raw === "string" ? raw.trim() : "";
  const time = typeof raw === "number" ? raw : /^\d+$/u.test(text) ? Number(text)
    : /^\d{4}-\d\d-\d\dT.+(?:Z|[+-]\d\d:\d\d)$/iu.test(text) ? Date.parse(text) : NaN;
  return Number.isSafeInteger(time) && time > 0 && Number.isFinite(new Date(time).getTime()) ? time : null;
}

export function timeLabel(time: number | null): string {
  if (time === null) return "—";
  const date = new Date(time);
  const offset = -date.getTimezoneOffset();
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}.${String(date.getMilliseconds()).padStart(3, "0")} `
    + `UTC${offset < 0 ? "-" : "+"}${pad(Math.floor(Math.abs(offset) / 60))}:${pad(Math.abs(offset) % 60)}`;
}

export function historyDisplayValue(row: HistoryRow): unknown {
  return row.value_text ?? row.valueText ?? row.value ?? row.currentValue ?? row.val ?? "-";
}

export function historyNumericValue(row: HistoryRow): number | undefined {
  // 原始值可供排障，但不能冒充处理后的工程值。
  const raw = historyDisplayValue(row);
  if (typeof raw !== "number" && (typeof raw !== "string"
    || !/^[+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?$/iu.test(raw.trim()))) return undefined;
  const value = Number(raw);
  return Number.isFinite(value) ? value : undefined;
}

export const sampleLabels = {
  valid: "有效", failed: "处理失败", quality: "质量异常", unknown: "质量或处理结果未知",
  invalid: "无效数值", untimed: "采样时间证据不足", outside: "采样时间在窗外"
};

export interface HistorySample {
  time: number | null;
  eventTime: number | null;
  collectTime?: number | null;
  sourceTime?: number | null;
  sourceIncarnation?: string;
  sourceRevision?: number;
  sourceDeviceId?: string;
  sourcePointId?: string;
  sourceProtocol?: string;
  interval?: SemanticInterval;
  isolation?: string;
  timeSource: string;
  state: keyof typeof sampleLabels;
  processed: boolean | null;
  physical: { address?: unknown; dataType?: unknown; protocol?: unknown; unitId?: unknown };
  value?: number;
  mode: string;
  intervalMs?: number;
  unit: string;
  row: HistoryRow;
}

interface SampleContext {
  startTs: number;
  endTs: number;
  mode?: string;
  baseRevision?: number;
}

function jsonFields(raw: unknown): Record<string, unknown> | null {
  if (raw == null || raw === "") return {};
  try {
    const value = typeof raw === "string" ? JSON.parse(raw) : raw;
    return value && typeof value === "object" && !Array.isArray(value) ? value : null;
  } catch {
    return null;
  }
}

/** 设备子表名经过规范化；存在原始身份时不能仅凭表名和响应外层确认归属。 */
export function matchesHistoryTarget(row: HistoryRow, deviceId: string, pointId: string): boolean {
  const meta = jsonFields(row.metadata_json ?? row.metadataJson);
  return [row.device_id, row.deviceId, meta?.deviceId].every(id => id == null || id === deviceId)
    && [row.point_id, row.pointId, meta?.pointId].every(id => id == null || id === pointId);
}

/** 横轴始终使用持久事件键。保留不同的来源/采集时刻用于排障，不将迟到旧记录挪到另一个查询窗。 */
export function classifyHistoryRow(row: HistoryRow, context: SampleContext): HistorySample {
  const raw = jsonFields(row.raw_json ?? row.rawJson);
  const meta = jsonFields(row.metadata_json ?? row.metadataJson);
  const eventTime = storedEventTime(row);
  const sources = [row.sourceTimestamp, meta?.sourceTimestamp, raw?.sourceTimestamp].filter(t => t != null);
  const collections = [row.collectTime, raw?.collectTime, meta?.collectTime].filter(t => t != null);
  const source = sources[0];
  const collected = collections[0];
  const collectTime = collected == null ? undefined : timestampOf(collected);
  const sourceTime = source == null ? undefined : timestampOf(source);
  const damaged = !raw || !meta || sourceTime === null || collectTime === null
    || sources.some(t => timestampOf(t) !== sourceTime) || collections.some(t => timestampOf(t) !== collectTime);
  const fallback = meta?.eventTimeFallback != null || meta?.collectTimeSource === "INGRESS_FALLBACK";
  const mismatch = (sourceTime != null && sourceTime !== eventTime) || (collectTime != null && collectTime !== eventTime);
  const time = eventTime;
  const unproven = damaged || mismatch || fallback || collectTime == null;
  const timeSource = damaged ? "时间证据损坏" : fallback ? "事件或接收时间回退" : mismatch ? "事件与原时间不一致"
    : collectTime == null ? "缺少采集时间" : meta?.collectTimeSource === "UPSTREAM" ? "上游时间"
    : meta?.collectTimeSource === "COLLECTOR_READ" ? "采集器读取" : meta?.collectTimeSource === "COLLECTOR_PUSH"
      ? "采集器推送" : "事件与采集字段一致";
  const success = typeof row.success === "string" ? row.success.trim().toLowerCase() : row.success;
  const failed = success === false || success === 0 || success === "false" || success === "0";
  const processed = success === true || success === 1 || success === "true" || success === "1";
  const qualities = [row.quality, row.qualityCode].filter(q => q != null && q !== "");
  const unknownQuality = !qualities.length || qualities.some(q => q === -1 || q === "-1");
  const badQuality = qualities.some(q => q !== 100 && (typeof q !== "string" || !["100", "GOOD"].includes(q.trim().toUpperCase())));
  const value = historyNumericValue(row);
  const state = time === null ? "untimed" : time < context.startTs || time > context.endTs ? "outside"
    : failed ? "failed" : unknownQuality ? "unknown" : badQuality ? "quality"
    : unproven ? "untimed" : !processed ? "unknown"
    : value === undefined ? "invalid" : "valid";
  const period = meta?.collectionInterval ?? row.collectionInterval;
  const interval = typeof period === "number" || (typeof period === "string" && /^\d+$/u.test(period)) ? Number(period) : NaN;
  const sourceRevision = typeof meta?.sourceRevision === "number" && Number.isSafeInteger(meta.sourceRevision)
    && meta.sourceRevision > 0 ? meta.sourceRevision : undefined;
  // 旧服务会回填 POLLING；不得用当前点表或回放时的模式为旧记录补证。
  const recorded = meta?.collectionMode ?? row.collectionMode;
  const origin = meta?.source ?? row.source;
  const mode = typeof recorded === "string" ? recorded.trim().toUpperCase() : "UNKNOWN";
  const conflictingMode = mode === "POLLING" && (origin !== "POLLING" || meta?.historySampleId == null);
  return {
    row, eventTime, collectTime, sourceTime, time, timeSource, state, value: state === "valid" ? value : undefined,
    mode: conflictingMode ? "UNKNOWN" : mode, sourceRevision,
    sourceIncarnation: typeof meta?.sourceIncarnation === "string" ? meta.sourceIncarnation : undefined,
    sourceDeviceId: typeof meta?.deviceId === "string" ? meta.deviceId : undefined,
    sourcePointId: typeof meta?.pointId === "string" ? meta.pointId : undefined,
    sourceProtocol: typeof meta?.protocolType === "string" ? meta.protocolType : undefined,
    processed: failed ? false : processed ? true : null,
    physical: { address: raw?.address, dataType: raw?.dataType, protocol: raw?.protocol, unitId: raw?.unitId },
    intervalMs: Number.isSafeInteger(interval) && interval > 0 ? interval : undefined,
    unit: typeof row.unit === "string" ? row.unit.trim() : ""
  };
}

export function sampleVerdict(sample: HistorySample): string {
  return sample.processed === false && sample.state !== "failed"
    ? `${sampleLabels.failed} · ${sampleLabels[sample.state]}` : sampleLabels[sample.state];
}

export function formatHistoryTime(row: HistoryRow): string {
  const timestamp = historyEventTime(row);
  if (timestamp !== null) {
    return timeLabel(timestamp);
  }
  const raw = row.event_ts ?? row.eventTs ?? row.ts ?? row.timestamp ?? row.time;
  return raw === null || raw === undefined || raw === "" ? "-" : String(raw);
}

export function sortHistoryRowsAscending(rows: HistoryRow[]): HistoryRow[] {
  // 后端按事件时间倒序截取最近记录；绘图使用副本升序，保留原始表格顺序和完整字段。
  return [...rows].sort((left, right) => {
    const leftTime = historyEventTime(left);
    const rightTime = historyEventTime(right);
    if (leftTime === null && rightTime === null) return 0;
    if (leftTime === null) return 1;
    if (rightTime === null) return -1;
    return leftTime - rightTime;
  });
}

export function latestHistoryRow(rows: HistoryRow[]): HistoryRow | undefined {
  return rows.reduce<HistoryRow | undefined>((latest, row) => {
    const timestamp = historyEventTime(row);
    return timestamp !== null && (latest === undefined || timestamp > (historyEventTime(latest) ?? -Infinity)) ? row : latest;
  }, undefined);
}

export function latestHistoryValueText(rows: HistoryRow[]): string {
  const latest = latestHistoryRow(rows);
  return latest ? String(historyDisplayValue(latest)) : "-";
}

export function normalizeHistoryRows(response: unknown): HistoryRow[] {
  const rows = extractRows(response, ["records", "rows", "items", "data", "values", "points"]);
  return rows as HistoryRow[];
}

function extractRows(value: unknown, keys: string[]): unknown[] {
  if (Array.isArray(value)) {
    return value;
  }
  if (value && typeof value === "object") {
    const body = value as Record<string, unknown>;
    for (const key of keys) {
      if (Array.isArray(body[key])) {
        return body[key] as unknown[];
      }
      const nestedRows = extractRows(body[key], keys);
      if (nestedRows.length > 0) {
        return nestedRows;
      }
    }
  }
  return [];
}
