<template>
  <section id="deviceOperationPanel" class="local-editor local-device-panel local-device-web-dialog device-operation-panel config-workspace">
    <nav class="config-breadcrumb" aria-label="当前位置">
      <button type="button" @click="backToDeviceList">设备管理</button><span aria-hidden="true">/</span><span>设备工作台</span>
    </nav>
    <div v-if="selectedDevice" class="local-editor-title">
      <div class="operation-device-identity">
        <div class="operation-device-name">
          <h3>{{ selectedDeviceName }}</h3>
          <span v-if="selectedStatusPresentation" class="operation-status-chip" :class="selectedStatusPresentation.statusTone"><i aria-hidden="true"></i>{{ selectedStatusPresentation.statusLabel }}</span>
        </div>
        <dl class="config-overview-fields" aria-label="当前设备配置上下文">
          <div><dt>设备 ID</dt><dd>{{ selectedDeviceId || '-' }}</dd></div>
          <div><dt>协议</dt><dd>{{ selectedDeviceProtocol }}</dd></div>
          <div><dt>地址</dt><dd>{{ deviceAddress(selectedDevice) }}</dd></div>
          <div><dt>配置来源</dt><dd>{{ selectedDevice?.configSource || '-' }}</dd></div>
          <div><dt>设备分组</dt><dd>{{ selectedDevice?.displayGroup || '未分组' }}</dd></div>
          <div><dt>采集周期</dt><dd>{{ selectedDevice?.collectionInterval == null ? '-' : `${selectedDevice.collectionInterval} ms` }}</dd></div>
        </dl>
      </div>
      <div class="config-overview-actions">
        <button type="button" :disabled="!!deviceConfigOperatingId || deviceStore.isDeviceOperating(selectedDeviceId)" @click="operateDeviceConfig(selectedDeviceId, 'refresh')">刷新配置</button>
        <button type="button" :disabled="!selectedDeviceId" @click="openSelectedDeviceRuntimeStatus">运行状态</button>
        <button type="button" :disabled="!selectedDeviceId" @click="openSelectedDeviceAlarmHistory">告警历史</button>
        <button type="button" class="danger" :disabled="!!deviceConfigOperatingId || deviceStore.isDeviceOperating(selectedDeviceId)" @click="operateDeviceConfig(selectedDeviceId, 'clear')">清理缓存</button>
        <button type="button" @click="backToDeviceList">返回列表</button>
      </div>
    </div>

    <div v-else class="local-editor-title">
      <div class="operation-device-identity">
        <div class="operation-device-name">
          <h3>设备工作台</h3>
          <span class="operation-status-chip is-wait">未核实 · 已暂停操作</span>
        </div>
        <p v-if="requestedLabel" class="operation-requested-id">链接指定的本地设备 ID：{{ requestedLabel }}</p>
      </div>
    </div>

    <nav class="local-editor-tabs" aria-label="设备操作工作台分区">
      <button type="button" class="local-editor-tab" :disabled="!selectedDevice" :class="{ 'is-active': activeTab === 'config' }" :aria-current="activeTab === 'config' ? 'page' : undefined" @click="openWorkbenchTab('config')">
        <strong>设备配置工作台</strong>
      </button>
      <button type="button" class="local-editor-tab" :disabled="!selectedDevice" :class="{ 'is-active': activeTab === 'control' }" :aria-current="activeTab === 'control' ? 'page' : undefined" @click="openWorkbenchTab('control')">
        <strong>批量和协议命令</strong>
      </button>
      <button type="button" class="local-editor-tab" :disabled="!selectedDevice" :class="{ 'is-active': activeTab === 'shadow' }" :aria-current="activeTab === 'shadow' ? 'page' : undefined" @click="openWorkbenchTab('shadow')">
        <strong>设备影子</strong>
      </button>
    </nav>

    <div v-if="!selectedDevice" class="operation-target-state" role="status" :aria-busy="target.state === 'loading'">
      <h3>{{ targetNotice[0] }}</h3>
      <p>{{ targetNotice[1] }}</p>
      <div class="config-overview-actions">
        <button v-if="target.state !== 'loading'" type="button" @click="reloadTarget">重新加载</button>
        <button type="button" @click="backToDeviceList">{{ target.state === 'missing' || target.state === 'invalid' ? '重新选择设备' : '返回设备管理' }}</button>
      </div>
    </div>
    <div v-else :key="selectedDeviceId" class="local-editor-layout">
      <DeviceWriteConfirmation ref="confirmation" />
      <div class="local-editor-body device-operation-body">
        <details v-if="activeTab !== 'config'" class="operation-runtime" aria-label="设备运行状态">
          <summary class="operation-runtime-heading"><strong>运行快照</strong><span class="runtime-preview-text" :class="previewChecklistClass">实时点位：{{ previewStatusText }}</span></summary>
          <dl>
            <div><dt>生命周期</dt><dd>{{ selectedStatusPresentation?.lifecycle || '未知' }}</dd></div>
            <div><dt>传输连接</dt><dd>{{ selectedDevice?.runtimeStale ? '未知' : selectedConnectionText }}</dd></div>
            <div><dt>协议就绪</dt><dd>{{ selectedDevice?.runtimeStale ? '未知' : selectedRuntimeSnapshot?.ready === true ? '就绪' : selectedRuntimeSnapshot?.ready === false ? '未就绪' : '未知' }}</dd></div>
          </dl>
        </details>
        <slot :device-id="selectedDeviceId" :device="selectedDevice" :is-current="isCurrent" :realtime-preview-rows="realtimePreviewRows" />
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { useRoute, useRouter } from "vue-router";

