import type { AlarmHistoryDataResponse, AlarmRow } from "@/types/monitor";
import { shouldDisableLatestRequestSubmit } from "../../request/utils/latest-request-owner";

import { normalizeAlarmHistoryRows } from "./alarm-history-utils";
import { alarmLevelText, buildAlarmIdentity } from "./alarm-utils";

export interface AlarmQueryContext {
  deviceId: string;
  level: string;
  keyword: string;
  hours: number;
  /** 仅诊断跳转固定截止时间，普通刷新仍查询最近时段。 */
  endTs?: number;
  limit: number;
}

export interface AlarmAcknowledgementRefreshContext {
  alarmIds: string[];
  identityKey: string;
}

export function describeAlarmScope(context: AlarmQueryContext): string {
  const level = context.level ? alarmLevelText(context.level) : "全部级别";
  const match = context.keyword ? ` · 结果内查找“${context.keyword}”` : "";
  const range = context.endTs == null ? `最近 ${context.hours} 小时`
    : `${new Date(context.endTs - context.hours * 3600000).toLocaleString()} 至 ${new Date(context.endTs).toLocaleString()}`;
  return `${context.deviceId || "全部设备"} · ${level} · ${range} · 上限 ${context.limit} 条${match}`;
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
  endTs?: number;
  limit?: number;
}): AlarmQueryContext {
  return {
    deviceId: normalizeText(input.deviceId),
    level: normalizeText(input.level),
    keyword: normalizeText(input.keyword),
    hours: normalizeInteger(input.hours),
    ...(input.endTs == null ? {} : { endTs: input.endTs }),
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
    && left.endTs === right.endTs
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
