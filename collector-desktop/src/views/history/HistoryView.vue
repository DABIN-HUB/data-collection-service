<template>
  <section class="exact-page history-view">
    <header class="history-heading">
      <div>
        <div class="history-title-line">
          <h1>历史趋势</h1>
          <button v-if="fromRealtime" type="button" class="history-button" @click="router.back()">返回实时数据</button>
          <button v-else-if="fromDiagnostic" type="button" class="history-button" @click="router.back()">返回故障时间线</button>
        </div>
      </div>
      <div class="history-heading-meta">
        <span>已加载结果</span>
        <span class="history-heading-count">{{ historyPresentation.recordCount }} 条</span>
        <span aria-hidden="true">·</span>
        <span>对比成功 {{ loadedHistoryContext ? successfulCompareRefs.length : '—' }} 个点位</span>
        <span class="history-badge" :class="{ 'is-warning': Boolean(historyError || historyPartialWarning || pageErrors.size) }">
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
            <input v-model="startTime" type="datetime-local" title="本地开始时间" step="0.001" @input="editTimeWindow('startTs')" />
          </label>
          <label class="history-field">
            <span>结束</span>
            <input v-model="endTime" type="datetime-local" title="本地结束时间" step="0.001" @input="editTimeWindow('endTs')" />
          </label>
          <label class="history-field history-limit">
            <span>每页条数</span>
            <input v-model.number="limit" type="number" min="10" max="2000" step="10" title="最大条数" @input="cancelHistoryQuery" />
          </label>
          <div class="history-query-actions">
            <button type="button" class="history-button primary" :disabled="historyQueryDisabled || !deviceId || !pointRef" @click="loadHistory()">查询历史</button>
            <button type="button" class="history-button" :disabled="loading || !canExportHistory" @click="downloadHistory">导出已加载</button>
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
              <p class="history-chart-note">查询、绘图与缩放使用同一事件时间。样本详情另列来源和采集时间。仅统计时间一致、归属明确且质量良好的成功数值；读完已存记录不代表采集没有中断。</p>
            </div>
            <button v-if="originalWindow" class="history-button" type="button" :disabled="loading || historyDraftChanged" @click="resetZoom">复位时间窗</button>
          </div>
          <div v-if="historySeries.length" class="history-stat-row">
            <button type="button" class="history-button" :disabled="loading || !hasBuckets" @click="exportScope('BUCKETS')">导出已加载分桶</button>
            <button type="button" class="history-button" :disabled="loading || !canExportRange" @click="exportScope('RANGE')">导出全窗已存记录</button>
            <span>全窗导出需各点读完；跨页非原子快照，不证明采集完整。告警仅取主点最近 20 条。</span>
          </div>
          <div v-for="series in historySeries" :key="series.key" class="history-stat-row">
            <b>{{ series.label }}</b>
            <template v-if="series.coverage">
              <span>已加载 {{ series.sampleCount }} 条 · 第 {{ series.coverage.pages }} 页 · 本页实际上限 {{ series.coverage.effectiveLimit ?? '未知' }}</span>
              <span class="history-badge" :class="{ 'is-warning': series.coverage.hasMore !== false }">{{ coverageLabel(series.coverage) }}</span>
              <span v-if="series.coverage.firstTs !== null && series.coverage.lastTs !== null">
                事件范围 {{ timeLabel(series.coverage.firstTs) }} 至 {{ timeLabel(series.coverage.lastTs) }} · 跨度 {{ (series.coverage.lastTs - series.coverage.firstTs) / 1000 }} 秒
              </span>
              <span v-else>无可证实时间范围</span>
              <span v-if="series.unitChanged">历史单位变化，按原单位分图</span>
              <span v-if="!series.semantics" class="history-badge is-warning">无法核实点位语义证据</span>
              <span v-else-if="!series.semantics.boundaries.length">没有可核实的物理语义分界</span>
              <details v-else>
                <summary>语义证据 · 配置修订 {{ series.semantics.baseRevision }} · {{ series.semantics.boundaries.length }} 项</summary>
                <p>{{ series.semantics.startsAtCreation ? '版本记录始于设备创建' : '版本记录不含创建起点' }}。保存不代表运行已切换，分界修订不代表样本原始修订。</p>
                <p v-for="boundary in series.semantics.boundaries" :key="boundary.revision">
                  修订 {{ boundary.revision }} · {{ boundary.fields.map(semanticFieldLabel).join('、') }} · 单位 {{ boundary.previousUnit || '-' }} → {{ boundary.unit || '-' }}
                  · 保存 {{ timeLabel(boundary.savedAt) }} · {{ boundary.status === 'EFFECTIVE' && boundary.effectiveAt != null ? `生效分界 ${timeLabel(boundary.effectiveAt)}` : '生效时间未确认' }}
                </p>
              </details>
              <span v-if="series.isolatedCount" class="history-badge is-warning">语义证据不足 {{ series.isolatedCount }} 条，不连线、不统计</span>
              <span>质量判定有效 {{ series.counts.valid }} · 失败 {{ series.counts.failed }} · 质量异常 {{ series.counts.quality }} · 无效值 {{ series.counts.invalid }} · 未知 {{ series.counts.unknown }} · 无法定位 {{ series.counts.untimed }} · 窗外 {{ series.counts.outside }}</span>
              <button v-if="series.coverage.nextBeforeTs && series.sampleCount < MAX_LOADED_PER_POINT" type="button" class="history-button"
                :disabled="interactionDisabled" @click="loadEarlier(series.key)">继续读取记录</button>
              <span v-else-if="series.coverage.nextBeforeTs">达到本地加载上限，请缩小时间窗。</span>
              <span v-if="pageErrors.has(series.key)" class="history-badge is-warning" role="alert">{{ pageErrors.get(series.key) }}</span>
            </template>
          </div>

          <HistoryTimeline v-if="loadedWindow && (historySeries.some(item => item.sampleCount) || relatedAlarms.length)" :series="historySeries" :range="loadedWindow"
            :alarms="relatedAlarms" :disabled="interactionDisabled" @zoom="zoomHistory" />
          <div v-else class="history-chart-empty">
            <strong>{{ historyPresentation.chartEmptyTitle }}</strong>
            <p>{{ historyPresentation.chartEmptyDetail }}</p>
          </div>
          <p v-if="failedComparePointRefs.length" class="history-compare-note">对比失败 {{ failedComparePointRefs.length }} 个：{{ failedComparePointRefs.map(pointLabelOf).join('、') }}。未计入曲线及样本统计。</p>
          <div class="history-stat-row">
            <span>主曲线记录数 <b>{{ historyPresentation.recordCount }}</b></span>
            <span>对比成功 <b>{{ loadedHistoryContext ? successfulCompareRefs.length : '—' }}</b></span>
            <span>最小值 <b>{{ historyMin }}</b></span>
            <span>最大值 <b>{{ historyMax }}</b></span>
            <span>最新有效值 <b>{{ historyLatest }}</b></span>
          </div>
          <HistorySampleDetails v-if="historySeries.length" :series="historySeries" />
          <HistoryBufferPanel v-if="recoverySelection && !interactionDisabled" :selection="recoverySelection" />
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
            <div><dt>查询上限</dt><dd>{{ loadedHistoryContext ? `${loadedHistoryContext.limit} 条 / 点位 / 页` : '尚未查询' }}</dd></div>
            <div><dt>当前对比</dt><dd>{{ loadedHistoryContext ? successfulCompareRefs.map(pointLabelOf).join('、') || '无' : '尚未查询' }}</dd></div>
            <div v-if="failedComparePointRefs.length"><dt>对比失败</dt><dd>{{ failedComparePointRefs.map(pointLabelOf).join('、') }}</dd></div>
          </dl>
          <div class="history-context-status" role="status">
            <strong>{{ historyReadStatusText || historyPresentation.stateLabel }}</strong>
            <p>{{ historyLastSuccessAt === null ? '尚无成功查询记录' : `主查询成功 ${timeLabel(historyLastSuccessAt)}` }}</p>
            <p v-if="loadedHistoryContext">已加载上下文：{{ loadedHistoryContext.deviceId }} / {{ loadedHistoryContext.pointRef }}</p>
          </div>
        </section>
        <details class="history-panel history-json-panel" @toggle="toggleJson">
          <summary class="history-panel-head"><h2>查询结果 JSON</h2></summary>
          <div class="history-json-actions">
            <button type="button" class="history-button history-json-refresh" :disabled="historyQueryDisabled || !deviceId || !pointRef" @click="loadHistory()">刷新</button>
          </div>
          <div class="history-json-body">
            <pre v-if="jsonOpen" class="history-json-view" tabindex="0" aria-label="完整历史查询 JSON，可独立横向和纵向滚动">{{ historyExportText || '尚未查询历史数据' }}</pre>
            <p class="history-mobile-access-note">移动端：左右滑动查看完整原始结果</p>
          </div>
        </details>

      </div>
      </div>

      <div class="history-lower-grid">
      <section class="history-panel history-alarm-panel">
        <div class="history-panel-head">
          <h2>相关告警</h2>
          <span>{{ historyPresentation.alarmSummary }} · 主点事件时间，最多 20 条</span>
        </div>
        <div class="history-table-scroll history-alarm-scroll" tabindex="0" role="region" aria-label="完整相关告警表，可独立滚动">
          <table class="history-alarm-table">
            <thead>
              <tr><th>时间</th><th>级别</th><th>设备</th><th>点位</th><th>内容</th></tr>
            </thead>
            <tbody>
              <tr v-for="(alarm, index) in relatedAlarms" :key="`${alarm.alarmId || alarm.id || '-'}-${alarm.timestamp || alarm.occurTime || '-'}-${index}`">
                <td class="history-mono">{{ timeLabel(historyAlarmTime(alarm)) }}</td>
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
              <tr><th>事件时间</th><th>值</th><th>原单位</th><th>质量 / 判定</th><th>语义依据</th><th>原始记录</th></tr>
            </thead>
            <tbody>
              <tr v-for="({ row, sample }, index) in visibleHistoryRows" :key="`${sample?.eventTime}-${index}`">
                <td class="history-mono">{{ timeLabel(sample?.eventTime ?? null) }}</td>
                <td :title="String(historyDisplayValue(row))">{{ historyDisplayValue(row) }}</td>
                <td>{{ sample?.unit || '未知' }}</td>
                <td>{{ row.quality ?? row.qualityCode ?? '-' }} · {{ sample ? sampleVerdict(sample) : '未知' }}</td>
                  <td>
                    <div>采样修订 {{ sample?.sourceRevision ?? '未知' }}</div>
                    <div>{{ sample?.interval ? `生效段起始修订 ${sample.interval.revision}` : sample?.isolation || '归属未确认' }}</div>
                  </td>
                <td><code>{{ compactJson(row) }}</code></td>
              </tr>
            </tbody>
          </table>
        </div>
        <el-pagination v-if="historyRows.length > tableSize" v-model:current-page="tablePage" :page-size="tableSize"
          :total="historyRows.length" :pager-count="5" layout="prev, pager, next" />
        <p class="history-table-note">已加载记录按事件时间倒序分页 · 长值可横向滚动查看</p>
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