import { clearDeviceConfig, refreshDeviceConfig } from "@/api/config.api";
import { getDeviceRealtimeData } from "@/api/data.api";
import DeviceWriteConfirmation from "@/features/device/components/DeviceWriteConfirmation.vue";
import { resolveOperationTarget, type DeviceCatalogState } from "@/features/device/utils/resolve-operation-target";
import { DEVICE_CONFIG_ACTIONS, buildDeviceConfigActionMessage, normalizeDeviceConfigActionResult, type DeviceConfigActionType } from "@/features/device/utils/device-config-actions-utils";
import { deviceListPresentation } from "@/features/device/utils/device-list-presentation";
import { buildDeviceRequestContext, isSameDeviceRequestContext } from "@/features/device/utils/device-request-lifecycle";
import { normalizeRealtimeRows } from "@/features/realtime/utils/realtime-utils";
import { buildContextualReadStatus, hasLastGoodForContext, shouldClearLastGoodForRequest } from "@/features/request/utils/context-last-good";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { routePathForWorkbenchTab, type WorkbenchNavigationTab } from "@/router/route-names";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import type { DeviceInfo, DeviceRuntimeSnapshot, DeviceViewModel } from "@/types/device";
import type { RealtimePointRow } from "@/types/monitor";

const props = defineProps<{ activeTab: WorkbenchNavigationTab }>();

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const route = useRoute();
const router = useRouter();

const realtimePreviewRows = ref<RealtimePointRow[]>([]);
const previewLoading = ref(false);
const previewError = ref("");
const lastSuccessfulPreviewContext = ref<ReturnType<typeof buildDeviceRequestContext> | null>(null);
const previewLastSuccessAt = ref<number | null>(null);
const deviceConfigOperatingId = ref("");

const previewRequestOwner = createLatestRequestOwner(isSameDeviceRequestContext);

