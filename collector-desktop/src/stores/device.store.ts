import { defineStore } from "pinia";

import { deleteLocalDevice, getDeviceDiff, triggerFullConfigSync } from "@/api/config.api";
import { ApiRequestError } from "@/api/http";
import { getConfigDevices, getDeviceRuntime, getDeviceRuntimeSnapshot, getDeviceStatus, reloadDevices, startDevice, startLocalDevice, stopDevice } from "@/api/device.api";
import { DeviceOperationCancelled } from "@/features/device/utils/device-request-lifecycle";
import type { DeviceCatalogState } from "@/features/device/utils/resolve-operation-target";
import type { DeviceInfo, DeviceRuntimeSnapshot, DeviceStatusResponse, DeviceViewModel } from "@/types/device";

export interface DeviceActionResult<T = unknown> {
  ok: boolean;
  result?: T;
  error?: string;
  runtime?: DeviceRuntimeSnapshot;
  refreshError?: string;
}

export const useDeviceStore = defineStore("device", {
  state: () => ({
    loading: false,
    catalogState: "loading" as DeviceCatalogState,
    unverifiedDeviceIds: [] as string[],
    remoteUnavailable: false,
    syncOperating: false,
    error: "",
    syncError: "",
    devices: [] as DeviceViewModel[],
    runtimeMap: {} as Record<string, DeviceRuntimeSnapshot>,
    runtimeErrors: {} as Record<string, string>,
    deviceOperations: {} as Record<string, boolean>,
    deviceErrors: {} as Record<string, string>,
    deviceEpochs: {} as Record<string, number>,
    runtimeReadEpochs: {} as Record<string, number>,
    requestSequence: 0,
    selectedDeviceId: "",
    lastUpdatedAt: 0,
    refreshGeneration: 0
  }),
  getters: {
    operating: (state) => state.syncOperating || Object.values(state.deviceOperations).some(Boolean),
    isDeviceOperating: (state) => (deviceId: string) => Boolean(state.deviceOperations[deviceId]),
    selectedDevice: (state) => state.devices.find((device) => device.normalizedId === state.selectedDeviceId) || null,
    onlineCount: (state) => state.devices.filter((device) => resolveDeviceStatus(device) === "ONLINE").length,
    offlineCount: (state) => state.devices.filter((device) => resolveDeviceStatus(device) === "OFFLINE").length,
    errorCount: (state) => state.devices.filter((device) => resolveDeviceStatus(device) === "ERROR").length,
    totalPointCount: (state) => state.devices.reduce((total, device) => total + resolvePointCount(device), 0)
  },
  actions: {
    async refresh() {
      const generation = ++this.refreshGeneration;
      const epochs = { ...this.deviceEpochs };
      const reads = { ...this.runtimeReadEpochs };
      this.catalogState = "loading";
      this.loading = true;
      this.error = "";
      const [devices, runtime] = await Promise.allSettled([getConfigDevices(), getDeviceRuntime()]);
      if (generation !== this.refreshGeneration) return;
      const canCommit = (id: string) => (epochs[id] || 0) === (this.deviceEpochs[id] || 0)
        && (reads[id] || 0) === (this.runtimeReadEpochs[id] || 0) && !this.isDeviceOperating(id);
      const catalog = devices.status === "fulfilled" ? devices.value : null;
      const listed = catalog?.devices;
      const incoming = new Set<string>();
      const raw = Array.isArray(listed) && (catalog?.count == null || catalog.count === listed.length)
        && listed.every(row => {
          const id = canonicalDeviceId(row);
          if (!id || incoming.has(id)) return false;
          incoming.add(id);
          return true;
        }) ? listed : null;
      const previous = new Map(this.devices.map(row => [row.normalizedId, row]));
      const ids = new Set([...previous.keys(), ...Object.keys(this.runtimeMap), ...Object.keys(this.runtimeErrors)]);
      if (raw) for (const id of incoming) ids.add(id);
      const rows = runtime.status === "fulfilled" && Array.isArray(runtime.value) ? runtime.value : null;
      const seen = new Set<string>();
      if (rows) {
        for (const row of rows) {
          const id = canonicalDeviceId(row);
          if (id) seen.add(id);
          else this.error = "部分运行快照缺少设备身份";
        }
      } else {
        this.error = runtime.status === "rejected" ? errorMessage(runtime.reason, "设备运行状态加载失败") : "运行快照格式无效";
      }
      // 运行清单缺席只标记来源状态，不撤销配置；只有核实完整配置清单后才允许移除设备。
      const missing = new Map<string, string>();
      for (const id of ids) {
        if (canCommit(id) && !seen.has(id)) missing.set(id, rows ? "运行快照缺失" : this.error);
      }
      const accepted = (id: string) => canCommit(id) && (!raw || incoming.has(id));
      const changed = mergeRuntimeBatch(this, rows ?? [], accepted, missing);
      if (raw) {
        this.unverifiedDeviceIds = [...ids].filter(id => !canCommit(id));
        const next = raw.map(row => {
          const id = canonicalDeviceId(row);
          return this.projectDevice(canCommit(id) ? row : previous.get(id) ?? row);
        });
        // 读请求开始后被写入的设备不能被旧配置列表移除，保留的旧行不授权操作。
        for (const id of ids) {
          if (incoming.has(id)) continue;
          const old = previous.get(id);
          if (canCommit(id)) this.clearDeviceIndexes(id);
          else if (old) next.push(this.projectDevice(old));
        }
        this.devices = next;
        if (this.selectedDeviceId && !incoming.has(this.selectedDeviceId) && canCommit(this.selectedDeviceId)) this.selectedDeviceId = "";
        this.lastUpdatedAt = Date.now();
      } else {
        const message = devices.status === "rejected" ? errorMessage(devices.reason, "设备列表加载失败") : "设备清单不完整或身份重复";
        this.error = [this.error, message].filter(Boolean).join("；");
        if (changed) this.reprojectDevices();
      }
      this.loading = false;
      this.remoteUnavailable = catalog?.remoteStatus != null && catalog.remoteStatus !== "AVAILABLE";
      this.catalogState = raw ? "ready" : "failed";
    },
    projectDevice(device: DeviceInfo): DeviceViewModel {
      const id = canonicalDeviceId(device);
      return normalizeDeviceViewModelWithRuntimeStatus({
        ...device,
        status: device.configStatus as string | undefined ?? device.status,
        runtimeStale: Boolean(this.runtimeErrors[id]),
        runtimeError: this.runtimeErrors[id] || ""
      }, this.runtimeMap);
    },
    reprojectDevices() {
      this.devices = this.devices.map((d) => this.projectDevice(d));
    },
    commitRuntimeBatch(rows: readonly DeviceRuntimeSnapshot[]): boolean {
      if (!mergeRuntimeBatch(this, rows)) return false;
      this.reprojectDevices();
      return true;
    },
    commitRuntime(runtime: DeviceRuntimeSnapshot): boolean {
      return this.commitRuntimeBatch([runtime]);
    },
    async refreshRuntime(deviceId: string) {
      const epoch = this.deviceEpochs[deviceId] || 0;
      const ticket = ++this.requestSequence;
      this.runtimeReadEpochs[deviceId] = ticket;
      const current = () => this.runtimeReadEpochs[deviceId] === ticket && (this.deviceEpochs[deviceId] || 0) === epoch;
      try {
        const runtime = await getDeviceRuntimeSnapshot(deviceId);
        if (!current()) return;
        if (canonicalDeviceId(runtime) !== deviceId) throw new Error("设备运行快照身份不匹配");
        this.commitRuntime(runtime);
      } catch (error) {
        if (!current()) return;
        const message = errorMessage(error, "设备运行状态加载失败");
        this.runtimeErrors[deviceId] = message;
        this.reprojectDevices();
        return message;
      }
    },
    selectDevice(deviceId: string) { this.selectedDeviceId = deviceId; },
    start(deviceId: string) { return this.operate(() => startDevice(deviceId), deviceId); },
    startSmart(deviceId: string) {
      const device = this.devices.find((d) => d.normalizedId === deviceId);
      return this.operate(() => resolveDeviceStartMode(device) === "local" ? startLocalDevice(deviceId) : startDevice(deviceId), deviceId);
    },
    stop(deviceId: string) { return this.operate(() => stopDevice(deviceId), deviceId); },
    reload() { return this.operate(() => reloadDevices()); },
    syncConfig() { return this.operate(() => triggerFullConfigSync()); },
    syncRemoteDevices() { return this.syncConfig(); },
    async deleteLocal(deviceId: string, baseRevision: number) {
      const rows = this.devices.filter(device => device.normalizedId === deviceId);
      if (this.catalogState !== "ready" || this.unverifiedDeviceIds.includes(deviceId) || rows.length !== 1
        || rows[0].deviceId !== deviceId || rows[0].configSource !== "local" || rows[0].temporaryConfig !== true
        || this.isDeviceOperating(deviceId) || !Number.isSafeInteger(baseRevision) || baseRevision < 0) {
        return { state: "rejected" as const, message: "设备身份、状态或修订已失效，未提交删除" };
      }
      let failure: "unknown" | "conflict" | "rejected" = "unknown";
      const operation = await this.operate(async () => {
        const result = await deleteLocalDevice(deviceId, baseRevision).catch((error: unknown) => {
          if (error instanceof ApiRequestError && error.machineCode !== "CONFIG_COMMIT_UNCONFIRMED") {
            if (error.httpStatus === 409 || error.machineCode === "CONFIG_PERSISTENCE_CONFLICT" || error.machineCode === "CONFIG_VERSION_CONFLICT") {
              failure = "conflict";
            } else if ([400, 401, 403, 404, 422].includes(error.httpStatus ?? 0)
              || error.machineCode === "CONFIG_PERSISTENCE_UNAVAILABLE") {
              failure = "rejected";
            }
          }
          throw error;
        });
        // 只按身份匹配的普通回执移除；异常提交必须回读，不假设运行投影已经恢复。
        if (result.committed === true) return result;
        ++this.refreshGeneration;
        // 失效的清单请求不会再结束加载状态，必须让工作台能显式重读。
        if (this.loading) this.catalogState = "failed";
        this.loading = false;
        this.devices = this.devices.filter((d) => d.normalizedId !== deviceId);
        this.clearDeviceIndexes(deviceId);
        if (this.selectedDeviceId === deviceId) this.selectedDeviceId = "";
        return result;
      }, deviceId, false);
      if (!operation.ok || !operation.result) return { state: failure as "conflict" | "rejected" | "unknown", message: operation.error };
      return operation.result.committed === true
        ? { state: "committed" as const, reconciled: operation.result.reconciled === true, reloadRequired: operation.result.reloadRequired }
        : { state: "deleted" as const };
    },
    clearDeviceIndexes(deviceId: string) {
      delete this.runtimeMap[deviceId];
      delete this.runtimeErrors[deviceId];
      delete this.deviceErrors[deviceId];
      delete this.deviceEpochs[deviceId];
      delete this.runtimeReadEpochs[deviceId];
      // 在途写操作仍持锁，只有它自己的 finally 可以释放。
      if (!this.deviceOperations[deviceId]) delete this.deviceOperations[deviceId];
    },
    async loadStatus(deviceId: string): Promise<DeviceStatusResponse> { return getDeviceStatus(deviceId); },
    async loadDiff(deviceId: string): Promise<unknown> { return getDeviceDiff(deviceId); },
    async operate<T>(action: () => Promise<T>, deviceId = "", refreshRuntime = true): Promise<DeviceActionResult<T>> {
      if (deviceId ? this.isDeviceOperating(deviceId) : this.syncOperating) return { ok: false, error: deviceId ? "该设备正在执行操作" : "配置同步正在执行" };
      if (deviceId) {
        this.deviceOperations[deviceId] = true;
        this.deviceEpochs[deviceId] = ++this.requestSequence;
      } else {
        this.syncOperating = true;
        this.syncError = "";
      }
      try {
        const result = await action();
        if (result && typeof result === "object" && "accepted" in result && result.accepted === false) throw new Error("后端未接受设备操作");
        const runtime = extractOperationRuntime(result);
        if (deviceId) {
          if (refreshRuntime) this.deviceEpochs[deviceId] = ++this.requestSequence;
          if (runtime && canonicalDeviceId(runtime) !== deviceId) throw new Error("设备操作返回身份不匹配");
          // 成功后再清除旧故障；删除已清理的索引不能由迟到回执重新创建。
          if (this.deviceEpochs[deviceId] !== undefined) this.deviceErrors[deviceId] = "";
          if (runtime) this.commitRuntime(runtime);
          const refreshError = refreshRuntime && !runtime ? await this.refreshRuntime(deviceId) : undefined;
          return { ok: true, result, runtime: this.runtimeMap[deviceId], refreshError };
        }
        await this.refresh();
        return { ok: true, result, refreshError: this.error || undefined };
      } catch (error) {
        if (error instanceof DeviceOperationCancelled) return { ok: false, error: error.message };
        const message = errorMessage(error, "设备操作失败");
        if (deviceId) {
          this.deviceErrors[deviceId] = message;
          this.runtimeErrors[deviceId] = message;
          this.reprojectDevices();
        } else this.syncError = message;
        return { ok: false, error: message };
      } finally {
        if (deviceId) delete this.deviceOperations[deviceId];
        else this.syncOperating = false;
      }
    }
  }
});

