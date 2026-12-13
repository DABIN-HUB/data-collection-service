// @vitest-environment happy-dom
import { afterEach, describe, expect, it, vi } from "vitest";
import { computed, createApp, h, nextTick, ref, type App } from "vue";
import LocalDeviceEditor from "../components/LocalDeviceEditor.vue";
import { createLocalDevice, updateLocalDevice } from "@/api/config.api";
import { ApiRequestError, unwrapApiResponse } from "@/api/http";
import { capturedPhase3Receipt } from "./phase3-http-receipts.test-fixtures";
import { getProtocol } from "@/api/protocol.api";
import type { LocalDeviceBundle } from "./local-device-utils";
import type { LocalDeviceConfigResponse } from "@/types/config";
import type { ProtocolSchema } from "@/types/protocol";

vi.mock("@/api/config.api", async (importOriginal) => ({ ...(await importOriginal<typeof import("@/api/config.api")>()), createLocalDevice: vi.fn(), updateLocalDevice: vi.fn() }));
vi.mock("@/api/protocol.api", () => ({ getProtocol: vi.fn() }));
vi.mock("element-plus", async (importOriginal) => {
  const actual = await importOriginal<typeof import("element-plus")>();
  const { defineComponent } = await import("vue");
  // 仅隔离 happy-dom 中昂贵的下拉控件渲染，编辑器、子表单和保存会话仍真实执行。
  const SelectStub = defineComponent({ render: () => null });
  return { ...actual, ElSelect: SelectStub };
});

import { alarmRules, parseBooleanOption, serializeAlarmRules, type AlarmRule } from "@/features/point/utils/point-draft-utils";
import localDeviceEditorSource from "../components/LocalDeviceEditor.vue?raw";
import {
  buildLocalEditorChecklist,
  buildPointModelingOverview,
  createLocalDeviceId,
  resolveEditorDeviceId,
  cloudPointStatus,
  cloudTargetSummary,
  countReportFields,
  defaultAddress,
  normalizeInitialPoints,
  removeDeprecatedCloudIdentityConfig,
  sanitizePointForSave,
} from "./local-device-editor-utils";
import type { DataPoint } from "@/types/point";