const activeTab = computed(() => props.activeTab);
const confirmation = ref<InstanceType<typeof DeviceWriteConfirmation> | null>(null);
const verification = ref<DeviceCatalogState>("loading");
let request = 0;
let active = true;
const requestedLabel = computed(() => {
  const value = route.query.deviceId;
  if (value === undefined) return "";
  return (Array.isArray(value) ? value : [value]).map(id => id?.trim() || "（空）").join("、");
});
const target = computed(() => resolveOperationTarget(
  route.query.deviceId,
  verification.value === "ready" ? deviceStore.catalogState : verification.value,
  deviceStore.devices,
  deviceStore.unverifiedDeviceIds,
  deviceStore.remoteUnavailable
));
const selectedDevice = computed(() => target.value.device);
const selectedDeviceId = computed(() => selectedDevice.value?.normalizedId || "");
const notices = {
  loading: ["正在核实设备", "正在读取设备清单，核实后才能操作。"],
  failed: ["暂时无法读取设备清单", "还不能判断这台设备是否存在。请检查服务连接后重新加载。"],
  empty: ["本次清单没有设备", "请核对配置来源，或在设备管理中新增本地设备。"],
  missing: ["指定设备已不在当前清单", "未找到链接指定的设备。没有改选其他设备，也没有改写原链接。"],
  invalid: ["链接中的设备 ID 无效", "请从设备管理中选择一台设备，设备 ID 不能为空或重复指定。"],
  unselected: ["请选择设备", "请从设备管理中打开要操作的设备。"],
  unverified: ["无法唯一核实设备", "清单中存在重复身份或保留的旧记录，请重新加载后再操作。"]
};
const targetNotice = computed(() => target.value.state === "verified" ? [] : notices[target.value.state]);
const selectedDeviceName = computed(() => selectedDevice.value?.displayName || selectedDeviceId.value || "请选择设备");
const selectedDeviceProtocol = computed(() => selectedDevice.value?.displayProtocol || String(selectedDevice.value?.protocolType || selectedDevice.value?.connectionType || "-"));
const selectedStatusPresentation = computed(() => {
  const device = selectedDevice.value;
  return device ? deviceListPresentation(device, device.runtimeStale ? "STALE" : String(device.status || "UNKNOWN").toUpperCase()) : null;
});
const selectedRuntimeSnapshot = computed<DeviceRuntimeSnapshot | undefined>(() => {
  const deviceId = selectedDeviceId.value;
  return selectedDevice.value?.runtime || (deviceId ? deviceStore.runtimeMap[deviceId] : undefined);
});
const selectedConnectionText = computed(() => selectedRuntimeSnapshot.value?.connected === true ? "已连接" : selectedRuntimeSnapshot.value?.connected === false ? "未连接" : "未知");
const previewStatusMessage = computed(() => buildContextualReadStatus({
  loading: previewLoading.value,
  error: previewError.value,
  lastSuccessfulContext: lastSuccessfulPreviewContext.value,
  currentContext: currentPreviewRequestContext(),
  isSameContext: isSameDeviceRequestContext,
  loadingText: "实时预览加载中",
  refreshingText: "实时预览刷新中 · 当前显示上次成功数据",
  staleText: "实时预览暂不可用 · 当前显示上次成功数据",
  initialErrorPrefix: "实时预览不可用",
  lastSuccessAt: previewLastSuccessAt.value
}));
const previewStatusText = computed(() => {
  if (previewStatusMessage.value) {
    return previewStatusMessage.value;
  }
  if (!hasLastGoodForContext(lastSuccessfulPreviewContext.value, currentPreviewRequestContext(), isSameDeviceRequestContext)) return "未知";
  return realtimePreviewRows.value.length > 0 ? `${realtimePreviewRows.value.length} 个` : "0 个";
});
const previewChecklistClass = computed(() => {
  const hasLastGood = hasLastGoodForContext(lastSuccessfulPreviewContext.value, currentPreviewRequestContext(), isSameDeviceRequestContext);
  if (previewError.value) return hasLastGood ? "is-warn" : "is-error";
  return hasLastGood && !previewLoading.value ? "is-ok" : "is-warn";
});
function isCurrent(deviceId: string) {
  return active && route.path === routePathForWorkbenchTab(activeTab.value) && !!deviceId && selectedDeviceId.value === deviceId;
}

async function reloadTarget() {
  const ticket = ++request;
  verification.value = "loading";
  try {
    await appStore.initialize();
    if (!active || ticket !== request) return;
    await deviceStore.refresh();
    if (active && ticket === request) verification.value = "ready";
  } catch {
    if (active && ticket === request) verification.value = "failed";
  }
}