export function canonicalDeviceId(device: Pick<DeviceInfo, "deviceId" | "id"> | undefined): string {
  const id = device?.deviceId ?? device?.id;
  return typeof id === "string" && id === id.trim() ? id : "";
}

type RuntimeState = {
  runtimeMap: Record<string, DeviceRuntimeSnapshot>;
  runtimeErrors: Record<string, string>;
};

// 运行快照只含标量。先在批内按代次和时间合并，再一次性公布新索引，由调用方投影清单。
function mergeRuntimeBatch(
  state: RuntimeState,
  rows: readonly DeviceRuntimeSnapshot[],
  accepts: (id: string) => boolean = () => true,
  missing: ReadonlyMap<string, string> = new Map()
): boolean {
  const pending = new Map<string, DeviceRuntimeSnapshot>();
  const errors = new Map<string, string>();
  for (const row of rows) {
    const id = canonicalDeviceId(row);
    if (!id || !accepts(id)) continue;
    const previous = pending.get(id) ?? state.runtimeMap[id];
    if (previous?.runtimeStartedAt !== undefined && row.runtimeStartedAt === undefined) {
      // 回退到旧服务时无法证明代次归属，不用上个进程的状态授权启停。
      if (!pending.has(id) && (row.generatedAt ?? 0) >= (previous.generatedAt ?? 0)) {
        errors.set(id, "无法核实服务进程，请重新打开控制台后核对运行状态");
      }
      continue;
    }
    if (!isOlderRuntime(row, previous)) pending.set(id, row);
  }
  const updates = new Map<string, DeviceRuntimeSnapshot>();
  for (const [id, row] of pending) {
    const previous = state.runtimeMap[id];
    const keys = Object.keys(row) as (keyof DeviceRuntimeSnapshot)[];
    if (!previous || keys.length !== Object.keys(previous).length || keys.some(key => !Object.is(row[key], previous[key]))) {
      updates.set(id, { ...row, deviceId: id });
    }
    if (state.runtimeErrors[id]) errors.set(id, "");
    else errors.delete(id);
  }
  for (const [id, message] of missing) {
    if (state.runtimeErrors[id] !== message) errors.set(id, message);
  }
  if (updates.size) state.runtimeMap = { ...state.runtimeMap, ...Object.fromEntries(updates) };
  if (errors.size) state.runtimeErrors = { ...state.runtimeErrors, ...Object.fromEntries(errors) };
  return updates.size > 0 || errors.size > 0;
}

