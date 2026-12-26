import { ApiRequestError, requestRaw } from "./http";
import type {
  AdaptiveResetResponse,
  AllDeviceRealtimeDataResponse,
  AlarmHistoryDataResponse,
  AlarmRow,
  CompactAllDeviceRealtimeDataResponse,
  CompactDeviceRealtimeDataResponse,
  CompactRealtimeDeltaResponse,
  DeviceListResponse,
  DevicePointListResponse,
  DeviceRealtimeDataResponse,
  HistoryDataResponse,
  PointRealtimeResponse,
  RealtimeSnapshotCursor
} from "@/types/monitor";

type DataQueryParams = Record<string, string | number | undefined>;

export function getPointRealtimeData(deviceId: string, pointId: string): Promise<PointRealtimeResponse> {
  return requestRaw<PointRealtimeResponse>({ url: `/api/data/device/${encodeURIComponent(deviceId)}/point/${encodeURIComponent(pointId)}`, method: "GET" });
}

export function getDeviceRealtimeData(deviceId: string, pointIds?: string[]): Promise<DeviceRealtimeDataResponse> {
  return requestRaw<DeviceRealtimeDataResponse>({
    url: `/api/data/device/${encodeURIComponent(deviceId)}`,
    method: "GET",
    params: pointIds?.length ? { pointIds: pointIds.join(",") } : undefined
  });
}

/** 仅认可原实时读取路径的明确空运行点位回执；通用错误及拒绝仍向上抛出。 */
export async function verifyDeviceRealtimeRead(deviceId: string, stopped: boolean): Promise<boolean> {
  try {
    const data = await getDeviceRealtimeData(deviceId);
    if (data.status !== "success" || data.deviceId !== deviceId) throw new Error();
    return true;
  } catch (error) {
    if (stopped && error instanceof ApiRequestError && error.httpStatus === 200 && error.machineCode === "NO_RUNTIME_POINTS"
      && (error.body as DeviceRealtimeDataResponse | undefined)?.deviceId === deviceId) return false;
    throw error;
  }
}

export function getAllDeviceRealtimeData(): Promise<AllDeviceRealtimeDataResponse> {
  return requestRaw<AllDeviceRealtimeDataResponse>({ url: "/api/data/realtime", method: "GET" });
}

export function getCompactAllDeviceRealtimeData(): Promise<CompactAllDeviceRealtimeDataResponse> {
  return requestRaw<CompactAllDeviceRealtimeDataResponse>({ url: "/api/data/realtime/compact", method: "GET" });
}

export function getCompactDeviceRealtimeData(deviceId: string): Promise<CompactDeviceRealtimeDataResponse> {
  return requestRaw<CompactDeviceRealtimeDataResponse>({ url: `/api/data/device/${encodeURIComponent(deviceId)}/compact`, method: "GET" });
}

export function getCompactAllDeviceRealtimeDelta(cursor: RealtimeSnapshotCursor): Promise<CompactRealtimeDeltaResponse> {
  return requestRaw<CompactRealtimeDeltaResponse>({
    url: "/api/data/realtime/compact/delta",
    method: "GET",
    params: {
      snapshotId: cursor.snapshotId,
      configEpoch: cursor.configEpoch,
      sinceRevision: cursor.revision
    }
  });
}

export function getCompactDeviceRealtimeDelta(deviceId: string, cursor: RealtimeSnapshotCursor): Promise<CompactRealtimeDeltaResponse> {
  return requestRaw<CompactRealtimeDeltaResponse>({
    url: `/api/data/device/${encodeURIComponent(deviceId)}/compact/delta`,
    method: "GET",
    params: {
      snapshotId: cursor.snapshotId,
      configEpoch: cursor.configEpoch,
      sinceRevision: cursor.revision
    }
  });
}

export function getAllDeviceDataSummaries(): Promise<DeviceListResponse> {
  return requestRaw<DeviceListResponse>({ url: "/api/data/devices", method: "GET" });
}

export function getDevicePointSummaries(deviceId: string): Promise<DevicePointListResponse> {
  return requestRaw<DevicePointListResponse>({ url: `/api/data/device/${encodeURIComponent(deviceId)}/points`, method: "GET" });
}

export function resetAdaptiveConfig(deviceId: string): Promise<AdaptiveResetResponse> {
  return requestRaw<AdaptiveResetResponse>({ url: `/api/data/device/${encodeURIComponent(deviceId)}/reset-adaptive`, method: "POST" });
}

export function getPointHistory(deviceId: string, pointId: string, params: DataQueryParams = {}): Promise<HistoryDataResponse> {
  return requestRaw<HistoryDataResponse>({ url: `/api/data/history/device/${encodeURIComponent(deviceId)}/point/${encodeURIComponent(pointId)}`, method: "GET", params });
}

export interface HistoryPageResponse extends HistoryDataResponse {
  beforeTs?: number | null;
  beforePosition?: string | null;
  nextBeforePosition?: string | null;
  pagination?: string;
  effectiveLimit?: number;
  firstTs?: number | null;
  lastTs?: number | null;
  coverage?: "UNKNOWN" | "TRUNCATED" | "EMPTY" | "EXHAUSTED";
  hasMore?: boolean | null;
  nextBeforeTs?: number | null;
}

/** 沿用原路径。旧服务忽略分页参数时只能展示已加载记录，不能推断已读完。 */
export function getPointHistoryPage(deviceId: string, pointId: string, params: {
  startTs: number; endTs: number; limit: number; beforeTs?: number; beforePosition?: string;
}): Promise<HistoryPageResponse> {
  return getPointHistory(deviceId, pointId, { ...params, coverage: 1 });
}

export function getRecentAlarms(params: DataQueryParams = {}): Promise<AlarmHistoryDataResponse> {
  return requestRaw<AlarmHistoryDataResponse>({ url: "/api/data/history/alarms", method: "GET", params });
}

export function getDeviceAlarmHistory(deviceId: string, params: DataQueryParams = {}): Promise<AlarmHistoryDataResponse> {
  return requestRaw<AlarmHistoryDataResponse>({ url: `/api/data/history/device/${encodeURIComponent(deviceId)}/alarms`, method: "GET", params });
}

export function normalizeAlarmRows(response: unknown): AlarmRow[] {
  if (Array.isArray(response)) {
    return response as AlarmRow[];
  }
  if (response && typeof response === "object") {
    const body = response as Record<string, unknown>;
    for (const key of ["alarms", "records", "rows", "data", "items"]) {
      if (Array.isArray(body[key])) {
        return body[key] as AlarmRow[];
      }
    }
  }
  return [];
}
