import { beforeEach, describe, expect, expectTypeOf, it, vi } from "vitest";

import type { ApiResult } from "@/types/api";
import { capturedPhase3Receipt } from "@/features/device/utils/phase3-http-receipts.test-fixtures";
import type {
  ConfigDiffResponse,
  ConfigExportResponse,
  ConfigImportResult,
  ConfigSummaryResponse,
  ConfigSyncStatusResponse,
  DeviceConnectionConfigResponse,
  DeviceIdResponse,
  LocalDeleteReceipt,
  LocalDeviceConfigResponse
} from "@/types/config";
import type { ConfigDeviceListResponse } from "@/types/device";
import type { DevicePointConfigResponse } from "@/types/point";

const httpMocks = vi.hoisted(() => ({
  request: vi.fn(),
  requestApiData: vi.fn(),
  requestEnvelope: vi.fn()
}));

vi.mock("./http", () => ({
  request: httpMocks.request,
  requestApiData: httpMocks.requestApiData,
  requestEnvelope: httpMocks.requestEnvelope
}));

import {
  clearDeviceConfig,
  createLocalDevice,
  deleteLocalDevice,
  exportConfigs,
  getConfigDevices,
  getConfigSummary,
  getConfigSyncStatus,
  getDeviceConfig,
  getDeviceConnection,
  getDeviceDiff,
  getDevicePointsConfig,
  getLocalDevice,
  importConfigs,
  refreshDeviceConfig,
  triggerFullConfigSync,
  triggerPartialConfigSync,
  updateDeviceConfig,
  updateDeviceConnection,
  updateDevicePointsConfig,
  updateLocalDevice
} from "./config.api";

beforeEach(() => {
  httpMocks.request.mockReset();
  httpMocks.requestApiData.mockReset();
  httpMocks.requestEnvelope.mockReset();
});

