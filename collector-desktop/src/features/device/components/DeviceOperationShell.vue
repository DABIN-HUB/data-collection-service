<template>
  <section id="deviceOperationPanel" class="local-editor local-device-panel local-device-web-dialog device-operation-panel config-workspace">
    <nav class="config-breadcrumb" aria-label="当前位置">
      <button type="button" @click="backToDeviceList">设备管理</button><span aria-hidden="true">/</span><span>设备工作台</span>
    </nav>
    <div class="local-editor-title">
      <div class="operation-device-identity">
        <div class="operation-device-name">
          <h3>{{ selectedDeviceName }}</h3>
          <span v-if="selectedStatusPresentation" class="operation-status-chip" :class="selectedStatusPresentation.statusTone"><i aria-hidden="true"></i>{{ selectedStatusPresentation.statusLabel }}</span>
        </div>
        <dl class="config-overview-fields" aria-label="当前设备配置上下文">
          <div><dt>设备 ID</dt><dd>{{ selectedDeviceId || '-' }}</dd></div>
          <div><dt>协议</dt><dd>{{ selectedDeviceProtocol }}</dd></div>
          <div><dt>地址</dt><dd>{{ deviceAddress(deviceStore.selectedDevice) }}</dd></div>
          <div><dt>配置来源</dt><dd>{{ deviceStore.selectedDevice?.configSource || '-' }}</dd></div>
          <div><dt>设备分组</dt><dd>{{ deviceStore.selectedDevice?.displayGroup || '未分组' }}</dd></div>
          <div><dt>采集周期</dt><dd>{{ deviceStore.selectedDevice?.collectionInterval == null ? '-' : `${deviceStore.selectedDevice.collectionInterval} ms` }}</dd></div>
        </dl>
      </div>
      <div class="config-overview-actions">
        <button type="button" :disabled="!selectedDeviceId || deviceConfigOperatingId === `refresh:${selectedDeviceId}`" @click="operateDeviceConfig(selectedDeviceId, 'refresh')">刷新配置</button>
        <button type="button" :disabled="!selectedDeviceId" @click="openSelectedDeviceRuntimeStatus">运行状态</button>
        <button type="button" :disabled="!selectedDeviceId" @click="openSelectedDeviceAlarmHistory">告警历史</button>
        <button type="button" class="danger" :disabled="!selectedDeviceId || deviceConfigOperatingId === `clear:${selectedDeviceId}`" @click="operateDeviceConfig(selectedDeviceId, 'clear')">清理缓存</button>
        <button type="button" @click="backToDeviceList">返回列表</button>
      </div>
    </div>

    <nav class="local-editor-tabs" aria-label="设备操作工作台分区">
      <button type="button" class="local-editor-tab" :class="{ 'is-active': activeTab === 'config' }" :aria-current="activeTab === 'config' ? 'page' : undefined" @click="openWorkbenchTab('config')">
        <strong>设备配置工作台</strong>
      </button>
      <button type="button" class="local-editor-tab" :class="{ 'is-active': activeTab === 'control' }" :aria-current="activeTab === 'control' ? 'page' : undefined" @click="openWorkbenchTab('control')">
        <strong>批量和协议命令</strong>
      </button>
      <button type="button" class="local-editor-tab" :class="{ 'is-active': activeTab === 'shadow' }" :aria-current="activeTab === 'shadow' ? 'page' : undefined" @click="openWorkbenchTab('shadow')">
        <strong>设备影子</strong>
      </button>
    </nav>

    <div class="local-editor-layout">
      <div class="local-editor-body device-operation-body">
        <details v-if="activeTab !== 'config'" class="operation-runtime" aria-label="设备运行状态">
          <summary class="operation-runtime-heading"><strong>运行快照</strong><span class="runtime-preview-text" :class="previewChecklistClass">实时点位：{{ previewStatusText }}</span></summary>
          <dl>
            <div><dt>生命周期</dt><dd>{{ selectedStatusPresentation?.lifecycle || '未知' }}</dd></div>
            <div><dt>传输连接</dt><dd>{{ deviceStore.selectedDevice?.runtimeStale ? '未知' : selectedConnectionText }}</dd></div>
            <div><dt>协议就绪</dt><dd>{{ deviceStore.selectedDevice?.runtimeStale ? '未知' : selectedRuntimeSnapshot?.ready === true ? '就绪' : selectedRuntimeSnapshot?.ready === false ? '未就绪' : '未知' }}</dd></div>
          </dl>
        </details>
        <slot :device-id="selectedDeviceId" :device="deviceStore.selectedDevice" :realtime-preview-rows="realtimePreviewRows" />
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { useRoute, useRouter } from "vue-router";

