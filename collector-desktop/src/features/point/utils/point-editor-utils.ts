import { createLocalPointId, defaultCollectionMode } from "@/features/device/utils/local-device-utils";
import { createUniqueCode } from "./point-draft-utils";
import type { DebugAddition } from "@/api/device-debug.api";
import type { RealtimePointRow } from "@/types/monitor";
import type { DataPoint } from "@/types/point";
import type { ProtocolFieldConfig } from "@/types/protocol";

export interface BuildIncrementalPointsOptions {
  count: number;
  baseAddress: string;
  addressStep: number;
  pointCodePrefix: string;
  pointNamePrefix: string;
  dataType: string;
  readWrite: string;
  collectionMode?: string;
  plannedAddresses?: string[];
}

export interface PointBatchEditPayload {
  fields: string[];
  values: Partial<DataPoint>;
}

export interface PointImportPreview {
  rows: DataPoint[];
  duplicatePointCodes: string[];
  duplicateAddresses: string[];
  warnings: string[];
  summary: string;
}

export interface PointLocationTarget {
  deviceId: string;
  pointRef: string;
  pointName: string;
  pointLabel: string;
}

export { defaultCollectionMode };

/** OPC UA 仅使用获准的完整 NodeId；不给浏览草稿附加写入、告警或上报能力。 */
export function browsedPoint(target: DebugAddition, source: DataPoint[]): DataPoint {
  const { pointId, deviceId, address, dataType, options } = target;
  const pointCode = createUniqueCode(source, "point");
  return { pointId, deviceId, address, dataType, pointCode, pointName: `点位 ${source.length + 1}`,
    readWrite: "R", status: 1, alarmEnabled: 0, additionalConfig: { ...options, nodeId: address, reportEnabled: false } };
}

/** 同一设备内复制时保留协议参数，避免复用身份、采样状态和云字段。 */
export function copyPointDraft(source: DataPoint, points: DataPoint[]): DataPoint {
  const copy: DataPoint = JSON.parse(JSON.stringify(source));
  for (const field of ["id", "createTime", "updateTime", "stableCount", "lastValue", "changeRate", "lastAdjustTime",
    "reportFieldConflict", "currentCollectionInterval", "actualValue", "quality", "realtimeStatus"]) delete copy[field];
  copy.pointId = createLocalPointId();
  copy.pointCode = createUniqueCode(points, `${source.pointCode || "point"}_copy`);
  copy.pointName = `${source.pointName || source.pointCode || "点位"} 副本`;
  if (copy.additionalConfig?.reportField) {
    const existing = new Set(points.map(point => point.additionalConfig?.reportField ?? point.pointCode));
    let index = 0;
    const base = `${copy.additionalConfig.reportField}_copy`;
    let field = base;
    while (existing.has(field)) field = `${base}_${++index}`;
    copy.additionalConfig.reportField = field;
  }
  return copy;
}

export function matchesPoint(point: DataPoint, keyword: string, type = "", readWrite = "") {
  const search = keyword.trim().toLowerCase();
  return (!type || type === point.dataType) && (!readWrite || readWrite === point.readWrite)
    && (!search || [point.pointName, point.pointCode, point.address, point.pointId]
      .some(value => String(value ?? "").toLowerCase().includes(search)));
}

export function buildIncrementalPoints(options: BuildIncrementalPointsOptions): DataPoint[] {
  const { count, plannedAddresses } = options;
  if (!Number.isSafeInteger(count) || count < 1 || count > 1000
      || !Number.isSafeInteger(options.addressStep) || options.addressStep < 1) throw new Error("数量或步长无效");
  if (plannedAddresses && (plannedAddresses.length !== count || new Set(plannedAddresses).size !== count
      || plannedAddresses.some(value => !value?.trim()))) throw new Error("规划地址不完整或重复，请重新预览");
  const collectionMode = options.collectionMode || "POLLING";
  return Array.from({ length: count }, (_unused, index) => {
    const suffix = String(index + 1).padStart(3, "0");
    return {
      pointId: createLocalPointId(),
      pointCode: `${options.pointCodePrefix}_${suffix}`,
      pointName: `${options.pointNamePrefix}${suffix}`,
      address: plannedAddresses?.[index] ?? incrementAddress(options.baseAddress, index * options.addressStep),
      dataType: options.dataType,
      readWrite: options.readWrite,
      collectionMode,
      status: 1,
      alarmEnabled: 0
    };
  });
}

export function applyPointBatchEdit(rows: DataPoint[], selectedIds: string[], payload: PointBatchEditPayload): DataPoint[] {
  const selected = new Set(selectedIds);
  return rows.map((row) => {
    const pointId = row.pointId || "";
    if (!selected.has(pointId)) return row;
    const patch = Object.fromEntries(payload.fields.map((field) => [field, payload.values[field]]));
    return { ...row, ...patch };
  });
}

export function buildPointImportPreview(points: DataPoint[], protocolType?: string): PointImportPreview {
  const rows = normalizePointRows(points, defaultCollectionMode(protocolType));
  const duplicatePointCodes = collectDuplicateValues(rows.map((row) => String(row.pointCode || "").trim()).filter(Boolean));
  const duplicateAddresses = collectDuplicateValues(rows.map((row) => String(row.address || "").trim()).filter(Boolean));
  const warnings = [
    duplicatePointCodes.length ? `点位编码重复：${duplicatePointCodes.join("、")}` : "",
    duplicateAddresses.length ? `地址重复：${duplicateAddresses.join("、")}` : ""
  ].filter(Boolean);
  return {
    rows,
    duplicatePointCodes,
    duplicateAddresses,
    warnings,
    summary: `共 ${rows.length} 条点位，${warnings.length ? `${warnings.length} 组重复` : "未发现重复项"}`
  };
}