onMounted(reloadTarget);
watch([() => route.query.deviceId, () => appStore.serverUrl, () => appStore.token, () => appStore.hasCredential], () => {
  if (appStore.initialized && route.path === routePathForWorkbenchTab(activeTab.value)) void reloadTarget();
}, { flush: "sync" });
watch(selectedDeviceId, id => {
  confirmation.value?.cancel();
  if (id) deviceStore.selectDevice(id);
  if (activeTab.value !== "config") void loadRealtimePreview();
}, { flush: "sync" });

onBeforeUnmount(() => {
  active = false;
  previewRequestOwner.invalidate();
});

async function operateDeviceConfig(deviceId: string, type: DeviceConfigActionType) {
  if (!isCurrent(deviceId) || deviceConfigOperatingId.value || deviceStore.isDeviceOperating(deviceId)) return;
  const option = DEVICE_CONFIG_ACTIONS.find((item) => item.type === type);
  const label = option?.label || "配置操作";
  const confirmText = option?.confirmText || "该操作只影响本地配置缓存。";
  const owner = confirmation.value;
  if (!owner || !await owner.confirm(`确认对设备 ${deviceId} 执行${label}？${confirmText}`, "确认配置操作", "确认执行")) return;
  if (owner !== confirmation.value || !isCurrent(deviceId) || deviceStore.isDeviceOperating(deviceId)) return;
  deviceConfigOperatingId.value = `${type}:${deviceId}`;
  try {
    const response = type === "clear" ? await clearDeviceConfig(deviceId) : await refreshDeviceConfig(deviceId);
    if (owner !== confirmation.value || !isCurrent(deviceId)) return;
    if (response?.deviceId !== deviceId) throw new Error("配置操作返回的设备身份不匹配，请重新核实");
    const result = normalizeDeviceConfigActionResult(response, deviceId);
    ElMessage.success(buildDeviceConfigActionMessage(type, result));
    await reloadTarget();
  } catch (error) {
    if (owner !== confirmation.value || !isCurrent(deviceId)) return;
    ElMessage.error(`设备 ${deviceId}：${error instanceof Error ? error.message : "设备配置操作失败"}`);
  } finally {
    deviceConfigOperatingId.value = "";
  }
}

async function loadRealtimePreview() {
  const requestContext = currentPreviewRequestContext();
  if (!requestContext.deviceId) {
    previewRequestOwner.invalidate();
    realtimePreviewRows.value = [];
    previewLoading.value = false;
    previewError.value = "";
    lastSuccessfulPreviewContext.value = null;
    previewLastSuccessAt.value = null;
    return;
  }
  if (shouldClearLastGoodForRequest(lastSuccessfulPreviewContext.value, requestContext, isSameDeviceRequestContext)) {
    realtimePreviewRows.value = [];
    previewError.value = "";
    lastSuccessfulPreviewContext.value = null;
    previewLastSuccessAt.value = null;
  } else {
    previewError.value = "";
  }
  const ticket = previewRequestOwner.begin(requestContext);
  previewLoading.value = true;
  try {
    const nextRows = normalizeRealtimeRows(await getDeviceRealtimeData(requestContext.deviceId), requestContext.deviceId);
    if (!previewRequestOwner.canCommit(ticket, currentPreviewRequestContext())) {
      return;
    }
    realtimePreviewRows.value = nextRows;
    previewError.value = "";
    lastSuccessfulPreviewContext.value = requestContext;
    previewLastSuccessAt.value = Date.now();
  } catch (caught) {
    if (!previewRequestOwner.canCommit(ticket, currentPreviewRequestContext())) {
      return;
    }
    previewError.value = caught instanceof Error ? caught.message : "实时预览加载失败";
    if (shouldClearLastGoodForRequest(lastSuccessfulPreviewContext.value, requestContext, isSameDeviceRequestContext)) {
      realtimePreviewRows.value = [];
    }
  } finally {
    if (previewRequestOwner.isLatest(ticket)) {
      previewLoading.value = false;
    }
  }
}

function currentPreviewRequestContext() {
  return buildDeviceRequestContext(selectedDeviceId.value);
}