export function isOlderRuntime(next: DeviceRuntimeSnapshot, previous?: DeviceRuntimeSnapshot): boolean {
  const start = next.runtimeStartedAt;
  if (start !== undefined && (!Number.isSafeInteger(start) || start <= 0 || next.generatedAt === undefined
    || !Number.isSafeInteger(next.generatedAt) || next.generatedAt < start)) return true;
  if (!previous) return false;
  if (previous.generatedAt !== undefined && (next.generatedAt === undefined || next.generatedAt < previous.generatedAt)) return true;
  if (previous.generation !== undefined && next.generation === undefined) return true;
  if (previous.runtimeStartedAt !== undefined && (start === undefined || start < previous.runtimeStartedAt)) return true;
  // 只有确定换了进程，才能接受回到零的代次。旧版快照用它的生成时间作为进程边界的下限。
  const boundary = previous.runtimeStartedAt ?? previous.generatedAt;
  if (start !== undefined && boundary !== undefined && start > boundary) return false;
  return previous.generation !== undefined && next.generation !== undefined && next.generation < previous.generation;
}

function errorMessage(error: unknown, fallback: string): string {
  return error instanceof Error ? error.message : fallback;
}

export function normalizeDeviceViewModel(device: DeviceInfo, runtimeMap: Record<string, DeviceRuntimeSnapshot> = {}): DeviceViewModel {
  const normalizedId = canonicalDeviceId(device);
  const runtime = normalizedId ? runtimeMap[normalizedId] : undefined;
  return {
    ...device,
    normalizedId,
    displayName: String(device.deviceName || device.deviceAlias || normalizedId || "未命名设备"),
    displayGroup: String(device.groupName || device.groupId || "未分组"),
    displayProtocol: String(device.protocolType || device.connectionType || "未知协议"),
    runtime
  };
}