export function buildPointLocationTarget(point: Pick<DataPoint, "pointId" | "pointCode" | "pointName" | "address">, deviceId: string): PointLocationTarget {
  const pointRef = String(point.pointId || point.pointCode || point.address || "");
  const pointName = String(point.pointName || point.pointCode || pointRef || "未命名点位");
  const pointLabel = [point.pointName || pointName, point.pointCode || pointRef].filter(Boolean).join(" / ");
  return { deviceId, pointRef, pointName, pointLabel: pointLabel || pointName };
}

/** 只为缺失模式的点位补默认值，不改写历史配置中的显式 collectionMode。 */
export function normalizePointRows(rows: DataPoint[], fallbackCollectionMode = "POLLING"): DataPoint[] {
  return rows.map((row, index) => {
    if (row.id !== undefined && !row.pointId?.trim()) throw new Error("历史点位缺少 pointId，请先修复身份，不能重新生成");
    const pointCode = row.pointCode || `point_${String(index + 1).padStart(3, "0")}`;
    return {
      readWrite: "R",
      alarmEnabled: 0,
      status: 1,
      ...row,
      collectionMode: row.collectionMode || fallbackCollectionMode,
      pointId: row.pointId || createLocalPointId(),
      pointCode
    };
  });
}

export type PointExtraModel = Record<string, unknown>;

export function buildPointExtraModel(fields: ProtocolFieldConfig[], point: Pick<DataPoint, "additionalConfig">): PointExtraModel {
  const additionalConfig = point.additionalConfig || {};
  return Object.fromEntries(fields.map((field) => [field.name, getPathValue(additionalConfig, field.name)]));
}

export function getPointExtraValue(point: Pick<DataPoint, "additionalConfig">, fieldName: string): unknown {
  return getPathValue(point.additionalConfig || {}, fieldName);
}

export function applyPointExtraModel<T extends DataPoint>(point: T, fields: ProtocolFieldConfig[], model: PointExtraModel): T {
  const additionalConfig = cloneRecord(point.additionalConfig);
  for (const field of fields) setPathValue(additionalConfig, field.name, model[field.name]);
  return { ...point, additionalConfig };
}

export function mergePointRuntime(points: DataPoint[], rows: RealtimePointRow[]): RealtimePointRow[] {
  const runtimeIndex = buildPointRuntimeLookup(rows);
  return points.map((point) => {
    const runtime = resolvePointRuntime(runtimeIndex, point);
    return runtime ? { ...point, ...runtime } : { ...point };
  });
}

export function buildPointRuntimeLookup(rows: RealtimePointRow[]): Map<string, RealtimePointRow> {
  const runtimeIndex = new Map<string, RealtimePointRow>();
  for (const row of rows) for (const key of buildRuntimeKeys(row)) runtimeIndex.set(key, row);
  return runtimeIndex;
}

export function resolvePointRuntime(runtimeIndex: ReadonlyMap<string, RealtimePointRow>, point: Pick<DataPoint, "pointId" | "pointCode" | "address">): RealtimePointRow | undefined {
  for (const key of buildRuntimeKeys(point)) {
    const runtime = runtimeIndex.get(key);
    if (runtime) return runtime;
  }
  return undefined;
}

export function formatJsonForTextarea(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2);
}

export function parseJsonTextarea<T>(text: string, fallback: T): T {
  const trimmed = text.trim();
  if (!trimmed) return fallback;
  return JSON.parse(trimmed) as T;
}

function incrementAddress(baseAddress: string, offset: number): string {
  // 只保留纯数字旧调用；复合地址必须使用后端按协议给出的结果，禁止回退复制原地址。
  if (!/^\d+$/.test(baseAddress)) throw new Error("复合地址必须先按协议规划");
  const numberValue = Number(baseAddress);
  if (!Number.isSafeInteger(numberValue + offset)) throw new Error("地址超过安全整数范围");
  return String(numberValue + offset).padStart(baseAddress.length, "0");
}

function buildRuntimeKeys(point: Pick<DataPoint, "pointId" | "pointCode" | "address">): string[] {
  return [point.pointId, point.pointCode, point.address].map((value) => String(value || "").trim()).filter(Boolean);
}

function getPathValue(source: unknown, path: string): unknown {
  if (!source || !path) return undefined;
  const segments = path.split(".").filter(Boolean);
  let current: unknown = source;
  for (const segment of segments) {
    if (!isRecord(current)) return undefined;
    current = current[segment];
  }
  return current;
}

function setPathValue(target: Record<string, unknown>, path: string, value: unknown): void {
  const segments = path.split(".").filter(Boolean);
  if (!segments.length) return;
  let current = target;
  for (const segment of segments.slice(0, -1)) {
    if (!isRecord(current[segment])) current[segment] = {};
    current = current[segment] as Record<string, unknown>;
  }
  current[segments[segments.length - 1]] = value;
}

function cloneRecord(value: unknown): Record<string, unknown> {
  if (!isRecord(value)) return {};
  return JSON.parse(JSON.stringify(value)) as Record<string, unknown>;
}

function collectDuplicateValues(values: string[]): string[] {
  const counts = new Map<string, number>();
  for (const value of values) counts.set(value, (counts.get(value) || 0) + 1);
  return Array.from(counts.entries()).filter(([, count]) => count > 1).map(([value]) => value);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}