function openWorkbenchTab(tab: WorkbenchNavigationTab) {
  if (!isCurrent(selectedDeviceId.value)) return;
  router.push({
    path: routePathForWorkbenchTab(tab),
    query: selectedDeviceId.value ? { deviceId: selectedDeviceId.value } : {}
  }).catch(() => undefined);
}

function backToDeviceList() {
  router.push({
    path: "/device",
    query: selectedDeviceId.value ? { deviceId: selectedDeviceId.value } : {}
  }).catch(() => undefined);
}

function openSelectedDeviceRuntimeStatus() {
  if (!selectedDeviceId.value) {
    ElMessage.warning("请先选择设备");
    return;
  }
  router.push({ path: "/diagnostic", query: { deviceId: selectedDeviceId.value } }).catch(() => undefined);
}

function openSelectedDeviceAlarmHistory() {
  if (!selectedDeviceId.value) {
    ElMessage.warning("请先选择设备");
    return;
  }
  router.push({ path: "/alarm", query: { deviceId: selectedDeviceId.value } }).catch(() => undefined);
}

function deviceAddress(device: DeviceInfo | DeviceViewModel | null): string {
  if (!device) {
    return "-";
  }
  const address = [device.ipAddress || device["host"], device.port].filter((value) => value !== null && value !== undefined && value !== "").join(":");
  return address || String(device["url"] || "-");
}
</script>

<style scoped>
.device-operation-panel.config-workspace {
  display: flex;
  min-width: 0;
  min-height: 0;
  height: 100%;
  padding: 15px 20px 22px;
  flex-direction: column;
  overflow: auto;
  color: var(--console-text-secondary);
  background: var(--console-bg);
  font-variant-numeric: tabular-nums;
}