import { getDeviceAlarmHistory } from "@/api/data.api";
import { ApiRequestError } from "@/api/http";
import { getDevicePointsConfig } from "@/api/config.api";
import { getPointSemantics, type PointSemantics } from "@/api/config-version.api";
import { checkedSemantics, semanticFieldLabel } from "@/features/history/utils/history-semantics";
import HistoryPointPicker from "@/features/history/components/HistoryPointPicker.vue";
import HistoryTimeline from "@/features/history/components/HistoryTimeline.vue";
import HistoryBufferPanel from "@/features/diagnostic/components/HistoryBufferPanel.vue";
import { MAX_LOADED_PER_POINT, MAX_WINDOW_MS, MAX_SERIES, coverageLabel, readHistorySlice, type HistorySlice } from "@/features/history/utils/history-coverage";
import type { TimeWindow } from "@/features/history/utils/history-buckets";
import HistorySampleDetails from "@/features/history/components/HistorySampleDetails.vue";
import { resolveOperationTarget } from "@/features/device/utils/resolve-operation-target";
import { historyUnavailableReason, indexDevicePoints, pointKey, readPointTarget, type PointTarget } from "@/router/point-navigation";
import { normalizeAlarmHistoryRows } from "@/features/alarm/utils/alarm-history-utils";
import { historyAlarmTime, historyDisplayValue, sampleVerdict, timeLabel, type HistoryRow } from "@/features/history/utils/history-data-utils";
import { resolveHistoryPartialFailure, type HistoryPartialFailureState } from "@/features/history/utils/history-partial-failure";
import {
  buildHistoryPointsRequestContext,
  buildHistoryPointsRequestSnapshot,
  buildHistoryQueryContext,
  buildHistoryRelatedAlarmQuery,
  isSameHistoryPointsRequestContext,
  isSameHistoryQueryContext,
  shouldDisableHistorySubmit,
  type HistoryQueryContext
} from "@/features/history/utils/history-request-lifecycle";
import { buildHistoryTrendExportText, buildHistoryTrendSeries, buildHistoryTrendSummaryCards, rangeReadComplete, type HistoryTrendExportInput } from "@/features/history/utils/history-trend-utils";
import { buildContextualReadStatus, hasLastGoodForContext, shouldClearLastGoodForRequest } from "@/features/request/utils/context-last-good";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import type { AlarmRow } from "@/types/monitor";
import type { DataPoint } from "@/types/point";

