import { ApiRequestError, requestApiData, requestEnvelope } from "./http";

import type {
  BatchPointWriteResponse,
  ControlDraft,
  ControlPreview,
  ControlResultResponse,
  DeviceCommandRequest,
  DeviceCommandResponse,
  PointWriteRequest,
  PointWriteResultResponse
} from "@/types/control";

function segment(id: string): string {
  if (!id || id !== id.trim() || id.length > 128 || id === "." || id === ".." || /[\\/;?#%\p{Cc}\p{Cf}\p{Cs}]/u.test(id)) {
    throw new Error("设备或点位 ID 无效");
  }
  return encodeURIComponent(id);
}

function devicePath(id: string): string {
  return `/api/control/device/${segment(id)}`;
}

function actionPath(deviceId: string, draft: ControlDraft): string {
  const base = devicePath(deviceId);
  if (draft.action === "SINGLE") return `${base}/point/${segment(draft.pointId)}`;
  return `${base}/${draft.action === "BATCH" ? "points" : "command"}`;
}

export function previewDeviceControl(deviceId: string, draft: ControlDraft): Promise<ControlPreview> {
  return requestApiData<ControlPreview>({
    url: `${actionPath(deviceId, draft)}/preview`, method: "POST", data: draft.body
  });
}

/** 只校验原票，不获取新确认、延长时限或触发写操作。 */
export function checkDeviceControl(deviceId: string, confirmation: string): Promise<string> {
  return requestApiData<string>({
    url: `${devicePath(deviceId)}/check`, method: "POST", data: { confirmation }
  });
}

/** 只撤销待确认票据；不取消在途动作，也不自动重试。 */
export function cancelDeviceControl(deviceId: string, confirmation: string): Promise<void> {
  return requestApiData<void>({ url: `${devicePath(deviceId)}/cancel`, method: "POST", data: { confirmation } });
}

async function execute<T extends ControlResultResponse>(deviceId: string, draft: ControlDraft, confirmation: string): Promise<T> {
  if (!confirmation) throw new Error("缺少设备操作确认");
  try {
    const receipt = await requestEnvelope<T>({
      url: actionPath(deviceId, draft), method: "POST", data: { ...draft.body, confirmation }
    });
    const result = receipt?.data;
    if (receipt?.code !== 200 || !result || !["ACKNOWLEDGED", "MATCHED", "COMPLETED"].includes(result.outcome)
      || receipt.machineCode !== `CONTROL_${result.outcome}` || receipt.success === false) {
      throw new Error("控制回执不完整");
    }
    return result;
  } catch (error) {
    // 通用解包会抛出业务失败；仅取本域明确的结构化回执，由面板核对操作 ID、目标和逐项身份。
    if (error instanceof ApiRequestError && (error.httpStatus === undefined || error.httpStatus === 200) && error.code === 1004
      && error.body && typeof error.body === "object" && !("success" in error.body && error.body.success !== false)
      && "data" in error.body && error.body.data && typeof error.body.data === "object"
      && "outcome" in error.body.data && typeof error.body.data.outcome === "string"
      && ["REJECTED", "FAILED", "UNKNOWN", "MISMATCH", "READBACK_UNKNOWN", "PARTIAL"].includes(error.body.data.outcome)
      && error.machineCode === `CONTROL_${error.body.data.outcome}`) {
      return error.body.data as T;
    }
    throw error;
  }
}

export function writeDevicePoint(deviceId: string, pointRef: string, payload: PointWriteRequest, confirmation: string) {
  return execute<PointWriteResultResponse>(deviceId, { action: "SINGLE", pointId: pointRef, body: payload }, confirmation);
}

export function writeDevicePoints(deviceId: string, payload: PointWriteRequest, confirmation: string) {
  return execute<BatchPointWriteResponse>(deviceId, { action: "BATCH", body: payload }, confirmation);
}

export function executeDeviceCommand(deviceId: string, payload: DeviceCommandRequest, confirmation: string) {
  return execute<DeviceCommandResponse>(deviceId, { action: "COMMAND", body: payload }, confirmation);
}
