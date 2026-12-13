<template>
  <section class="exact-page diagnostic-view">
    <div class="section-heading diagnostic-heading">
      <div class="diagnostic-heading-copy">
        <div class="heading-title-line">
          <h1>系统诊断</h1>
          <span class="diagnostic-sampling-label">{{ loading ? '诊断中' : lastRefresh ? '诊断快照' : '尚未成功读取' }}</span>
        </div>

      </div>
      <div class="heading-actions">
        <RouterLink v-if="route.query.from === 'dashboard'" class="diagnostic-link" :to="{ path: '/dashboard', query: riskViewQuery(route.query) }">返回概览</RouterLink>
        <span class="diagnostic-refresh-time">{{ lastRefreshText }}</span>
        <button type="button" class="primary" :disabled="loading" @click="runDiagnostic">{{ loading ? '诊断中' : '运行完整诊断' }}</button>
        <button type="button" :disabled="exporting || (explicitTarget && !target.device)" @click="downloadDiagnosticPackage">{{ exporting ? '导出中' : '导出诊断包' }}</button>
      </div>
    </div>

    <div class="exact-page-body diagnostic-body">
      <section v-if="explicitTarget" class="exact-surface diagnostic-target" aria-labelledby="target-title">
        <div class="diagnostic-target-heading">
          <h2 id="target-title">排查设备：{{ target.device?.displayName || requestedLabel }}</h2>
          <span v-if="target.device && target.device.displayName !== requestedLabel">本地 ID：{{ requestedLabel }}</span>
          <RouterLink class="diagnostic-link" to="/diagnostic">切换到全局诊断</RouterLink>
        </div>
        <template v-if="target.device">
          <dl v-if="targetRuntime" class="diagnostic-target-data">
            <div><dt>生命周期 / 期望</dt><dd>{{ targetRuntime.lifecycle }} / {{ targetRuntime.desired }}</dd></div>
            <div><dt>传输 / 协议</dt><dd>{{ targetRuntime.transportProtocol }}</dd></div>
            <div><dt>采集健康</dt><dd>{{ targetRuntime.health }}</dd></div>
            <div><dt>最近有效数据</dt><dd>{{ targetRuntime.lastValid }}</dd></div>
          </dl>
          <p v-else class="diagnostic-message is-error" role="alert">设备运行快照不可用，当前状态未知。<span v-if="target.device.runtimeStale && target.device.runtime?.generatedAt">上次快照：{{ new Date(target.device.runtime.generatedAt).toLocaleString() }}</span></p>
          <p v-if="targetRuntime">{{ targetRuntime.points }}</p>
          <div class="diagnostic-target-actions">
            <button type="button" :disabled="checkingTarget" @click="checkTarget">{{ checkingTarget ? '正在核实…' : '查询单设备状态并检查是否运行' }}</button>
            <span role="status">{{ targetCheck }}</span>
            <RouterLink class="diagnostic-link" :to="{ path: '/log', query: { deviceId: target.device.normalizedId } }">打开日志</RouterLink>
            <RouterLink class="diagnostic-link" :to="{ path: '/realtime', query: { deviceId: target.device.normalizedId } }">实时数据</RouterLink>
            <RouterLink class="diagnostic-link" :to="{ path: '/device/workbench', query: { deviceId: target.device.normalizedId } }">设备工作台</RouterLink>
          </div>
          <details v-if="targetRuntime" class="exact-json-panel"><summary>单设备状态 JSON</summary><pre class="json-view" tabindex="0">{{ JSON.stringify(target.device.runtime, null, 2) }}</pre></details>
        </template>
        <p v-else class="diagnostic-message" :class="{ 'is-error': target.state !== 'loading' }" role="status">{{ targetNotice }}</p>
      </section>
      <p v-if="exportMessage" class="diagnostic-message" :class="{ 'is-error': exportMessageType === 'error' }" role="status">{{ exportMessage }}</p>
      <p v-if="error" class="diagnostic-message is-error" role="alert">{{ error }}</p>
      <p v-else-if="partialWarning" class="diagnostic-message" role="status">{{ partialWarning }}</p>

      <section class="exact-surface diagnostic-summary-surface">
        <div class="exact-surface-head diagnostic-panel-head"><h2>{{ explicitTarget ? '全局诊断上下文' : '诊断上下文' }}</h2><span>{{ diagnosticDeviceContextText }}</span></div>
        <div class="diagnostic-client-state"><strong title="仅表示本地初始化，不作为服务健康依据">{{ systemStatusText }}</strong></div>
        <div class="exact-diagnostic-cards diagnostic-summary-rail">
          <div v-for="item in diagnosticCards" :key="item.label" class="exact-diagnostic-card diagnostic-summary-item"><span>{{ item.label }}</span><strong>{{ item.value }}</strong><small v-if="item.sourceWarning" class="diagnostic-source-note">{{ item.sourceText }}</small><details v-else class="diagnostic-metric-source"><summary>来源</summary><small>{{ item.sourceText }}</small></details></div>
        </div>
        <details class="diagnostic-source-ledger">
          <summary>查看各来源读取状态与时间</summary>
          <OperationSourceStatus v-for="(source, key) in diagnosticSources" :key="key" :state="diagnosticSourceState(source, loading)" :source="source.label" :last-attempt-at="source.lastAttemptAt" :last-success-at="source.lastSuccessAt" :detail="diagnosticSourceDetail(source)" />
        </details>

      </section>

      <div class="diagnostic-workbench" :class="{ 'has-target': explicitTarget }">
      <div class="diagnostic-primary">
      <section class="exact-surface diagnostic-risk-surface" aria-labelledby="diagnostic-risk-title">
        <div class="exact-surface-head diagnostic-panel-head"><h2 id="diagnostic-risk-title">优先关注</h2></div>
        <div class="diagnostic-risk-counts" aria-label="诊断项严重性分布">
          <span class="is-error">异常 <strong>{{ diagnosticRiskCounts.abnormal }}</strong> 项</span>
          <span class="is-warning">警告 <strong>{{ diagnosticRiskCounts.warning }}</strong> 项</span>
          <span class="is-unknown">未知 <strong>{{ diagnosticRiskCounts.unknown }}</strong> 项</span>
          <span>正常 / 未启用 <strong>{{ diagnosticRiskCounts.normal }}</strong> 项</span>
        </div>
        <div v-if="priorityRow" class="diagnostic-priority" :class="priorityRow.tone">
          <div class="diagnostic-priority-copy">
            <p><span class="status-badge" :class="priorityRow.tone">{{ priorityRow.status }}</span><span v-if="priorityRow.readFailed" class="status-badge is-error">来源读取失败</span><strong>{{ priorityRow.name }}</strong></p>
            <p>{{ priorityRow.readFailed ? '先恢复对应来源读取；未读取项不作健康判断。' : priorityRow.reason }}</p>
            <p v-if="priorityRow.readFailed" class="diagnostic-source-note">来源：{{ diagnosticRowSourceNames(priorityRow.sourceKeys) }}</p>
          </div>
          <div class="diagnostic-recovery-actions">
            <button type="button" @click="focusDiagnosticRow(priorityRow.id)">查看该项</button>
            <button type="button" :disabled="loading" @click="runDiagnostic">重试完整诊断</button>
          </div>
        </div>
        <p v-else class="diagnostic-summary-note">未发现已知异常，不代表全部业务健康。</p>
      </section>

      <section class="exact-table-card diagnostic-rows-table">
        <div class="exact-table-title diagnostic-panel-head"><h2 id="diagnostic-rows-title">诊断项与读取来源</h2><span>{{ diagnosticRows.length }} 项</span></div>
        <div class="diagnostic-table-scroll" tabindex="0" role="region" aria-labelledby="diagnostic-rows-title">
          <table class="diagnostic-check-table">
            <colgroup><col class="diagnostic-col-name"><col class="diagnostic-col-status"><col class="diagnostic-col-current"><col class="diagnostic-col-advice"></colgroup>
            <thead><tr><th scope="col">诊断项</th><th scope="col">状态</th><th scope="col">当前值</th><th scope="col">处理建议</th></tr></thead>
            <tbody>
              <tr v-for="row in diagnosticRows" :id="row.id" :key="row.id" tabindex="-1">
                <td>{{ row.name }}</td>
                <td><span v-if="row.readFailed" class="status-badge is-error">来源读取失败</span><span class="status-badge" :class="row.tone">{{ row.status }}</span><small v-if="row.retained" class="diagnostic-source-note">上次成功数据</small></td>
                <td>
                  {{ row.current }}
                  <details class="diagnostic-row-source">
                    <summary>读取时间与详情</summary>
                    <p class="diagnostic-row-reason">{{ row.reason }}</p>
                    <OperationSourceStatus v-for="key in row.sourceKeys" :key="key" :state="diagnosticSourceState(diagnosticSources[key], loading)" :source="diagnosticSources[key].label" :last-attempt-at="diagnosticSources[key].lastAttemptAt" :last-success-at="diagnosticSources[key].lastSuccessAt" :detail="diagnosticSourceDetail(diagnosticSources[key])" />
                  </details>
                </td>
                <td>{{ row.readFailed ? '查看来源详情，再重试完整诊断。' : row.suggestion }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>


      <DiagnosticDetailPanel
        :cache-metrics="cacheMetrics"
        :device-metrics="deviceConnectionMetrics"
        :performance-metrics="performanceDetail"
        :exception-stats="exceptionStats"
        :storage-metrics="storageMetrics"
        :pipeline-metrics="pipelineMetrics"
        :sources="diagnosticSources"
        :loading="loading"
        @retry="runDiagnostic"
      />

      <details class="exact-json-panel diagnostic-raw-panel">
        <summary>查看原始诊断 JSON</summary>
        <pre class="json-view" tabindex="0" aria-label="完整原始诊断 JSON">{{ prettyJson(diagnosticRaw) }}</pre>
      </details>
      </div>

      <aside v-if="!explicitTarget" class="diagnostic-aside" aria-labelledby="diagnostic-device-title">
      <section class="exact-surface diagnostic-device-context">
        <div class="exact-surface-head diagnostic-panel-head"><h2 id="diagnostic-device-title">所选设备运行态</h2></div>
        <p>{{ diagnosticDeviceContextText }}</p>

      </section>
      <OperationSourceStatus :compact="!deviceStore.error" :state="deviceStore.loading ? 'loading' : deviceStore.lastUpdatedAt ? 'ready' : deviceStore.error ? 'error' : 'unknown'" source="设备配置列表" :last-success-at="deviceStore.lastUpdatedAt || null" :detail="deviceStore.error ? '设备上下文部分不可用；配置列表的成功时间不代表运行快照成功。' : '配置、运行快照与单设备状态独立读取。'">
        <button type="button" :disabled="loading" @click="runDiagnostic">重试完整诊断</button>
      </OperationSourceStatus>
      <DeviceRuntimePanel
        :devices="deviceStore.devices"
        :selected-device-id="deviceStore.selectedDeviceId"
        :inventory-count="deviceStore.lastUpdatedAt > 0 ? deviceStore.devices.length : null"
        @select-device="selectDevice"
      />
      </aside>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { useRoute } from "vue-router";

import { getConfigSummary } from "@/api/config.api";
import { getRecentAlarms } from "@/api/data.api";
import { isDeviceRunning } from "@/api/device.api";
import { riskViewQuery } from "@/features/dashboard/utils/device-risk-summary";
import { resolveOperationTarget, type DeviceCatalogState } from "@/features/device/utils/resolve-operation-target";
import { runtimePresentation } from "@/features/diagnostic/utils/device-runtime-utils";
import {
  getCacheMetrics,
  getCloudReportMetrics,
  getCollectorPerformance,
  getDeviceConnectionMetrics,
  getExceptionStats,
  getPerformanceDetail,
  getPipelineBackpressure,
  getRuntimeStatus,
  getStorageMetrics,
  getSystemResources
} from "@/api/monitor.api";
import { getOpsLogs, normalizeLogRows } from "@/api/ops.api";
import DiagnosticDetailPanel from "@/features/diagnostic/components/DiagnosticDetailPanel.vue";
import DeviceRuntimePanel from "@/features/diagnostic/components/DeviceRuntimePanel.vue";
import OperationSourceStatus from "@/components/ui/OperationSourceStatus.vue";
import {
  buildDisplayDiagnosticRows, createDiagnosticSources, diagnosticField, diagnosticNumber, diagnosticRecord,
  diagnosticSourceDetail, diagnosticSourceStamp, diagnosticSourceState, hasDiagnosticNumber
} from "@/features/operations/diagnostic-presentation";
import type { DiagnosticSourceKey } from "@/features/operations/diagnostic-presentation";
import { knownInventoryPointCount } from "@/features/operations/inventory-presentation";
import {
  buildDiagnosticCards,
  buildDiagnosticExportWarning,
  buildDiagnosticPartialWarning,
  buildDiagnosticRaw,
  buildDiagnosticRows,
  buildDiagnosticRuntimeSummary,
  buildResourceSummary,
  hasDiagnosticData
} from "@/features/diagnostic/utils/diagnostic-utils";
import { normalizeAlarmHistoryRows } from "@/features/alarm/utils/alarm-history-utils";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import type { AlarmRow, LogRow } from "@/types/monitor";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const route = useRoute();

// 指定目标与全局面板分开：后者会自动查询默认选中项，不能用于核实深链接。
const explicitTarget = computed(() => route.query.deviceId !== undefined || route.query.from === "dashboard");
const requestedLabel = computed(() => typeof route.query.deviceId === "string" && route.query.deviceId.trim() ? route.query.deviceId : "无效的本地 ID");
const catalogRead = ref<DeviceCatalogState>("loading");
const target = computed(() => resolveOperationTarget(
  route.query.deviceId, catalogRead.value === "ready" ? deviceStore.catalogState : catalogRead.value,
  deviceStore.devices, deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable
));
const targetNotice = computed(() => {
  switch (target.value.state) {
    case "loading": return "正在核实指定设备…";
    case "unselected":
    case "invalid": return "设备链接无效，请指定唯一的本地设备 ID。";
    case "failed": return "设备清单读取失败或来源不完整，无法核实指定设备。请重试完整诊断。";
    case "empty": return "本次清单没有设备，未改选其他设备。";
    case "missing": return "指定设备已不在当前清单，未改选其他设备。";
    default: return "指定设备身份不唯一或尚未核实，请重试完整诊断。";
  }
});
const targetRuntime = computed(() => {
  const device = target.value.device;
  if (!device || device.runtimeStale || device.runtimeError || device.runtime?.deviceId !== device.normalizedId) return null;
  return runtimePresentation(device.runtime);
});
const checkingTarget = ref(false);
const targetCheck = ref("");
let contextVersion = 0;
let diagnosticVersion = 0;

const runtimeStatus = ref<unknown>({});
const systemResource = ref<unknown>({});
const reportMetrics = ref<unknown>({});
const configSummary = ref<unknown>({});
const cacheMetrics = ref<unknown>({});
const deviceConnectionMetrics = ref<unknown>({});
const collectorPerformance = ref<unknown>({});
const exceptionStats = ref<unknown>({});
const storageMetrics = ref<unknown>({});
const performanceDetail = ref<unknown>({});
const pipelineMetrics = ref<unknown>({});
const diagnosticRaw = ref<unknown>({});
const loading = ref(false);
const exporting = ref(false);
const error = ref("");
const partialWarning = ref("");
const exportMessage = ref("");
const exportMessageType = ref<"success" | "warning" | "error">("success");
const lastRefresh = ref<Date | null>(null);

type DiagnosticSnapshotKey = DiagnosticSourceKey;
const diagnosticSources = ref(createDiagnosticSources());

const systemStatusText = computed(() => appStore.initialized ? "客户端就绪" : "初始化中");
const resourceSummary = computed(() => buildResourceSummary({
  systemResource: systemResource.value,
  reportMetrics: reportMetrics.value,
  performanceDetail: performanceDetail.value
}));
const diagnosticCards = computed(() => {
  const cards = buildDiagnosticCards({
    systemResource: systemResource.value,
    configSummary: configSummary.value,
    deviceConnectionMetrics: deviceConnectionMetrics.value,
    cacheMetrics: cacheMetrics.value,
    runtimeStatus: runtimeStatus.value,
    exceptionStats: exceptionStats.value,
    pipelineMetrics: pipelineMetrics.value,
    devices: deviceStore.devices,
    onlineCount: deviceStore.onlineCount,
    totalPointCount: deviceStore.totalPointCount
  });
  const unknownText = loading.value ? "加载中" : "未知";
  return cards.map((card) => {
    const stats = diagnosticRecord(diagnosticRecord(configSummary.value).cacheStats);
    let known: boolean;
    let valueText = card.value;
    let sourceText: string;
    let sourceWarning: boolean;
    if (card.label === "设备配置总数" || card.label === "点位总数") {
      const key = card.label === "设备配置总数" ? "deviceCount" : "pointCount";
      const fromSummary = Boolean(diagnosticSources.value.configSummary.lastSuccessAt) && hasDiagnosticNumber(stats, [key]);
      known = fromSummary || hasKnownInventoryCount(key);
      if (!fromSummary && known) valueText = key === "deviceCount" ? `${deviceStore.devices.length} 台` : `${deviceStore.totalPointCount} 个`;
      sourceText = fromSummary ? diagnosticSourceStamp(diagnosticSources.value.configSummary) : deviceStore.lastUpdatedAt ? `设备配置列表接口 · 最后成功 ${new Date(deviceStore.lastUpdatedAt).toLocaleString("zh-CN", { hour12: false })}${deviceStore.error ? " · 设备上下文部分不可用" : ""}` : "设备配置列表 / 配置摘要 · 尚未成功读取";
      sourceWarning = fromSummary ? diagnosticSources.value.configSummary.failed : Boolean(deviceStore.error) || !deviceStore.lastUpdatedAt;
    } else {
      const cacheKeys = ["totalHitRate", "cacheHitRatio", "hitRatio", "cacheHitRate"];
      const cacheSource = diagnosticField(cacheMetrics.value, cacheKeys) !== undefined ? "cacheMetrics" : "runtimeStatus";
      const key = card.label === "系统运行时间" ? "systemResource" : card.label === "活跃连接" ? "deviceConnectionMetrics" : card.label === "异常统计" ? "exceptionStats" : cacheSource;
      const fields = card.label === "系统运行时间" ? ["uptimeMillis", "uptime"] : card.label === "活跃连接" ? ["activeConnections", "connectedCount", "onlineCount"] : card.label === "异常统计" ? ["totalExceptions", "totalCount", "exceptionCount", "errorCount"] : key === "runtimeStatus" ? ["cacheHitRatio", "hitRatio", "cacheHitRate"] : cacheKeys;
      const value = key === "systemResource" ? systemResource.value : key === "deviceConnectionMetrics" ? deviceConnectionMetrics.value : key === "exceptionStats" ? exceptionStats.value : key === "cacheMetrics" ? cacheMetrics.value : runtimeStatus.value;
      known = Boolean(diagnosticSources.value[key].lastSuccessAt) && hasDiagnosticNumber(value, fields);
      sourceText = diagnosticSourceStamp(diagnosticSources.value[key]);
      sourceWarning = diagnosticSources.value[key].failed || !diagnosticSources.value[key].lastSuccessAt;
    }
    return { ...card, value: known ? valueText : unknownText, sourceText, sourceWarning: sourceWarning || !known };
  });
});
const diagnosticBaseRows = computed(() => buildDiagnosticRows({
  appInitialized: appStore.initialized,
  systemStatusText: systemStatusText.value,
  resourceSummary: resourceSummary.value,
  runtimeStatus: runtimeStatus.value,
  cacheMetrics: cacheMetrics.value,
  deviceConnectionMetrics: deviceConnectionMetrics.value,
  performanceDetail: performanceDetail.value,
  storageMetrics: storageMetrics.value,
  exceptionStats: exceptionStats.value,
  reportMetrics: reportMetrics.value,
  pipelineMetrics: pipelineMetrics.value,
  devices: deviceStore.devices,
  onlineCount: deviceStore.onlineCount
}));
const diagnosticRows = computed(() => buildDisplayDiagnosticRows({
  rows: diagnosticBaseRows.value,
  sources: diagnosticSources.value,
  resourceSummary: resourceSummary.value,
  values: {
    runtimeStatus: runtimeStatus.value, systemResource: systemResource.value, reportMetrics: reportMetrics.value,
    configSummary: configSummary.value, cacheMetrics: cacheMetrics.value, deviceConnectionMetrics: deviceConnectionMetrics.value,
    collectorPerformance: collectorPerformance.value, exceptionStats: exceptionStats.value, storageMetrics: storageMetrics.value,
    performanceDetail: performanceDetail.value, pipelineMetrics: pipelineMetrics.value
  }
}));
const diagnosticRiskCounts = computed(() => ({
  abnormal: diagnosticRows.value.filter((row) => row.status === "异常").length,
  warning: diagnosticRows.value.filter((row) => row.status === "警告").length,
  unknown: diagnosticRows.value.filter((row) => row.status === "未知").length,
  normal: diagnosticRows.value.filter((row) => row.status === "正常" || row.status === "未启用").length
}));
const priorityRow = computed(() => diagnosticRows.value.find((row) => row.status !== "正常" && row.status !== "未启用"));
function diagnosticRowSourceNames(keys: DiagnosticSourceKey[]): string {
  return keys.map((key) => diagnosticSources.value[key].label).join("、");
}
const lastRefreshText = computed(() => lastRefresh.value ? `本轮诊断结束 ${lastRefresh.value.toLocaleString("zh-CN", { hour12: false })}` : "本轮尚未结束");
const diagnosticDeviceContextText = computed(() => {
  if (deviceStore.lastUpdatedAt > 0) {
    const prefix = deviceStore.error ? "上次已加载：" : "设备上下文：";
    return `${prefix}${deviceStore.devices.length} 台设备，${hasKnownInventoryCount("pointCount") ? `${deviceStore.totalPointCount} 个点位` : "点位数量未知"}`;
  }
  return deviceStore.loading ? "设备上下文加载中" : "设备上下文未知";
});

function focusDiagnosticRow(id: string) {
  const row = document.getElementById(id);
  row?.scrollIntoView({ block: "nearest", inline: "nearest" });
  row?.focus({ preventScroll: true });
}

function hasKnownInventoryCount(key: "deviceCount" | "pointCount"): boolean {
  if (deviceStore.lastUpdatedAt > 0) {
    if (key === "deviceCount") return true;
    return knownInventoryPointCount(deviceStore.devices) !== null;
  }
  if (!diagnosticSources.value.configSummary.lastSuccessAt) return false;
  const summary = configSummary.value;
  if (!summary || typeof summary !== "object" || !("cacheStats" in summary)) return false;
  const stats = summary.cacheStats;
  if (!stats || typeof stats !== "object") return false;
  const value = key === "deviceCount" ? ("deviceCount" in stats ? stats.deviceCount : null) : ("pointCount" in stats ? stats.pointCount : null);
  return diagnosticNumber(value) !== null;
}

async function loadDiagnostic() {
  const version = ++diagnosticVersion;
  loading.value = true;
  catalogRead.value = "loading";
  error.value = "";
  partialWarning.value = "";
  const failures: string[] = [];
  try {
    try {
      await appStore.initialize();
    } catch {
      failures.push("应用服务");
    }

    if (version !== diagnosticVersion) return;
    const requests: Array<{ key: DiagnosticSnapshotKey; label: string; run: () => Promise<unknown> }> = [
      { key: "runtimeStatus", label: "运行状态", run: getRuntimeStatus },
      { key: "systemResource", label: "系统资源", run: getSystemResources },
      { key: "reportMetrics", label: "云端上报", run: getCloudReportMetrics },
      { key: "configSummary", label: "配置摘要", run: getConfigSummary },
      { key: "cacheMetrics", label: "缓存服务", run: getCacheMetrics },
      { key: "deviceConnectionMetrics", label: "设备连接", run: getDeviceConnectionMetrics },
      { key: "collectorPerformance", label: "采集性能", run: getCollectorPerformance },
      { key: "exceptionStats", label: "异常统计", run: getExceptionStats },
      { key: "storageMetrics", label: "历史存储", run: getStorageMetrics },
      { key: "performanceDetail", label: "性能详情", run: getPerformanceDetail },
      { key: "pipelineMetrics", label: "管线背压", run: getPipelineBackpressure }
    ];
    requests.forEach((request) => { diagnosticSources.value[request.key].lastAttemptAt = Date.now(); });
    const catalog = deviceStore.refresh().then(() => {
      if (version === diagnosticVersion) catalogRead.value = "ready";
    }, (reason: unknown) => {
      if (version === diagnosticVersion) catalogRead.value = "failed";
      throw reason;
    });
    const [deviceResult, ...metricResults] = await Promise.allSettled([catalog, ...requests.map((request) => request.run())]);
    if (version !== diagnosticVersion) return;

    if (deviceResult.status === "rejected" || deviceStore.error) {
      failures.push("设备列表");
    }
    metricResults.forEach((result, index) => {
      const request = requests[index];
      if (result.status === "fulfilled") {
        applyDiagnosticValue(request.key, result.value);
        diagnosticSources.value[request.key].lastSuccessAt = Date.now();
        diagnosticSources.value[request.key].failed = false;
        return;
      }
      diagnosticSources.value[request.key].failed = true;
      failures.push(request.label);
    });
    diagnosticRaw.value = buildCurrentDiagnosticRaw();
    lastRefresh.value = new Date();
    if (failures.length) {
      partialWarning.value = buildDiagnosticPartialWarning(failures);
    }
    if (metricResults.every((result) => result.status === "rejected") && deviceStore.error) {
      error.value = "诊断读取失败，请检查接口访问权限或连接";
    }
  } finally {
    if (version === diagnosticVersion) loading.value = false;
  }
}

async function runDiagnostic() {
  await loadDiagnostic();
}

async function downloadDiagnosticPackage() {
  const selectedDevice = explicitTarget.value ? target.value.device : deviceStore.selectedDevice;
  if (explicitTarget.value && !selectedDevice) return;
  const targetDeviceId = selectedDevice?.normalizedId || "all-devices";
  const version = contextVersion;
  exporting.value = true;
  exportMessage.value = "";
  try {
    const [alarmSample, logSample] = await Promise.all([loadDiagnosticAlarmSample(), loadDiagnosticLogSample()]);
    if (version !== contextVersion) return;
    const sampleWarning = buildDiagnosticExportWarning([
      { label: "最近告警", value: alarmSample.rows, failed: alarmSample.failed },
      { label: "最近日志", value: logSample.rows, failed: logSample.failed }
    ]);
    const payload = {
      generatedAt: new Date().toISOString(),
      selectedDeviceId: targetDeviceId,
      selectedDevice,
      overview: diagnosticRaw.value,
      alarms: alarmSample.rows,
      logs: logSample.rows,
      warnings: sampleWarning ? [sampleWarning] : [],
      runtimeSummary: buildDiagnosticRuntimeSummary({
        devices: deviceStore.devices,
        onlineCount: deviceStore.onlineCount,
        reportMetrics: reportMetrics.value
      })
    };
    const blob = new Blob([JSON.stringify(payload, null, 2)], { type: "application/json;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = `collector-diagnostic-${new Date().toISOString().replace(/[:.]/g, "-")}.json`;
    anchor.click();
    URL.revokeObjectURL(url);
    exportMessageType.value = sampleWarning ? "warning" : "success";
    exportMessage.value = sampleWarning ? `设备 ${targetDeviceId} 诊断包已生成；${sampleWarning}` : `设备 ${targetDeviceId} 诊断包已生成`;
    if (sampleWarning) {
      ElMessage.warning(exportMessage.value);
    } else {
      ElMessage.success(exportMessage.value);
    }
  } catch (caught) {
    if (version !== contextVersion) return;
    const message = caught instanceof Error ? caught.message : "诊断包导出失败";
    exportMessageType.value = "error";
    exportMessage.value = `设备 ${targetDeviceId} 诊断包导出失败：${message}`;
    ElMessage.error(exportMessage.value);
  } finally {
    if (version === contextVersion) exporting.value = false;
  }
}

async function loadDiagnosticLogSample(): Promise<{ rows: LogRow[]; failed: boolean }> {
  try {
    return { rows: normalizeLogRows(await getOpsLogs({ limit: 50 })), failed: false };
  } catch {
    return { rows: [], failed: true };
  }
}

async function loadDiagnosticAlarmSample(): Promise<{ rows: AlarmRow[]; failed: boolean }> {
  try {
    return { rows: normalizeAlarmHistoryRows(await getRecentAlarms({ limit: 20 })), failed: false };
  } catch {
    return { rows: [], failed: true };
  }
}

function buildCurrentDiagnosticRaw(): Record<string, unknown> {
  return buildDiagnosticRaw({
    runtimeStatus: runtimeStatus.value,
    systemResource: systemResource.value,
    deviceConnectionMetrics: deviceConnectionMetrics.value,
    cacheMetrics: cacheMetrics.value,
    collectorPerformance: collectorPerformance.value,
    performanceDetail: performanceDetail.value,
    exceptionStats: exceptionStats.value,
    storageMetrics: storageMetrics.value,
    reportMetrics: reportMetrics.value,
    pipelineMetrics: pipelineMetrics.value,
    configSummary: configSummary.value
  });
}

function applyDiagnosticValue(key: DiagnosticSnapshotKey, value: unknown) {
  const setters: Record<DiagnosticSnapshotKey, (nextValue: unknown) => void> = {
    runtimeStatus: (nextValue) => { runtimeStatus.value = nextValue; },
    systemResource: (nextValue) => { systemResource.value = nextValue; },
    reportMetrics: (nextValue) => { reportMetrics.value = nextValue; },
    configSummary: (nextValue) => { configSummary.value = nextValue; },
    cacheMetrics: (nextValue) => { cacheMetrics.value = nextValue; },
    deviceConnectionMetrics: (nextValue) => { deviceConnectionMetrics.value = nextValue; },
    collectorPerformance: (nextValue) => { collectorPerformance.value = nextValue; },
    exceptionStats: (nextValue) => { exceptionStats.value = nextValue; },
    storageMetrics: (nextValue) => { storageMetrics.value = nextValue; },
    performanceDetail: (nextValue) => { performanceDetail.value = nextValue; },
    pipelineMetrics: (nextValue) => { pipelineMetrics.value = nextValue; }
  };
  setters[key](value);
}

function selectDevice(deviceId: string) {
  if (deviceId) {
    deviceStore.selectDevice(deviceId);
  }
}

async function checkTarget() {
  const id = target.value.device?.normalizedId;
  if (!id || checkingTarget.value) return;
  const version = contextVersion;
  checkingTarget.value = true;
  targetCheck.value = "";
  const [snapshot, flag] = await Promise.allSettled([deviceStore.refreshRuntime(id), isDeviceRunning(id)]);
  if (version !== contextVersion) return;
  const snapshotNote = snapshot.status === "rejected" || snapshot.value ? "运行快照读取失败；" : "";
  const flagNote = flag.status === "rejected" ? "运行标记读取失败，是否运行未知" : flag.value ? "正在运行" : "未运行";
  targetCheck.value = `${id}：${snapshotNote}${flagNote}`;
  checkingTarget.value = false;
}

function prettyJson(value: unknown): string {
  return JSON.stringify(hasDiagnosticData(value) ? value : buildCurrentDiagnosticRaw(), null, 2);
}

function invalidateTarget() {
  contextVersion++;
  checkingTarget.value = false;
  targetCheck.value = "";
  exporting.value = false;
  exportMessage.value = "";
}

watch([explicitTarget, () => route.query.deviceId, () => explicitTarget.value ? target.value.device?.normalizedId : deviceStore.selectedDeviceId], invalidateTarget, { flush: "sync" });
watch([() => appStore.serverUrl, () => appStore.hasCredential], () => {
  if (!appStore.initialized) return;
  diagnosticVersion++;
  catalogRead.value = "failed";
  loading.value = false;
  invalidateTarget();
}, { flush: "sync" });
onBeforeUnmount(() => {
  diagnosticVersion++;
  invalidateTarget();
});

onMounted(() => {
  void runDiagnostic();
});
</script>

<style scoped src="@/features/diagnostic/styles/diagnostic-view.css"></style>
