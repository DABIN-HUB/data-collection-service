import { requestApiData, requestEnvelope } from "./http";
import type { ApiResult } from "@/types/api";
import type {
  ConfigDiffResponse,
  DeviceConfigBundleRequest,
  DeviceConfigBundleResponse,
  DeviceConfigCommitResponse,
  DeviceConfigValidationResponse,
  ConfigExportResponse,
  ConfigImportRequest,
  ConfigImportResult,
  ConfigSummaryResponse,
  ConfigSyncStatusResponse,
  DeviceConfigDetailResponse,
  DeviceConnection,
  DeviceConnectionConfigResponse,
  DeviceIdResponse,
  LocalDeleteReceipt,
  LocalDeviceConfigRequest,
  LocalDeviceConfigResponse
} from "@/types/config";
import type { DeviceInfo, ConfigDeviceListResponse } from "@/types/device";
import type { DataPoint, DevicePointConfigResponse } from "@/types/point";

export function getConfigSummary(): Promise<ConfigSummaryResponse> {
  return requestApiData<ConfigSummaryResponse>({ url: "/api/config/summary", method: "GET" });
}

export function getConfigDevices(): Promise<ConfigDeviceListResponse> {
  return requestApiData<ConfigDeviceListResponse>({ url: "/api/config/devices", method: "GET" });
}

// 保存可能返回仅含对账信息的回执，不能把缺少成功标志的响应当成已保存。
async function saveLocalConfig(url: string, method: "POST" | "PUT", data: LocalDeviceConfigRequest): Promise<LocalDeviceConfigResponse> {
  const result = await requestEnvelope<LocalDeviceConfigResponse>({ url, method, data });
  if (!result?.data || result.success === false || (result.status !== "success" && result.success !== true)) {
    throw new Error("本地保存回执未确认，请回读配置核对");
  }
  return result.data;
}

export function createLocalDevice(payload: LocalDeviceConfigRequest): Promise<LocalDeviceConfigResponse> {
  return saveLocalConfig("/api/config/local/devices", "POST", payload);
}

export function getLocalDevice(deviceId: string): Promise<LocalDeviceConfigResponse> {
  return requestApiData<LocalDeviceConfigResponse>({ url: `/api/config/local/device/${encodeURIComponent(deviceId)}`, method: "GET" });
}

export function updateLocalDevice(deviceId: string, payload: LocalDeviceConfigRequest): Promise<LocalDeviceConfigResponse> {
  return saveLocalConfig(`/api/config/local/device/${encodeURIComponent(deviceId)}`, "PUT", payload);
}

export async function deleteLocalDevice(deviceId: string, baseRevision?: number): Promise<LocalDeleteReceipt> {
  // 旧调用方缺少修订时在请求发出前拒绝，不能降级为只按 ID 删除。
  if (!deviceId || deviceId !== deviceId.trim() || baseRevision == null || !Number.isSafeInteger(baseRevision) || baseRevision < 0) {
    throw new Error("请先读取并确认本地设备及持久修订");
  }
  const receipt = await requestEnvelope<LocalDeleteReceipt>({
    url: `/api/config/local/device/${encodeURIComponent(deviceId)}`,
    method: "DELETE",
    params: { baseRevision }
  });
  const data = receipt?.data;
  if (!data || receipt.success === false || (receipt.status !== "success" && receipt.success !== true)) {
    throw new Error("删除回执不完整，请回读本地配置");
  }
  if (data.committed === true) {
    if (Array.isArray(data.deviceIds) && data.deviceIds.length === 1 && data.deviceIds[0] === deviceId
      && (data.deviceId == null || data.deviceId === deviceId)) return data;
  } else if (data.committed === undefined && !data.reloadRequired && data.deviceId === deviceId
    && data.configSource === "local" && data.temporaryConfig === true) {
    return data;
  }
  throw new Error("无法核实删除回执，请回读本地配置");
}

export function getDeviceConfig(deviceId: string): Promise<DeviceConfigDetailResponse> {
  return requestApiData<DeviceConfigDetailResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}`, method: "GET" });
}

export function getDeviceConfigBundle(deviceId: string): Promise<DeviceConfigBundleResponse> {
  return requestApiData<DeviceConfigBundleResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/bundle`, method: "GET" });
}

