import { shouldDisableLatestRequestSubmit } from "../../request/utils/latest-request-owner";

export interface HistoryPointsRequestContext {
  deviceId: string;
}

export interface HistoryPointsRequestSnapshot {
  deviceId: string;
  preferredPointRef: string;
  autoQuery: boolean;
}

export interface HistoryQueryContext {
  deviceId: string;
  pointRef: string;
  comparePointRefs: string[];
  startTs?: number;
  endTs?: number;
  limit: number;
}

export interface HistoryQueryContextInput {
  deviceId: string;
  pointRef: string;
  comparePointRefs: string[];
  startTime?: string;
  endTime?: string;
  startTs?: number;
  endTs?: number;
  limit: number;
}

export function buildHistoryPointsRequestSnapshot(input: {
  deviceId: string;
  preferredPointRef?: string;
  autoQuery?: boolean;
}): HistoryPointsRequestSnapshot {
  return {
    deviceId: normalizeText(input.deviceId),
    preferredPointRef: normalizeText(input.preferredPointRef),
    autoQuery: Boolean(input.autoQuery)
  };
}

export function buildHistoryPointsRequestContext(input: { deviceId: string }): HistoryPointsRequestContext {
  return {
    deviceId: normalizeText(input.deviceId)
  };
}

export function isSameHistoryPointsRequestContext(
  left: HistoryPointsRequestContext | null | undefined,
  right: HistoryPointsRequestContext | null | undefined
): boolean {
  if (!left || !right) {
    return false;
  }
  return normalizeText(left.deviceId) === normalizeText(right.deviceId);
}

export function buildHistoryQueryContext(input: HistoryQueryContextInput | HistoryQueryContext): HistoryQueryContext {
  const pointRef = normalizeText(input.pointRef);
  return {
    deviceId: normalizeText(input.deviceId),
    pointRef,
    comparePointRefs: normalizeComparePointRefs(input.comparePointRefs, pointRef),
    startTs: normalizeTimestamp(input.startTs, "startTime" in input ? input.startTime : undefined),
    endTs: normalizeTimestamp(input.endTs, "endTime" in input ? input.endTime : undefined),
    limit: normalizeInteger(input.limit)
  };
}

export function buildHistoryDataQueryParams(context: HistoryQueryContext): {
  startTs?: number;
  endTs?: number;
  limit: number;
} {
  return {
    startTs: context.startTs,
    endTs: context.endTs,
    limit: context.limit
  };
}

export function buildHistoryRelatedAlarmQuery(context: HistoryQueryContext): {
  pointId: string;
  startTs?: number;
  endTs?: number;
  limit: number;
} {
  return {
    pointId: context.pointRef,
    startTs: context.startTs,
    endTs: context.endTs,
    limit: 20
  };
}

export function isSameHistoryQueryContext(
  left: HistoryQueryContext | null | undefined,
  right: HistoryQueryContext | null | undefined
): boolean {
  if (!left || !right) {
    return false;
  }
  return normalizeText(left.deviceId) === normalizeText(right.deviceId)
    && normalizeText(left.pointRef) === normalizeText(right.pointRef)
    && normalizeInteger(left.limit) === normalizeInteger(right.limit)
    && normalizeOptionalNumber(left.startTs) === normalizeOptionalNumber(right.startTs)
    && normalizeOptionalNumber(left.endTs) === normalizeOptionalNumber(right.endTs)
    && isSameTextArray(left.comparePointRefs, right.comparePointRefs);
}

export function shouldDisableHistorySubmit(
  loading: boolean,
  pendingContext: HistoryQueryContext | null | undefined,
  liveContext: HistoryQueryContext
): boolean {
  return shouldDisableLatestRequestSubmit(loading, pendingContext, liveContext, isSameHistoryQueryContext);
}

function normalizeComparePointRefs(values: string[], pointRef: string): string[] {
  return [...new Set(values
    .map((value) => normalizeText(value))
    .filter((value) => value && value !== pointRef))];
}

function isSameTextArray(left: string[], right: string[]): boolean {
  if (left.length !== right.length) {
    return false;
  }
  return left.every((value, index) => normalizeText(value) === normalizeText(right[index]));
}

function normalizeTimestamp(rawNumber?: number, rawText?: string): number | undefined {
  if (rawNumber !== undefined) {
    return Number.isSafeInteger(rawNumber) && Number.isFinite(new Date(rawNumber).getTime()) ? rawNumber : undefined;
  }
  if (!rawText) {
    return undefined;
  }
  const local = new Date(rawText);
  if (!Number.isFinite(local.getTime())) return undefined;
  // datetime-local 中不存在的本地时刻会被 Date 自动进位，不能静默改查另一个时间窗。
  const parts = /^(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d)(?::(\d\d)(?:\.(\d{1,3}))?)?$/u.exec(rawText);
  if (parts && (local.getFullYear() !== Number(parts[1]) || local.getMonth() + 1 !== Number(parts[2])
    || local.getDate() !== Number(parts[3]) || local.getHours() !== Number(parts[4])
    || local.getMinutes() !== Number(parts[5]) || local.getSeconds() !== Number(parts[6] ?? 0))) return undefined;
  return local.getTime();
}

function normalizeInteger(value: unknown): number {
  const numberValue = Number(value);
  return Number.isFinite(numberValue) ? Math.trunc(numberValue) : 0;
}

function normalizeOptionalNumber(value: unknown): number | undefined {
  const numberValue = Number(value);
  return Number.isFinite(numberValue) ? Math.trunc(numberValue) : undefined;
}

function normalizeText(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}
