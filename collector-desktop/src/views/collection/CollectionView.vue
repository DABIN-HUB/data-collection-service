<template>
  <section class="exact-page collection-view">
    <div class="section-heading">
      <div class="heading-title-line">
        <h1>数据采集配置</h1>
        <span class="collection-protocol-count">{{ protocolCountText }}</span>
      </div>
      <div class="heading-actions">
        <button type="button" class="primary" :disabled="collectionLoading" @click="refreshCollectionContext">{{ collectionLoading ? '读取中…' : '刷新配置' }}</button>
      </div>
    </div>

    <div class="exact-page-body">
      <el-alert v-if="collectionError" title="部分配置读取失败，请检查接口访问权限或连接；各来源状态见下方。" type="warning" :closable="false" />
      <section class="exact-surface exact-global-config" aria-labelledby="collection-summary-title">
        <div class="exact-surface-head"><h2 id="collection-summary-title">全局采集配置</h2><span v-if="collectionDataContextText">{{ collectionDataContextText }}</span></div>
        <div class="exact-config-grid collection-summary-grid">
          <div v-for="item in collectionSummaryItems" :key="item.label" class="exact-config-item">
            <span>{{ item.label }}<span v-if="item.source">（{{ item.source }}）</span></span>
            <strong>{{ item.value }}</strong>
          </div>
        </div>
      </section>

      <div class="collection-device-context" aria-label="当前设备配置上下文">
        <template v-if="currentDevice">
          <div><strong>{{ currentDevice.displayName }}</strong><span>{{ currentDevice.normalizedId }}</span></div>
          <span>{{ currentDevice.displayProtocol }}</span>
          <router-link :to="workbenchTarget">打开设备工作台</router-link>
        </template>
        <template v-else>
          <span role="status">{{ targetHint }}</span>
          <router-link to="/device">选择设备</router-link>
        </template>
      </div>

      <AcquisitionDiagnosticsPanel />

      <div class="collection-workspace">
        <div class="collection-main-stack">
          <section class="collection-point-card" aria-labelledby="collection-point-title">
            <div class="exact-table-title"><h2 id="collection-point-title" title="设备库存附带字段，非独立点位查询">库存点位摘要</h2></div>
            <div v-if="currentDevice?.points?.length" class="collection-point-scroll" tabindex="0" role="region" aria-label="库存附带点位明细，可横向及纵向滚动">
              <table>
                <thead><tr><th scope="col">点位编码</th><th scope="col">点位名称</th><th scope="col">数据类型</th><th scope="col">基础采集周期</th><th scope="col">上报字段</th></tr></thead>
                <tbody>
                  <tr v-for="(point, index) in currentDevice.points as Record<string, unknown>[]" :key="index">
                    <td :title="String(point?.pointCode ?? '-')">{{ point?.pointCode ?? '-' }}</td>
                    <td :title="String(point?.pointName ?? '-')">{{ point?.pointName ?? '-' }}</td>
                    <td>{{ point?.dataType ?? '-' }}</td>
                    <td>{{ point?.baseCollectionInterval ?? '-' }}<span v-if="point?.baseCollectionInterval != null"> ms</span></td>
                    <td :title="String((point?.additionalConfig as Record<string, unknown> | undefined)?.reportField ?? '-')">{{ (point?.additionalConfig as Record<string, unknown> | undefined)?.reportField ?? '-' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p v-else class="collection-unavailable" role="status">{{ !currentDevice ? targetHint : currentDevice?.points ? '库存点位列表为空，请在工作台查看完整配置。' : '库存未提供点位明细，请在工作台读取。' }}</p>
          </section>
          <section class="collection-diff-card" aria-labelledby="collection-diff-title">
            <div class="exact-table-title"><h2 id="collection-diff-title">配置差异</h2></div>
            <div class="collection-diff-body">
              <p>差异与同步状态尚未确认。</p>
              <router-link v-if="currentDevice" :to="workbenchTarget">在工作台读取配置差异</router-link>
            </div>
          </section>
          <details class="collection-protocol-disclosure">
            <summary>协议能力矩阵<span>{{ protocolCountText }}</span></summary>
            <div class="exact-surface">
              <el-select v-model="capabilityCode" filterable clearable aria-label="选择要查看能力的协议" placeholder="按名称或编码选择协议" :loading="protocolStore.loading">
                <el-option v-for="item in protocolStore.protocols" :key="item.protocol" :value="item.protocol" :label="`${item.title || item.protocol} · ${item.protocol}`" />
              </el-select>
              <p v-if="protocolStore.error" role="alert">协议清单读取失败，请刷新配置后重试。</p>
              <p v-else-if="!protocolStore.loading && !protocolStore.protocols.length" role="status">当前没有可查看的协议定义。</p>
              <ProtocolCapabilityPanel v-else-if="!protocolStore.loading" :protocol="capabilityCode || ''" />
            </div>
          </details>
          <details class="collection-protocol-disclosure">
            <summary>协议定义与设备配置入口<span>{{ protocolCountText }}</span></summary>
      <section class="exact-table-card collection-protocol-table" aria-labelledby="collection-protocol-title">
        <div class="exact-table-title"><h2 id="collection-protocol-title">新增本地临时设备</h2><span>新建独立配置，不覆盖当前设备</span></div>
        <OperationSourceStatus compact class="collection-protocol-source" :state="protocolSourceState" source="协议定义列表" :last-attempt-at="collectionLastAttemptAt" :last-success-at="protocolLastSuccessAt" :detail="protocolStore.error ? '协议读取失败，保留已有列表。' : '时间对应本次成功读取。'" />
        <div class="collection-table-scroll" tabindex="0" role="region" aria-label="协议配置列表，可横向及纵向滚动">
          <table>
            <colgroup><col class="collection-col-name" /><col class="collection-col-code" /><col class="collection-col-port" /><col class="collection-col-mode" /><col class="collection-col-capability" /><col class="collection-col-action" /></colgroup>
            <thead>
              <tr><th scope="col">协议名称</th><th scope="col">规范编码</th><th scope="col">默认端口</th><th scope="col">采集方式</th><th scope="col">能力状态</th><th scope="col">操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="item in protocolStore.protocols" :key="item.protocol">
                <td><strong>{{ item.title || item.protocol || '-' }}</strong></td>
                <td><code>{{ item.protocol || '-' }}</code></td>
                <td>{{ protocolDefaultPort(item) }}</td>
                <td>{{ protocolMode(item) }}</td>
                <td><span class="capability-badge">{{ protocolCapability(item) }}</span></td>
                <td>
                  <button type="button" :disabled="!!creationBlock(item) || localEditorVisible" :aria-label="`按此协议新增：${item.title || item.protocol}`" @click="openProtocolConfig(item)">按此协议新增</button>
                  <span v-if="creationBlock(item)" class="creation-block">{{ creationBlock(item) }}</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="protocolStore.protocols.length === 0" class="collection-empty" role="status">{{ protocolStore.loading ? '协议加载中' : protocolStore.error ? '协议数据不可用，请刷新重试' : protocolLastSuccessAt ? '当前没有可用的协议定义' : '协议尚未成功读取' }}</div>
      </section>

          </details>
        </div>
        <aside class="collection-aside-stack" aria-label="配置来源与高级操作">
          <section class="collection-source-card">
            <div class="exact-table-title"><h2>配置来源</h2></div>
            <div class="collection-sources" aria-label="配置读取来源与时间">
              <OperationSourceStatus compact :state="configSummarySourceState" source="运行配置摘要" :last-attempt-at="configSummaryLastAttemptAt" :last-success-at="configSummaryLastSuccessAt" :detail="configSummaryError ? '摘要读取失败，已知库存另行显示。' : '配置读取不代表采集健康。'" />
              <OperationSourceStatus :compact="!deviceStore.error" :state="deviceSourceState" source="设备配置库存" :last-attempt-at="collectionLastAttemptAt" :last-success-at="deviceStore.lastUpdatedAt || null" :detail="deviceSourceDetail" />
            </div>
          </section>
      <ConfigOpsPanel
        :devices="syncOptions"
        :selected-device-id="currentDevice?.normalizedId || ''"
        @imported="refreshCollectionContext"
        @synced="refreshCollectionContext"
      />

      <details v-if="selectedProtocol" class="exact-json-panel">
        <summary>{{ selectedProtocol.title || selectedProtocol.protocol }} Schema</summary>
        <pre class="json-view" tabindex="0" aria-label="完整协议 Schema，可滚动查看">{{ prettyJson(selectedProtocol) }}</pre>
      </details>
        </aside>
      </div>
    </div>

    <LocalDeviceEditor v-model="localEditorVisible" :initial-protocol="selectedProtocol?.protocol" :protocols="protocolStore.protocols" @saved="handleLocalSaved" />
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useRoute } from "vue-router";

import { getConfigSummary } from "@/api/config.api";
import OperationSourceStatus from "@/components/ui/OperationSourceStatus.vue";
import LocalDeviceEditor from "@/features/device/components/LocalDeviceEditor.vue";
import type { LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import { resolveOperationTarget } from "@/features/device/utils/resolve-operation-target";
import AcquisitionDiagnosticsPanel from "@/features/collection/components/AcquisitionDiagnosticsPanel.vue";
import ConfigOpsPanel from "@/features/collection/components/ConfigOpsPanel.vue";
import ProtocolCapabilityPanel from "@/features/protocol/components/ProtocolCapabilityPanel.vue";
import { knownInventoryPointCount } from "@/features/operations/inventory-presentation";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import { useProtocolStore } from "@/stores/protocol.store";
import type { ConfigSummaryResponse } from "@/types/config";
import type { ProtocolSchema } from "@/types/protocol";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const protocolStore = useProtocolStore();
const route = useRoute();

const configSummary = ref<ConfigSummaryResponse | null>(null);
const selectedProtocol = ref<ProtocolSchema | null>(null);
const capabilityCode = ref("");
const localEditorVisible = ref(false);
// 只沿用进入页面前的选择。路由带错目标、目标消失时，刷新不能偷偷改用第一台设备。
const entryId = ref(deviceStore.selectedDeviceId || undefined);
const target = computed(() => resolveOperationTarget(
  route.query.deviceId === undefined ? entryId.value : route.query.deviceId,
  deviceStore.catalogState, deviceStore.devices, deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable
));
const currentDevice = computed(() => target.value.device);
const syncOptions = computed(() => {
  if (deviceStore.catalogState !== "ready") return [];
  const unverified = new Set(deviceStore.unverifiedDeviceIds);
  return deviceStore.devices.filter(row => row.deviceId === row.normalizedId && !unverified.has(row.normalizedId)
    && (!deviceStore.remoteUnavailable || (row.configSource === "local" && row.temporaryConfig === true)));
});
const targetHint = computed(() => {
  if (target.value.state === "loading") return "正在核对设备清单…";
  if (target.value.state === "unselected" || target.value.state === "empty") return "尚未选择设备";
  return "无法核实指定设备，请刷新或重新选择";
});
const workbenchTarget = computed(() => ({ path: "/device/workbench", query: { deviceId: currentDevice.value?.normalizedId } }));
let requestId = 0;
let disposed = false;
const collectionLoading = ref(false);
const configSummaryError = ref("");
const collectionLastAttemptAt = ref<number | null>(null);
const configSummaryLastAttemptAt = ref<number | null>(null);
const configSummaryLastSuccessAt = ref<number | null>(null);
const configSummaryReadLoading = ref(false);
const protocolLastSuccessAt = ref<number | null>(null);

const configSummarySourceState = computed(() => configSummaryReadLoading.value ? "loading" : configSummaryError.value ? "error" : configSummary.value ? "ready" : "unknown");
const deviceSourceState = computed(() => {
  if (deviceStore.loading) return "loading";
  if (deviceStore.lastUpdatedAt > 0) {
    return deviceStore.error && deviceStore.lastUpdatedAt < (collectionLastAttemptAt.value ?? 0) ? "degraded" : deviceStore.devices.length ? "ready" : "empty";
  }
  return deviceStore.error ? "error" : "unknown";
});
const deviceSourceDetail = computed(() => deviceStore.error
  ? deviceStore.lastUpdatedAt >= (collectionLastAttemptAt.value ?? 0) && deviceStore.lastUpdatedAt > 0
    ? "配置库存已读取，但设备运行状态读取存在错误；库存不代表运行健康。"
    : "配置或运行来源读取存在错误；已知库存依据独立的配置列表成功时间。"
  : "设备与点位未知时不填零；配置摘要不可用时沿用已知库存回退。"
);
const protocolSourceState = computed(() => protocolStore.loading ? "loading" : protocolStore.error ? protocolStore.protocols.length ? "degraded" : "error" : protocolLastSuccessAt.value ? protocolStore.protocols.length ? "ready" : "empty" : "unknown");

const collectionError = computed(() => deviceStore.error || protocolStore.error || configSummaryError.value);
const collectionSummaryItems = computed(() => {
  const summary = configSummary.value;
  const stats = summary?.cacheStats;
  return [
    { label: "设备配置", value: formatSummaryCount(stats?.deviceCount ?? knownDeviceCount(), "台"), source: stats?.deviceCount != null ? "配置摘要" : knownDeviceCount() !== null ? "设备库存" : "" },
    { label: "点位总数", value: formatSummaryCount(stats?.pointCount ?? knownPointCount(), "个"), source: stats?.pointCount != null ? "配置摘要" : knownPointCount() !== null ? "设备库存" : "" },
    { label: "连接配置", value: formatSummaryCount(stats?.connectionCount, "个"), source: stats?.connectionCount != null ? "配置摘要" : "" },
    { label: "配置来源", value: summary?.serviceId ? "当前运行配置" : "未知", source: "" }
  ];
});
const protocolCountText = computed(() => {
  if (protocolStore.loading) return "协议加载中";
  if (protocolStore.error && protocolStore.protocols.length === 0) return "协议未知";
  if (protocolStore.error) return `上次已加载 ${protocolStore.protocols.length} 种协议`;
  if (!protocolLastSuccessAt.value) return protocolStore.protocols.length ? `已加载 ${protocolStore.protocols.length} 种协议（时间未知）` : "协议未知";
  return `${protocolStore.protocols.length} 种协议`;
});
const collectionDataContextText = computed(() => {
  if (configSummary.value?.cacheStats) return "";
  if (deviceStore.lastUpdatedAt > 0) return deviceStore.error ? "上次已加载的设备配置" : "设备配置列表";
  return collectionLoading.value ? "配置加载中" : "配置数据未知";
});

onMounted(async () => {
  await appStore.initialize();
  if (!disposed) await refreshCollectionContext();
});

watch(currentDevice, device => {
  if (device) deviceStore.selectDevice(device.normalizedId);
}, { immediate: true });
watch([() => appStore.serverUrl, () => appStore.token, () => appStore.hasCredential], () => {
  ++requestId;
  entryId.value = undefined;
  selectedProtocol.value = null;
  configSummary.value = null;
  configSummaryLastSuccessAt.value = null;
  protocolLastSuccessAt.value = null;
  if (appStore.initialized) void refreshCollectionContext();
}, { flush: "sync" });
onBeforeUnmount(() => { disposed = true; ++requestId; });

async function refreshCollectionContext() {
  const ticket = ++requestId;
  collectionLoading.value = true;
  collectionLastAttemptAt.value = Date.now();
  const expectedProtocolGeneration = protocolStore.refreshGeneration + 1;
  const previousProtocols = protocolStore.protocols;
  try {
    const results = await Promise.allSettled([
      deviceStore.refresh(),
      protocolStore.refresh(),
      loadConfigSummary(ticket)
    ]);
    if (ticket !== requestId) return;
    // Store 内部捕获错误；列表引用被本轮实际提交后才有成功证据，不以 fulfilled 盖章。
    if (results[1]?.status === "fulfilled" && protocolStore.refreshGeneration === expectedProtocolGeneration && protocolStore.protocols !== previousProtocols && !protocolStore.loading && !protocolStore.error) {
      protocolLastSuccessAt.value = Date.now();
    }
  } finally {
    if (ticket === requestId) collectionLoading.value = false;
  }
}

async function loadConfigSummary(ticket: number) {
  configSummaryLastAttemptAt.value = Date.now();
  configSummaryReadLoading.value = true;
  try {
    const summary = await getConfigSummary();
    if (ticket !== requestId) return;
    configSummary.value = summary;
    configSummaryLastSuccessAt.value = Date.now();
    configSummaryError.value = "";
  } catch (error) {
    if (ticket !== requestId) return;
    configSummary.value = null;
    configSummaryError.value = error instanceof Error ? error.message : "配置摘要加载失败";
  } finally {
    if (ticket === requestId) configSummaryReadLoading.value = false;
  }
}

function creationBlock(protocol: ProtocolSchema): string {
  if (protocolStore.loading) return "正在读取定义";
  if (protocolStore.error || !protocolLastSuccessAt.value) return "请先刷新协议定义";
  const code = protocol.protocol;
  if (!code || code !== code.trim() || protocolStore.protocols.filter(item => item.protocol === code).length !== 1) return "协议定义无效";
  if (protocol.implemented === false || protocol.implementationState === "UNSUPPORTED") return "暂不支持新增";
  if (protocol.implemented !== true) return "能力未确认";
  return "";
}

function openProtocolConfig(protocol: ProtocolSchema) {
  if (localEditorVisible.value || !protocolStore.protocols.includes(protocol) || creationBlock(protocol)) return;
  selectedProtocol.value = protocol;
  localEditorVisible.value = true;
}

// 保存、启动和首样本由编辑器分别展示；后台刷新不能关闭回执或替换编辑会话。
async function handleLocalSaved(deviceId: string, outcome: LocalSaveOutcome) {
  if (!deviceId || outcome?.kind !== "saved" || outcome.deviceId !== deviceId || !localEditorVisible.value || disposed) return;
  await refreshCollectionContext();
}

function protocolDefaultPort(protocol: ProtocolSchema): string {
  const record = asRecord(protocol);
  const fields = Array.isArray(record.connectionFields) ? record.connectionFields.map((item) => asRecord(item)) : [];
  const portField = fields.find((field) => field.name === "port");
  return String(valueOf(record, ["defaultPort"], valueOf(portField || {}, ["defaultValue"], "-")));
}

function protocolMode(protocol: ProtocolSchema): string {
  const record = asRecord(protocol);
  return String(valueOf(record, ["collectionMode", "triggerMode", "addressingMode", "collectorType"], "轮询/协议驱动"));
}

function protocolCapability(protocol: ProtocolSchema): string {
  if (protocol.implemented === false) return "不支持";
  switch (protocol.implementationState) {
    case "RUNTIME_DEPENDENT": return "依赖运行环境";
    case "EXPERIMENTAL": return "实验性";
    case "SUPPORTED": return "支持";
    case "UNSUPPORTED": return "不支持";
    default: return protocol.implemented ? "已实现" : "能力未知";
  }
}

function knownDeviceCount(): number | null {
  return deviceStore.lastUpdatedAt > 0 ? deviceStore.devices.length : null;
}

function knownPointCount(): number | null {
  return deviceStore.lastUpdatedAt > 0 ? knownInventoryPointCount(deviceStore.devices) : null;
}

function formatSummaryCount(value: number | null | undefined, unit: string): string {
  if (typeof value === "number" && Number.isFinite(value) && value >= 0) return `${value} ${unit}`;
  return collectionLoading.value ? "加载中" : "未知";
}

function asRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value) ? value as Record<string, unknown> : {};
}

function valueOf(value: unknown, keys: string[], fallback: unknown): unknown {
  const record = asRecord(value);
  for (const key of keys) {
    if (record[key] !== undefined && record[key] !== null) {
      return record[key];
    }
  }
  return fallback;
}

function prettyJson(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2);
}
</script>

<style scoped src="../../features/collection/styles/collection-view.css"></style>
