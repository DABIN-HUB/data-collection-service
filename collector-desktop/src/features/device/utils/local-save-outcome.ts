import { classifyConfigCommitResponse } from "@/api/config.api";
import { ApiRequestError } from "@/api/http";
import type { LocalDeviceConfigResponse } from "@/types/config";
import type { StartOperation } from "@/types/device";
import { ownsStart, sameFirst, startIdentity } from "./start-evidence";
import { resolveEditorDeviceId } from "./local-device-editor-utils";
import { extractLocalDeviceBundle, type LocalDeviceBundle } from "./local-device-utils";

type StartStatus = NonNullable<LocalDeviceConfigResponse["startStatus"]> | "UNKNOWN";

/** 只向父页传递已确认的配置结果，不外传连接参数、原始错误或运行快照。 */
export interface LocalSaveOutcome {
  kind: "saved";
  deviceId: string;
  configVersion: number;
  persistedRevision: number;
  changed?: boolean;
  startStatus: StartStatus;
  startError?: string;
  firstSampleAt?: number;
  startOperation?: Readonly<StartOperation>;
}

export type LocalSaveReview = "unknown" | "reconciled" | "recovery" | "conflict";
export interface LocalSaveTarget {
  deviceId: string;
  startRequested: boolean;
  submittedAt: number;
  previousGeneration?: number;
  baseRevision?: number;
}

export function validRevision(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

function startStatusOf(result: LocalDeviceConfigResponse, requested: boolean): StartStatus {
  if (result.startRequested !== requested) return "UNKNOWN";
  if (!requested) return result.startStatus === "NOT_REQUESTED" && result.started === false ? "NOT_REQUESTED" : "UNKNOWN";
  switch (result.startStatus) {
    case "ALREADY_RUNNING":
    case "ACCEPTED":
      return result.started === true ? result.startStatus : "UNKNOWN";
    case "RESTART_PENDING":
    case "STOP_SUPERSEDED":
    case "FAILED":
      return result.started === false ? result.startStatus : "UNKNOWN";
    default:
      return "UNKNOWN";
  }
}

// 保存回执只是当时的快照；窗口尚未提交时继续只读跟踪，不比较浏览器墙钟或上个进程的代次。
function verifiedSample(result: LocalDeviceConfigResponse, request?: StartOperation): number | undefined {
  const runtime = result.runtime;
  if (!request || !runtime || runtime.ready !== true || runtime.phase !== "ONLINE"
    || !validRevision(result.configVersion) || !validRevision(result.persistedRevision)
    || !ownsStart(request, runtime, result.configVersion, result.persistedRevision)
    || !sameFirst(runtime, runtime.acquisitionEvidence)) return;
  return runtime.acquisitionEvidence?.first?.sampleAt;
}

export function resolveLocalSave(result: LocalDeviceConfigResponse, target: LocalSaveTarget): LocalSaveOutcome | LocalSaveReview {
  const kind = classifyConfigCommitResponse(result, target.deviceId);
  if (kind !== "normal") return kind;
  if (result.saved !== true || result.configSource !== "local" || result.temporaryConfig !== true
    || result.reconciled === false || result.deviceIds !== undefined || !validRevision(result.configVersion)
    || !validRevision(result.persistedRevision) || (target.baseRevision !== undefined && result.persistedRevision < target.baseRevision)) return "unknown";
  const startStatus = startStatusOf(result, target.startRequested);
  const startOperation = startStatus === "ACCEPTED" ? startIdentity(target.deviceId, result.startOperation) : undefined;
  return {
    kind: "saved", deviceId: target.deviceId, configVersion: result.configVersion, persistedRevision: result.persistedRevision,
    changed: result.changed, startStatus,
    startOperation, firstSampleAt: verifiedSample(result, startOperation),
    // 仅映射服务端已知原因，禁止回显底层异常、地址或凭据。
    startError: startStatus !== "FAILED" ? undefined : result.startError === "启动未被接受，请检查设备运行状态"
      ? "启动未被接受，请检查设备运行状态。" : "启动失败，请核对通信参数和本机日志。"
  };
}

export function localSaveFailure(error: unknown): LocalSaveReview | "rejected" {
  if (!(error instanceof ApiRequestError)) return "unknown";
  if (error.machineCode === "CONFIG_COMMIT_UNCONFIRMED") return "unknown";
  if (error.httpStatus === 409 || error.machineCode === "CONFIG_VERSION_CONFLICT" || error.machineCode === "CONFIG_PERSISTENCE_CONFLICT") return "conflict";
  return [400, 401, 403, 422].includes(error.httpStatus ?? 0) ? "rejected" : "unknown";
}

/** 回读只证明当前权威快照，不证明之前那次写入成功。 */
export function verifiedLocalReadback(result: LocalDeviceConfigResponse, deviceId: string): LocalDeviceBundle {
  const bundle = extractLocalDeviceBundle(result);
  if (result.deviceId !== deviceId || result.configSource !== "local" || result.temporaryConfig !== true
    || result.reloadRequired || result.committed === "UNKNOWN" || !result.bundle || !bundle?.device
    || bundle.device.deviceId !== deviceId || resolveEditorDeviceId(bundle, deviceId) !== deviceId
    || !bundle.connection || !Array.isArray(bundle.points) || !validRevision(result.configVersion) || !validRevision(result.persistedRevision)) {
    throw new Error("回读未能核实设备及修订");
  }
  return bundle;
}