export function validateDeviceConfigBundle(deviceId: string, payload: DeviceConfigBundleRequest): Promise<DeviceConfigValidationResponse> {
  return requestApiData<DeviceConfigValidationResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/bundle/validate`, method: "POST", data: payload });
}

export function commitDeviceConfigBundle(deviceId: string, payload: DeviceConfigBundleRequest): Promise<DeviceConfigCommitResponse> {
  return requestApiData<DeviceConfigCommitResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/bundle`, method: "PUT", data: payload });
}

/** requestApiData 已解开 ApiResult.data；已提交异常回执没有 deviceId 或版本，必须核对 deviceIds。 */
export function classifyConfigCommitResponse(
  result: DeviceConfigCommitResponse | LocalDeviceConfigResponse,
  targetDeviceId: string
): "normal" | "reconciled" | "recovery" {
  if (result?.committed === true && result.reloadRequired === true) {
    if (result.deviceId !== undefined || !Array.isArray(result.deviceIds)
      || result.deviceIds.length !== 1 || result.deviceIds[0] !== targetDeviceId
      || typeof result.reconciled !== "boolean") {
      throw new Error("已提交回执的设备身份与请求不一致，草稿已保留；请显式重新加载权威配置核对，勿重复提交");
    }
    return result.reconciled ? "reconciled" : "recovery";
  }
  if (result?.deviceId !== targetDeviceId) {
    throw new Error("保存响应缺少设备身份或与请求不一致，草稿已保留；请显式重新加载权威配置核对，勿重复提交");
  }
  if (result.committed === false || result.committed === "UNKNOWN" || result.reloadRequired === true
    || !Number.isFinite(result.configVersion)) {
    throw new Error("配置提交状态或版本未确认，草稿已保留；请显式重新加载权威配置核对，勿重复提交");
  }
  return "normal";
}
export function updateDeviceConfig(deviceId: string, payload: DeviceInfo): Promise<DeviceIdResponse> {
  return requestApiData<DeviceIdResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}`, method: "PUT", data: payload });
}
export function getDevicePointsConfig(deviceId: string, includeAdaptive = true): Promise<DevicePointConfigResponse> {
  return requestApiData<DevicePointConfigResponse>({
    url: `/api/config/device/${encodeURIComponent(deviceId)}/points`,
    method: "GET",
    params: { includeAdaptive }
  });
}

export function updateDevicePointsConfig(deviceId: string, points: DataPoint[]): Promise<DeviceIdResponse> {
  return requestApiData<DeviceIdResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/points`, method: "PUT", data: points });
}

export function getDeviceConnection(deviceId: string): Promise<DeviceConnectionConfigResponse> {
  return requestApiData<DeviceConnectionConfigResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/connection`, method: "GET" });
}

export function updateDeviceConnection(deviceId: string, payload: DeviceConnection): Promise<DeviceIdResponse> {
  return requestApiData<DeviceIdResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/connection`, method: "PUT", data: payload });
}

export function getDeviceDiff(deviceId: string): Promise<ConfigDiffResponse> {
  return requestApiData<ConfigDiffResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/diff`, method: "GET" });
}

export function refreshDeviceConfig(deviceId: string): Promise<DeviceIdResponse> {
  return requestApiData<DeviceIdResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/refresh`, method: "POST" });
}

export function clearDeviceConfig(deviceId: string): Promise<DeviceIdResponse> {
  return requestApiData<DeviceIdResponse>({ url: `/api/config/device/${encodeURIComponent(deviceId)}/clear`, method: "POST" });
}

export function triggerFullConfigSync(): Promise<ApiResult<null>> {
  return requestEnvelope<null>({ url: "/api/config/sync", method: "POST" });
}

export function triggerPartialConfigSync(type: string, deviceId?: string): Promise<DeviceIdResponse> {
  return requestApiData<DeviceIdResponse>({ url: `/api/config/sync/${encodeURIComponent(type)}`, method: "POST", params: { deviceId } });
}

export function getConfigSyncStatus(): Promise<ConfigSyncStatusResponse> {
  return requestApiData<ConfigSyncStatusResponse>({ url: "/api/config/sync/status", method: "GET" });
}

export function exportConfigs(): Promise<ConfigExportResponse> {
  return requestApiData<ConfigExportResponse>({ url: "/api/config/export", method: "GET" });
}

export function importConfigs(payload: ConfigImportRequest): Promise<ConfigImportResult> {
  return requestApiData<ConfigImportResult>({ url: "/api/config/import", method: "POST", data: payload });
}