.operation-requested-id,
.operation-target-state p {
  margin: 8px 0 0;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.operation-target-state {
  padding: 24px 20px;
  background: var(--console-bg-soft);
}

.operation-target-state h3 {
  margin: 0;
  color: var(--console-text-primary);
}

.operation-target-state .config-overview-actions {
  margin-top: 16px;
}

.config-breadcrumb {
  display: flex;
  flex: none;
  align-items: center;
  gap: 10px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.config-workspace .config-breadcrumb button {
  min-height: 24px;
  padding: 0;
  color: var(--console-info-text);
  border: 0;
  background: transparent;
  font: inherit;
}

.config-workspace .local-editor-title {
  display: flex;
  min-width: 0;
  padding: 10px 0 13px;
  flex-shrink: 0;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px 16px;
}

.operation-device-identity {
  min-width: 0;
  flex: 1 1 600px;
}

.operation-device-name {
  display: flex;
  min-width: 0;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
}

.local-editor-title h3 {
  margin: 0;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-title);
  font-weight: 600;
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.operation-status-chip {
  display: inline-flex;
  min-height: 26px;
  padding: 1px 8px;
  align-items: center;
  gap: 7px;
  color: var(--console-text-muted);
  border: 1px solid color-mix(in srgb, currentColor 42%, transparent);
  border-radius: var(--console-radius-md);
  background: color-mix(in srgb, currentColor 8%, transparent);
  font-size: var(--app-font-size-secondary);
}

.operation-status-chip i {
  width: 6px;
  height: 6px;
  flex: none;
  border-radius: 50%;
  background: currentColor;
}

.operation-status-chip.is-online {
  color: var(--console-success-text);
}

.operation-status-chip.is-wait {
  color: var(--console-warning-text);
}

.operation-status-chip.is-error {
  color: var(--console-danger-text);
}

.config-workspace .local-editor-tabs {
  display: flex;
  min-width: 0;
  min-height: 44px;
  margin-bottom: 14px;
  flex-shrink: 0;
  gap: 20px;
  overflow-x: auto;
  border-bottom: 1px solid var(--console-border-soft);
}

.config-workspace button.local-editor-tab {
  position: relative;
  min-height: 44px;
  padding: 0 13px;
  flex: 0 0 auto;
  color: var(--console-text-muted);
  border: 0;
  border-bottom: 2px solid transparent;
  border-radius: 0;
  background: transparent;
  font: inherit;
  font-size: 15px;
  white-space: nowrap;
}

.local-editor-tab strong {
  font-weight: 400;
}

.config-workspace button.local-editor-tab.is-active {
  color: var(--console-info-text);
  border-bottom: 2px solid var(--console-primary);
}

.local-editor-tab.is-active strong {
  font-weight: 600;
}

.config-workspace button.local-editor-tab:hover:not(:disabled),
.config-workspace .config-breadcrumb button:hover:not(:disabled) {
  color: var(--console-primary);
  background: transparent;
}

.local-editor-layout,
.device-operation-body {
  min-width: 0;
  min-height: 0;
  flex: none;
}

.config-overview-fields,
.config-overview-fields > div,
.config-overview-actions {
  display: flex;
  min-width: 0;
  align-items: center;
  flex-wrap: wrap;
}

.config-overview-fields {
  margin: 7px 0 0;
  gap: 4px 16px;
  font-size: var(--app-font-size-secondary);
}

.config-overview-fields > div {
  gap: 6px;
}

.config-overview-fields dt {
  flex: none;
  color: var(--console-text-muted);
}

.config-overview-fields dd {
  min-width: 0;
  margin: 0;
  overflow-wrap: anywhere;
}

.config-overview-actions {
  flex: 0 1 auto;
  justify-content: flex-end;
  gap: 8px;
}

.config-workspace .config-overview-actions button {
  min-height: var(--app-control-height);
  padding: 0 12px;
  color: var(--console-text-primary);
  border: 1px solid var(--console-input-border);
  border-radius: var(--console-radius-md);
  background: var(--console-input-bg);
  font: inherit;
  font-size: var(--app-font-size-body);
}

.config-workspace .config-overview-actions button.danger {
  color: var(--console-danger-text);
  border-color: color-mix(in srgb, var(--console-danger-text) 44%, transparent);
  background: transparent;
}

.config-workspace .config-overview-actions button:hover:not(:disabled) {
  border-color: var(--console-input-border-hover);
  background: var(--console-bg-soft);
}

.config-workspace button:disabled {
  opacity: 0.46;
  cursor: not-allowed;
}

.config-workspace button:focus-visible {
  outline: 2px solid var(--console-input-border-focus);
  outline-offset: 3px;
}

.operation-runtime {
  min-width: 0;
  margin-bottom: 14px;
  padding: 0 14px;
  border: 0;
  border-radius: var(--console-radius-panel);
  background: var(--console-panel);
}

.operation-runtime-heading {
  min-height: 36px;
  padding: 7px 0;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-body);
  cursor: pointer;
}

.runtime-preview-text {
  margin-left: 12px;
  overflow-wrap: anywhere;
}

.runtime-preview-text,
.operation-runtime dt {
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.operation-runtime dl {
  display: grid;
  min-width: 0;
  margin: 0;
  padding: 12px 0;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px 32px;
  border-top: 1px solid var(--console-border-soft);
}

.operation-runtime dd {
  max-width: 350px;
  margin: 6px 0 0;
  font-size: var(--app-font-size-body);
  overflow-wrap: anywhere;
}

.operation-runtime .is-ok {
  color: var(--console-success-text);
}

.operation-runtime .is-warn {
  color: var(--console-warning-text);
}

.operation-runtime .is-error {
  color: var(--console-danger-text);
}

@media (max-width: 1280px) {
  .device-operation-panel.config-workspace {
    padding: 15px 20px 20px;
  }

  .config-overview-actions {
    justify-content: flex-start;
  }
}

@media (max-width: 760px) {
  .device-operation-panel.config-workspace {
    padding: 12px 14px 20px;
  }

  .config-workspace .local-editor-title {
    align-items: flex-start;
    flex-wrap: wrap;
  }

  .config-workspace .local-editor-tabs {
    gap: 6px;
  }

  .operation-device-identity {
    flex-basis: 100%;
  }

  .operation-runtime dl {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px 16px;
  }
}
</style>
