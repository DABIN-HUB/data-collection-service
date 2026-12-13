import type { LocationQuery } from "vue-router";
import type { DataPoint } from "@/types/point";
import type { SystemCapabilities } from "@/types/system";

export interface PointReference {
  pointId?: string;
  pointRef?: string;
}

export interface PointTarget extends PointReference {
  deviceId: string;
}

function validId(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value === value.trim();
}

/** 只传本地身份，不把名称、显示标签或整行数据带入路由。 */
export function pointLocation(path: "/history" | "/realtime", target: PointTarget) {
  const { deviceId, pointId, pointRef } = target;
  if (!validId(deviceId)) return null;
  if (validId(pointId)) return { path, query: { deviceId, pointId } };
  if (validId(pointRef)) return { path, query: { deviceId, pointRef } };
  return null;
}

/** 没有导航参数才允许页面默认选择；空参数、重复参数不能被解释为未指定。 */
export function readPointTarget({ deviceId, pointId, pointRef }: LocationQuery) {
  if (deviceId === undefined && pointId === undefined && pointRef === undefined) {
    return { target: null, error: "" };
  }
  if (!validId(deviceId)) return { target: null, error: "链接缺少有效的设备标识，或指定了多个设备。" };
  if ((pointId !== undefined && !validId(pointId)) || (pointRef !== undefined && !validId(pointRef))) {
    return { target: null, error: "链接中的点位标识为空或不唯一，请重新选择点位。" };
  }
  const target: PointTarget = { deviceId };
  if (validId(pointId)) target.pointId = pointId;
  else if (validId(pointRef)) target.pointRef = pointRef;
  return { target, error: "" };
}

export function pointKey(point: DataPoint): string {
  if (validId(point.pointId)) return point.pointId;
  if (validId(point.pointCode)) return point.pointCode;
  if (Number.isSafeInteger(point.id)) return String(point.id);
  return validId(point.address) ? point.address : "";
}

/** 每次仅索引一台设备的完整清单。旧引用跨字段重名也算冲突，稳定 ID 则只与 ID 比较。 */
export function indexDevicePoints(points: readonly DataPoint[]) {
  const ids = new Map<string, DataPoint | null>();
  const references = new Map<string, DataPoint | null>();
  for (const point of points) {
    if (validId(point.pointId)) ids.set(point.pointId, ids.has(point.pointId) ? null : point);
    const legacyId = Number.isSafeInteger(point.id) ? String(point.id) : undefined;
    for (const key of new Set([point.pointId, point.pointCode, legacyId, point.address])) {
      if (validId(key)) references.set(key, references.has(key) ? null : point);
    }
  }

  function resolve({ pointId, pointRef }: PointReference) {
    const match = pointId ? ids.get(pointId) : references.get(pointRef || "");
    if (!match) return match;
    // 旧地址即使唯一，也不能解析到一个无法唯一查询的主键。
    const key = pointKey(match);
    return validId(match.pointId) ? ids.get(key) : references.get(key);
  }
  return { resolve };
}

export function historyUnavailableReason(history: SystemCapabilities["history"] | undefined, error: string) {
  if (history?.available === true) return "";
  if (history?.available === false) return history.reason || "当前服务未启用历史存储，无法查看趋势。";
  return error ? `无法确认历史存储能力：${error}` : "正在确认历史存储能力。";
}