interface AlarmRuleRow {
  point: DataPoint;
  pointIndex: number;
  rule: AlarmRule;
  ruleIndex: number;
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

function savedConfig(deviceId: string, overrides: LocalDeviceConfigResponse = {}): LocalDeviceConfigResponse {
  const normal = unwrapApiResponse<LocalDeviceConfigResponse>(capturedPhase3Receipt("normal", deviceId), 200);
  return { ...normal, ...overrides };
}

interface EditorState {
  protocol: string;
  points: DataPoint[];
  configJson: string;
  schemaReady: boolean;
  connectionFields: ProtocolSchema["connectionFields"];
  ensureProtocolSchema: (protocol: string) => Promise<void>;
  duplicatePoint: () => void;
  onProtocolChanged: () => Promise<void>;
  buildConfigSnapshot: () => { device: Record<string, unknown>; connection: Record<string, unknown> };
  addAlarmRuleForCurrent: () => void;
  deviceId: string;
  deviceName: string;
  saving: boolean;
  error: string;
  startAfterSave: boolean;
  connectionModel: Record<string, unknown>;
  save: () => Promise<void>;
  setActiveStep: (index: number) => void;
  saveBlocked: boolean;
  baseVersion?: number;
  baseRevision?: number;
  reset: (bundle?: LocalDeviceBundle | null) => void;
  applyConfigJson: () => boolean;
}

let mountedApp: App | null = null;
let mountedHost: HTMLElement | null = null;
afterEach(() => {
  mountedApp?.unmount();
  mountedHost?.remove();
  mountedApp = null;
  mountedHost = null;
  // 前置校验可能阻止请求，不能把未消费的一次性回执留给下一用例。
  vi.resetAllMocks();
});

function mountEditor(protocols: ProtocolSchema[] = [{ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string", defaultValue: "127.0.0.1" }], pointFields: [] }]) {
  const visible = ref(true);
  const saved = vi.fn();
  mountedHost = document.createElement("div");
  document.body.append(mountedHost);
  mountedApp = createApp({ render: () => h(LocalDeviceEditor, { modelValue: visible.value, protocols, onSaved: saved, "onUpdate:modelValue": (value: boolean) => { visible.value = value; } }) });
  // 与无全局组件的单元测试宿主保持一致，不影响组件内部真实执行。
  mountedApp.config.warnHandler = () => {};
  mountedApp.mount(mountedHost);
  const instance = mountedApp._instance?.subTree.component as unknown as { setupState: EditorState };
  const state = instance.setupState;
  return { state, visible, saved };
}

const adaptive = {
  baseCollectionInterval: 1500,
  minCollectionInterval: 500,
  maxCollectionInterval: 5000,
  pointChangeThreshold: 0.02
};

describe("LocalDeviceEditor 保存会话", () => {
  for (const [code, reconciled] of [["RECONCILED", true], ["RECOVERY_REQUIRED", false], ["APPLY_FAILED", false]] as const) {
    it(`HTTP200 CONFIG_COMMITTED_${code} 保留编辑草稿与旧令牌，拒绝再次提交`, async () => {
      const { state, visible, saved } = mountEditor();
      state.reset({ configVersion: 3, persistedRevision: 0, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
      state.deviceName = "草稿";
      const draftPoints = JSON.stringify(state.points);
      const kind = code === "RECONCILED" ? "reconciled" : code === "RECOVERY_REQUIRED" ? "recoveryRequired" : "applyFailed";
      vi.mocked(updateLocalDevice).mockResolvedValueOnce(unwrapApiResponse(capturedPhase3Receipt(kind, "historic"), 200));
      await state.save();
      expect(state.error).toContain("刷新配置");
      if (!reconciled) expect(state.error).toContain("配置已提交，运行态待恢复");
      else expect(state.error).toContain("已完成权威对账");
      expect(visible.value).toBe(true);
      expect(state.deviceName).toBe("草稿");
      expect(JSON.stringify(state.points)).toBe(draftPoints);
      expect(saved).not.toHaveBeenCalled();
      state.setActiveStep(4);
      await nextTick();
      expect((document.querySelector("#saveLocalDeviceBtn") as HTMLButtonElement).disabled).toBe(true);
      expect((document.querySelector("#localEditorNextBtn") as HTMLButtonElement).disabled).toBe(true);
      expect(document.querySelector("#localSaveBlockedHint")?.textContent).toContain("不可重复保存");
      await state.save();
      expect(updateLocalDevice).toHaveBeenCalledTimes(1);
      expect(vi.mocked(updateLocalDevice).mock.calls[0][1]).toMatchObject({ baseVersion: 3, baseRevision: 0 });
    });
  }

  it("已提交回执 deviceIds 不匹配必须阻止成功和再次保存", async () => {
    const { state, saved } = mountEditor();
    state.reset({ configVersion: 3, persistedRevision: 0, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
    vi.mocked(updateLocalDevice).mockResolvedValue({ committed: true, reconciled: true, reloadRequired: true, deviceIds: ["other"] });
    await state.save(); await state.save();
    expect(state.error).toContain("身份");
    expect(saved).not.toHaveBeenCalled();
    expect(updateLocalDevice).toHaveBeenCalledTimes(1);
  });

  it("UNKNOWN 503 阻止继续提交并保留草稿", async () => {
    const { state, visible, saved } = mountEditor();
    state.reset({ configVersion: 3, persistedRevision: 0, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
    state.deviceName = "草稿";
    const body = capturedPhase3Receipt("unconfirmed", "historic");
    vi.mocked(updateLocalDevice).mockImplementationOnce(async () => unwrapApiResponse(body, 503));
    await state.save(); await state.save();
    expect(state.deviceName).toBe("草稿");
    expect(state.error).toContain("勿重复提交");
    expect(state.saveBlocked).toBe(true);
    expect(visible.value).toBe(true);
    expect(saved).not.toHaveBeenCalled();
    expect(updateLocalDevice).toHaveBeenCalledTimes(1);
    await nextTick();
    expect((document.querySelector("#saveLocalDeviceBtn") as HTMLButtonElement).disabled).toBe(true);
  });
  it("编辑本地配置使用读取的持久修订；409 保留草稿并要求显式重新加载", async () => {
    const { state, visible, saved } = mountEditor();
    state.reset({ configVersion: 7, persistedRevision: 0, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
    state.deviceName = "未保存的改名";
    const draftPoints = JSON.stringify(state.points);
    vi.mocked(updateLocalDevice).mockImplementationOnce(async () => unwrapApiResponse(capturedPhase3Receipt("conflict", "historic"), 409));
    await state.save();
    expect(vi.mocked(updateLocalDevice).mock.calls[0][1]).toMatchObject({ baseVersion: 7, baseRevision: 0 });
    expect(state.error).toContain("重新加载");
    expect(state.deviceName).toBe("未保存的改名");
    expect(JSON.stringify(state.points)).toBe(draftPoints);
    expect(visible.value).toBe(true);
    expect(saved).not.toHaveBeenCalled();
    await state.save();
    expect(updateLocalDevice).toHaveBeenCalledTimes(1);
    await nextTick();
    expect((document.querySelector("#saveLocalDeviceBtn") as HTMLButtonElement).disabled).toBe(true);
  });

  it("普通成功必须同时具备匹配 deviceId 和有效 configVersion，缺失版本不能成功或写入 undefined", async () => {
    const { state, visible, saved } = mountEditor();
    state.reset({ configVersion: 3, persistedRevision: 0, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
    state.deviceName = "草稿";
    const incomplete = savedConfig("historic", { persistedRevision: 7 });
    delete incomplete.configVersion;
    vi.mocked(updateLocalDevice).mockResolvedValueOnce(incomplete);
    await state.save();
    expect(state.error).toContain("版本未确认");
    expect(state.baseVersion).toBe(3);
    expect(state.baseRevision).toBe(0);
    expect(state.deviceName).toBe("草稿");
    expect(visible.value).toBe(true);
    expect(saved).not.toHaveBeenCalled();
    expect(state.saveBlocked).toBe(true);
    await state.save();
    expect(updateLocalDevice).toHaveBeenCalledTimes(1);
    state.reset({ configVersion: 4, persistedRevision: 1, device: { deviceId: "historic", deviceName: "权威", protocolType: "MODBUS_TCP" }, connection: { host: "authority" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
    const normal = savedConfig("historic");
    vi.mocked(updateLocalDevice).mockResolvedValueOnce(normal);
    await state.save();
    expect(saved).toHaveBeenCalledWith("historic", expect.objectContaining({
      kind: "saved", deviceId: "historic", configVersion: normal.configVersion, persistedRevision: 1, startStatus: "NOT_REQUESTED"
    }));
    expect(visible.value).toBe(true);
    expect(document.querySelector(".local-receipt")?.textContent).toContain("未请求启动");
    expect(vi.mocked(updateLocalDevice).mock.calls[1][1]).toMatchObject({ baseVersion: 4, baseRevision: 1 });
  });

  it("本地保存响应分别更新运行版本与持久修订，缺失修订不复用 JVM 版本", async () => {
    const { state, saved } = mountEditor();
    const bundle = { configVersion: 3, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] };
    state.reset(bundle);
    await state.save();
    expect(state.saveBlocked).toBe(true);
    expect(state.error).toContain("修订");
    expect(updateLocalDevice).not.toHaveBeenCalled();
    expect(createLocalDevice).not.toHaveBeenCalled();
    expect(saved).not.toHaveBeenCalled();

    state.reset({ ...bundle, persistedRevision: 2 });
    vi.mocked(updateLocalDevice)
      .mockResolvedValueOnce(savedConfig("historic", { configVersion: 8, persistedRevision: 9 }))
      .mockResolvedValueOnce(savedConfig("historic", { configVersion: 10, persistedRevision: 11 }));
    await state.save();
    expect(vi.mocked(updateLocalDevice).mock.calls[0][1]).toMatchObject({ baseVersion: 3, baseRevision: 2 });
    expect(saved).toHaveBeenCalledWith("historic", expect.objectContaining({ configVersion: 8, persistedRevision: 9 }));
    state.setActiveStep(0);
    state.deviceName = "再次改名";
    await state.save();
    expect(vi.mocked(updateLocalDevice).mock.calls[1][1]).toMatchObject({ baseVersion: 8, baseRevision: 9 });
    expect(saved).toHaveBeenCalledTimes(2);
  });

  it("持久化已提交但运行态需恢复时保持编辑器打开，不提示正常应用成功", async () => {
    const { state, visible, saved } = mountEditor();
    state.reset({ configVersion: 3, persistedRevision: 2, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP" }, connection: { host: "saved" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }] });
    vi.mocked(updateLocalDevice).mockResolvedValueOnce({ committed: true, reconciled: false, reloadRequired: true, deviceIds: ["historic"] });
    await state.save();
    expect(state.error).toContain("恢复");
    expect(visible.value).toBe(true);
    expect(saved).not.toHaveBeenCalled();
  });

  it("改名保存及高级 JSON 在完整设备和连接 base 上往返，并使用读取版本", async () => {
    const { state, saved } = mountEditor();
    const bundle = { configVersion: 7, persistedRevision: 2, device: { deviceId: "historic", deviceName: "旧名", protocolType: "MODBUS_TCP", remark: "保留", authConfig: { custom: [null, 1] } }, connection: { deviceId: "historic", connectionType: "MODBUS_TCP", host: "saved", authParams: { secret: "masked" }, extJson: { custom: { empty: "", nil: null } } }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002", pointChangeThreshold: 0 }] };
    state.reset(bundle);
    state.deviceName = "改名";
    const snapshot = state.buildConfigSnapshot();
    expect(snapshot.device).toMatchObject({ remark: "保留", authConfig: { custom: [null, 1] } });
    expect(snapshot.connection).toMatchObject(bundle.connection);
    state.configJson = JSON.stringify({ ...snapshot, device: { ...snapshot.device, remark: "JSON 修改" }, connection: { ...snapshot.connection, extJson: { custom: { changed: true } } } });
    expect(state.applyConfigJson()).toBe(true);
    vi.mocked(updateLocalDevice).mockResolvedValueOnce(savedConfig("historic", { configVersion: 8, persistedRevision: 3 }));
    await state.save();
    expect(vi.mocked(updateLocalDevice).mock.calls[0][1]).toMatchObject({ baseVersion: 7, baseRevision: 2, device: { deviceName: "改名", remark: "JSON 修改", authConfig: { custom: [null, 1] } }, connection: { host: "saved", authParams: { secret: "masked" }, extJson: { custom: { changed: true } } }, points: [{ pointId: "p1", pointChangeThreshold: 0 }] });
    expect(saved).toHaveBeenCalledWith("historic", expect.objectContaining({ kind: "saved", configVersion: 8, persistedRevision: 3 }));
  });

  it("Schema 加载中与失败均不可保存，迟到成功后才允许", async () => {
    const pending = deferred<ProtocolSchema>();
    vi.mocked(getProtocol).mockReturnValueOnce(pending.promise);
    const { state, saved } = mountEditor([{ protocol: "MODBUS_TCP" }]);
    state.deviceName = "Schema 尚未就绪";
    expect(getProtocol).toHaveBeenCalledWith("MODBUS_TCP");
    await state.save();
    expect(createLocalDevice).not.toHaveBeenCalled();
    expect(state.schemaReady).toBe(false);
    pending.reject(new Error("读取失败"));
    await pending.promise.catch(() => undefined);
    await nextTick();
    await state.save();
    expect(createLocalDevice).not.toHaveBeenCalled();
    expect(state.schemaReady).toBe(false);
    expect(state.error).toContain("协议字段加载失败");

    vi.mocked(getProtocol).mockResolvedValueOnce({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string", defaultValue: "127.0.0.1" }] });
    await state.ensureProtocolSchema(state.protocol);
    expect(state.schemaReady).toBe(true);
    vi.mocked(createLocalDevice).mockResolvedValueOnce(savedConfig(state.deviceId));
    await state.save();
    expect(createLocalDevice).toHaveBeenCalledTimes(1);
    expect(saved).toHaveBeenCalledWith(state.deviceId, expect.objectContaining({ kind: "saved" }));
  });

  it("复制进入草稿即分配 UUID，保存失败重试不改变身份", async () => {
    const { state, visible, saved } = mountEditor();
    const identity = state.deviceId;
    state.deviceName = "设备";
    const originalId = state.points[0].pointId;
    state.duplicatePoint();
    const copyId = state.points[1].pointId;
    const draft = JSON.stringify(state.points);
    expect(copyId).toMatch(/^[0-9a-f-]{36}$/i);
    expect(copyId).not.toBe(originalId);
    vi.mocked(createLocalDevice)
      .mockRejectedValueOnce(new ApiRequestError("无操作权限", { httpStatus: 403 }))
      .mockRejectedValueOnce(new Error("连接中断"));
    await state.save();
    expect(state.error).toContain("保存请求被拒绝");
    expect(state.saveBlocked).toBe(false);
    expect(JSON.stringify(state.points)).toBe(draft);
    await state.save();
    expect(state.error).toContain("勿重复提交");
    expect(state.saveBlocked).toBe(true);
    await state.save();
    expect(vi.mocked(createLocalDevice).mock.calls.map(([payload]) => payload.points[1].pointId)).toEqual([copyId, copyId]);
    expect(vi.mocked(createLocalDevice).mock.calls.map(([payload]) => payload.device.deviceId)).toEqual([identity, identity]);
    expect(state.deviceId).toBe(identity);
    expect(JSON.stringify(state.points)).toBe(draft);
    expect(state.saving).toBe(false);
    expect(visible.value).toBe(true);
    expect(saved).not.toHaveBeenCalled();
  });

  it("对象告警明确保留，新增规则不能覆盖原规则", () => {
    const { state } = mountEditor();
    state.points[0].alarmRule = '{"custom":{"threshold":0,"unknown":null}}';
    state.addAlarmRuleForCurrent();
    expect(state.points[0].alarmRule).toBe('{"custom":{"threshold":0,"unknown":null}}');
    expect(state.error).toContain("原规则保留");
  });

  it("配置重启待完成不是启动失败，保持同一设备身份并展示保存结果", async () => {
    const { state, visible, saved } = mountEditor();
    const identity = state.deviceId;
    state.deviceName = "配置重启中的设备";
    state.startAfterSave = true;
    vi.mocked(createLocalDevice).mockResolvedValueOnce(savedConfig(identity, {
      configVersion: 1, startRequested: true, startStatus: "RESTART_PENDING"
    }));
    await state.save();
    expect(state.error).toBe("");
    expect(visible.value).toBe(true);
    expect(state.deviceId).toBe(identity);
    expect(saved).toHaveBeenCalledWith(identity, expect.objectContaining({
      kind: "saved", deviceId: identity, startStatus: "RESTART_PENDING", firstSampleAt: undefined
    }));
    const receipt = document.querySelector(".local-receipt")?.textContent;
    expect(receipt).toContain("配置重启待完成");
    expect(receipt).toContain("等待新代次的有效样本");
    expect(receipt).not.toContain("启动失败");
    expect(createLocalDevice).toHaveBeenCalledTimes(1);
  });

  it("保存期间用户停止设备不显示启动失败或重新启动", async () => {
    const { state, visible, saved } = mountEditor();
    const identity = state.deviceId;
    state.deviceName = "保持停止的设备";
    state.startAfterSave = true;
    vi.mocked(createLocalDevice).mockResolvedValueOnce(savedConfig(identity, {
      configVersion: 1, startRequested: true, startStatus: "STOP_SUPERSEDED", startError: "保存期间已收到停止请求，设备保持停止"
    }));
    await state.save();
    expect(state.error).not.toContain("启动失败");
    expect(visible.value).toBe(true);
    expect(state.startAfterSave).toBe(false);
    expect(saved).toHaveBeenCalledWith(identity, expect.objectContaining({
      kind: "saved", deviceId: identity, startStatus: "STOP_SUPERSEDED", firstSampleAt: undefined
    }));
    const receipt = document.querySelector(".local-receipt")?.textContent;
    expect(receipt).toContain("停止请求优先");
    expect(receipt).not.toContain("启动失败");
    await state.save();
    expect(createLocalDevice).toHaveBeenCalledTimes(1);
    expect(updateLocalDevice).not.toHaveBeenCalled();
  });

  it("启动失败保持 UUID 和草稿，重试保存不再发第二次启动请求", async () => {
    const { state, visible, saved } = mountEditor();
    const identity = state.deviceId;
    state.deviceName = "新设备";
    state.startAfterSave = true;
    const draft = JSON.stringify(state.points);
    vi.mocked(createLocalDevice).mockResolvedValueOnce(savedConfig(identity, {
      configVersion: 8, persistedRevision: 1, startRequested: true, startStatus: "FAILED", startError: "底层连接异常"
    }));
    await state.save();
    expect(vi.mocked(createLocalDevice).mock.calls[0][0]).toMatchObject({ overwrite: false, startAfterSave: true, device: { deviceId: identity, deviceName: "新设备" } });
    expect(visible.value).toBe(true);
    expect(state.deviceId).toBe(identity);
    expect(state.deviceName).toBe("新设备");
    expect(JSON.stringify(state.points)).toBe(draft);
    expect(state.startAfterSave).toBe(false);
    expect(state.saving).toBe(false);
    expect(state.error).toBe("");
    expect(saved).toHaveBeenCalledWith(identity, expect.objectContaining({
      kind: "saved", deviceId: identity, configVersion: 8, persistedRevision: 1,
      startStatus: "FAILED", startError: expect.stringContaining("启动失败"), firstSampleAt: undefined
    }));
    const receipt = document.querySelector(".local-receipt")?.textContent;
    expect(receipt).toContain("配置已保存");
    expect(receipt).toContain("启动失败");
    expect(receipt).not.toContain("底层连接异常");
    await state.save();
    expect(createLocalDevice).toHaveBeenCalledTimes(1);
    expect(updateLocalDevice).not.toHaveBeenCalled();

    const edit = Array.from(document.querySelectorAll<HTMLButtonElement>(".local-receipt button"))
      .find(button => button.textContent === "返回基础连接");
    expect(edit).toBeDefined();
    edit!.click();
    await nextTick();
    vi.mocked(updateLocalDevice).mockResolvedValueOnce(savedConfig(identity, { configVersion: 9, persistedRevision: 2 }));
    await state.save();
    expect(createLocalDevice).toHaveBeenCalledTimes(1);
    expect(updateLocalDevice).toHaveBeenCalledTimes(1);
    expect(updateLocalDevice).toHaveBeenCalledWith(identity, expect.objectContaining({
      overwrite: true, startAfterSave: false, baseVersion: 8, baseRevision: 1,
      device: expect.objectContaining({ deviceId: identity, deviceName: "新设备" })
    }));
    expect(vi.mocked(updateLocalDevice).mock.calls[0][1].points).toEqual(vi.mocked(createLocalDevice).mock.calls[0][0].points);
    expect(visible.value).toBe(true);
    expect(state.error).toBe("");
    expect(saved).toHaveBeenCalledTimes(2);
    expect(saved).toHaveBeenLastCalledWith(identity, expect.objectContaining({
      kind: "saved", deviceId: identity, startStatus: "NOT_REQUESTED", configVersion: 9, persistedRevision: 2
    }));
    expect(localDeviceEditorSource).not.toContain("await startLocalDevice");
  });

  it.each(["成功", "失败"])("保存旧会话后切到新设备，旧 success/error/finally 都不能污染新会话（旧请求%s）", async (result) => {
    const pending = deferred<LocalDeviceConfigResponse>();
    const { state, saved } = mountEditor();
    const oldId = state.deviceId;
    state.deviceName = "A";
    vi.mocked(createLocalDevice).mockReturnValueOnce(pending.promise);
    const oldSave = state.save();
    expect(createLocalDevice).toHaveBeenCalledTimes(1);
    state.reset({
      configVersion: 4, persistedRevision: 0, device: { deviceId: "B", deviceName: "B", protocolType: "MODBUS_TCP" },
      connection: { host: "saved-B" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }]
    });
    const current = deferred<LocalDeviceConfigResponse>();
    vi.mocked(updateLocalDevice).mockReturnValueOnce(current.promise);
    const currentSave = state.save();
    expect(updateLocalDevice).toHaveBeenCalledWith("B", expect.objectContaining({ baseVersion: 4, baseRevision: 0 }));
    if (result === "成功") pending.resolve(savedConfig(oldId));
    else pending.reject(new Error("旧请求失败"));
    await oldSave;
    expect(state.deviceId).toBe("B");
    expect(state.baseVersion).toBe(4);
    expect(state.baseRevision).toBe(0);
    expect(state.saving).toBe(true);
    expect(state.error).toBe("");
    expect(saved).not.toHaveBeenCalled();
    current.resolve(savedConfig("B", { configVersion: 5, persistedRevision: 1 }));
    await currentSave;
    expect(state.saving).toBe(false);
    expect(saved).toHaveBeenCalledTimes(1);
    expect(saved).toHaveBeenCalledWith("B", expect.objectContaining({
      kind: "saved", deviceId: "B", configVersion: 5, persistedRevision: 1, startStatus: "NOT_REQUESTED"
    }));
  });

  it("同协议的旧 schema 返回不得覆盖新会话连接，迟到 schema 不清用户草稿", async () => {
    const first = deferred<ProtocolSchema>();
    const second = deferred<ProtocolSchema>();
    vi.mocked(getProtocol).mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    const { state } = mountEditor([{ protocol: "MODBUS_TCP" }]);
    state.reset({
      configVersion: 3, persistedRevision: 0, device: { id: "historic-B", deviceName: "设备 B", protocolType: "MODBUS_TCP" },
      connection: { host: "saved-host" }, points: [{ pointId: "p1", pointCode: "p1", pointName: "点位", address: "40002" }]
    });
    expect(vi.mocked(getProtocol).mock.calls).toEqual([["MODBUS_TCP"], ["MODBUS_TCP"]]);
    expect(state.schemaReady).toBe(false);
    state.connectionModel = { host: "user-draft" };
    second.resolve({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string", defaultValue: "new-default" }] });
    await second.promise;
    await nextTick();
    first.resolve({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string", defaultValue: "old-default" }] });
    await first.promise;
    await nextTick();
    expect(state.deviceId).toBe("historic-B");
    expect(state.schemaReady).toBe(true);
    expect(state.connectionFields?.[0].defaultValue).toBe("new-default");
    expect(state.connectionModel.host).toBe("user-draft");
    const snapshot = state.buildConfigSnapshot();
    state.configJson = JSON.stringify({ ...snapshot, device: { ...snapshot.device, deviceId: "renamed" } });
    expect(state.applyConfigJson()).toBe(false);
    expect(state.error).toContain("身份");
    expect(state.deviceId).toBe("historic-B");
    expect(state.buildConfigSnapshot()).toEqual(snapshot);
  });
});

describe("local-device-editor-utils", () => {
  it("为新设备生成 UUID 而不影响历史 ID", () => {
    const generated = createLocalDeviceId();
    expect(generated).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i);
    expect(resolveEditorDeviceId({ device: { id: "legacy-device" } }, "")).toBe("legacy-device");
    expect(resolveEditorDeviceId({}, generated)).toBe(generated);
  });

  it("双字段与高级 JSON 不得修改会话身份", () => {
    expect(resolveEditorDeviceId({ device: { id: "legacy", deviceId: "legacy" } }, "legacy")).toBe("legacy");
    expect(() => resolveEditorDeviceId({ device: { id: "A", deviceId: "B" } }, "A")).toThrow("身份");
    expect(() => resolveEditorDeviceId({ device: { deviceId: "new" } }, "legacy")).toThrow("身份");
    expect(() => resolveEditorDeviceId({ deviceId: "A", device: { id: "B" } }, "A")).toThrow("身份");
  });
  it("保留默认协议地址", () => {
    expect(defaultAddress("MQTT")).toBe("sensor/temperature");
    expect(defaultAddress("OPC_UA")).toBe("ns=2;s=Channel1.Device1.Tag1");
    expect(defaultAddress("OPC_UA_MILO")).toBe("ns=2;s=Channel1.Device1.Tag1");
    expect(defaultAddress("SIEMENS_S7")).toBe("DB1.DBW0");
    expect(defaultAddress("MODBUS_TCP")).toBe("40001");
    expect(defaultAddress("MODBUS_RTU")).toBe("40001");
  });

  it("按编辑器规则规范化默认点位并清理旧云身份字段", () => {
    const points = normalizeInitialPoints([
      {
        pointCode: "temp",
        pointName: "温度",
        address: "",
        additionalConfig: {
          reportProductKey: "oldPk",
          reportDeviceName: "oldDevice",
          productKey: "oldProduct",
          cloudBindings: [{ field: "temp" }],
          reportBindings: [{ field: "temp" }]
        }
      } as DataPoint
    ], "local-1", "MODBUS_TCP", { adaptive, pointDataTypes: ["DOUBLE", "FLOAT"] });

    expect(points[0]).toMatchObject({
      pointId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
      pointCode: "temp",
      pointName: "温度",
      deviceId: "local-1",
      address: "40001",
      dataType: "FLOAT",
      baseCollectionInterval: 1500,
      minCollectionInterval: 500,
      maxCollectionInterval: 5000,
      pointChangeThreshold: 0.02,
      additionalConfig: { reportEnabled: true, reportField: "temp", configSource: "local", temporaryConfig: true }
    });
    expect(points[0].additionalConfig).not.toHaveProperty("reportProductKey");
    expect(points[0].additionalConfig).not.toHaveProperty("reportDeviceName");
    expect(points[0].additionalConfig).not.toHaveProperty("productKey");
    expect(points[0].additionalConfig).not.toHaveProperty("cloudBindings");
    expect(points[0].additionalConfig).not.toHaveProperty("reportBindings");
  });

  it("保存前清理旧 cloud identity 字段", () => {
    const additionalConfig = {
      reportProductKey: "pk",
      reportDeviceName: "dn",
      productKey: "pk2",
      cloudBindings: ["old"],
      reportBindings: ["old"],
      reportField: "temperature"
    } as Record<string, unknown>;

    removeDeprecatedCloudIdentityConfig(additionalConfig);
    expect(additionalConfig).toEqual({ reportField: "temperature" });

    const sanitized = sanitizePointForSave({ pointCode: "p1", additionalConfig } as DataPoint);
    expect(sanitized.additionalConfig).toEqual({ reportField: "temperature" });
  });

  it("保持云目标与点位上报状态摘要", () => {
    const cloudTarget = { enabled: true, deviceType: "SUB_DEVICE", productKey: "pk", deviceName: "dn", topologyEnabled: true };

    expect(cloudTargetSummary({ pointCode: "p1" }, cloudTarget)).toBe("pk / dn");
    expect(cloudPointStatus({ pointCode: "p1", additionalConfig: { reportField: "temperature", reportEnabled: true } }, cloudTarget)).toBe("可上报");
    expect(cloudPointStatus({ pointCode: "p1", additionalConfig: { reportField: "temperature", reportEnabled: false } }, cloudTarget)).toBe("未开启上报");
    expect(cloudPointStatus({ pointCode: "p1", additionalConfig: {} }, cloudTarget)).toBe("缺少上报属性");
    expect(cloudPointStatus({ pointCode: "p1", additionalConfig: {} }, { ...cloudTarget, enabled: false })).toBe("设备未上云");
  });

  it("Step02 建模概览随点位增删、地址和编码变化实时更新", () => {
    const points = ref<DataPoint[]>([
      { pointCode: "point_1", pointName: "点位 1", address: "40001", dataType: "INT", additionalConfig: { reportField: "point_1" } }
    ]);
    const overview = computed(() => buildPointModelingOverview(points.value));

    expect(overview.value.pointCount).toBe(1);
    expect(overview.value.completenessText).toBe("100%");
    expect(overview.value.duplicatePointCode).toBe("");
    expect(overview.value.missingPointAddressCount).toBe(0);

    points.value = [...points.value, { pointCode: "point_2", pointName: "点位 2", address: "40002", dataType: "FLOAT" }];
    expect(overview.value.pointCount).toBe(2);
    expect(overview.value.completenessText).toBe("100%");

    points.value[1].address = "";
    expect(overview.value.missingPointAddressCount).toBe(1);
    expect(overview.value.completenessText).toBe("50%");

    points.value[1].pointCode = "point_1";
    expect(overview.value.duplicatePointCode).toBe("point_1");

    points.value[1].pointCode = "point_2";
    points.value[1].address = "40002";
    expect(overview.value.duplicatePointCode).toBe("");
    expect(overview.value.missingPointAddressCount).toBe(0);
    expect(overview.value.completenessText).toBe("100%");

    points.value = points.value.slice(0, 1);
    expect(overview.value.pointCount).toBe(1);
  });

  it("Step01 配置状态随设备基础信息、连接错误、点位和上报字段变化实时更新", () => {
    const deviceId = ref("");
    const deviceName = ref("");
    const connectionErrors = ref<string[]>([]);
    const points = ref<DataPoint[]>([
      { pointCode: "point_1", pointName: "点位 1", address: "40001", additionalConfig: {} }
    ]);
    const checklist = computed(() => buildLocalEditorChecklist({
      deviceId: deviceId.value,
      deviceName: deviceName.value,
      connectionErrors: connectionErrors.value,
      points: points.value,
      totalReportFieldCount: countReportFields(points.value),
      cloudTarget: { enabled: false, deviceType: "SUB_DEVICE", topologyEnabled: true }
    }));
    const stateOf = (label: string) => checklist.value.find((item) => item.label.includes(label))?.state;

    expect(stateOf("设备 ID 待填写")).toBe("error");
    expect(stateOf("设备名称待填写")).toBe("error");

    deviceId.value = "local-1";
    deviceName.value = "本地设备";
    expect(stateOf("设备 ID 已填写")).toBe("ok");
    expect(stateOf("设备名称已填写")).toBe("ok");

    connectionErrors.value = ["host 必填"];
    expect(stateOf("连接参数需要修正")).toBe("error");
    connectionErrors.value = [];
    expect(stateOf("连接参数格式正常")).toBe("ok");

    points.value = [];
    expect(stateOf("至少需要 1 个点位")).toBe("error");

    points.value = [{ pointCode: "point_1", pointName: "点位 1", address: "40001", additionalConfig: { reportField: "temperature" } }];
    expect(stateOf("已配置 1 个点位")).toBe("ok");
    expect(stateOf("已配置 1 个上报属性")).toBe("ok");
  });

  it("Step03 告警规则表格、左侧统计和触发预览共用同一份响应式点位状态", () => {
    const points = ref<DataPoint[]>([
      {
        pointCode: "temp",
        pointName: "温度",
        unit: "℃",
        alarmEnabled: 1,
        alarmRule: serializeAlarmRules([
          { ruleId: "rule_1", ruleName: "高温", operator: ">=", threshold: 80, duration: 30, level: "WARNING", enabled: true }
        ])
      }
    ]);
    const selectedPointIndex = ref(0);
    const selectedAlarmRuleIndex = ref(0);
    const selectedPoint = computed<DataPoint | null>(() => points.value[selectedPointIndex.value] || null);
    const alarmRuleRows = computed<AlarmRuleRow[]>(() => points.value.flatMap((point, pointIndex) => alarmRules(point).map((rule, ruleIndex) => ({ point, pointIndex, rule, ruleIndex }))));
    const filteredAlarmRows = computed(() => alarmRuleRows.value);
    const enabledAlarmRuleCount = computed(() => alarmRuleRows.value.filter((row) => row.rule.enabled !== false).length);
    const alarmLevelCounts = computed<Record<string, number>>(() => alarmRuleRows.value.reduce<Record<string, number>>((acc, row) => {
      const level = String(row.rule.level || "UNSET");
      acc[level] = (acc[level] || 0) + 1;
      return acc;
    }, {}));
    const currentAlarmRule = computed(() => selectedPoint.value ? alarmRules(selectedPoint.value)[selectedAlarmRuleIndex.value] || null : null);
    const alarmLevels = [{ label: "信息", value: "INFO" }, { label: "警告", value: "WARNING" }, { label: "错误", value: "ERROR" }, { label: "严重", value: "CRITICAL" }];
    const alarmLevelLabel = (level: unknown) => alarmLevels.find((item) => item.value === String(level || ""))?.label || String(level || "未设置");
    const alarmThresholdText = (row: AlarmRuleRow) => {
      const unit = row.point.unit ? ` ${String(row.point.unit)}` : "";
      const threshold = row.rule.threshold;
      return threshold === undefined || threshold === null || String(threshold).trim() === "" ? "-" : `${threshold}${unit}`;
    };
    const alarmTriggerHint = computed(() => {
      if (!currentAlarmRule.value || !selectedPoint.value) {
        return "未选择规则";
      }
      const unit = selectedPoint.value.unit ? String(selectedPoint.value.unit) : "";
      return [
        `${selectedPoint.value.pointName || selectedPoint.value.pointCode || "点位"} ${selectedPoint.value.pointCode || "-"}`,
        `${currentAlarmRule.value.operator || "?"} ${currentAlarmRule.value.threshold ?? "?"}${unit}`,
        `持续 ${currentAlarmRule.value.duration ?? 0} 秒`,
        `${alarmLevelLabel(currentAlarmRule.value.level)}告警`
      ].join(" · ");
    });
    const tableRows = computed(() => filteredAlarmRows.value.map((row) => ({
      operator: row.rule.operator || "-",
      threshold: alarmThresholdText(row),
      duration: `${row.rule.duration ?? "-"} s`,
      level: alarmLevelLabel(row.rule.level),
      enabled: row.rule.enabled === false ? "禁用" : "启用"
    })));
    const updateAlarmRule = (index: number, field: string, value: unknown) => {
      const point = selectedPoint.value;
      if (!point || index < 0) {
        return;
      }
      const rules = alarmRules(point);
      while (rules.length <= index) {
        rules.push({});
      }
      if (value === undefined || value === null || value === "") {
        delete rules[index][field];
      } else {
        rules[index][field] = value;
      }
      point.alarmEnabled = rules.length ? 1 : 0;
      point.alarmRule = serializeAlarmRules(rules);
    };
    const updateSelectedAlarmEnabled = (value: boolean) => {
      if (selectedPoint.value) {
        selectedPoint.value.alarmEnabled = value ? 1 : 0;
      }
    };

    expect(tableRows.value[0]).toMatchObject({ operator: ">=", threshold: "80 ℃", duration: "30 s", level: "警告", enabled: "启用" });
    expect(enabledAlarmRuleCount.value).toBe(1);
    expect(alarmLevelCounts.value.WARNING).toBe(1);
    expect(alarmTriggerHint.value).toContain(">= 80℃");

    updateAlarmRule(0, "threshold", 92.5);
    expect(tableRows.value[0].threshold).toBe("92.5 ℃");
    expect(alarmTriggerHint.value).toContain(">= 92.5℃");

    updateAlarmRule(0, "operator", "<");
    expect(tableRows.value[0].operator).toBe("<");
    expect(alarmTriggerHint.value).toContain("< 92.5℃");

    updateAlarmRule(0, "duration", 45);
    expect(tableRows.value[0].duration).toBe("45 s");
    expect(alarmTriggerHint.value).toContain("持续 45 秒");

    updateAlarmRule(0, "enabled", parseBooleanOption("false"));
    expect(tableRows.value[0].enabled).toBe("禁用");
    expect(enabledAlarmRuleCount.value).toBe(0);

    updateAlarmRule(0, "level", "CRITICAL");
    expect(tableRows.value[0].level).toBe("严重");
    expect(alarmLevelCounts.value.WARNING || 0).toBe(0);
    expect(alarmLevelCounts.value.CRITICAL).toBe(1);
    expect(alarmTriggerHint.value).toContain("严重告警");

    updateSelectedAlarmEnabled(false);
    expect(selectedPoint.value?.alarmEnabled).toBe(0);
    updateSelectedAlarmEnabled(true);
    expect(selectedPoint.value?.alarmEnabled).toBe(1);
  });

  it("LocalDeviceEditor 告警联动没有 alarmForm 副本或告警 watch 手工同步", () => {
    const source = localDeviceEditorSource;

    expect(source).not.toMatch(/\balarmForm\b/);
    expect(source).toContain("const alarmRuleRows = computed");
    expect(source).toContain("const currentAlarmRule = computed");
    expect(source).toContain("const alarmTriggerHint = computed");
    expect(source).not.toMatch(/watch\([\s\S]{0,160}(alarmRuleRows|currentAlarmRule|alarmTriggerHint)/);
  });
});
