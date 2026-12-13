// @vitest-environment happy-dom
import { afterEach, describe, expect, it, vi } from "vitest";
import { createApp, defineComponent, h, nextTick, type App } from "vue";
import DeviceConfigPanel from "./DeviceConfigPanel.vue";
import { unwrapApiResponse } from "@/api/http";
import { capturedPhase3Receipt } from "@/features/device/utils/phase3-http-receipts.test-fixtures";

const mocks = vi.hoisted(() => ({
  bundle: vi.fn(), validate: vi.fn(), commit: vi.fn(), protocol: vi.fn(), realtime: vi.fn(),
  success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn()
}));
vi.mock("@/api/config.api", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/api/config.api")>()),
  getDeviceConfigBundle: mocks.bundle,
  validateDeviceConfigBundle: mocks.validate,
  commitDeviceConfigBundle: mocks.commit,
  getDeviceDiff: vi.fn().mockResolvedValue({})
}));
vi.mock("@/api/protocol.api", () => ({ getProtocol: mocks.protocol }));
vi.mock("@/api/data.api", () => ({ getDeviceRealtimeData: mocks.realtime }));
vi.mock("element-plus", () => ({ ElMessage: { success: mocks.success, error: mocks.error, warning: mocks.warning, info: mocks.info } }));
vi.mock("@/stores/device.store", () => ({
  useDeviceStore: () => ({
    deviceEpochs: {}, runtimeMap: {}, runtimeErrors: {}, deviceErrors: {},
    isDeviceOperating: () => false,
    refreshRuntime: async () => undefined,
    operate: async (action: () => Promise<unknown>) => {
      try { return { ok: true, result: await action() }; }
      catch (error) { return { ok: false, error: error instanceof Error ? error.message : "保存失败" }; }
    }
  })
}));
vi.mock("@/features/point/components/PointEditor.vue", () => ({ default: defineComponent({ render: () => null }) }));
vi.mock("@/features/protocol/components/WorkbenchProtocolForm.vue", () => ({ default: defineComponent({ render: () => null }) }));
vi.mock("@/components/realtime/RealtimeDataPanel.vue", () => ({ default: defineComponent({ render: () => null }) }));
vi.mock("@/components/alarm/AlarmTablePanel.vue", () => ({ default: defineComponent({ render: () => null }) }));
vi.mock("@/components/log/LogPanel.vue", () => ({ default: defineComponent({ render: () => null }) }));

interface PanelState {
  protocolModel: Record<string, unknown>;
  protocolError: string;
  configBundle: { configVersion: number; persistedRevision?: number } | null;
  setActiveTab: (tab: "points" | "alarm") => void;
  saveProtocolConfig: () => Promise<void>;
  loadProtocolConfig: (explicit?: boolean) => Promise<void>;
}
let app: App | null = null;
let host: HTMLElement | null = null;
afterEach(() => {
  app?.unmount();
  host?.remove();
  app = null;
  host = null;
  vi.resetAllMocks();
});
async function settle() { await nextTick(); await new Promise(resolve => setTimeout(resolve, 0)); await nextTick(); }

async function mountPanel(ownership: { isCurrent?: (id: string) => boolean } = { isCurrent: id => id === "dev" }) {
  host = document.createElement("div");
  document.body.append(host);
  app = createApp(DeviceConfigPanel, {
    device: { normalizedId: "dev", deviceId: "dev", displayName: "设备", protocolType: "MODBUS_TCP" },
    ...ownership
  });
  app.config.warnHandler = () => {};
  const stub = defineComponent({ setup: (_, { slots }) => () => h("div", slots.default?.()) });
  for (const name of ["el-button", "el-alert", "el-tag", "el-table", "el-pagination", "el-dialog", "el-empty"]) app.component(name, stub);
  app.component("el-table-column", defineComponent({ render: () => null }));
  app.directive("loading", {});
  app.mount(host);
  await settle();
  return (app._instance as unknown as { setupState: PanelState }).setupState;
}

