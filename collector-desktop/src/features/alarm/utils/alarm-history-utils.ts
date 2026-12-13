import type { AlarmRow } from "@/types/monitor";

import { isAlarmAcknowledged } from "./alarm-utils";

export interface AlarmHistoryQueryInput {
  level?: string;
  pointId?: string;
  pointCode?: string;
  ruleId?: string;
  keyword?: string;
  hours?: number;
  limit?: number;
}

export interface AlarmHistorySummary {
  total: number;
  active: number;
  acknowledged: number;
  critical: number;
  warning: number;
  info: number;
}

/** 未启用时服务仍可能返回空列表，不能据此更新最近成功时间。 */
export const ALARM_HISTORY_DISABLED = "告警历史存储未启用";

export function normalizeAlarmHistoryRows(response: unknown, expectedDeviceId?: string): AlarmRow[] {
  const records = extractRows(response, expectedDeviceId);
  if (!records) throw new Error("告警历史缺少记录列表");
  const rows = records.map(normalizeAlarmRow);
  if (expectedDeviceId && rows.some((row) => row.deviceId && row.deviceId !== expectedDeviceId)) {
    throw new Error("返回的设备与查询目标不一致");
  }
  return rows;
}

export function buildAlarmHistoryQuery(input: AlarmHistoryQueryInput, now = Date.now()): Record<string, string | number> {
  const query: Record<string, string | number> = {};
  addText(query, "level", input.level);
  addText(query, "pointId", input.pointId);
  addText(query, "pointCode", input.pointCode || input.keyword);
  addText(query, "ruleId", input.ruleId);
  if (input.hours && Number.isFinite(input.hours) && input.hours > 0) {
    query.startTs = now - input.hours * 60 * 60 * 1000;
    query.endTs = now;
  }
  if (input.limit && Number.isFinite(input.limit) && input.limit > 0) {
    query.limit = Math.floor(input.limit);
  }
  return query;
}

export function summarizeAlarmHistory(rows: AlarmRow[]): AlarmHistorySummary {
  return rows.reduce<AlarmHistorySummary>((summary, row) => {
    const acknowledged = isAlarmAcknowledged(row);
    const level = String(row.level || row.alarmType || "").toUpperCase();
    summary.total += 1;
    summary.acknowledged += acknowledged ? 1 : 0;
    summary.active += acknowledged ? 0 : 1;
    if (["CRITICAL", "FATAL", "ERROR", "HIGH", "MAJOR", "严重", "重要"].includes(level)) {
      summary.critical += 1;
    } else if (["WARNING", "WARN", "MINOR", "MEDIUM", "警告", "提醒", "一般"].includes(level)) {
      summary.warning += 1;
    } else {
      summary.info += 1;
    }
    return summary;
  }, { total: 0, active: 0, acknowledged: 0, critical: 0, warning: 0, info: 0 });
}

function normalizeAlarmRow(row: Record<string, unknown>): AlarmRow {
  return {
    ...row,
    alarmId: textValue(row.alarmId ?? row.alarm_id ?? row.id),
    level: textValue(row.level ?? row.alarmLevel ?? row.alarm_level ?? row.alarmType ?? row.alarm_type),
    alarmType: textValue(row.alarmType ?? row.alarm_type ?? row.level ?? row.alarm_level),
    deviceId: textValue(row.deviceId ?? row.device_id),
    deviceName: textValue(row.deviceName ?? row.device_name ?? row.deviceId ?? row.device_id),
    pointId: textValue(row.pointId ?? row.point_id),
    pointCode: textValue(row.pointCode ?? row.point_code),
    pointName: textValue(row.pointName ?? row.point_name ?? row.pointCode ?? row.point_code),
    ruleId: textValue(row.ruleId ?? row.rule_id),
    ruleName: textValue(row.ruleName ?? row.rule_name),
    content: textValue(row.content ?? row.message ?? row.alarmContent ?? row.alarm_content ?? row.ruleName ?? row.rule_name),
    message: textValue(row.message ?? row.content ?? row.alarmContent ?? row.alarm_content),
    alarmContent: textValue(row.alarmContent ?? row.alarm_content ?? row.content ?? row.message),
    timestamp: timeValue(row.timestamp ?? row.eventTs ?? row.event_ts ?? row.ts ?? row.occurTime ?? row.occur_time),
    occurTime: timeValue(row.occurTime ?? row.occur_time ?? row.eventTs ?? row.event_ts ?? row.timestamp ?? row.ts),
    status: textValue(row.status ?? row.alarmStatus ?? row.alarm_status),
    acknowledged: isAlarmAcknowledged({
      acknowledged: ["true", "1"].includes(String(row.acknowledged ?? row.ack).toLowerCase()),
      status: textValue(row.status ?? row.alarmStatus ?? row.alarm_status)
    })
  };
}

function extractRows(value: unknown, expectedDeviceId?: string): Record<string, unknown>[] | undefined {
  if (Array.isArray(value)) {
    const rows = value.map(asRecord);
    if (rows.some((row) => !Object.keys(row).length)) throw new Error("告警历史记录格式无效");
    return rows;
  }
  const record = asRecord(value);
  const status = String(record.status ?? "").trim().toLowerCase();
  if (status === "disabled") throw new Error(ALARM_HISTORY_DISABLED);
  if (status && status !== "success") throw new Error("服务未返回成功的告警历史");
  // 单设备子表可能省略设备列；如果返回了身份，必须匹配提交时的目标。
  const deviceId = record.deviceId ?? record.device_id;
  if (expectedDeviceId && deviceId && deviceId !== expectedDeviceId) {
    throw new Error("返回的设备与查询目标不一致");
  }
  for (const key of ["alarms", "records", "rows", "items", "data"]) {
    const nested = record[key];
    if (!nested || typeof nested !== "object") continue;
    const rows = extractRows(nested, expectedDeviceId);
    if (rows) return rows;
  }
  return undefined;
}

function addText(target: Record<string, string | number>, key: string, value: unknown) {
  const text = textValue(value).trim();
  if (text) {
    target[key] = text;
  }
}

function textValue(value: unknown): string {
  return value === undefined || value === null ? "" : String(value);
}

function timeValue(value: unknown): string | number | undefined {
  if (typeof value === "string" || typeof value === "number") {
    return value;
  }
  if (value instanceof Date) {
    return value.toISOString();
  }
  return undefined;
}

function asRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value) ? value as Record<string, unknown> : {};
}
