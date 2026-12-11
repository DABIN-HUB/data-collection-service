import { runtimePresentation } from "@/features/diagnostic/utils/device-runtime-utils";
import type { DeviceViewModel } from "@/types/device";

const STATUS_REASON_CODES = new Set([
  "ONLINE", "OFFLINE", "ERROR", "DISABLED", "UNKNOWN", "STALE",
  "STOPPED", "STARTING", "CONNECTING", "WAITING_FIRST_SAMPLE", "RECONNECTING", "FAILED", "DEGRADED",
  "ONLINE_HEALTHY", "ONLINE_PARTIAL", "ONLINE_NO_DATA", "HEALTHY", "GOOD", "WAITING", "UNHEALTHY"
]);

// 沿用清单筛选的运行分类；在线只表示运行分类，不代替采集健康。
function listStatusPresentation(status: string, phase: string, lifecycle: string) {
  switch (status) {
    case "ONLINE": return { label: "在线", tone: "is-online" };
    case "ERROR": return { label: "异常", tone: "is-error" };
    case "OFFLINE": return { label: "离线", tone: "is-offline" };
    case "CONNECTING": return {
      label: ["STARTING", "CONNECTING", "WAITING_FIRST_SAMPLE", "RECONNECTING"].includes(phase) ? lifecycle : "连接中",
      tone: "is-wait"
    };
    case "STALE": return { label: "快照过期", tone: "is-stale" };
    case "DISABLED": return { label: "已禁用", tone: "is-offline" };
    default: return { label: "未知", tone: "is-unknown" };
  }
}

// 仅拆分现有展示事实；生命周期、传输和协议状态不能推导点位健康。
export function deviceListPresentation(device: DeviceViewModel, status: string) {
  const runtime = device.runtime;
  const presentation = runtimePresentation(runtime, device.runtimeStale);
  const separator = presentation.transportProtocol.indexOf(" / 协议 ");
  const phase = String(runtime?.phase || "").toUpperCase();
  const health = String(runtime?.deviceHealth || "").toUpperCase();
  const count = (value?: number) => value === undefined ? "未知" : String(value);
  const badge = listStatusPresentation(status, phase, presentation.lifecycle);
  // 后端可能用 health.name() 作为缺省原因，仅过滤重复的状态枚举，不过滤实际错误字段。
  const healthReason = runtime?.healthReason?.trim() || "";
  const reasonCode = healthReason.toUpperCase();
  const redundantReason = STATUS_REASON_CODES.has(reasonCode) && [status, phase, health].includes(reasonCode);
  const noticeReason = (redundantReason ? "" : healthReason)
    || runtime?.degradedReason?.trim() || runtime?.lastError?.trim() || "";
  const healthTone = device.runtimeStale ? "is-stale"
    : ["ONLINE_HEALTHY", "HEALTHY", "GOOD"].includes(health) ? "is-good"
      : ["ONLINE_PARTIAL", "ONLINE_NO_DATA", "DEGRADED", "WAITING", "WAITING_FIRST_SAMPLE", "STALE"].includes(health) ? "is-warning"
        : ["FAILED", "UNHEALTHY", "ERROR"].includes(health) ? "is-error" : "";
  return {
    ...presentation,
    statusLabel: badge.label,
    statusTone: badge.tone,
    noticeReason,
    healthTone,
    transportText: separator >= 0 ? presentation.transportProtocol.slice(0, separator) : presentation.transportProtocol,
    protocolText: separator >= 0 ? presentation.transportProtocol.slice(separator + 3) : "协议 未知",
    good: count(runtime?.goodPointCount),
    total: count(runtime?.participatingPointCount ?? runtime?.configuredPointCount),
    failed: count(runtime?.failedPointCount),
    stale: count(runtime?.stalePointCount),
    waiting: count(runtime?.waitingPointCount)
  };
}
