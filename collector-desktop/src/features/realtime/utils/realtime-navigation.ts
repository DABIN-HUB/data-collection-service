import type { RealtimePointRow } from "@/types/monitor";
import { indexDevicePoints, pointKey, type PointTarget } from "@/router/point-navigation";
import { qualityFilter } from "./acquisition-quality";
import { REALTIME_PAGE_SIZE_OPTIONS } from "./realtime-table-window";

/** 只恢复本条历史记录的只读筛选，游标、行内容和单点结果必须重新读取。 */
export function readRealtimeFilters(value: unknown) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const { deviceId, quality, keyword, page, pageSize, auto } = value as Record<string, unknown>;
  if (typeof deviceId !== "string" || deviceId !== deviceId.trim() || typeof keyword !== "string"
    || typeof auto !== "boolean" || typeof page !== "number" || !Number.isSafeInteger(page) || page < 1
    || quality !== qualityFilter(quality)) return null;
  const size = REALTIME_PAGE_SIZE_OPTIONS.find(item => item === pageSize);
  if (!size) return null;
  return { deviceId, keyword, page, pageSize: size, auto, quality: qualityFilter(quality) } as const;
}

/** 只为可见操作涉及的设备建索引，校验范围仍是筛选和分页前的全部记录。 */
export function realtimePointIndexes(rows: RealtimePointRow[], visible: RealtimePointRow[], scope: string) {
  const groups = new Map<string, RealtimePointRow[]>();
  for (const row of visible) {
    const id = row.deviceId || scope;
    if (id && (!scope || scope === id) && !groups.has(id)) groups.set(id, []);
  }
  for (const row of rows) groups.get(row.deviceId || scope)?.push(row);
  const indexes = new Map<string, ReturnType<typeof indexDevicePoints>>();
  for (const [id, points] of groups) indexes.set(id, indexDevicePoints(points));
  return indexes;
}

export function realtimePointTarget(row: RealtimePointRow, scope: string, indexes: ReturnType<typeof realtimePointIndexes>): PointTarget | null {
  const deviceId = row.deviceId || scope;
  const target = { deviceId, pointId: row.pointId, pointRef: pointKey(row) };
  return indexes.get(deviceId)?.resolve(target) ? target : null;
}
