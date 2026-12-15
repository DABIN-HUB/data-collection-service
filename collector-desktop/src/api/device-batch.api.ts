import { ApiRequestError, requestEnvelope } from "./http";
import type { ApiResult } from "@/types/api";

export const actionNames = { RECOVER: "恢复采集", START: "启动采集", STOP: "停止采集", REFRESH: "刷新配置" } as const;
export type BatchAction = keyof typeof actionNames;
export const statusNames = {
  NOT_EXECUTED: "未执行", REJECTED: "已拒绝", UNKNOWN: "结果未知", ALREADY_RUNNING: "已在运行",
  ACCEPTED: "已受理", WAITING_FIRST_SAMPLE: "等待首采", READY: "首采已就绪", STOPPED: "停止完成",
  REFRESHED: "已刷新", FAILED: "操作失败", CANCELLED: "取消未执行", QUEUED: "待执行", SENDING: "正在执行"
} as const;
export type BatchStatus = keyof typeof statusNames;

export interface BatchTarget {
  deviceId: string;
  source: "local" | "remote";
  incarnation: string;
  revision: string;
  sequence: string;
  runtimeStartedAt: string;
  runtimeIntent: string;
  generation: string;
  actorId: string;
}
export interface RecoveryItem {
  target: BatchTarget;
  name?: string;
  intent?: "START" | "STOP";
  previousRevision?: string;
  outcome?: string;
  recordedMs: number;
  phase?: string;
  advice: string;
  actions: BatchAction[];
}
interface RecoveryPage { items: RecoveryItem[]; next?: string | null }
interface Receipt { deviceId: string; action: BatchAction; status: BatchStatus; message: string }
const phases = ["STOPPED", "STARTING", "CONNECTING", "WAITING_FIRST_SAMPLE", "RECONNECTING", "ONLINE", "DEGRADED", "FAILED"];
const startReceipts = ["ALREADY_RUNNING", "ACCEPTED", "WAITING_FIRST_SAMPLE", "READY"];
const accepted: Record<BatchAction, readonly string[]> = {
  START: startReceipts, RECOVER: startReceipts, STOP: ["STOPPED"], REFRESH: ["REFRESHED"]
};

/** 只有清单全部读取完成才能跨页全选。换会话、跨进程、重复设备或异常游标均使本轮失效。 */
export async function readRecoveryItems(actor: string, current: () => boolean): Promise<RecoveryItem[]> {
  const items: RecoveryItem[] = [];
  const seen = new Set<string>();
  const cursors = new Set<string>();
  let after = "";
  let process = "";
  do {
    if (!current()) throw new Error("清单读取已失效");
    const response = await requestEnvelope<RecoveryPage>({
      url: "/api/device/batch", method: "GET", params: { after }
    });
    const page = response?.data;
    if (!current() || response?.code !== 200 || response.status !== "success" || response.success === false
      || !Array.isArray(page?.items) || page.items.length > 200) throw new Error("清单不完整");
    for (const item of page.items) {
      const target = item?.target;
      if (typeof target?.deviceId !== "string" || !target.deviceId || target.deviceId !== target.deviceId.trim()
        || seen.has(target.deviceId) || !actor || target.actorId !== actor || !["local", "remote"].includes(target.source)
        || !Array.isArray(item.actions) || item.actions.some(action => !Object.prototype.hasOwnProperty.call(actionNames, action))) {
        throw new Error("设备或用户身份无法核对");
      }
      if (item.actions.length) {
        process ||= target.runtimeStartedAt;
        if (!phases.includes(item.phase ?? "") || process !== target.runtimeStartedAt || typeof process !== "string" || !/^[1-9]\d*$/.test(process)
          || typeof target.incarnation !== "string" || !target.incarnation.trim()
          || ![target.revision, target.sequence, target.runtimeIntent, target.generation]
            .every(value => typeof value === "string" && /^\d+$/.test(value))) throw new Error("设备版本无法核对");
        if (item.actions.includes("START") && item.phase !== "STOPPED") throw new Error("启动状态未核实");
        if (item.actions.includes("RECOVER") && (item.phase !== "STOPPED" || item.intent !== "START"
          || !/^[1-9]\d*$/u.test(target.revision)
          || !["WAITING_FIRST_SAMPLE", "RUNNING", "READY"].includes(item.outcome ?? "") || item.previousRevision !== target.revision
          || target.runtimeIntent !== "0" || !/^[1-9]\d*$/.test(target.sequence) || !Number.isSafeInteger(item.recordedMs)
          || item.recordedMs <= 0 || BigInt(item.recordedMs) >= BigInt(process))) throw new Error("恢复依据未核实");
      }
      seen.add(target.deviceId);
      items.push(item);
    }
    if (page.next == null) return items;
    if (typeof page.next !== "string" || !page.next.trim() || page.next.length > 256 || cursors.has(page.next)) throw new Error("清单游标无效");
    after = page.next;
    cursors.add(after);
  } while (cursors.size < 500);
  throw new Error("清单超出可核对范围");
}

/** 仅服务端精确匹配的未执行回执可以重试。网络异常、缺失或不匹配的响应一律按未知处理。 */
export async function executeBatchItem(action: BatchAction, target: BatchTarget): Promise<Receipt> {
  const deviceId = target.deviceId;
  let receipt: Receipt | undefined;
  try {
    const response = await requestEnvelope<Receipt>({ url: `/api/device/${encodeURIComponent(deviceId)}/batch/${action}`,
      method: "POST", data: target, timeout: 60000 });
    if (response?.code === 200 && response.status === "success" && response.success !== false && response.deviceId === deviceId
      && response.data && accepted[action].includes(response.data.status)) {
      receipt = response.data;
    }
  } catch (error) {
    if (error instanceof ApiRequestError) {
      const body = error.body as ApiResult<Receipt> | undefined;
      const data = body?.data;
      if (body?.status === "error" && body.deviceId === deviceId && data && error.machineCode === `DEVICE_BATCH_${data.status}` && (
        (error.httpStatus === 429 && data.status === "NOT_EXECUTED")
        || (error.httpStatus === 409 && ["REJECTED", "FAILED"].includes(data.status))
        || (error.httpStatus === 503 && data.status === "UNKNOWN")
      )) receipt = data;
    }
  }
  return receipt?.deviceId === deviceId && receipt.action === action && typeof receipt.message === "string"
    ? receipt : { deviceId, action, status: "UNKNOWN", message: "回执缺失或无法核实，请回读，不要重试。" };
}
