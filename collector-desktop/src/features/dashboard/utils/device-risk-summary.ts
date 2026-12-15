import type { LocationQuery } from "vue-router";
import { deviceQuality, type QualityFilter } from "@/features/realtime/utils/acquisition-quality";
import type { DeviceViewModel } from "@/types/device";

export const riskLevels = ["error", "interrupted", "attention"] as const;
export type RiskLevel = typeof riskLevels[number];
export const riskLabels: Record<RiskLevel, string> = {
  error: "明确异常", interrupted: "通信中断", attention: "其他关注"
};
const previewLimit = 6;

export interface DeviceRiskRow {
  id: string;
  name: string;
  level: RiskLevel;
  reasons: string[];
  lastValidSampleAt?: number;
  filters?: QualityFilter[];
  valid?: string;
}

// 只往返概览自身的固定筛选项，不接受任意返回地址或转发其他查询参数。
export function riskViewQuery(query: LocationQuery) {
  const level = riskLevels.find(value => value === query.riskLevel);
  return { riskLevel: level, riskView: query.riskView === "all" ? "all" : undefined };
}

function classifyDevice(device: DeviceViewModel, quality: ReturnType<typeof deviceQuality>): DeviceRiskRow | "stopped" | "notStarted" | "unknown" | "healthy" {
  const runtime = device.runtime;
  if (!runtime || runtime.deviceId !== device.normalizedId || device.runtimeStale || device.runtimeError) return "unknown";
  const { phase, desiredState, deviceHealth, transport, protocol } = runtime;
  // 未建立运行代次时调度器默认期望停止，不能据此断言用户执行过停止操作。
  if (phase === "STOPPED" && runtime.generation === 0 && desiredState !== "RUNNING") return "notStarted";
  if (phase === "STOPPED" && desiredState !== "RUNNING") return "stopped";

  const errors: string[] = [];
  const notes: string[] = [];
  const starting = runtime.starting || phase === "STARTING" || phase === "CONNECTING";
  const expected = desiredState === "RUNNING" || runtime.running === true;
  const interrupted = expected && phase !== "STOPPED" && !starting && (transport === "DISCONNECTED" || runtime.connected === false
    || phase === "RECONNECTING" || runtime.reconnecting === true || deviceHealth === "OFFLINE");
  if (phase === "FAILED") errors.push("运行失败");
  if (desiredState === "STOPPED") notes.push("已请求停采");
  if (phase === "DEGRADED" || deviceHealth === "DEGRADED") errors.push("采集降级");
  if (runtime.healthReason === "NO_FIRST_VALUE") errors.push("首采超时");
  // 运行中断线也会使协议标为异常，不以同一证据重复提升严重度。
  if (protocol === "ERROR" && !interrupted) errors.push("协议异常");
  if (phase === "STOPPED" && expected) notes.push("应运行但已停止");
  if (phase === "RECONNECTING" || runtime.reconnecting) notes.push("重连中");
  if (phase === "WAITING_FIRST_SAMPLE") notes.push("等待首采");
  else if (deviceHealth === "ONLINE_NO_DATA") notes.push("无有效数据");
  if (deviceHealth === "ONLINE_PARTIAL") notes.push("部分点位有效");
  if (quality.filters.includes("FAILED")) notes.push(quality.breakdown);
  if (quality.filters.includes("STALE")) notes.push(quality.oldCount ? `${quality.oldCount} 个点位保留旧值` : "存在旧值");
  if (quality.filters.includes("WAITING")) notes.push(`${runtime.waitingPointCount} 个点位等待首值`);
  if (runtime.consecutiveFailures && runtime.consecutiveFailures > 0) notes.push(`连续失败 ${runtime.consecutiveFailures} 次`);
  if (!errors.length && (runtime.lastError || device.lastError)) notes.push("有最近错误记录");
  if (starting) notes.push(phase === "STARTING" ? "启动中" : "连接中");
  if (!errors.length && !interrupted && !notes.length && quality.filters.includes("UNKNOWN")) {
    notes.push("应采点质量未评估");
  }
  if (!errors.length && !interrupted && !notes.length) {
    return quality.healthy ? "healthy" : "unknown";
  }
  return {
    id: device.normalizedId,
    name: device.displayName,
    level: errors.length ? "error" : interrupted ? "interrupted" : "attention",
    reasons: [...errors, ...(interrupted ? ["通信中断"] : []), ...notes],
    filters: quality.filters, valid: quality.valid, lastValidSampleAt: runtime.lastValidSampleAt
  };
}

/** 仅聚合本轮可核实的本地身份。缺失、重复或过期的投影不计为正常，也不作为排查入口。 */
export function buildDeviceRiskSummary(devices: readonly DeviceViewModel[], unverifiedIds: readonly string[]) {
  const unverified = new Set(unverifiedIds);
  const byId = new Map<string, DeviceViewModel>();
  for (const device of devices) {
    const id = device.normalizedId;
    if (!id || id !== id.trim() || device.deviceId !== id || byId.has(id)) unverified.add(id);
    byId.set(id, device);
  }
  const counts = { stopped: 0, notStarted: 0, unknown: 0, healthy: 0, error: 0, interrupted: 0, attention: 0 };
  let faults = 0;
  let incomplete = false;
  const rows: DeviceRiskRow[] = [];
  for (const [id, device] of byId) {
    const projection = deviceQuality(device, !unverified.has(id));
    if (projection.fault) faults++;
    if (projection.filters.includes("UNKNOWN")) incomplete = true;
    const result = unverified.has(id) ? "unknown" : classifyDevice(device, projection);
    if (typeof result === "string") counts[result]++;
    else {
      counts[result.level]++;
      rows.push(result);
    }
  }
  rows.sort((a, b) => riskLevels.indexOf(a.level) - riskLevels.indexOf(b.level) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  return { counts, faults, incomplete, total: rows.length, highest: rows[0]?.level, rows, preview: rows.slice(0, previewLimit) };
}

export function visibleRiskRows(summary: ReturnType<typeof buildDeviceRiskSummary>, level: RiskLevel | undefined, expanded: boolean, quality: QualityFilter = "ALL") {
  if (!level && quality === "ALL") return expanded ? summary.rows : summary.preview;
  const matches = summary.rows.filter(row => (!level || row.level === level) && (quality === "ALL" || row.filters?.includes(quality)));
  return expanded ? matches : matches.slice(0, previewLimit);
}