export function normalizeDeviceViewModelWithRuntimeStatus(device: DeviceInfo, runtimeMap: Record<string, DeviceRuntimeSnapshot> = {}): DeviceViewModel {
  const view = normalizeDeviceViewModel(device, runtimeMap);
  const effectiveStatus = resolveDeviceStatus(view);
  return {
    ...view,
    configStatus: view.status,
    runtimeStatus: effectiveStatus,
    status: effectiveStatus
  };
}

export function resolveDeviceStatus(device: DeviceViewModel): "ONLINE" | "CONNECTING" | "ERROR" | "OFFLINE" | "DISABLED" | "UNKNOWN" | "STALE" {
  const runtime = device.runtime;
  if (device.runtimeStale) {
    if (runtime) return "STALE";
    return device.runtimeError === "运行快照缺失" ? "OFFLINE" : "UNKNOWN";
  }
  switch (runtime?.phase) {
    case "ONLINE": return "ONLINE";
    case "DEGRADED":
    case "FAILED": return "ERROR";
    case "STARTING":
    case "CONNECTING":
    case "WAITING_FIRST_SAMPLE":
    case "RECONNECTING": return "CONNECTING";
    case "STOPPED": return "OFFLINE";
  }
  if (device.configStatus === "DISABLED" || device.status === "DISABLED") return "DISABLED";
  return "UNKNOWN";
}

function extractOperationRuntime(result: unknown): DeviceRuntimeSnapshot | undefined {
  if (!result || typeof result !== "object") return undefined;
  const runtime = (result as { runtime?: unknown }).runtime;
  return runtime && typeof runtime === "object" ? runtime as DeviceRuntimeSnapshot : undefined;
}

export function resolvePointCount(device: DeviceViewModel): number {
  if (typeof device.pointCount === "number") {
    return device.pointCount;
  }
  if (Array.isArray(device.points)) {
    return device.points.length;
  }
  const raw = device["pointTotal"] ?? device["pointsCount"] ?? device["dataPointCount"];
  return typeof raw === "number" ? raw : 0;
}

export function isLocalDevice(device: DeviceViewModel | undefined): boolean {
  if (!device) {
    return false;
  }
  if (device.temporaryConfig === true || device["local"] === true || device["localDevice"] === true) {
    return true;
  }
  const source = String(device.configSource || device["source"] || "").toUpperCase();
  return source.includes("LOCAL") || source.includes("TEMP");
}

export function resolveDeviceStartMode(device: DeviceViewModel | undefined): "local" | "remote" {
  return isLocalDevice(device) ? "local" : "remote";
}