import { clearDeviceConfig, refreshDeviceConfig } from "@/api/config.api";
import { getDeviceRealtimeData } from "@/api/data.api";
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
const selectedDeviceId = computed(() => deviceStore.selectedDevice?.normalizedId || deviceStore.selectedDeviceId || queryDeviceId());
const selectedDeviceName = computed(() => deviceStore.selectedDevice?.displayName || selectedDeviceId.value || "请选择设备");
const selectedDeviceProtocol = computed(() => deviceStore.selectedDevice?.displayProtocol || String(deviceStore.selectedDevice?.protocolType || deviceStore.selectedDevice?.connectionType || "-"));
const selectedStatusPresentation = computed(() => {
  const device = deviceStore.selectedDevice;
  return device ? deviceListPresentation(device, device.runtimeStale ? "STALE" : String(device.status || "UNKNOWN").toUpperCase()) : null;
});
const selectedRuntimeSnapshot = computed<DeviceRuntimeSnapshot | undefined>(() => {
  const deviceId = selectedDeviceId.value;
  return deviceStore.selectedDevice?.runtime || (deviceId ? deviceStore.runtimeMap[deviceId] : undefined);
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
onMounted(async () => {
  await appStore.initialize();
  applyRouteDevice();
  await deviceStore.refresh();
  applyRouteDevice();
  if (activeTab.value !== "config") {
    await loadRealtimePreview();
  }
});

watch(() => route.query.deviceId, () => {
  applyRouteDevice();
  if (activeTab.value !== "config") {
    void loadRealtimePreview();
  }
});

onBeforeUnmount(() => {
  previewRequestOwner.invalidate();
});

async function operateDeviceConfig(deviceId: string, type: DeviceConfigActionType) {
  if (!deviceId) {
    ElMessage.warning("请先选择设备");
    return;
  }
  const option = DEVICE_CONFIG_ACTIONS.find((item) => item.type === type);
  const label = option?.label || "配置操作";
  const confirmText = option?.confirmText || "该操作只影响本地配置缓存。";
  try {
    await ElMessageBox.confirm(`确认对设备 ${deviceId} 执行${label}？${confirmText}`, "确认配置操作", {
      confirmButtonText: "确认执行",
      cancelButtonText: "取消",
      type: "warning"
    });
  } catch {
    return;
  }
  deviceConfigOperatingId.value = `${type}:${deviceId}`;
  try {
    const response = type === "clear" ? await clearDeviceConfig(deviceId) : await refreshDeviceConfig(deviceId);
    const result = normalizeDeviceConfigActionResult(response, deviceId);
    ElMessage.success(buildDeviceConfigActionMessage(type, result));
    await deviceStore.refresh();
    applyRouteDevice();
    await loadRealtimePreview();
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : "设备配置操作失败");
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

function applyRouteDevice() {
  const routeQueryDeviceId = queryDeviceId();
  if (routeQueryDeviceId) {
    const matchedDeviceId = deviceStore.devices.find((device) => device.normalizedId === routeQueryDeviceId)?.normalizedId;
    if (matchedDeviceId) {
      deviceStore.selectDevice(matchedDeviceId);
      return;
    }
    deviceStore.selectDevice(deviceStore.devices[0]?.normalizedId || routeQueryDeviceId);
    return;
  }
  if (deviceStore.selectedDevice) {
    return;
  }
  const firstDeviceId = deviceStore.devices[0]?.normalizedId || "";
  if (firstDeviceId) {
    deviceStore.selectDevice(firstDeviceId);
  }
}

function queryDeviceId(): string {
  const value = route.query.deviceId;
  if (Array.isArray(value)) {
    return String(value[0] || "");
  }
  return String(value || "");
}

function openWorkbenchTab(tab: WorkbenchNavigationTab) {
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