const route = useRoute();
const router = useRouter();
const fromRealtime = ref(false);
const fromDiagnostic = ref(false);
let diagnosticWindow = false;
const appStore = useAppStore();
const deviceStore = useDeviceStore();

const deviceId = ref("");
const pointRef = ref("");
const comparePointRefs = ref<string[]>([]);
const pointOptions = shallowRef(new Map<string, DataPoint>());
const pickerGeneration = ref(0);
const targetError = ref("");
const pointsLoading = ref(false);
type LoadedPoint = HistorySlice & {
  semantics: PointSemantics | null;
  label: string;
  deviceLabel: string;
  mode?: string;
};
const slices = shallowRef(new Map<string, LoadedPoint>());
const historyRows = computed(() => slices.value.get(loadedPointRef.value)?.rows ?? []);
const pageErrors = ref(new Map<string, string>());
const jsonOpen = ref(false);
const originalWindow = ref<TimeWindow | null>(null);
const pinnedWindow = ref<Partial<TimeWindow>>({});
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
  return slices.value.get(loadedPointRef.value)?.deviceLabel || historyResultDeviceId.value;
});
const historyResultPointLabel = computed(() => slices.value.get(loadedPointRef.value)?.label || "未选择点位");

const loadedWindow = computed<TimeWindow | null>(() => {
  const query = loadedHistoryContext.value;
  return query?.startTs && query.endTs ? { startTs: query.startTs, endTs: query.endTs } : null;
});
// 只联查本轮已加载成功的点位；不拿尚未提交的筛选条件重新标记旧证据。
const recoverySelection = computed(() => loadedWindow.value && loadedHistoryContext.value ? {
  ...loadedWindow.value, deviceId: historyResultDeviceId.value, points: [loadedPointRef.value, ...successfulCompareRefs.value]
} : null);
const historySeries = computed(() => {
  if (!loadedWindow.value) return [];
  return buildHistoryTrendSeries([loadedPointRef.value, ...successfulCompareRefs.value].map(key => {
    const slice = slices.value.get(key);
    return {
      key, label: slice?.label ?? key, semantics: slice?.semantics ?? null, mode: slice?.mode,
      rows: slice?.rows ?? [], coverage: slice?.coverage
    };
  }), loadedWindow.value);
});
const tableSize = 100;
const tablePage = ref(1);
const mainSamples = computed(() => new Map(historySeries.value[0]?.samples.map(sample => [sample.row, sample] as const)));
const visibleHistoryRows = computed(() => historyRows.value.slice((tablePage.value - 1) * tableSize, tablePage.value * tableSize)
  .map(row => ({ row, sample: mainSamples.value.get(row) })));