describe("config.api", () => {
  it("稳定 ConfigController 响应均走 ApiResult.data boundary 并返回 typed payload", async () => {
    const summary: ConfigSummaryResponse = { cacheStats: { deviceCount: 2, pointCount: 6, connectionCount: 2, contextCount: 2 }, lastSyncTime: 1000, nextSyncTime: 2000, syncInterval: 1000, serviceId: "svc-1", listenerCount: 3 };
    const devices: ConfigDeviceListResponse = { devices: [{ deviceId: "device-1", deviceName: "设备一", protocolType: "MODBUS_TCP" }], count: 1 };
    const localDevice: LocalDeviceConfigResponse = { deviceId: "local-1", configSource: "local", temporaryConfig: true, bundle: { device: { deviceId: "local-1", deviceName: "本地设备" }, connection: { deviceId: "local-1", connectionType: "MODBUS_TCP", host: "127.0.0.1", port: 502 }, points: [{ pointId: "point-1", pointCode: "temperature" }] }, pointCount: 1 };
    const deviceDetail = { deviceId: "device-1", local: { deviceId: "device-1" }, remote: { deviceId: "device-1" }, inSync: true };
    const points: DevicePointConfigResponse = { deviceId: "device-1", count: 1, points: [{ pointId: "point-1" }] };
    const connection: DeviceConnectionConfigResponse = { deviceId: "device-1", connection: { deviceId: "device-1", connectionType: "MODBUS_TCP", host: "127.0.0.1", port: 502, status: "CONNECTED", extJson: { unitId: 1 } } };
    const diff: ConfigDiffResponse = { deviceChanged: false, connectionChanged: true, missingPointCodes: [], extraPointCodes: ["legacy"], changedPointCodes: ["temperature"] };
    const syncStatus: ConfigSyncStatusResponse = { serviceId: "svc-1", lastSyncTime: 1000, syncInterval: 30000, listenerCount: 2, consecutiveFailures: 0, lastFailureTime: null, sourceVersion: "v1", snapshotDeviceCount: 1 };
    const exported: ConfigExportResponse = { bundles: [localDevice.bundle!] };
    const imported: ConfigImportResult = { total: 1, success: 1, failedDevices: [] };
    const deviceIdResponse: DeviceIdResponse = { deviceId: "device-1", count: 1 };

    const importPayload = { bundles: [], reloadAfterImport: true };

    const calls = [
      { run: () => getConfigSummary(), url: "/api/config/summary", fixture: summary },
      { run: () => getConfigDevices(), url: "/api/config/devices", fixture: devices },
      { run: () => getLocalDevice("local-1"), url: "/api/config/local/device/local-1", fixture: localDevice },
      { run: () => getDeviceConfig("device-1"), url: "/api/config/device/device-1", fixture: deviceDetail },
      { run: () => updateDeviceConfig("device-1", { deviceName: "设备一" }), url: "/api/config/device/device-1", method: "PUT", data: { deviceName: "设备一" }, fixture: deviceIdResponse },
      { run: () => getDevicePointsConfig("device-1", false), url: "/api/config/device/device-1/points", params: { includeAdaptive: false }, fixture: points },
      { run: () => updateDevicePointsConfig("device-1", [{ pointId: "point-1" }]), url: "/api/config/device/device-1/points", method: "PUT", data: [{ pointId: "point-1" }], fixture: deviceIdResponse },
      { run: () => getDeviceConnection("device-1"), url: "/api/config/device/device-1/connection", fixture: connection },
      { run: () => updateDeviceConnection("device-1", { host: "127.0.0.1" }), url: "/api/config/device/device-1/connection", method: "PUT", data: { host: "127.0.0.1" }, fixture: deviceIdResponse },
      { run: () => getDeviceDiff("device-1"), url: "/api/config/device/device-1/diff", fixture: diff },
      { run: () => refreshDeviceConfig("device-1"), url: "/api/config/device/device-1/refresh", method: "POST", fixture: deviceIdResponse },
      { run: () => clearDeviceConfig("device-1"), url: "/api/config/device/device-1/clear", method: "POST", fixture: deviceIdResponse },
      { run: () => triggerPartialConfigSync("device", "device-1"), url: "/api/config/sync/device", method: "POST", params: { deviceId: "device-1" }, fixture: deviceIdResponse },
      { run: () => getConfigSyncStatus(), url: "/api/config/sync/status", fixture: syncStatus },
      { run: () => exportConfigs(), url: "/api/config/export", fixture: exported },
      { run: () => importConfigs(importPayload), url: "/api/config/import", method: "POST", data: importPayload, fixture: imported }
    ] as const;

    for (const call of calls) {
      httpMocks.requestApiData.mockResolvedValueOnce(call.fixture);
      await expect(call.run()).resolves.toBe(call.fixture);
    }

    expect(httpMocks.requestApiData.mock.calls.map(([config]) => config)).toEqual(calls.map((call) => ({
      url: call.url,
      method: "method" in call ? call.method : "GET",
      ...("params" in call ? { params: call.params } : {}),
      ...("data" in call ? { data: call.data } : {})
    })));
    expect(httpMocks.requestEnvelope).not.toHaveBeenCalled();
    expect(httpMocks.request).not.toHaveBeenCalled();
  });

  it("本地新增与更新核验完整响应，待恢复回执原样交给编辑器判断", async () => {
    const create = {
      device: { deviceId: "local-1", deviceName: "本地设备" },
      connection: { deviceId: "local-1", connectionType: "MODBUS_TCP" },
      points: [{ pointId: "point-1", pointCode: "temperature" }],
      overwrite: false,
      startAfterSave: false
    };
    const update = { ...create, overwrite: true, baseVersion: 41, baseRevision: 0 };
    const normal = capturedPhase3Receipt("normal", "local-1");
    const recovery = capturedPhase3Receipt("recoveryRequired", "local-1");
    httpMocks.requestEnvelope.mockResolvedValueOnce(normal).mockResolvedValueOnce(recovery);
    await expect(createLocalDevice(create)).resolves.toBe(normal.data);
    await expect(updateLocalDevice("local-1", update)).resolves.toBe(recovery.data);
    expect(httpMocks.requestEnvelope.mock.calls).toEqual([
      [{ url: "/api/config/local/devices", method: "POST", data: create }],
      [{ url: "/api/config/local/device/local-1", method: "PUT", data: update }]
    ]);
    for (const receipt of [{ data: normal.data }, { ...normal, success: false }, { ...normal, data: null }]) {
      httpMocks.requestEnvelope.mockResolvedValueOnce(receipt);
      await expect(updateLocalDevice("local-1", update)).rejects.toThrow("回执未确认");
    }
    expect(httpMocks.requestEnvelope).toHaveBeenCalledTimes(5);
    expect(httpMocks.requestApiData).not.toHaveBeenCalled();
    expect(httpMocks.request).not.toHaveBeenCalled();
  });

  it("本地删除必须携带持久修订，拒绝不明身份及未确认回执，不自动重删", async () => {
    for (const revision of [undefined, -1, 1.5, Number.MAX_SAFE_INTEGER + 1]) {
      await expect(deleteLocalDevice("local-1", revision)).rejects.toThrow("持久修订");
    }
    expect(httpMocks.requestEnvelope).not.toHaveBeenCalled();
    const deleted = { deviceId: "local-1", temporaryConfig: true, configSource: "local" } satisfies LocalDeleteReceipt;
    const recovery = capturedPhase3Receipt("recoveryRequired", "local-1");
    httpMocks.requestEnvelope.mockResolvedValueOnce({ status: "success", data: deleted }).mockResolvedValueOnce(recovery);
    await expect(deleteLocalDevice("local-1", 0)).resolves.toBe(deleted);
    await expect(deleteLocalDevice("local-1", 7)).resolves.toBe(recovery.data);
    expect(httpMocks.requestEnvelope.mock.calls).toEqual([
      [{ url: "/api/config/local/device/local-1", method: "DELETE", params: { baseRevision: 0 } }],
      [{ url: "/api/config/local/device/local-1", method: "DELETE", params: { baseRevision: 7 } }]
    ]);
    for (const receipt of [
      { status: "success", data: { ...deleted, deviceId: "other" } },
      { status: "success", data: { ...deleted, configSource: "remote" } },
      { status: "success", data: { ...deleted, committed: "UNKNOWN" } },
      capturedPhase3Receipt("recoveryRequired", "other"),
      { success: false, data: deleted }
    ]) {
      httpMocks.requestEnvelope.mockResolvedValueOnce(receipt);
      await expect(deleteLocalDevice("local-1", 7)).rejects.toThrow("回读本地配置");
    }
    expect(httpMocks.requestEnvelope).toHaveBeenCalledTimes(7);
    expect(httpMocks.requestApiData).not.toHaveBeenCalled();
    expect(httpMocks.request).not.toHaveBeenCalled();
  });

  it("全量同步保留 command envelope metadata", async () => {
    const envelope: ApiResult<null> = { status: "success", message: "已触发异步全量同步任务", data: null, timestamp: 123 };
    httpMocks.requestEnvelope.mockResolvedValue(envelope);

    await expect(triggerFullConfigSync()).resolves.toBe(envelope);

    expect(httpMocks.requestEnvelope).toHaveBeenCalledWith({ url: "/api/config/sync", method: "POST" });
    expect(httpMocks.request).not.toHaveBeenCalled();
    expect(httpMocks.requestApiData).not.toHaveBeenCalled();
  });

  it("公开稳定 ConfigController TypeScript 返回类型", async () => {
    httpMocks.requestApiData.mockResolvedValue({});
    httpMocks.requestEnvelope.mockResolvedValue({ data: null });

    expectTypeOf(await getConfigSummary()).toEqualTypeOf<ConfigSummaryResponse>();
    expectTypeOf(await getLocalDevice("local-1")).toEqualTypeOf<LocalDeviceConfigResponse>();
    expectTypeOf(await getDeviceConnection("device-1")).toEqualTypeOf<DeviceConnectionConfigResponse>();
    expectTypeOf(await getDeviceDiff("device-1")).toEqualTypeOf<ConfigDiffResponse>();
    expectTypeOf(await getConfigSyncStatus()).toEqualTypeOf<ConfigSyncStatusResponse>();
    expectTypeOf(await exportConfigs()).toEqualTypeOf<ConfigExportResponse>();
    expectTypeOf(await importConfigs({ bundles: [], reloadAfterImport: true })).toEqualTypeOf<ConfigImportResult>();
    expectTypeOf(await refreshDeviceConfig("device-1")).toEqualTypeOf<DeviceIdResponse>();
    expectTypeOf(await clearDeviceConfig("device-1")).toEqualTypeOf<DeviceIdResponse>();
    expectTypeOf(await triggerFullConfigSync()).toEqualTypeOf<ApiResult<null>>();
  });
});
