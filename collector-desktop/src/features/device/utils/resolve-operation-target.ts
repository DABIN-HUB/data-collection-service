import type { DeviceViewModel } from "@/types/device";

export type DeviceCatalogState = "loading" | "failed" | "ready";

type OperationTarget =
  | { state: "verified"; device: DeviceViewModel }
  | { state: "loading" | "failed" | "empty" | "missing" | "invalid" | "unselected" | "unverified"; device: null };

/** 只有路由明确指定且本轮清单唯一命中的本地身份才能用于写入。列表的默认选中项不代表操作意图。 */
export function resolveOperationTarget(
  requested: string | null | (string | null)[] | undefined,
  catalog: DeviceCatalogState,
  devices: readonly DeviceViewModel[],
  unverifiedIds: readonly string[],
  remoteUnavailable: boolean
): OperationTarget {
  if (catalog !== "ready") return { state: catalog, device: null };
  if (requested === undefined) {
    if (!devices.length && remoteUnavailable) return { state: "failed", device: null };
    return { state: devices.length ? "unselected" : "empty", device: null };
  }
  if (typeof requested !== "string" || !requested || requested !== requested.trim()) {
    return { state: "invalid", device: null };
  }
  // 远端清单未对账时，不能把缺行当作不存在；已核实的本地配置仍可操作。
  if (remoteUnavailable && !devices.some(device => device.normalizedId === requested && device.configSource === "local" && device.temporaryConfig === true)) {
    return { state: "failed", device: null };
  }
  if (!devices.length) return { state: "empty", device: null };
  const matches = devices.filter(device => device.normalizedId === requested);
  if (!matches.length) return { state: "missing", device: null };
  if (matches.length !== 1 || unverifiedIds.includes(requested) || matches[0].deviceId !== requested) {
    return { state: "unverified", device: null };
  }
  return { state: "verified", device: matches[0] };
}