watch(historyRows, () => { tablePage.value = 1; });
const historyMin = computed(() => historySeries.value[0]?.minimumText ?? "-");
const historyMax = computed(() => historySeries.value[0]?.maximumText ?? "-");
const historyLatest = computed(() => historySeries.value[0]?.latestText ?? "-");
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
const exportInput = computed<HistoryTrendExportInput | null>(() => loadedHistoryContext.value ? {
  query: loadedHistoryContext.value,
  deviceId: historyResultDeviceId.value,
  pointRef: loadedPointRef.value,
  pointLabel: historyResultPointLabel.value,
  series: historySeries.value,
  relatedAlarms: relatedAlarms.value,
  relatedAlarmsUnavailable: relatedAlarmsUnavailable.value,
  failedComparePointRefs: failedComparePointRefs.value,
  partialWarning: [historyPartialWarning.value, ...pageErrors.value.values()].filter(Boolean).join("；"),
  lastSuccessAt: historyLastSuccessAt.value,
  stale: Boolean(historyError.value || pageErrors.value.size || appStore.capabilities?.history.available !== true)
} : null);
const canExportRange = computed(() => !!exportInput.value && rangeReadComplete(exportInput.value));
const hasBuckets = computed(() => historySeries.value.some(series => series.tracks.some(track => track.buckets.length)));
const historyExportText = computed(() => exportInput.value ? buildHistoryTrendExportText(exportInput.value) : "");
const relatedAlarmsSummaryText = computed(() => relatedAlarmsUnavailable.value ? "暂不可用" : `已加载 ${relatedAlarms.value.length} 条`);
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
const interactionDisabled = computed(() => loading.value || historyDraftChanged.value || !!historyError.value
  || appStore.capabilities?.history.available !== true);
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
  const epoch = appStore.sessionEpoch;
  if (!appStore.capabilities) void appStore.refreshCapabilities();
  await deviceStore.refresh();
  if (!active) return;
  initialized.value = true;
  if (epoch === appStore.sessionEpoch) applyRouteQuery();
});

