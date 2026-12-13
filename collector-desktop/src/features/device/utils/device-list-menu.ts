import type { DeviceConfigActionType } from "@/features/device/utils/device-config-actions-utils";
import type { DeviceViewModel } from "@/types/device";
import type { SystemCapabilities } from "@/types/system";

export type DeviceMenuAction = "alarms" | "diff" | "control" | "shadow" | "start" | "stop" | DeviceConfigActionType | "delete";

interface MenuItem {
  action: DeviceMenuAction;
  label: string;
  icon: string;
  reason?: string;
}

export interface DeviceMenuGroup {
  label: string;
  danger?: boolean;
  items: MenuItem[];
}

function sourceOf(device: DeviceViewModel) {
  if (device.configSource === "local" && device.temporaryConfig === true) return "local";
  if (device.configSource === "remote" && device.temporaryConfig !== true && device.local !== true && device.localDevice !== true) return "remote";
  return "unknown";
}

export function deviceListSource(device: DeviceViewModel) {
  return { local: "本地临时", remote: "远端同步", unknown: "来源待核实" }[sourceOf(device)];
}

function capabilityReason(available: boolean | undefined) {
  if (available === true) return "";
  return available === false ? "服务未启用" : "服务能力待核实";
}

function lifecycleItem(device: DeviceViewModel, busy: string): MenuItem {
  const runtime = device.runtime;
  const unavailable = (reason: string): MenuItem => ({ action: "start", label: "启动 / 停止", icon: "play", reason: busy || reason });
  if (device.runtimeStale || device.runtimeError) return unavailable("运行快照不可用，请刷新");
  if (!runtime || runtime.deviceId !== device.normalizedId || typeof runtime.running !== "boolean") return unavailable("运行状态未知");
  // 断线或采集失败时任务可能仍在运行；不能按通信状态或配置中的 OFFLINE 推断可启动。
  if (runtime.phase === "STOPPED" && !runtime.running && !runtime.starting && !runtime.reconnecting) {
    const reason = sourceOf(device) === "unknown" ? "启动来源待核实"
      : device.configStatus === "DISABLED" || device.status === "DISABLED" ? "设备已禁用" : "";
    return { action: "start", label: "启动", icon: "play", reason: busy || reason };
  }
  if (runtime.running && ["ONLINE", "DEGRADED", "FAILED", "WAITING_FIRST_SAMPLE", "RECONNECTING", "CONNECTING", "STARTING"].includes(runtime.phase || "")) {
    return { action: "stop", label: "停止", icon: "stop", reason: busy };
  }
  if (runtime.starting || runtime.reconnecting) return unavailable("设备正在启动或重连");
  return unavailable("运行状态待核实");
}

/** 展示与执行前复核共用一套规则。运行状态不决定配置缓存及本地配置的归属。 */
export function deviceMenuGroups(device: DeviceViewModel, capabilities: SystemCapabilities | null, operating: boolean): DeviceMenuGroup[] {
  const busy = operating ? "该设备操作进行中" : "";
  const danger: MenuItem[] = [{ action: "clear", label: "清理配置缓存", icon: "trash", reason: busy }];
  if (sourceOf(device) === "local") {
    danger.push({ action: "delete", label: "删除本地配置", icon: "trash", reason: busy });
  }
  return [
    { label: "查看", items: [
      { action: "alarms", label: "告警历史", icon: "alert" },
      { action: "diff", label: "差异", icon: "diff" }
    ] },
    { label: "工作台", items: [
      { action: "control", label: "控制", icon: "control", reason: capabilityReason(capabilities?.control?.available) },
      { action: "shadow", label: "影子", icon: "shadow", reason: capabilityReason(capabilities?.shadow?.available) }
    ] },
    { label: "运行与维护", items: [
      lifecycleItem(device, busy),
      { action: "refresh", label: "刷新配置", icon: "refresh", reason: busy }
    ] },
    { label: "危险操作", danger: true, items: danger }
  ];
}
