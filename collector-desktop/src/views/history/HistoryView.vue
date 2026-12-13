<template>
  <section class="exact-page history-view">
    <header class="history-heading">
      <div>
        <div class="history-title-line">
          <h1>历史趋势</h1>
          <button v-if="fromRealtime" type="button" class="history-button" @click="router.back()">返回实时数据</button>
        </div>
      </div>
      <div class="history-heading-meta">
        <span>已加载结果</span>
        <span class="history-heading-count">{{ historyPresentation.recordCount }} 条</span>
        <span aria-hidden="true">·</span>
        <span>对比成功 {{ loadedHistoryContext ? successfulCompareRefs.length : '—' }} 个点位</span>
        <span class="history-badge" :class="{ 'is-warning': Boolean(historyError || historyPartialWarning) }">
          {{ historyPresentation.stateLabel }}
        </span>
      </div>
    </header>

    <div class="history-page-body">
      <section class="history-panel history-query-panel" aria-label="历史查询条件">
        <div class="history-query-head">
          <h2>查询条件</h2>
          <span v-if="!initialized || pointsLoading" role="status">{{ initialized ? '正在读取点位清单' : '正在核实设备' }}</span>
          <span v-else-if="pointRef">{{ historyDraftChanged || !loadedHistoryContext ? '已选未查' : '与已加载条件一致' }} · 对比 {{ comparePointRefs.length }} 个</span>
        </div>
        <div class="history-query-fields">
          <label class="history-field">
            <span>设备</span>
            <select v-model="deviceId" :disabled="!initialized" @change="handleDeviceChange">
              <option value="">选择设备</option>
              <option v-for="device in devices" :key="device.normalizedId" :value="device.normalizedId">
                {{ device.displayName }} · {{ device.normalizedId }}
              </option>
            </select>
          </label>
          <HistoryPointPicker :key="`main-${pickerGeneration}`" :device-id="deviceId" :options="pointOptions" :main="pointRef"
            :selected="comparePointRefs" @select="selectMainPoint" />
          <label class="history-field">
            <span>开始</span>
            <input v-model="startTime" type="datetime-local" title="开始时间" @input="usesDefaultTimeWindow = false; cancelHistoryQuery()" />
          </label>
          <label class="history-field">
            <span>结束</span>
            <input v-model="endTime" type="datetime-local" title="结束时间" @input="usesDefaultTimeWindow = false; cancelHistoryQuery()" />
          </label>
          <label class="history-field history-limit">
            <span>条数</span>
            <input v-model.number="limit" type="number" min="10" max="2000" step="10" title="最大条数" @input="cancelHistoryQuery" />
          </label>
          <div class="history-query-actions">
            <button type="button" class="history-button primary" :disabled="historyQueryDisabled || !deviceId || !pointRef" @click="loadHistory">查询历史</button>
            <button type="button" class="history-button" :disabled="loading || !canExportHistory" @click="downloadHistory">导出趋势</button>
          </div>
        </div>
        <HistoryPointPicker :key="`compare-${pickerGeneration}`" compare :device-id="deviceId" :options="pointOptions"
          :main="pointRef" :selected="comparePointRefs" @change="selectComparePoints" />
      </section>

      <el-alert v-if="targetError" class="history-notice" :title="targetError" type="warning" :closable="false" />
      <el-alert v-if="historyCapabilityMessage" class="history-notice" :title="historyCapabilityMessage" type="warning" :closable="false" />
      <el-alert v-if="historyReadStatusText" class="history-notice" :title="historyReadStatusText" :type="historyReadStatusType" :closable="false" />
      <el-alert v-if="historyDraftStatusText" class="history-notice" :title="historyDraftStatusText" type="info" :closable="false" />
      <el-alert v-if="historyPartialWarning" class="history-notice" :title="historyPartialWarning" type="warning" :closable="false" />

      <div class="history-workspace">
      <div v-if="historySummaryCards.length" class="history-primary-summary" aria-label="历史查询主摘要">
        <article v-for="card in historySummaryCards.slice(0, 3)" :key="card.label">
          <span>{{ card.label }}</span>
          <strong :title="historyPresentation.hasResult ? card.value : historyPresentation.stateLabel">{{ historyPresentation.hasResult ? card.value : '—' }}</strong>
          <small v-if="historyPresentation.hasResult && card.detail">{{ card.detail }}</small>
        </article>
      </div>
      <div class="history-trend-grid">
        <section class="history-panel history-curve-panel">
          <div class="history-panel-head">
            <div>
              <h2>点位历史曲线</h2>
              <p class="history-chart-note">按样本序号，横向位置不代表相同时间</p>
            </div>
            <span>{{ historyResultPointLabel }}</span>
          </div>
          <p v-if="unitWarning" class="history-compare-note" role="note">{{ unitWarning }}</p>
          <div v-if="historyChartPresentation" class="history-chart-wrap">
            <div class="history-chart-caption"><span>原始数值 · 不换算单位</span><span>各曲线分别按事件时间升序排列</span></div>
            <svg class="history-chart-svg" viewBox="0 0 780 320" role="img" aria-label="主点位与对比点位历史折线，按各自样本序号排列，使用统一原始数值轴">
              <g class="history-chart-grid">
                <path d="M64 56H744M64 107H744M64 158H744M64 209H744M64 260H744" />
                <line v-for="tick in historyChartPresentation.sampleTicks" :key="tick.index" :x1="tick.x" y1="56" :x2="tick.x" y2="260" class="history-chart-grid-vertical" />
              </g>
              <g class="history-chart-value-labels">
                <text v-for="tick in historyChartPresentation.valueTicks" :key="tick.y" x="50" :y="tick.y + 4" text-anchor="end" :textLength="tick.label.length > 8 ? 48 : undefined" lengthAdjust="spacingAndGlyphs">
                  <title>{{ tick.value }}</title>{{ tick.label }}
                </text>
              </g>
              <g class="history-chart-sample-labels">
                <text v-for="tick in historyChartPresentation.sampleTicks" :key="tick.index" :x="tick.x" y="290" text-anchor="middle">{{ tick.label }}</text>
              </g>
              <svg x="64" y="30.5" width="680" height="255" viewBox="0 0 100 40" preserveAspectRatio="none" class="history-chart-curves">
                <polyline
                  v-for="(series, index) in historySeries"
                  :key="series.key"
                  :points="series.points"
                  fill="none"
                  :stroke="series.color"
                  :stroke-dasharray="index ? '6 4' : undefined"
                  stroke-width="2.5"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                  vector-effect="non-scaling-stroke"
                />
              </svg>
            </svg>
          </div>
          <div v-else class="history-chart-empty">
            <strong>{{ historyPresentation.chartEmptyTitle }}</strong>
            <p>{{ historyPresentation.chartEmptyDetail }}</p>
          </div>
          <div v-if="historyPresentation.hasResult" class="history-legend" aria-label="当前曲线">
            <span v-for="(series, index) in historySeries" :key="series.key">
              <i :class="{ 'is-compare': index > 0 }" :style="{ color: series.color }"></i>
              {{ index ? '对比' : '主点' }} · {{ series.label }} <b>{{ series.latestText }} {{ series.unit || '单位未知' }}</b>
            </span>
          </div>
          <p v-if="failedComparePointRefs.length" class="history-compare-note">对比失败 {{ failedComparePointRefs.length }} 个：{{ failedComparePointRefs.map(pointLabelOf).join('、') }}。未计入曲线及样本统计。</p>
          <div class="history-stat-row">
            <span>主曲线记录数 <b>{{ historyPresentation.recordCount }}</b></span>
            <span>对比成功 <b>{{ loadedHistoryContext ? successfulCompareRefs.length : '—' }}</b></span>
            <span>最小值 <b>{{ historyMin }}</b></span>
            <span>最大值 <b>{{ historyMax }}</b></span>
            <span>最新值 <b>{{ historyLatest }}</b></span>
          </div>
          <HistorySampleDetails v-if="historySeries.length" :series="historySeries" />
        </section>

      </div>

      <details v-if="historySummaryCards.length" class="history-summary-details">
        <summary>补充查询摘要</summary>
      <div class="history-summary">
        <article v-for="card in historySummaryCards" :key="card.label" :class="{ 'history-time-range': card.label === '时间范围', 'history-value-range': card.label === '数值范围' }">
          <span>{{ card.label }}</span>
          <strong :title="historyPresentation.hasResult || card.label === '时间范围' ? card.value : historyPresentation.stateLabel">
            {{ historyPresentation.hasResult || card.label === '时间范围' ? card.value : '—' }}
          </strong>
          <small v-if="(historyPresentation.hasResult || card.label === '时间范围') && card.detail">{{ card.detail }}</small>
        </article>
      </div>
      </details>

      <div class="history-context-grid">
        <section class="history-panel history-query-context">
          <div class="history-panel-head"><h2>查询上下文</h2><span>已加载结果</span></div>
          <dl class="history-context-list">
            <div><dt>设备</dt><dd :title="historyResultDeviceId">{{ historyResultDeviceLabel }}</dd></div>
            <div><dt>主点位</dt><dd :title="loadedPointRef">{{ historyResultPointLabel || loadedPointRef || '尚未查询' }}</dd></div>
            <div><dt>时间范围</dt><dd>{{ historyResultTimeRangeText }}</dd></div>
            <div><dt>查询上限</dt><dd>{{ loadedHistoryContext ? `${loadedHistoryContext.limit} 条 / 点位` : '尚未查询' }}</dd></div>
            <div><dt>当前对比</dt><dd>{{ loadedHistoryContext ? successfulCompareRefs.map(pointLabelOf).join('、') || '无' : '尚未查询' }}</dd></div>
            <div v-if="failedComparePointRefs.length"><dt>对比失败</dt><dd>{{ failedComparePointRefs.map(pointLabelOf).join('、') }}</dd></div>
          </dl>
          <div class="history-context-status" role="status">
            <strong>{{ historyReadStatusText || historyPresentation.stateLabel }}</strong>
            <p>{{ historyLastSuccessAt === null ? '尚无成功查询记录' : `最后成功 ${new Date(historyLastSuccessAt).toLocaleString()}` }}</p>
            <p v-if="loadedHistoryContext">已加载上下文：{{ loadedHistoryContext.deviceId }} / {{ loadedHistoryContext.pointRef }}</p>
          </div>
        </section>
        <details class="history-panel history-json-panel">
          <summary class="history-panel-head"><h2>查询结果 JSON</h2></summary>
          <div class="history-json-actions">
            <button type="button" class="history-button history-json-refresh" :disabled="historyQueryDisabled || !deviceId || !pointRef" @click="loadHistory">刷新</button>
          </div>
          <div class="history-json-body">
            <pre class="history-json-view" tabindex="0" aria-label="完整历史查询 JSON，可独立横向和纵向滚动">{{ historyExportText || '尚未查询历史数据' }}</pre>
            <p class="history-mobile-access-note">移动端：左右滑动查看完整原始结果</p>
          </div>
        </details>

      </div>
      </div>

      <div class="history-lower-grid">
      <section class="history-panel history-alarm-panel">
        <div class="history-panel-head">
          <h2>相关告警</h2>
          <span>{{ historyPresentation.alarmSummary }}</span>
        </div>
        <div class="history-table-scroll history-alarm-scroll" tabindex="0" role="region" aria-label="完整相关告警表，可独立滚动">
          <table class="history-alarm-table">
            <thead>
              <tr><th>时间</th><th>级别</th><th>设备</th><th>点位</th><th>内容</th></tr>
            </thead>
            <tbody>
              <tr v-for="alarm in relatedAlarms" :key="`${alarm.alarmId || alarm.id || '-'}-${alarm.timestamp || alarm.occurTime || '-'}`">
                <td class="history-mono">{{ formatHistoryTime({ timestamp: alarm.timestamp || alarm.occurTime }) }}</td>
                <td><span class="history-badge" :class="{ 'is-warning': alarm.level === 'WARN' }">{{ alarm.level || alarm.alarmType || '-' }}</span></td>
                <td>{{ alarm.deviceName || alarm.deviceId || '-' }}</td>
                <td>{{ alarm.pointName || alarm.pointCode || alarm.pointId || '-' }}</td>
                <td>{{ alarm.content || alarm.message || alarm.alarmContent || '-' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="history-table-note">完整表格可横向滚动</p>
        <div v-if="relatedAlarms.length === 0" class="history-table-empty" role="status">{{ historyPresentation.alarmEmpty }}</div>
      </section>

      <section class="history-panel history-data-panel">
        <div class="history-panel-head">
          <h2>历史数据表</h2>
          <span class="history-mono">{{ historyResultDeviceId || '-' }} / {{ loadedPointRef || '-' }}</span>
        </div>
        <div class="history-table-scroll history-data-scroll" tabindex="0" role="region" aria-label="完整历史记录表，可独立横向和纵向滚动">
          <table class="history-data-table">
            <thead>
              <tr><th>时间</th><th>值</th><th>质量</th><th>原始记录</th></tr>
            </thead>
            <tbody>
              <tr v-for="(row, index) in historyRows" :key="`${formatHistoryTime(row)}-${index}`">
                <td class="history-mono">{{ formatHistoryTime(row) }}</td>
                <td :title="String(historyDisplayValue(row))">{{ historyDisplayValue(row) }}</td>
                <td>{{ row.quality ?? row.qualityCode ?? '-' }}</td>
                <td><code>{{ compactJson(row) }}</code></td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="history-table-note">完整表格可横向滚动 · 长值不截断</p>
        <div v-if="historyRows.length === 0" class="history-table-empty" role="status">{{ historyPresentation.dataEmpty }}</div>
      </section>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { ElMessage } from "element-plus";
import { useRoute, useRouter } from "vue-router";

import { getDeviceAlarmHistory, getPointHistory } from "@/api/data.api";
import { getDevicePointsConfig } from "@/api/config.api";
import HistoryPointPicker from "@/features/history/components/HistoryPointPicker.vue";
import HistorySampleDetails from "@/features/history/components/HistorySampleDetails.vue";
import { resolveOperationTarget } from "@/features/device/utils/resolve-operation-target";
import { historyUnavailableReason, indexDevicePoints, pointKey, readPointTarget, type PointTarget } from "@/router/point-navigation";
import { normalizeAlarmHistoryRows } from "@/features/alarm/utils/alarm-history-utils";
import { formatHistoryTime, historyDisplayValue, historyNumericValue, latestHistoryValueText, normalizeHistoryRows, type HistoryRow } from "@/features/history/utils/history-data-utils";
import { resolveHistoryPartialFailure, type HistoryPartialFailureState } from "@/features/history/utils/history-partial-failure";
import {
  buildHistoryDataQueryParams,
  buildHistoryPointsRequestContext,
  buildHistoryPointsRequestSnapshot,
  buildHistoryQueryContext,
  buildHistoryRelatedAlarmQuery,
  isSameHistoryPointsRequestContext,
  isSameHistoryQueryContext,
  shouldDisableHistorySubmit,
  type HistoryQueryContext
} from "@/features/history/utils/history-request-lifecycle";
import { buildHistoryTrendExportText, buildHistoryTrendSeries, buildHistoryTrendSummaryCards } from "@/features/history/utils/history-trend-utils";
import { buildContextualReadStatus, hasLastGoodForContext, shouldClearLastGoodForRequest } from "@/features/request/utils/context-last-good";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import type { AlarmRow, HistoryDataResponse } from "@/types/monitor";
import type { DataPoint } from "@/types/point";

const route = useRoute();
const router = useRouter();
const fromRealtime = ref(false);
const appStore = useAppStore();
const deviceStore = useDeviceStore();

const deviceId = ref("");
const pointRef = ref("");
const comparePointRefs = ref<string[]>([]);
const pointOptions = shallowRef(new Map<string, DataPoint>());
const pickerGeneration = ref(0);
const targetError = ref("");
const pointsLoading = ref(false);
const historyRows = ref<HistoryRow[]>([]);
const comparePointRows = ref<Record<string, HistoryRow[]>>({});
const relatedAlarms = ref<AlarmRow[]>([]);
const historyError = ref("");
const historyPartialWarning = ref("");
const failedComparePointRefs = ref<string[]>([]);
const relatedAlarmsUnavailable = ref(false);
const loading = ref(false);
const limit = ref(200);
const initialWindowEnd = Date.now();
const startTime = ref(defaultDateTimeLocal(-60 * 60 * 1000, initialWindowEnd));
const endTime = ref(defaultDateTimeLocal(0, initialWindowEnd));
const usesDefaultTimeWindow = ref(true);
const pendingAutoHistoryQuery = ref(false);
const initialized = ref(false);
let active = true;
let waitingForCatalog = false;
const pendingHistoryQueryContext = ref<HistoryQueryContext | null>(null);
const lastSuccessfulHistoryContext = ref<HistoryQueryContext | null>(null);
const historyLastSuccessAt = ref<number | null>(null);

const historyPointsOwner = createLatestRequestOwner(isSameHistoryPointsRequestContext);
const historyQueryOwner = createLatestRequestOwner(isSameHistoryQueryContext);

const devices = computed(() => deviceStore.devices);

const loadedHistoryContext = computed(() => lastSuccessfulHistoryContext.value);
const loadedPointRef = computed(() => loadedHistoryContext.value?.pointRef || "");
const loadedComparePointRefs = computed(() => loadedHistoryContext.value?.comparePointRefs || []);
const successfulCompareRefs = computed(() => loadedComparePointRefs.value.filter(key => !failedComparePointRefs.value.includes(key)));
const historyResultDeviceId = computed(() => loadedHistoryContext.value?.deviceId || "");
const historyResultDeviceLabel = computed(() => {
  if (!historyResultDeviceId.value) {
    return "尚未查询";
  }
  return deviceStore.devices.find(device => device.normalizedId === historyResultDeviceId.value)?.displayName
    || historyResultDeviceId.value;
});
const historyResultPointLabel = computed(() => loadedPointRef.value ? pointLabelOf(loadedPointRef.value) : "未选择点位");

const historySeries = computed(() => {
  if (!loadedHistoryContext.value) {
    return [];
  }
  return buildHistoryTrendSeries([loadedPointRef.value, ...successfulCompareRefs.value].map(key => ({
    key, label: pointLabelOf(key), unit: pointOptions.value.get(key)?.unit,
    rows: key === loadedPointRef.value ? historyRows.value : comparePointRows.value[key] || []
  })));
});
const unitWarning = computed(() => {
  const units = new Set(historySeries.value.map(item => item.unit?.trim()));
  return historySeries.value.length > 1 && (units.size > 1 || units.has(undefined) || units.has(""))
    ? "单位不同或未知。曲线共用原始数值轴，仅供观察变化，不能直接比较大小。" : "";
});

const numericValues = computed(() => historyRows.value.map(historyNumericValue).filter((value): value is number => value !== undefined));
const historyMin = computed(() => numericValues.value.length ? Math.min(...numericValues.value).toFixed(2) : "-");
const historyMax = computed(() => numericValues.value.length ? Math.max(...numericValues.value).toFixed(2) : "-");
const historyLatest = computed(() => latestHistoryValueText(historyRows.value));
const historyResultTimeRangeText = computed(() => formatHistoryQueryTimeRange(loadedHistoryContext.value));
const historySummaryCards = computed(() => loadedHistoryContext.value ? buildHistoryTrendSummaryCards({
  deviceId: historyResultDeviceId.value,
  pointRef: loadedPointRef.value,
  pointLabel: historyResultPointLabel.value,
  series: historySeries.value,
  relatedAlarms: relatedAlarms.value,
  relatedAlarmsUnavailable: relatedAlarmsUnavailable.value,
  timeRangeText: historyResultTimeRangeText.value
}) : []);
const historyExportText = computed(() => loadedHistoryContext.value ? buildHistoryTrendExportText({
  query: loadedHistoryContext.value,
  deviceId: historyResultDeviceId.value,
  pointRef: loadedPointRef.value,
  pointLabel: historyResultPointLabel.value,
  series: historySeries.value,
  relatedAlarms: relatedAlarms.value,
  relatedAlarmsUnavailable: relatedAlarmsUnavailable.value,
  failedComparePointRefs: failedComparePointRefs.value,
  partialWarning: historyPartialWarning.value
}) : "");
const relatedAlarmsSummaryText = computed(() => relatedAlarmsUnavailable.value ? "暂不可用" : `${relatedAlarms.value.length} 条`);
const relatedAlarmsEmptyText = computed(() => relatedAlarmsUnavailable.value ? "关联告警暂不可用" : "暂无相关告警");
const historyStatusContext = computed(() => loadedHistoryContext.value || currentHistoryQueryContext());
const hasHistoryLastGoodForCurrentContext = computed(() => hasLastGoodForContext(
  lastSuccessfulHistoryContext.value,
  historyStatusContext.value,
  isSameHistoryQueryContext
));
const historyReadStatusText = computed(() => buildContextualReadStatus({
  loading: loading.value,
  error: historyError.value,
  lastSuccessfulContext: lastSuccessfulHistoryContext.value,
  currentContext: historyStatusContext.value,
  isSameContext: isSameHistoryQueryContext,
  loadingText: "历史数据加载中...",
  refreshingText: "刷新中 · 当前显示上次成功历史数据",
  staleText: "刷新失败 · 显示上次数据",
  initialErrorPrefix: "历史数据加载失败",
  lastSuccessAt: historyLastSuccessAt.value
}));
const historyReadStatusType = computed(() => historyError.value && hasHistoryLastGoodForCurrentContext.value ? "warning" : "error");
const historyDraftChanged = computed(() => loadedHistoryContext.value !== null
  && !isSameHistoryQueryContext(loadedHistoryContext.value, currentHistoryQueryContext()));
const historyDraftStatusText = computed(() => historyDraftChanged.value
  ? "当前显示已加载结果，查询条件尚未提交"
  : "");
const canExportHistory = computed(() => loadedHistoryContext.value !== null);
const historyEmptyText = computed(() => historyError.value ? `历史数据加载失败：${historyError.value}` : "暂无历史数据");
const historyQueryDisabled = computed(() => !appStore.capabilities?.history.available || shouldDisableHistorySubmit(
  loading.value,
  pendingHistoryQueryContext.value,
  currentHistoryQueryContext()
));
const historyCapabilityMessage = computed(() => historyUnavailableReason(appStore.capabilities?.history, appStore.capabilitiesError));

onMounted(async () => {
  await appStore.initialize();
  if (!active) return;
  if (!appStore.capabilities) void appStore.refreshCapabilities();
  await deviceStore.refresh();
  if (!active) return;
  initialized.value = true;
  applyRouteQuery();
});

watch(() => appStore.capabilities?.history.available, (available) => {
  if (available === true) void autoQueryHistory();
  else if (loading.value) cancelHistoryQuery();
});

watch(() => route.fullPath, () => {
  if (initialized.value && route.path === "/history") applyRouteQuery();
});

watch(() => deviceStore.catalogState, state => {
  if (waitingForCatalog && state !== "loading" && route.path === "/history") applyRouteQuery();
});

onBeforeUnmount(() => {
  active = false;
  historyPointsOwner.invalidate();
  cancelHistoryQuery();
});

function cancelHistoryQuery() {
  historyQueryOwner.invalidate();
  pendingAutoHistoryQuery.value = false;
  loading.value = false;
  pendingHistoryQueryContext.value = null;
}

function selectMainPoint(key: string) {
  if (!pointOptions.value.has(key)) return;
  cancelHistoryQuery();
  targetError.value = "";
  pointRef.value = key;
  comparePointRefs.value = comparePointRefs.value.filter(item => item !== key);
}

function selectComparePoints(keys: string[]) {
  cancelHistoryQuery();
  comparePointRefs.value = [...new Set(keys.filter(key => key !== pointRef.value && pointOptions.value.has(key)))];
}

function resetSelection() {
  historyPointsOwner.invalidate();
  cancelHistoryQuery();
  pickerGeneration.value++;
  pointsLoading.value = false;
  pointOptions.value = new Map();
  targetError.value = "";
  pointRef.value = "";
  comparePointRefs.value = [];
  clearHistoryInvestigationState();
  clearHistoryLastGoodState();
  clearHistoryFeedbackState();
}

function handleDeviceChange() {
  waitingForCatalog = false;
  resetSelection();
  if (deviceId.value) void loadPoints(deviceId.value);
}

function applyRouteQuery() {
  resetSelection();
  deviceId.value = "";
  fromRealtime.value = router.options.history.state.fromRealtime === true;
  waitingForCatalog = deviceStore.catalogState === "loading";
  if (waitingForCatalog) {
    targetError.value = "正在核实设备清单。";
    return;
  }
  const { target, error } = readPointTarget(route.query);
  if (error) {
    targetError.value = error;
    return;
  }
  const selected = devices.value.find(device => device.normalizedId === deviceStore.selectedDeviceId);
  const id = target?.deviceId ?? selected?.normalizedId ?? devices.value[0]?.normalizedId;
  if (!id) {
    targetError.value = deviceStore.catalogState === "ready" && !deviceStore.remoteUnavailable
      ? "暂无可查询的设备。" : "设备清单暂不可用，无法核实查询目标。";
    return;
  }
  void loadPoints(id, target);
}

async function loadPoints(id: string, target: PointTarget | null = null) {
  const resolution = resolveOperationTarget(id, deviceStore.catalogState, devices.value,
    deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable);
  if (!resolution.device) {
    deviceId.value = "";
    targetError.value = resolution.state === "failed" || resolution.state === "loading"
      ? "设备清单暂不可用，无法核实查询目标。" : `设备 ${id} 不存在或标识不唯一，未选择其他设备。`;
    return;
  }
  deviceId.value = id;
  deviceStore.selectDevice(id);
  const snapshot = buildHistoryPointsRequestSnapshot({ deviceId: id, preferredPointRef: target?.pointId || target?.pointRef, autoQuery: true });
  const ticket = historyPointsOwner.begin(buildHistoryPointsRequestContext(snapshot));
  pointsLoading.value = true;
  try {
    const response = await getDevicePointsConfig(snapshot.deviceId);
    if (!historyPointsOwner.canCommit(ticket, currentHistoryPointsRequestContext())) return;
    const list = response.points;
    if ((response.deviceId != null && response.deviceId !== snapshot.deviceId) || !Array.isArray(list)
      || (response.count != null && response.count !== list.length)
      || list.some(point => !point || (point.deviceId && point.deviceId !== snapshot.deviceId))) {
      targetError.value = "点位清单不完整或与设备不符，未发起查询。";
      return;
    }
    const index = indexDevicePoints(list);
    const options = new Map<string, DataPoint>();
    for (const point of list) {
      const key = pointKey(point);
      if (key && index.resolve({ pointId: point.pointId, pointRef: key }) === point) options.set(key, point);
    }
    pointOptions.value = options;
    if (target && !snapshot.preferredPointRef) {
      targetError.value = "链接未指定点位，请选择主点位后查询。";
      return;
    }
    const match = target ? index.resolve(target) : options.values().next().value;
    if (!match) {
      targetError.value = match === null ? "指定点位引用不唯一，请核对编码或标识。"
        : target ? "该设备下未找到指定点位，未选择其他点位。" : "该设备暂无可唯一识别的点位。";
      return;
    }
    pointRef.value = pointKey(match);
    pendingAutoHistoryQuery.value = snapshot.autoQuery;
    void autoQueryHistory();
  } catch (error) {
    if (historyPointsOwner.canCommit(ticket, currentHistoryPointsRequestContext())) {
      targetError.value = error instanceof Error ? `点位配置加载失败：${error.message}` : "点位配置加载失败";
    }
  } finally {
    if (historyPointsOwner.isLatest(ticket)) pointsLoading.value = false;
  }
}

async function autoQueryHistory() {
  if (!pendingAutoHistoryQuery.value || !deviceId.value || !pointRef.value || appStore.capabilities?.history.available !== true) {
    return;
  }
  pendingAutoHistoryQuery.value = false;
  limit.value = 200;
  await loadHistory();
}

async function loadHistory() {
  if (appStore.capabilities?.history.available !== true) {
    ElMessage.warning(appStore.capabilities?.history.reason || appStore.capabilitiesError || "当前服务未启用历史存储能力");
    return;
  }
  refreshDefaultTimeWindow();
  const requestContext = currentHistoryQueryContext();
  if (!requestContext.deviceId || !requestContext.pointRef) {
    ElMessage.warning("请先选择设备和点位");
    return;
  }
  pendingAutoHistoryQuery.value = false;
  const ticket = historyQueryOwner.begin(requestContext);
  const canPreserveLastGood = hasLastGoodForContext(lastSuccessfulHistoryContext.value, requestContext, isSameHistoryQueryContext);
  if (shouldClearLastGoodForRequest(lastSuccessfulHistoryContext.value, requestContext, isSameHistoryQueryContext)) {
    clearHistoryInvestigationState();
    clearHistoryLastGoodState();
  }
  loading.value = true;
  pendingHistoryQueryContext.value = requestContext;
  if (canPreserveLastGood) {
    historyError.value = "";
  } else {
    clearHistoryFeedbackState();
  }
  try {
    const params = buildHistoryDataQueryParams(requestContext);
    const mainRequest = getPointHistory(requestContext.deviceId, requestContext.pointRef, params)
      .then(response => checkedRows(response, requestContext.deviceId, requestContext.pointRef));
    const compareRequests = requestContext.comparePointRefs.map((ref) => ({
      ref,
      request: getPointHistory(requestContext.deviceId, ref, params)
        .then(response => checkedRows(response, requestContext.deviceId, ref))
    }));
    const relatedAlarmRequest = loadRelatedAlarms(requestContext);
    const settledResults = await Promise.allSettled([
      mainRequest,
      ...compareRequests.map((item) => item.request),
      relatedAlarmRequest
    ]);
    const nextState = resolveHistoryPartialFailure({
      mainResult: settledResults[0] as PromiseSettledResult<HistoryRow[]>,
      compareResults: compareRequests.map((item, index) => ({
        ref: item.ref,
        result: settledResults[index + 1] as PromiseSettledResult<HistoryRow[]>
      })),
      relatedAlarmsResult: settledResults[settledResults.length - 1] as PromiseSettledResult<AlarmRow[]>,
      pointLabelOf
    });
    if (!historyQueryOwner.canCommit(ticket, currentHistoryQueryContext())) {
      return;
    }
    if (nextState.historyError) {
      applyHistoryMainFailureState(nextState, canPreserveLastGood);
    } else {
      applyHistoryPartialState(nextState);
      lastSuccessfulHistoryContext.value = requestContext;
      historyLastSuccessAt.value = Date.now();
    }
    if (nextState.historyError) {
      ElMessage.error(nextState.historyError);
    } else if (nextState.historyPartialWarning) {
      ElMessage.warning(nextState.historyPartialWarning);
    }
  } catch (error) {
    if (!historyQueryOwner.canCommit(ticket, currentHistoryQueryContext())) {
      return;
    }
    const nextState = buildUnexpectedHistoryFailureState(error);
    applyHistoryMainFailureState(nextState, canPreserveLastGood);
    ElMessage.error(nextState.historyError);
  } finally {
    if (historyQueryOwner.isLatest(ticket)) {
      loading.value = false;
      pendingHistoryQueryContext.value = null;
    }
  }
}

async function loadRelatedAlarms(snapshot: HistoryQueryContext): Promise<AlarmRow[]> {
  const response = await getDeviceAlarmHistory(snapshot.deviceId, buildHistoryRelatedAlarmQuery(snapshot));
  return normalizeAlarmHistoryRows(response, snapshot.deviceId);
}

function applyHistoryPartialState(state: HistoryPartialFailureState) {
  historyRows.value = state.historyRows;
  comparePointRows.value = state.comparePointRows;
  relatedAlarms.value = state.relatedAlarms;
  failedComparePointRefs.value = state.failedComparePointRefs;
  relatedAlarmsUnavailable.value = state.relatedAlarmsUnavailable;
  historyError.value = state.historyError;
  historyPartialWarning.value = state.historyPartialWarning;
}

function applyHistoryMainFailureState(state: HistoryPartialFailureState, preserveLastGood: boolean) {
  if (preserveLastGood) {
    historyError.value = state.historyError;
    return;
  }
  applyHistoryPartialState(state);
}

function clearHistoryInvestigationState() {
  historyRows.value = [];
  comparePointRows.value = {};
  relatedAlarms.value = [];
  failedComparePointRefs.value = [];
  relatedAlarmsUnavailable.value = false;
}

function clearHistoryLastGoodState() {
  lastSuccessfulHistoryContext.value = null;
  historyLastSuccessAt.value = null;
}

function clearHistoryFeedbackState() {
  historyError.value = "";
  historyPartialWarning.value = "";
  failedComparePointRefs.value = [];
  relatedAlarmsUnavailable.value = false;
}

function buildUnexpectedHistoryFailureState(error: unknown): HistoryPartialFailureState {
  return {
    historyRows: [],
    comparePointRows: {},
    relatedAlarms: [],
    failedComparePointRefs: [],
    relatedAlarmsUnavailable: false,
    historyError: error instanceof Error && error.message
      ? `主历史查询失败：${error.message}`
      : "主历史查询失败",
    historyPartialWarning: ""
  };
}

function currentHistoryPointsRequestContext() {
  return buildHistoryPointsRequestContext({ deviceId: deviceId.value });
}

function currentHistoryQueryContext() {
  return buildHistoryQueryContext({
    deviceId: deviceId.value,
    pointRef: pointRef.value,
    comparePointRefs: [...comparePointRefs.value],
    startTime: startTime.value,
    endTime: endTime.value,
    limit: limit.value
  });
}

function downloadHistory() {
  const context = loadedHistoryContext.value;
  if (!context || !canExportHistory.value || !historyExportText.value) {
    return;
  }
  const blob = new Blob([historyExportText.value], { type: "application/json;charset=utf-8" });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = `collector-history-${context.deviceId || "device"}-${context.pointRef || "point"}-${new Date().toISOString().replace(/[:.]/g, "-")}.json`;
  anchor.click();
  URL.revokeObjectURL(url);
}

function checkedRows(response: HistoryDataResponse, device: string, point: string): HistoryRow[] {
  if (response.status?.toLowerCase() === "disabled") throw new Error(response.message || "当前服务未启用历史存储");
  if ((response.deviceId != null && response.deviceId !== device) || (response.pointId != null && response.pointId !== point)) {
    throw new Error("历史数据与请求的设备或点位不符");
  }
  return normalizeHistoryRows(response);
}

function pointLabelOf(ref: string): string {
  const point = pointOptions.value.get(ref);
  return [point?.pointName, point?.pointCode || ref, point?.dataType].filter(Boolean).join(" · ");
}

function formatHistoryQueryTimeRange(context: HistoryQueryContext | null): string {
  if (!context || context.startTs === undefined || context.endTs === undefined) {
    return "-";
  }
  return `${defaultDateTimeLocal(0, context.startTs).replace("T", " ")} ~ ${defaultDateTimeLocal(0, context.endTs).replace("T", " ")}`;
}

function compactJson(value: unknown): string {
  return JSON.stringify(value);
}

function defaultDateTimeLocal(offsetMs: number, now = Date.now()): string {
  const date = new Date(now + offsetMs);
  const pad = (value: number) => String(value).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function refreshDefaultTimeWindow() {
  if (!usesDefaultTimeWindow.value) {
    return;
  }
  const now = Date.now();
  startTime.value = defaultDateTimeLocal(-60 * 60 * 1000, now);
  endTime.value = defaultDateTimeLocal(0, now);
}

// 展示派生只读取原状态；首次未成功时不把空数组画成零，保留原有上次成功结果与反馈。
const historyPresentation = computed(() => {
  const hasResult = historyLastSuccessAt.value !== null;
  const capabilityUnavailable = appStore.capabilities?.history.available === false;
  const stateLabel = loading.value ? "历史数据加载中" : historyError.value ? "历史数据加载失败" : capabilityUnavailable ? "历史存储能力不可用" : hasResult ? "已加载结果" : appStore.capabilities == null ? "历史存储能力待确认" : "尚未查询";
  const dataEmpty = hasResult || historyError.value ? historyEmptyText.value : stateLabel;
  return {
    hasResult,
    stateLabel,
    recordCount: hasResult ? String(historyRows.value.length) : "—",
    alarmSummary: relatedAlarmsUnavailable.value || hasResult ? relatedAlarmsSummaryText.value : loading.value ? "加载中" : "未知",
    alarmEmpty: relatedAlarmsUnavailable.value || hasResult ? relatedAlarmsEmptyText.value : loading.value ? "关联告警加载中" : "关联告警尚未加载，数量未知",
    dataEmpty,
    chartEmptyTitle: hasResult
      ? historySeries.value.some((series) => series.rows.length) ? "当前历史记录无可绘制数值" : "当前范围内暂无历史数据"
      : stateLabel,
    chartEmptyDetail: hasResult
      ? "可调整设备、点位或时间范围；完整记录保留在 JSON 和历史数据表中。"
      : historyError.value ? historyEmptyText.value : capabilityUnavailable
        ? historyCapabilityMessage.value || "保留查询条件，当前不能判断历史数据是否为零。"
        : loading.value ? "主点位与对比点位分别查询，等待当前请求完成。" : "请选择设备和点位后查询历史数据。"
  };
});

// 轴读取成功 series 的原始数值，取值优先级与原 helper 相同；不改任何 curve 点或 formatter。
const historyChartPresentation = computed(() => {
  const valuesBySeries = historySeries.value.map((series) => series.rows
    .map(historyNumericValue)
    .filter((value): value is number => value !== undefined));
  const allValues = valuesBySeries.flat();
  if (!allValues.length) {
    return null;
  }
  const minimum = allValues.reduce((result, value) => Math.min(result, value), allValues[0]);
  const maximum = allValues.reduce((result, value) => Math.max(result, value), allValues[0]);
  const sampleCount = Math.max(...valuesBySeries.map((values) => values.length));
  const differentLengths = valuesBySeries.some(values => values.length > 0 && values.length !== sampleCount);
  const tickCount = differentLengths ? 2 : Math.min(6, sampleCount);
  const sampleTicks = Array.from({ length: tickCount }, (_, index) => {
    const sampleIndex = tickCount === 1 ? 0 : Math.round(index * (sampleCount - 1) / (tickCount - 1));
    const label = differentLengths ? (index === 0 ? "首个样本" : "末个样本") : `样本 ${sampleIndex + 1}`;
    return { label, index: sampleIndex + 1, x: sampleCount === 1 ? 64 : 64 + sampleIndex / (sampleCount - 1) * 680 };
  });
  const valueTicks = Array.from({ length: minimum === maximum ? 1 : 5 }, (_, index) => {
    const fraction = minimum === maximum ? 1 : index / 4;
    const value = fraction === 1 ? minimum : fraction === 0 ? maximum : maximum - (maximum - minimum) * fraction;
    return { value, label: String(value), y: 56 + fraction * 204 };
  });
  return { sampleTicks, valueTicks };
});
</script>

<style scoped src="@/features/history/styles/history-view.css"></style>