watch(() => appStore.capabilities?.history.available, (available) => {
  if (available === true) void autoQueryHistory();
  else if (loading.value) cancelHistoryQuery();
});

watch(() => appStore.sessionEpoch, () => {
  waitingForCatalog = false;
  resetSelection();
  deviceId.value = "";
  targetError.value = "会话已变更，请重新选择设备。";
}, { flush: "sync" });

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
  const selected = [...new Set(keys.filter(key => key !== pointRef.value && pointOptions.value.has(key)))];
  if (selected.length >= MAX_SERIES) {
    ElMessage.warning(`一次最多对比 ${MAX_SERIES - 1} 个点位`);
    return;
  }
  comparePointRefs.value = selected;
}

function resetSelection() {
  historyPointsOwner.invalidate();
  cancelHistoryQuery();
  originalWindow.value = null;
  if (diagnosticWindow) {
    diagnosticWindow = false;
    usesDefaultTimeWindow.value = true;
    refreshDefaultTimeWindow();
  }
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
  fromDiagnostic.value = router.options.history.state.fromDiagnostic === true;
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
  const { diagFrom, diagTo } = route.query;
  if (diagFrom !== undefined || diagTo !== undefined || fromDiagnostic.value) {
    const startTs = diagnosticTimestamp(diagFrom);
    const endTs = diagnosticTimestamp(diagTo);
    if (!target?.pointId || route.query.pointRef !== undefined || !startTs || !endTs || endTs <= startTs || endTs - startTs > MAX_WINDOW_MS) {
      targetError.value = "故障时间窗或点位标识无效，未使用默认范围查询。请返回时间线重新选择。";
      return;
    }
    diagnosticWindow = true;
    pinWindow({ startTs, endTs });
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
  if (appStore.sessionChanges) return;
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
      // 历史查询仅按持久化点位标识过滤；编码和地址只能用来解析旧链接。
      if (key && key === point.pointId && index.resolve({ pointId: key }) === point) options.set(key, point);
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
    const key = pointKey(match);
    if (options.get(key) !== match) {
      targetError.value = "该点位缺少唯一的稳定标识，不能查询历史记录。";
      return;
    }
    pointRef.value = key;
    pendingAutoHistoryQuery.value = snapshot.autoQuery;
    void autoQueryHistory();
  } catch (error) {
    if (historyPointsOwner.canCommit(ticket, currentHistoryPointsRequestContext())) {
      targetError.value = accessDenied(error) ? "无权读取点位配置，请检查登录和查看权限。" : "点位配置加载失败，请重新选择设备。";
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

async function loadHistory(zoom = false) {
  if (appStore.sessionChanges || appStore.capabilities?.history.available !== true) {
    ElMessage.warning(appStore.capabilities?.history.reason || appStore.capabilitiesError || "当前服务未启用历史存储能力");
    return;
  }
  refreshDefaultTimeWindow();
  const requestContext = currentHistoryQueryContext();
  if (!requestContext.deviceId || !requestContext.pointRef) {
    ElMessage.warning("请先选择设备和点位");
    return;
  }
  const { startTs, endTs } = requestContext;
  if (!startTs || !endTs || startTs < 0 || endTs < startTs || endTs - startTs > MAX_WINDOW_MS
    || !Number.isInteger(limit.value) || limit.value < 10 || limit.value > 2000) {
    ElMessage.warning("请指定有效的起止时间（不超过 31 天），每页 10 至 2000 条。");
    return;
  }
  if (!zoom && (historyDraftChanged.value || !loadedHistoryContext.value)) originalWindow.value = null;
  pendingAutoHistoryQuery.value = false;
  const ticket = historyQueryOwner.begin(requestContext);
  const canPreserveLastGood = hasLastGoodForContext(lastSuccessfulHistoryContext.value, requestContext, isSameHistoryQueryContext);
  if (shouldClearLastGoodForRequest(lastSuccessfulHistoryContext.value, requestContext, isSameHistoryQueryContext)) {
    clearHistoryInvestigationState();
    clearHistoryLastGoodState();
  }
  loading.value = true;
  pendingHistoryQueryContext.value = requestContext;
  // 同条件刷新途中被取消，不能抹掉旧快照原有的过期或续读失败提示。
  if (!canPreserveLastGood) clearHistoryFeedbackState();
  try {
    const received = new Map<string, LoadedPoint>();
    const fetchPoint = async (key: string) => {
      const slice = await readPoint(requestContext, key, () => historyQueryOwner.canCommit(ticket, currentHistoryQueryContext()));
      received.set(key, slice);
      return slice.rows;
    };
    const mainRequest = fetchPoint(requestContext.pointRef);
    const compareRequests = requestContext.comparePointRefs.map(ref => ({ ref, request: fetchPoint(ref) }));
    const relatedAlarmRequest = loadRelatedAlarms(requestContext);
    const settledResults = await Promise.allSettled([
      mainRequest,
      ...compareRequests.map((item) => item.request),
      relatedAlarmRequest
    ]);
    if (!historyQueryOwner.canCommit(ticket, currentHistoryQueryContext())) return;
    if (settledResults[0].status === "rejected" && accessDenied(settledResults[0].reason)) {
      clearDeniedHistory();
      return;
    }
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
      slices.value = received;
      pageErrors.value.clear();
      applyHistoryPartialState(nextState);
      lastSuccessfulHistoryContext.value = requestContext;
      historyLastSuccessAt.value = Date.now();
    }
    if (nextState.historyError) {
      ElMessage.error(nextState.historyError);
    } else if (nextState.historyPartialWarning) {
      ElMessage.warning(nextState.historyPartialWarning);
    }
  } catch {
    if (!historyQueryOwner.canCommit(ticket, currentHistoryQueryContext())) {
      return;
    }
    const nextState = buildUnexpectedHistoryFailureState();
    applyHistoryMainFailureState(nextState, canPreserveLastGood);
    ElMessage.error(nextState.historyError);
  } finally {
    if (historyQueryOwner.isLatest(ticket)) {
      loading.value = false;
      pendingHistoryQueryContext.value = null;
    }
  }
}

// 证据只随本轮点位结果一起提交，不在异步回调中改写已显示的语义段。
async function readPoint(query: HistoryQueryContext, key: string, isCurrent: () => boolean, prior?: LoadedPoint): Promise<LoadedPoint> {
  const point = pointOptions.value.get(key);
  const stableId = point?.pointId;
  const device = devices.value.find(item => item.normalizedId === query.deviceId);
  const local = device?.configSource === "local" && device.temporaryConfig === true;
  const label = prior?.label ?? pointLabelOf(key);
  const deviceLabel = prior?.deviceLabel ?? device?.displayName ?? query.deviceId;
  const mode = prior ? prior.mode : point?.collectionMode;
  const slice = await readHistorySlice(query, key, prior);
  // 先固定历史页，再读语义证据，避免用较早取到的开放区间解释其后才写入的样本。
  const semantics = local && stableId === key && isCurrent()
    ? await getPointSemantics(query.deviceId, key).then(checkedSemantics).catch(() => null) : null;
  if (prior && JSON.stringify(prior.semantics) !== JSON.stringify(semantics)) {
    throw new Error("点位语义证据已变化或无法复核，请重新查询");
  }
  return { ...slice, semantics, label, deviceLabel, mode };
}

async function loadRelatedAlarms(snapshot: HistoryQueryContext): Promise<AlarmRow[]> {
  const point = pointOptions.value.get(snapshot.pointRef);
  const params = buildHistoryRelatedAlarmQuery(snapshot);
  // 告警存储把 ID 与编码作为 AND 条件，不能把同一引用同时当作两者。
  const pointId = point?.pointId;
  const { startTs, endTs } = params;
  if (!pointId || pointId !== snapshot.pointRef || !startTs || !endTs) throw new Error("无法核实关联告警的点位和窗口");
  const response = await getDeviceAlarmHistory(snapshot.deviceId, params);
  const rows = normalizeAlarmHistoryRows(response, snapshot.deviceId);
  if (response.status?.toLowerCase() !== "success" || response.deviceId !== snapshot.deviceId
    || response.startTs !== params.startTs || response.endTs !== params.endTs
    || response.count !== rows.length || rows.length > params.limit
    || response.pointId !== pointId
    || rows.some(row => {
      const time = historyAlarmTime(row);
      return row.pointId !== pointId
        || time === null || time < startTs || time > endTs;
    })) {
    throw new Error("关联告警与已提交的点位、时间窗或条数不符");
  }
  return rows;
}

function applyHistoryPartialState(state: HistoryPartialFailureState) {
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
  slices.value = new Map();
  pageErrors.value.clear();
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

function buildUnexpectedHistoryFailureState(): HistoryPartialFailureState {
  return {
    historyRows: [],
    comparePointRows: {},
    relatedAlarms: [],
    failedComparePointRefs: [],
    relatedAlarmsUnavailable: false,
    historyError: "主历史结果无法核实，请重新查询。",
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
    ...pinnedWindow.value,
    startTime: startTime.value,
    endTime: endTime.value,
    limit: limit.value
  });
}

function toggleJson(event: Event) {
  jsonOpen.value = (event.currentTarget as HTMLDetailsElement).open;
}

function downloadHistory() {
  exportScope("LOADED");
}

function exportScope(scope: "LOADED" | "RANGE" | "BUCKETS") {
  const context = loadedHistoryContext.value;
  const input = exportInput.value;
  if (loading.value || !context || !input || (scope === "RANGE" && !canExportRange.value)
    || (scope === "BUCKETS" && !hasBuckets.value)) return;
  const content = scope === "LOADED" ? historyExportText.value : buildHistoryTrendExportText({ ...input, scope });
  const blob = new Blob([content], { type: "application/json;charset=utf-8" });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = `collector-history-${context.deviceId}-${context.pointRef}-${context.startTs}-${context.endTs}-${scope}.json`;
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 0);
}

function accessDenied(error: unknown) {
  return error instanceof ApiRequestError && (error.httpStatus === 401 || error.httpStatus === 403
    || error.code === 401 || error.code === 403);
}

function clearDeniedHistory() {
  clearHistoryInvestigationState();
  clearHistoryLastGoodState();
  clearHistoryFeedbackState();
  historyError.value = "当前会话无法读取历史数据，请检查登录和查看权限。";
}

async function loadEarlier(key: string) {
  const context = loadedHistoryContext.value;
  const prior = slices.value.get(key);
  if (interactionDisabled.value || !context || !prior?.coverage.nextBeforeTs || prior.rows.length >= MAX_LOADED_PER_POINT) return;
  const ticket = historyQueryOwner.begin(context);
  loading.value = true;
  pendingHistoryQueryContext.value = context;
  try {
    const slice = await readPoint(context, key, () => historyQueryOwner.canCommit(ticket, currentHistoryQueryContext()), prior);
    if (!historyQueryOwner.canCommit(ticket, currentHistoryQueryContext())) return;
    slices.value = new Map(slices.value).set(key, slice);
    pageErrors.value.delete(key);
  } catch (error) {
    if (historyQueryOwner.canCommit(ticket, currentHistoryQueryContext())) {
      if (accessDenied(error)) return clearDeniedHistory();
      pageErrors.value.set(key, `${prior.label} 续读失败，保留已加载记录。${error instanceof Error ? error.message : ""}`);
    }
  } finally {
    if (historyQueryOwner.isLatest(ticket)) {
      loading.value = false;
      pendingHistoryQueryContext.value = null;
    }
  }
}

function editTimeWindow(endpoint: keyof TimeWindow) {
  diagnosticWindow = false;
  // 只解锁已编辑的端点，另一端可能是夏令时回拨后第二次出现的本地时刻。
  delete pinnedWindow.value[endpoint];
  usesDefaultTimeWindow.value = false;
  cancelHistoryQuery();
}

function zoomHistory(range: TimeWindow) {
  const current = loadedWindow.value;
  if (interactionDisabled.value || !current || range.startTs < current.startTs || range.endTs > current.endTs
    || range.startTs >= range.endTs || (range.startTs === current.startTs && range.endTs === current.endTs)) return;
  originalWindow.value ??= current;
  queryWindow(range);
}

function resetZoom() {
  if (!originalWindow.value || loading.value || historyDraftChanged.value || appStore.capabilities?.history.available !== true) return;
  const range = originalWindow.value;
  originalWindow.value = null;
  queryWindow(range);
}

function diagnosticTimestamp(value: unknown): number | undefined {
  if (typeof value !== "string" || !/^[1-9]\d{0,12}$/.test(value)) return;
  const stamp = Number(value);
  return Number.isSafeInteger(stamp) && Number.isFinite(new Date(stamp).getTime()) ? stamp : undefined;
}

// 绝对时间另存，避免夏令时回拨时 datetime-local 把第二个同名时刻变为第一个。
function pinWindow(range: TimeWindow) {
  usesDefaultTimeWindow.value = false;
  pinnedWindow.value = { ...range };
  startTime.value = defaultDateTimeLocal(0, range.startTs);
  endTime.value = defaultDateTimeLocal(0, range.endTs);
}

function queryWindow(range: TimeWindow) {
  pinWindow(range);
  void loadHistory(true);
}

function pointLabelOf(ref: string): string {
  const point = pointOptions.value.get(ref);
  return [...new Set([point?.pointName, point?.pointCode, ref].filter(Boolean))].join(" · ");
}

function formatHistoryQueryTimeRange(context: HistoryQueryContext | null): string {
  if (!context || context.startTs === undefined || context.endTs === undefined) {
    return "-";
  }
  return `${timeLabel(context.startTs)} 至 ${timeLabel(context.endTs)}`;
}

function compactJson(value: unknown): string {
  return JSON.stringify(value);
}

function defaultDateTimeLocal(offsetMs: number, now = Date.now()): string {
  return timeLabel(now + offsetMs).slice(0, 23).replace(" ", "T");
}

function refreshDefaultTimeWindow() {
  if (!usesDefaultTimeWindow.value) {
    return;
  }
  const now = Math.floor(Date.now() / 60000) * 60000;
  pinnedWindow.value = { startTs: now - 3600000, endTs: now };
  startTime.value = defaultDateTimeLocal(-60 * 60 * 1000, now);
  endTime.value = defaultDateTimeLocal(0, now);
}

// 展示派生只读取原状态；首次未成功时不把空数组画成零，保留原有上次成功结果与反馈。
const historyPresentation = computed(() => {
  const hasResult = historyLastSuccessAt.value !== null;
  const capabilityUnavailable = appStore.capabilities?.history.available === false;
  const stateLabel = loading.value ? "历史数据加载中"
    : historyError.value ? (hasResult ? "刷新失败，显示上次结果" : "历史数据加载失败")
    : capabilityUnavailable ? "历史存储能力不可用" : appStore.capabilities == null ? "历史存储能力待确认"
    : pageErrors.value.size ? "续读失败，保留已加载记录" : historyPartialWarning.value ? "部分数据不可用"
    : hasResult ? "已加载结果" : "尚未查询";
  const unknown = slices.value.get(loadedPointRef.value)?.coverage.coverage === "UNKNOWN";
  const dataEmpty = hasResult ? (unknown ? "覆盖证据不足，不能确认是否为空" : "上次成功查询未返回记录")
    : historyError.value ? historyEmptyText.value : stateLabel;
  return {
    hasResult,
    stateLabel,
    recordCount: hasResult ? String(historyRows.value.length) : "—",
    alarmSummary: relatedAlarmsUnavailable.value || hasResult ? relatedAlarmsSummaryText.value : loading.value ? "加载中" : "未知",
    alarmEmpty: relatedAlarmsUnavailable.value || hasResult ? relatedAlarmsEmptyText.value : loading.value ? "关联告警加载中" : "关联告警尚未加载，数量未知",
    dataEmpty,
    chartEmptyTitle: hasResult
      ? historySeries.value.some(series => series.coverage?.coverage === "UNKNOWN") ? "覆盖证据不足" : "已查询点位未返回记录"
      : stateLabel,
    chartEmptyDetail: hasResult
      ? "可调整设备、点位或时间范围；完整记录保留在 JSON 和历史数据表中。"
      : historyError.value ? historyEmptyText.value : capabilityUnavailable
        ? historyCapabilityMessage.value || "保留查询条件，当前不能判断历史数据是否为零。"
        : loading.value ? "主点位与对比点位分别查询，等待当前请求完成。" : "请选择设备和点位后查询历史数据。"
  };
});

</script>

<style scoped src="@/features/history/styles/history-view.css"></style>