describe("DeviceConfigPanel 持久修订", () => {
  it.each([
    { reason: "未提供目标核验", ownership: {} },
    { reason: "当前目标是其他设备", ownership: { isCurrent: (id: string) => id === "other" } }
  ])("$reason 时，已加载的配置包也不能授权保存", async ({ ownership }) => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValue({ configVersion: 4, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
    mocks.realtime.mockResolvedValue([]);
    mocks.validate.mockResolvedValue({ valid: true });
    const state = await mountPanel(ownership);
    expect(state.protocolModel.host).toBe("old");
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(mocks.validate).not.toHaveBeenCalled();
    expect(mocks.commit).not.toHaveBeenCalled();
    expect(state.protocolModel.host).toBe("draft");
  });

  it("设备 ID 未变但校验期间失去目标授权，不发出提交", async () => {
    let currentId = "dev";
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [] });
    mocks.bundle.mockResolvedValue({ configVersion: 4, device: { deviceId: "dev" }, connection: {}, points: [] });
    mocks.realtime.mockResolvedValue([]);
    mocks.validate.mockResolvedValue({ valid: true });
    const state = await mountPanel({ isCurrent: id => id === currentId });
    const saving = state.saveProtocolConfig();
    expect(mocks.validate).toHaveBeenCalledWith("dev", expect.objectContaining({ baseVersion: 4 }));
    currentId = "other";
    await saving;
    expect(mocks.commit).not.toHaveBeenCalled();
    expect(state.protocolError).toContain("操作目标已变化");
  });

  it("新会话已读取 v9 后，迟到的 v2 回执不能覆盖新配置和草稿", async () => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValueOnce({ configVersion: 1, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] })
      .mockResolvedValueOnce({ configVersion: 9, persistedRevision: 8, device: { deviceId: "dev" }, connection: { host: "new" }, points: [] });
    mocks.realtime.mockResolvedValue([]);
    mocks.validate.mockResolvedValue({ valid: true });
    let complete!: () => void;
    mocks.commit.mockImplementationOnce(() => new Promise(resolve => {
      complete = () => resolve({ deviceId: "dev", configVersion: 2, persistedRevision: 1 });
    }));
    const state = await mountPanel();
    state.protocolModel.host = "submitted";
    const saving = state.saveProtocolConfig();
    await settle();
    expect(mocks.commit).toHaveBeenCalledWith("dev", expect.objectContaining({ baseVersion: 1, baseRevision: 0 }));

    // 此处隔离存储层写锁，直接验证面板对已生效重读的保护。
    await state.loadProtocolConfig(true);
    expect(state.protocolModel.host).toBe("new");
    expect(state.configBundle).toMatchObject({ configVersion: 9, persistedRevision: 8 });
    state.protocolModel.host = "new-draft";
    complete();
    await saving;
    expect(state.configBundle).toMatchObject({ configVersion: 9, persistedRevision: 8 });
    expect(state.protocolModel.host).toBe("new-draft");
    expect(state.protocolError).toBe("");
    expect(mocks.commit).toHaveBeenCalledTimes(1);
  });

  it("503 UNKNOWN 保留草稿并禁止再次提交，显式重新加载后恢复权威版本", async () => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValueOnce({ configVersion: 4, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
    mocks.validate.mockResolvedValue({ valid: true }); mocks.realtime.mockResolvedValue([]);
    mocks.commit.mockImplementationOnce(async () => unwrapApiResponse(capturedPhase3Receipt("unconfirmed", "dev"), 503));
    const state = await mountPanel();
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(state.protocolError).toContain("勿重复提交");
    expect(state.configBundle).toMatchObject({ configVersion: 4, persistedRevision: 0 });
    await state.saveProtocolConfig();
    expect(mocks.commit).toHaveBeenCalledTimes(1);
    expect(state.protocolModel.host).toBe("draft");
    mocks.bundle.mockResolvedValueOnce({ configVersion: 5, persistedRevision: 1, device: { deviceId: "dev" }, connection: { host: "authority" }, points: [] });
    await state.loadProtocolConfig(true);
    expect(state.configBundle).toMatchObject({ configVersion: 5, persistedRevision: 1 });
    expect(state.protocolModel.host).toBe("authority");
  });
  for (const [code, reconciled] of [["RECONCILED", true], ["RECOVERY_REQUIRED", false], ["APPLY_FAILED", false]] as const) {
    it(`HTTP200 CONFIG_COMMITTED_${code} 保留草稿/旧版本，只允许显式重读`, async () => {
      mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
      mocks.bundle.mockResolvedValueOnce({ configVersion: 4, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
      mocks.validate.mockResolvedValue({ valid: true });
      mocks.realtime.mockResolvedValue([]);
      const kind = code === "RECONCILED" ? "reconciled" : code === "RECOVERY_REQUIRED" ? "recoveryRequired" : "applyFailed";
      mocks.commit.mockResolvedValueOnce(unwrapApiResponse(capturedPhase3Receipt(kind, "dev"), 200));
      const state = await mountPanel();
      state.protocolModel.host = "draft";
      await state.saveProtocolConfig();
      expect(state.protocolError).toContain("显式重新加载");
      if (!reconciled) expect(state.protocolError).toContain("配置已提交，运行态待恢复");
      else expect(state.protocolError).toContain("已完成权威对账");
      expect(state.protocolModel.host).toBe("draft");
      expect(state.configBundle).toMatchObject({ configVersion: 4, persistedRevision: 0 });
      expect(mocks.success).not.toHaveBeenCalled();
      await state.saveProtocolConfig();
      expect(mocks.commit).toHaveBeenCalledTimes(1);
      state.setActiveTab("alarm"); await settle(); state.setActiveTab("points"); await settle();
      expect(mocks.bundle).toHaveBeenCalledTimes(1);
      mocks.bundle.mockResolvedValueOnce({ configVersion: 5, persistedRevision: 1, device: { deviceId: "dev" }, connection: { host: "authoritative" }, points: [] });
      await state.loadProtocolConfig(true);
      expect(state.protocolModel.host).toBe("authoritative");
      expect(state.configBundle).toMatchObject({ configVersion: 5, persistedRevision: 1 });
    });
  }

  it("HTTP200 已提交回执的 deviceIds 不匹配时不得冒充本设备提交", async () => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValue({ configVersion: 4, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
    mocks.validate.mockResolvedValue({ valid: true }); mocks.realtime.mockResolvedValue([]);
    mocks.commit.mockResolvedValue({ committed: true, reconciled: true, reloadRequired: true, deviceIds: ["other"] });
    const state = await mountPanel();
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(state.protocolError).toContain("身份");
    expect(state.configBundle).toMatchObject({ configVersion: 4, persistedRevision: 0 });
    expect(state.protocolModel.host).toBe("draft");
    expect(mocks.success).not.toHaveBeenCalled();
  });

  it("普通成功必须校验 deviceId，合法响应保留真实版本", async () => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValue({ configVersion: 4, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
    mocks.validate.mockResolvedValue({ valid: true }); mocks.realtime.mockResolvedValue([]);
    mocks.commit.mockResolvedValueOnce({ deviceId: "other", configVersion: 5, persistedRevision: 1 })
      .mockResolvedValueOnce(unwrapApiResponse(capturedPhase3Receipt("normal", "dev"), 200));
    const state = await mountPanel();
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(state.protocolError).toContain("身份");
    expect(state.configBundle).toMatchObject({ configVersion: 4, persistedRevision: 0 });
    await state.loadProtocolConfig(true);
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(state.configBundle).toMatchObject({ configVersion: 1793253989808, persistedRevision: 1 });
  });
  it("提交读取到的 revision，409 保留草稿，只有显式重新加载才覆盖", async () => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValue({ configVersion: 4, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
    mocks.validate.mockResolvedValue({ valid: true });
    mocks.commit.mockImplementationOnce(async () => unwrapApiResponse(capturedPhase3Receipt("conflict", "dev"), 409));
    mocks.realtime.mockResolvedValue([]);
    const state = await mountPanel();
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(mocks.validate).toHaveBeenCalledWith("dev", expect.objectContaining({ baseVersion: 4, baseRevision: 0 }));
    expect(mocks.commit).toHaveBeenCalledWith("dev", expect.objectContaining({ baseVersion: 4, baseRevision: 0 }));
    expect(state.protocolError).toContain("显式重新加载");
    expect(state.protocolModel.host).toBe("draft");
    await state.saveProtocolConfig();
    expect(mocks.commit).toHaveBeenCalledTimes(1);
    state.setActiveTab("alarm");
    await settle();
    state.setActiveTab("points");
    await settle();
    expect(mocks.bundle).toHaveBeenCalledTimes(1);
    expect(state.protocolModel.host).toBe("draft");
    await state.loadProtocolConfig(true);
    expect(mocks.bundle).toHaveBeenCalledTimes(2);
    expect(state.protocolModel.host).toBe("old");
  });

  it("提交已持久化但运行态未应用时提示恢复，不提示正常成功", async () => {
    mocks.protocol.mockResolvedValue({ protocol: "MODBUS_TCP", connectionFields: [{ name: "host", type: "string" }] });
    mocks.bundle.mockResolvedValue({ configVersion: 4, persistedRevision: 0, device: { deviceId: "dev" }, connection: { host: "old" }, points: [] });
    mocks.validate.mockResolvedValue({ valid: true });
    mocks.commit.mockResolvedValue({ committed: true, reconciled: false, reloadRequired: true, deviceIds: ["dev"] });
    mocks.realtime.mockResolvedValue([]);
    const state = await mountPanel();
    state.protocolModel.host = "draft";
    await state.saveProtocolConfig();
    expect(state.protocolError).toContain("恢复");
    expect(state.protocolModel.host).toBe("draft");
    expect(mocks.success).not.toHaveBeenCalled();
  });
});
