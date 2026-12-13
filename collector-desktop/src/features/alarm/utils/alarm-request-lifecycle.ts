import type { AlarmHistoryDataResponse, AlarmRow } from "@/types/monitor";
import { shouldDisableLatestRequestSubmit } from "../../request/utils/latest-request-owner";

import { normalizeAlarmHistoryRows } from "./alarm-history-utils";
import { alarmLevelText, buildAlarmIdentity } from "./alarm-utils";

export interface AlarmQueryContext {
  deviceId: string;
  level: string;
  keyword: string;
  hours: number;
  limit: number;
}

export interface AlarmAcknowledgementRefreshContext {
  alarmIds: string[];
  identityKey: string;
}

export function describeAlarmScope(context: AlarmQueryContext): string {
  const level = context.level ? alarmLevelText(context.level) : "全部级别";
  const match = context.keyword ? ` · 结果内查找“${context.keyword}”` : "";
  return `${context.deviceId || "全部设备"} · ${level} · 最近 ${context.hours} 小时 · 上限 ${context.limit} 条${match}`;
}

export function readAlarmResult(response: AlarmHistoryDataResponse, context: AlarmQueryContext) {
  const rows = normalizeAlarmHistoryRows(response, context.deviceId);
  const keyword = context.keyword.toLowerCase();
  const matches = (row: AlarmRow) => !keyword || [row.pointCode, row.ruleId]
    .some((value) => String(value ?? "").toLowerCase().includes(keyword));
  return {
    returned: rows.length,
    rows: rows.filter(matches).map((row) => row.deviceId || !context.deviceId ? row : { ...row, deviceId: context.deviceId })
  };
}

export function buildAlarmQueryContext(input: {
  deviceId?: string;
  level?: string;
  keyword?: string;
  hours?: number;
  limit?: number;
}): AlarmQueryContext {
  return {
    deviceId: normalizeText(input.deviceId),
    level: normalizeText(input.level),
    keyword: normalizeText(input.keyword),
    hours: normalizeInteger(input.hours),
    limit: normalizeInteger(input.limit)
  };
}

export function isSameAlarmQueryContext(
  left: AlarmQueryContext | null | undefined,
  right: AlarmQueryContext | null | undefined
): boolean {
  if (!left || !right) {
    return false;
  }
  return normalizeText(left.deviceId) === normalizeText(right.deviceId)
    && normalizeText(left.level) === normalizeText(right.level)
    && normalizeText(left.keyword) === normalizeText(right.keyword)
    && normalizeInteger(left.hours) === normalizeInteger(right.hours)
    && normalizeInteger(left.limit) === normalizeInteger(right.limit);
}

export function shouldDisableAlarmSubmit(
  loading: boolean,
  pendingContext: AlarmQueryContext | null | undefined,
  liveContext: AlarmQueryContext
): boolean {
  return shouldDisableLatestRequestSubmit(loading, pendingContext, liveContext, isSameAlarmQueryContext);
}

export function buildAlarmAcknowledgementRefreshContext(
  rows: Array<Record<string, unknown>>
): AlarmAcknowledgementRefreshContext {
  const alarmIds = Array.from(new Set(rows
    .map((row) => buildAlarmIdentity(row))
    .filter(Boolean))).slice(0, 500);
  return {
    alarmIds,
    identityKey: alarmIds.join("|")
  };
}

export function isSameAlarmAcknowledgementRefreshContext(
  left: AlarmAcknowledgementRefreshContext | null | undefined,
  right: AlarmAcknowledgementRefreshContext | null | undefined
): boolean {
  if (!left || !right) {
    return false;
  }
  return left.identityKey === right.identityKey
    && left.alarmIds.length === right.alarmIds.length
    && left.alarmIds.every((id, index) => right.alarmIds[index] === id);
}

function normalizeInteger(value: unknown): number {
  const numberValue = Number(value);
  return Number.isFinite(numberValue) ? Math.trunc(numberValue) : 0;
}

function normalizeText(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}
