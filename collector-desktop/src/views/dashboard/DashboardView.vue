<template>
  <section class="overview-section dashboard-view">
    <div class="dashboard-heading">
      <div>
        <div class="dashboard-title-line">
          <h1>控制台总览</h1>
          <span class="dashboard-badge">设备连接 <b>{{ deviceState.lastSuccessAt === null ? '-' : deviceConnectionText }}</b></span>
        </div>
        <p class="dashboard-heading-note">{{ lastRefreshText }}</p>
      </div>
      <div class="dashboard-heading-actions">
        <button type="button" :disabled="dashboardLoading" @click="refreshDashboard">刷新全部</button>
        <button type="button" @click="goToDevice">设备管理</button>
        <button type="button" class="primary" @click="openLocalEditor">新增本地设备</button>
      </div>
    </div>

    <div v-if="dashboardError || dashboardPartialWarning || dashboardLoading" class="dashboard-alerts">
      <el-alert v-if="dashboardError" :title="dashboardError" type="error" :closable="false" />
      <el-alert v-else-if="dashboardPartialWarning" :title="dashboardPartialWarning" type="warning" :closable="false" />
      <div v-else class="dashboard-loading" role="status">正在刷新总览…</div>
    </div>

    <div class="dashboard-metric-rail" aria-label="设备与点位主摘要">
      <article class="dashboard-metric">
        <span>{{ incompleteScope ? '当前已加载设备' : '设备总数' }}</span><strong>{{ deviceState.lastSuccessAt === null ? '未知' : deviceCount }}</strong>
        <p v-if="devicesStale">上次读取 {{ formatTime(deviceState.lastSuccessAt) }}</p>
      </article>
      <article class="dashboard-metric">
        <span>通信已连接</span><strong>{{ riskSummary && (!incompleteScope || onlineCount) ? onlineCount : '未知' }}</strong>
        <p>通信中断：{{ riskSummary && (!incompleteScope || offlineCount) ? offlineCount : '未知' }}</p>
      </article>
      <article class="dashboard-metric">
        <span>采集异常</span><strong class="dashboard-warning">{{ riskSummary && (!incompleteScope || riskSummary.faults) ? riskSummary.faults : '未知' }}</strong>

      </article>
      <article class="dashboard-metric">
        <span>停止意图 / 已停止</span><strong>{{ riskSummary?.counts.stopped ?? '未知' }}</strong>
        <p>尚未启动：{{ riskSummary?.counts.notStarted ?? '未知' }}</p>

      </article>
      <article class="dashboard-metric">
        <span>点位数</span><strong>{{ configuredPointsKnown ? totalPointCount : '未知' }}</strong>

      </article>
    </div>

    <div class="dashboard-workspace">
    <div class="home-dashboard-row home-dashboard-primary">
      <section class="home-panel home-panel-attention">
        <div class="home-panel-head risk-head">
          <h2>优先关注</h2>
          <span class="dashboard-badge" :class="collectorToneClass" role="status">{{ riskDeviceBadge }}</span>
          <RouterLink v-if="expanded || (riskSummary && riskSummary.total > riskSummary.preview.length)"
            class="risk-link" replace :to="{ query: { ...route.query, riskLevel: undefined, riskView: expanded ? undefined : 'all' } }">
            {{ expanded ? '收起' : `查看全部 ${riskSummary?.total} 台` }}
          </RouterLink>
        </div>
        <div v-if="riskSummary && (riskSummary.total || riskView.riskLevel)" class="risk-filters" role="group" aria-label="按优先原因筛选">
          <RouterLink replace :to="{ query: { ...route.query, riskLevel: undefined } }" :class="{ 'is-selected': !riskView.riskLevel }">全部 {{ riskSummary.total }}</RouterLink>
          <RouterLink v-for="level in riskLevels" :key="level" replace :to="{ query: { ...route.query, riskView: 'all', riskLevel: level } }" :class="{ 'is-selected': riskView.riskLevel === level }">
            {{ riskLabels[level] }} {{ riskSummary.counts[level] }}
          </RouterLink>
        </div>
        <div v-if="riskSummary" class="risk-filters" role="group" aria-label="按采集质量筛选风险">
          <RouterLink replace :to="{ query: { ...route.query, quality: undefined } }" :class="{ 'is-selected': riskQuality === 'ALL' }">全部质量</RouterLink>
          <RouterLink v-for="key in riskFilters" :key="key" replace :class="{ 'is-selected': key === riskQuality }"
            :to="{ query: { ...route.query, riskView: 'all', quality: key } }">{{ qualityOptions[key] }}</RouterLink>
          <RouterLink :to="{ path: '/device', query: { quality: riskQuality }, state: { qualityFrom: 'dashboard' } }">筛选清单</RouterLink>
        </div>
        <div class="dashboard-source-note">历史存储：{{ historyState }} · 云上报：{{ reportState }}（独立于采集质量）</div>
        <div v-if="riskSourceNote" class="dashboard-source-note">{{ riskSourceNote }}</div>
        <div class="home-risk-list" :class="{ 'is-expanded': expanded }" tabindex="0" role="region" aria-label="设备异常风险，可独立滚动">
          <div v-if="!riskRows.length" class="dashboard-empty">{{ riskDeviceEmptyText }}</div>
          <div v-for="row in riskRows" :key="row.id" class="home-risk-row" :class="row.level === 'error' ? 'is-error' : 'is-warn'">
            <i class="dashboard-dot" :class="row.level === 'error' ? 'is-error' : 'is-warn'" aria-hidden="true"></i>
            <div>
              <strong>{{ row.name }}</strong>
              <small v-if="row.id !== row.name">{{ row.id }}</small>
            </div>
            <p>{{ row.reasons.join(' · ') }}</p>
            <small>有效 / 应采 {{ row.valid }}<br>最近有效 {{ qualityTime(row.lastValidSampleAt) }}</small>
            <div class="quality-links">
              <RouterLink class="risk-link" :to="{ path: '/realtime', query: { deviceId: row.id, quality: riskQuality }, state: { qualityFrom: 'dashboard' } }">实时</RouterLink>
              <RouterLink class="risk-link" :to="{ path: '/device/workbench', query: { deviceId: row.id, quality: riskQuality }, state: { qualityFrom: 'dashboard' } }">工作台</RouterLink>
              <RouterLink class="risk-link" :aria-label="`排查设备 ${row.id}`" :to="{ path: '/diagnostic', query: { deviceId: row.id, from: 'dashboard', ...riskView } }">排查</RouterLink>
            </div>
          </div>
        </div>
        <div class="home-panel-head"><h2>最近事件</h2><span class="dashboard-badge" :class="{ 'dashboard-warning': alarmsStale || alarmsUnavailable }">{{ alarmState.lastSuccessAt === null && !alarmsUnavailable ? '数据待确认' : recentAlarmBadge }}</span></div>
        <div class="home-event-list" tabindex="0" role="region" aria-label="最近告警，可独立滚动">
          <div v-if="recentAlarms.length === 0" class="dashboard-empty">{{ alarmState.lastSuccessAt === null && !alarmsUnavailable ? '正在读取最近告警' : recentAlarmEmptyText }}</div>
          <div v-for="(alarm, index) in recentAlarms" :key="alarmListKey(alarm, index)" class="home-event-row" :class="alarmToneClass(alarm)">
            <b class="home-event-level">{{ alarmLevelText(alarm.level || alarm.alarmType) }}</b>
            <div class="home-event-main"><strong :title="alarmMessage(alarm)">{{ alarmMessage(alarm) }}</strong><span>{{ alarm.deviceName || alarm.deviceId || '-' }} / {{ alarm.pointName || alarm.pointCode || '-' }}</span></div>
            <time>{{ formatTime(alarm.timestamp || alarm.occurTime) }}</time>
          </div>
        </div>
      </section>
      <section class="home-panel home-panel-devices">
        <div class="home-panel-head">
          <h2>设备运行快照</h2>
          <RouterLink class="dashboard-text-link" to="/device">全部设备</RouterLink>
        </div>
        <div v-if="devicesStale" class="dashboard-source-note">刷新失败，上次成功读取 {{ formatTime(deviceState.lastSuccessAt) }}。</div>
        <div class="home-device-list" tabindex="0" role="region" aria-label="设备运行快照，可独立滚动">
          <div v-if="deviceState.lastSuccessAt === null || deviceStore.devices.length === 0" class="dashboard-empty">{{ devicesUnavailable ? '设备运行快照暂不可用' : deviceState.lastSuccessAt === null ? '正在读取设备运行快照' : incompleteScope ? '当前已加载范围内没有设备' : '暂无已配置设备' }}</div>
          <div v-for="device in deviceSnapshotRows" :key="device.id" class="home-device-row">
            <div class="home-device-name">
              <span class="dashboard-equipment-icon" aria-hidden="true"><svg viewBox="0 0 24 24"><rect x="5" y="3" width="14" height="18" rx="2" /><path d="M8 7h8M8 11h8M8 15h3M14 15h2M8 18h3" /></svg></span>
              <div><strong :title="device.name">{{ device.name }}</strong><small :title="device.id">{{ device.id }}</small><small v-if="device.staleAt">上次快照 {{ formatTime(device.staleAt) }}</small></div>
            </div>
            <span class="dashboard-device-status" :class="device.tone" :title="device.detail"><i class="dashboard-dot" :class="device.tone" aria-hidden="true"></i>{{ device.status }}</span>
            <small class="home-device-protocol" :title="device.protocol">{{ device.protocol }}</small>
          </div>
        </div>
      </section>
    </div>

    <div class="home-dashboard-row home-dashboard-observability">
      <section class="home-panel home-panel-sources">
        <div class="home-panel-head"><h2>来源新鲜度</h2></div>
        <div class="dashboard-source-list">
          <div v-for="(source, key) in dashboardMetricStates" :key="key" class="dashboard-source-row">
            <div><strong>{{ sourceLabel(key) }}</strong><small>{{ source.lastSuccessAt === null ? '尚无成功读取' : `最后成功 ${new Date(source.lastSuccessAt).toLocaleTimeString()}` }}</small></div>
            <span v-if="key === 'alarms' && alarmHistoryDisabled" class="dashboard-badge dashboard-warning">未启用</span>
            <span v-else class="dashboard-badge" :class="{ 'dashboard-warning': source.status === 'error' }">{{ source.status === 'success' ? '已读取' : source.status === 'loading' ? '读取中' : source.status === 'error' ? '读取失败' : '未读取' }}</span>
          </div>
        </div>
      </section>

      <section class="home-panel home-panel-runtime">
        <div class="home-panel-head"><h2>系统资源与线程池</h2><span>{{ runtimeState }}</span></div>
        <div class="resource-rows">
          <div v-for="gauge in resourceDisplayRows.slice(0, 2)" :key="gauge.label" class="resource-row">
            <div><span>{{ gauge.label }}</span><strong>{{ gauge.value }}</strong></div>
            <div class="resource-load-track" :class="{ 'is-unknown': !gauge.known }" :aria-label="gauge.known ? `${gauge.label} ${gauge.value}` : `${gauge.label} 未知`"><i v-if="gauge.known" :style="{ width: `calc(${gauge.degrees} / 360 * 100%)` }"></i></div>
          </div>
          <div class="resource-row"><div><span>采集线程池</span><strong>{{ collectionPoolDisplay }}</strong></div><div class="resource-load-track is-unknown" aria-label="采集线程池利用率未知"></div></div>
          <div class="resource-row"><div><span>遥测队列</span><strong>未知</strong></div><div class="resource-load-track is-unknown" aria-label="遥测队列指标未知"></div></div>
          <div v-for="gauge in resourceDisplayRows.slice(2)" :key="gauge.label" class="resource-row resource-row-secondary">
            <div><span>{{ gauge.label }}</span><strong>{{ gauge.value }}</strong></div>
            <div class="resource-load-track" :class="{ 'is-unknown': !gauge.known }" :aria-label="gauge.known ? `${gauge.label} ${gauge.value}` : `${gauge.label} 未知`"><i v-if="gauge.known" :style="{ width: `calc(${gauge.degrees} / 360 * 100%)` }"></i></div>
          </div>
        </div>
        <div class="resource-runtime-summary" :title="resourceSummaryDisplay.title">
          <div><span>活跃线程（汇总）</span><strong>{{ resourceSummaryDisplay.activeThreads }} / {{ resourceSummaryDisplay.maxThreads }}</strong><span>队列积压（汇总）</span><strong :class="{ 'dashboard-warning': resourceSummaryDisplay.queuedTasks !== '-' && Number(resourceSummaryDisplay.queuedTasks) > 0 }">{{ resourceSummaryDisplay.queuedTasks }}</strong></div>
          <div class="resource-load-track" :class="{ 'is-unknown': resourceSummaryDisplay.maxThreads === '-' }"><i v-if="resourceSummaryDisplay.maxThreads !== '-'" :style="{ width: resourceSummaryDisplay.threadUsage }"></i></div>
        </div>
      </section>

      <details class="home-panel home-panel-report dashboard-technical-details">
        <summary>技术拓扑与上报链路 <span>{{ reportState }}</span></summary>
        <div class="dashboard-pipeline" role="list" aria-label="设备采集、遥测管线、可靠发件箱、云端确认">
          <template v-for="(stage, index) in pipelineStages" :key="stage.label">
            <span v-if="index" class="dashboard-pipeline-arrow" aria-hidden="true">→</span>
            <div class="dashboard-pipeline-node" :class="stage.tone" role="listitem">
              <svg viewBox="0 0 24 24" aria-hidden="true">
                <template v-if="index === 0"><rect x="5" y="3" width="14" height="18" rx="2" /><path d="M8 7h8M8 11h8M8 15h3M14 15h2" /></template>
                <template v-else-if="index === 1"><ellipse cx="12" cy="5" rx="7" ry="3" /><path d="M5 5v14c0 4 14 4 14 0V5M5 12c0 4 14 4 14 0" /></template>
                <template v-else-if="index === 2"><path d="M6 18H5a4 4 0 0 1-1-8 8 8 0 0 1 15-1 5 5 0 0 1 0 9h-1M12 20V9m-4 4 4-4 4 4" /></template>
                <path v-else d="m12 2 8 4v6c0 5-8 10-8 10S4 17 4 12V6l8-4m-4 10 3 3 5-6" />
              </svg>
              <strong>{{ stage.label }}</strong><small>{{ stage.text }}</small>
            </div>
          </template>
        </div>
        <p class="dashboard-panel-note">发送成功、云端 ACK 与影子提交分别推进，不能混为一个“成功”。</p>
        <RouterLink class="dashboard-technical-link" to="/cloud">查看云链路详情</RouterLink>
        <details class="dashboard-topology-details">
          <summary>技术拓扑与连接指标 <span>{{ reportState }}</span></summary>
          <div class="topology-flow" aria-label="数据采集与上报技术拓扑">
          <div class="topology-node" :class="collectorToneClass" :title="collectorDetail">
            <span class="topology-icon">采</span><strong>采集器</strong>
            <span class="topology-status-dots"><i class="dashboard-dot" :class="runningToneClass"></i><i class="dashboard-dot" :class="collectorToneClass"></i>连接与风险</span>
          </div>
          <span class="topology-connector" aria-hidden="true"></span>
          <div class="topology-node" :class="gatewayToneClass" :title="gatewayDetail">
            <span class="topology-icon">网</span><strong>边缘网关</strong><small :title="nodeIdentity">{{ nodeIdentity }}</small>
          </div>
          <span class="topology-connector" aria-hidden="true"></span>
          <div class="topology-storage-stack">
            <div class="topology-storage-pill" title="Redis 缓存状态"><span>Redis 缓存</span><i class="dashboard-dot" :class="cacheToneClass"></i></div>
            <div class="topology-storage-pill" title="TDengine 历史存储状态"><span>TDengine</span><i class="dashboard-dot" :class="storageToneClass"></i></div>
          </div>
          <span class="topology-connector" aria-hidden="true"></span>
          <div class="topology-node" :class="cloudToneClass" :title="reportState">
            <span class="topology-icon">云</span><strong>云平台</strong><small :title="reportState">{{ reportState }}</small>
          </div>
        </div>
          <div class="topology-foot"><span><i class="dashboard-dot is-ok"></i>状态指标已加载</span><span><i class="dashboard-dot is-warn"></i>风险 / 上次数据</span><span><i class="dashboard-dot is-muted"></i>未知</span></div>
        </details>
      </details>
    </div>
    </div>

    <details class="home-panel dashboard-secondary-metrics" aria-label="补充运行指标">
      <summary>补充运行指标</summary>
    <div class="dashboard-auxiliary-rail" aria-label="其他运行摘要">
      <article class="dashboard-metric">
        <span>设备运行</span>
        <strong>{{ deviceState.lastSuccessAt === null ? '未知' : onlineCount }}<small v-if="deviceState.lastSuccessAt !== null">/ {{ deviceCount }} 在线</small></strong>
        <div v-if="deviceState.lastSuccessAt !== null && deviceCount > 0" class="dashboard-health-bar" aria-hidden="true"><i v-for="segment in deviceHealthSegments" :key="segment.status" :class="segment.tone" :style="{ flexGrow: segment.count }"></i></div>
        <p>{{ devicesUnavailable ? '设备数据暂不可用' : deviceState.lastSuccessAt === null ? '设备数据待确认' : devicesStale ? '刷新失败 · 上次设备数据' : '来自设备运行快照' }}</p>
      </article>
      <article class="dashboard-metric">
        <span>已配置点位</span>
        <strong>{{ configuredPointsKnown ? totalPointCount : '未知' }}<small v-if="configuredPointsKnown">个</small></strong>
        <p>{{ devicesUnavailable ? '设备数据暂不可用' : deviceState.lastSuccessAt === null ? '设备数据待确认' : !configuredPointsKnown ? '设备清单缺少点位数量' : devicesStale ? '刷新失败 · 上次设备清单' : '来自设备配置清单' }}</p>
      </article>
      <article class="dashboard-metric">
        <span>未确认告警</span>
        <strong>未知</strong>
        <p>当前来源仅含最近告警，不能确定未确认总数</p>
        <RouterLink class="dashboard-text-link" to="/alarm">查看告警与处理记录</RouterLink>
      </article>
      <article class="dashboard-metric">
        <span>上报待处理</span>
        <strong :class="{ 'dashboard-warning': outboxDisplay.pending !== null && outboxDisplay.pending > 0 }">{{ outboxDisplay.pending ?? '未知' }}<small v-if="outboxDisplay.pending !== null">条待发送</small></strong>
        <p>{{ outboxDisplay.note }}</p>
      </article>
    </div>
      <div class="dashboard-secondary-rail">
        <article v-for="card in secondaryOverviewCards" :key="card.label" class="dashboard-metric" :class="{ 'dashboard-link-metric': card.label === '云上报链路' }">
          <span>{{ card.label }}</span>
          <strong :class="{ 'dashboard-warning': card.label === '全局告警' && Number(card.value) > 0 }" :title="String(card.value)"><i v-if="card.label === '云上报链路'" class="dashboard-dot" :class="cloudToneClass" aria-hidden="true"></i>{{ card.value }}</strong>
          <p v-if="card.meta" class="dashboard-metric-meta"><span v-for="item in card.meta" :key="String(item[0])">{{ item[0] }} <b>{{ item[1] }}</b></span></p>
          <p v-else>{{ card.subtext }}</p>
        </article>
      </div>
    </details>

    <LocalDeviceEditor v-model="localEditorVisible" :editing-bundle="editingBundle" :protocols="protocolStore.protocols" @saved="handleLocalSaved" />
  </section>
</template>

<script setup lang="ts">
import { ElMessage } from "element-plus";
import { computed, onBeforeUnmount, onMounted, reactive, ref } from "vue";
import { useRoute, useRouter } from "vue-router";

import { getRecentAlarms } from "@/api/data.api";
import { getCacheMetrics, getCloudReportMetrics, getPerformanceDetail, getRuntimeStatus, getStorageMetrics, getSystemResources } from "@/api/monitor.api";
import LocalDeviceEditor from "@/features/device/components/LocalDeviceEditor.vue";
import {
  buildDashboardFatalError,
  buildDashboardInitializeError,
  buildDashboardPartialWarning,
  createDashboardMetricState,
  DASHBOARD_METRIC_LABELS,
  isDashboardMetricStale,
  isDashboardMetricUnavailable,
  runDashboardMetric,
  type DashboardMetricKey,
  type DashboardMetricState
} from "@/features/dashboard/utils/dashboard-metric-state";
import { createDashboardRefreshCycle } from "@/features/dashboard/utils/dashboard-request-lifecycle";
import { deviceQuality, qualityOptions, qualityTime, riskFilters } from "@/features/realtime/utils/acquisition-quality";
import { buildDeviceRiskSummary, riskLabels, riskLevels, riskViewQuery, visibleRiskRows } from "@/features/dashboard/utils/device-risk-summary";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import { useProtocolStore } from "@/stores/protocol.store";
import type { LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import { ALARM_HISTORY_DISABLED, normalizeAlarmHistoryRows } from "@/features/alarm/utils/alarm-history-utils";
import { buildAlarmIdentity } from "@/features/alarm/utils/alarm-utils";
import type { AlarmRow, CacheMetricsSnapshot, CloudReportMetricsResponse, ConsoleRuntimeStatusSnapshot, PerformanceStatsSnapshot, StorageMetricsSnapshot, SystemResourceSnapshot } from "@/types/monitor";
import type { LocalDeviceBundle } from "@/features/device/utils/local-device-utils";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const protocolStore = useProtocolStore();
const router = useRouter();
const route = useRoute();

const recentAlarms = ref<AlarmRow[]>([]);
const reportMetrics = ref<CloudReportMetricsResponse | null>(null);
const runtimeStatus = ref<ConsoleRuntimeStatusSnapshot | null>(null);
const systemResource = ref<SystemResourceSnapshot | null>(null);
const cacheMetrics = ref<CacheMetricsSnapshot | null>(null);
const storageMetrics = ref<StorageMetricsSnapshot | null>(null);
const performanceDetail = ref<PerformanceStatsSnapshot | null>(null);
const lastRefresh = ref<Date | null>(null);
const dashboardLoading = ref(false);
const dashboardError = ref("");
const dashboardPartialWarning = ref("");
const localEditorVisible = ref(false);
const editingBundle = ref<LocalDeviceBundle | null>(null);

const dashboardRefreshCycle = createDashboardRefreshCycle();
const dashboardMetricStates = reactive<Record<DashboardMetricKey, DashboardMetricState>>({
  devices: createDashboardMetricState(),
  alarms: createDashboardMetricState(),
  report: createDashboardMetricState(),
  runtime: createDashboardMetricState(),
  systemResource: createDashboardMetricState(),
  cache: createDashboardMetricState(),
  storage: createDashboardMetricState(),
  performance: createDashboardMetricState()
});

const dashboardSourceKeys: DashboardMetricKey[] = ["devices", "alarms", "report", "runtime", "systemResource", "cache", "storage", "performance"];

const nodeIdentity = computed(() => appStore.platform === "browser" ? "本地浏览器" : `Electron/${appStore.platform}`);
const deviceState = computed(() => dashboardMetricStates.devices);
const alarmState = computed(() => dashboardMetricStates.alarms);
const reportMetricState = computed(() => dashboardMetricStates.report);
const runtimeMetricState = computed(() => dashboardMetricStates.runtime);
const systemResourceState = computed(() => dashboardMetricStates.systemResource);
const cacheMetricState = computed(() => dashboardMetricStates.cache);
const storageMetricState = computed(() => dashboardMetricStates.storage);
const performanceMetricState = computed(() => dashboardMetricStates.performance);
const deviceCount = computed(() => deviceStore.devices.length);
const communication = computed(() => {
  const excluded = new Set(deviceStore.unverifiedDeviceIds);
  let connected = 0, disconnected = 0;
  for (const device of deviceStore.devices) {
    if (excluded.has(device.normalizedId) || device.runtimeStale || device.runtimeError || !device.runtime?.running) continue;
    if (device.runtime.transport === "CONNECTED") connected++;
    if (device.runtime.transport === "DISCONNECTED") disconnected++;
  }
  return { connected, disconnected };
});
const onlineCount = computed(() => communication.value.connected);
const offlineCount = computed(() => communication.value.disconnected);
const totalPointCount = computed(() => deviceStore.totalPointCount);
const devicesUnavailable = computed(() => isDashboardMetricUnavailable(deviceState.value));
const devicesStale = computed(() => isDashboardMetricStale(deviceState.value));
const alarmsUnavailable = computed(() => isDashboardMetricUnavailable(alarmState.value));
const alarmsStale = computed(() => isDashboardMetricStale(alarmState.value));
const alarmHistoryDisabled = computed(() => alarmState.value.error === ALARM_HISTORY_DISABLED);
const reportUnavailable = computed(() => isDashboardMetricUnavailable(reportMetricState.value));
const reportStale = computed(() => isDashboardMetricStale(reportMetricState.value));
const runtimeUnavailable = computed(() => isDashboardMetricUnavailable(runtimeMetricState.value));
const runtimeStale = computed(() => isDashboardMetricStale(runtimeMetricState.value));
const systemResourceUnavailable = computed(() => isDashboardMetricUnavailable(systemResourceState.value));
const systemResourceStale = computed(() => isDashboardMetricStale(systemResourceState.value));
const cacheStale = computed(() => isDashboardMetricStale(cacheMetricState.value));
const cacheUnavailable = computed(() => isDashboardMetricUnavailable(cacheMetricState.value));
const storageStale = computed(() => isDashboardMetricStale(storageMetricState.value));
const storageUnavailable = computed(() => isDashboardMetricUnavailable(storageMetricState.value));
const performanceStale = computed(() => isDashboardMetricStale(performanceMetricState.value));
const performanceUnavailable = computed(() => isDashboardMetricUnavailable(performanceMetricState.value));
const riskView = computed(() => riskViewQuery(route.query));

const riskQuality = computed(() => riskFilters.find(key => key === route.query.quality) ?? "ALL");
const expanded = computed(() => riskView.value.riskView === "all");
const riskSummary = computed(() => deviceState.value.status === "success" && deviceStore.catalogState === "ready" && !deviceStore.error && !dashboardError.value
  ? buildDeviceRiskSummary(deviceStore.devices, deviceStore.unverifiedDeviceIds) : null);
const incompleteScope = computed(() => deviceStore.remoteUnavailable || deviceStore.unverifiedDeviceIds.length > 0 || Boolean(riskSummary.value?.counts.unknown || riskSummary.value?.incomplete));
const riskRows = computed(() => riskSummary.value ? visibleRiskRows(riskSummary.value, riskView.value.riskLevel, expanded.value, riskQuality.value) : []);
const deviceConnectionText = computed(() => devicesUnavailable.value ? "-" : `${onlineCount.value}/${deviceCount.value}`);
const historyState = computed(() => {
  if (storageUnavailable.value) return "不可用";
  if (storageStale.value) return "上次数据已过期";
  if (storageMetricState.value.status !== "success") return "未评估";
  if (storageMetrics.value?.enabled === false) return "未启用";
  const status = storageMetrics.value?.status?.toUpperCase();
  if (["UP", "HEALTHY", "OK", "NORMAL"].includes(status ?? "")) return "可用";
  if (["ERROR", "DOWN", "FAILED", "DEGRADED"].includes(status ?? "")) return "异常";
  return "未评估";
});
const reportState = computed(() => {
  if (reportUnavailable.value) return "数据不可用";
  if (reportStale.value) return "刷新失败 · 上次数据";
  if (reportMetricState.value.status === "loading" && reportMetrics.value) return "刷新中 · 上次数据";
  return reportMetrics.value?.statusText || reportMetrics.value?.status || (reportMetrics.value ? "已加载" : "未知");
});
const runtimeState = computed(() => {
  if (systemResourceUnavailable.value) return "系统资源不可用";
  if (systemResourceStale.value) return "系统资源刷新失败 · 上次数据";
  if (runtimeUnavailable.value) return "运行状态不可用";
  if (runtimeStale.value) return "运行状态刷新失败 · 上次数据";
  if (performanceStale.value || performanceUnavailable.value) return "性能详情刷新失败";
  return systemResource.value || runtimeStatus.value ? "资源已加载" : "资源未知";
});
const lastRefreshText = computed(() => {
  if (!lastRefresh.value) {
    return "等待刷新";
  }
  const suffix = dashboardPartialWarning.value ? " · 部分数据降级" : "";
  return `刷新于 ${lastRefresh.value.toLocaleTimeString()}${suffix}`;
});
const recentAlarmBadge = computed(() => {
  if (alarmHistoryDisabled.value) return alarmsStale.value ? "未启用 · 上次数据" : "未启用";
  if (alarmsUnavailable.value) return "数据不可用";
  if (alarmsStale.value) return `${recentAlarms.value.length} 条 · 上次数据`;
  return `${recentAlarms.value.length} 条`;
});
const recentAlarmEmptyText = computed(() => {
  if (alarmHistoryDisabled.value) return ALARM_HISTORY_DISABLED;
  if (alarmsUnavailable.value) return "最近告警数据暂不可用";
  return alarmsStale.value ? "本次读取失败，上次未查到告警记录" : "暂无告警记录";
});
const riskDeviceBadge = computed(() => {
  const summary = riskSummary.value;
  if (!summary) return "风险未知";
  if (!deviceCount.value) return incompleteScope.value ? "风险未知" : "无设备";
  if (!summary.total) return incompleteScope.value ? "风险未知" : "未发现风险";
  const shown = riskView.value.riskLevel || riskQuality.value !== "ALL" ? `筛选后 ${riskRows.value.length} 台` : expanded.value ? "已全部展示" : `展示前 ${summary.preview.length} 台`;
  return `${incompleteScope.value ? "当前已加载范围内" : "共"} ${summary.total} 台风险，${shown}`;
});
const riskSourceNote = computed(() => {
  if (!riskSummary.value) return deviceState.value.lastSuccessAt ? `上次成功读取 ${formatTime(deviceState.value.lastSuccessAt)}` : "";
  const unknown = riskSummary.value.counts.unknown;
  return [riskSummary.value.incomplete ? "部分应采点尚未评估，不能确认整体质量" : "", deviceStore.remoteUnavailable ? "远端清单不完整，仅统计当前已加载设备" : "", unknown ? `${unknown} 台状态或身份未核实，不计入风险数` : ""].filter(Boolean).join("；");
});
const riskDeviceEmptyText = computed(() => {
  if (!riskSummary.value) return dashboardError.value || deviceState.value.status === "error" || deviceStore.catalogState === "failed" ? "设备状态读取失败，风险未知" : "正在读取设备状态";
  if (!deviceCount.value) return incompleteScope.value ? "当前已加载范围内没有设备" : "暂无已配置设备";
  if (riskSummary.value.total) return incompleteScope.value ? "已核实的设备中没有匹配项，部分来源仍待核对。" : "当前筛选条件下没有匹配的风险设备";
  return incompleteScope.value ? "当前已加载范围不完整，无法确认全部设备风险" : "本次清单未发现设备风险";
});

const overviewCards = computed(() => {
  const runtimeCacheRatio = ratioFrom(runtimeStatus.value?.cache?.totalHitRate ?? null);
  const cacheRatio = ratioFrom(cacheMetrics.value?.totalHitRate ?? null) ?? runtimeCacheRatio;
  const devicesMeta = devicesUnavailable.value
    ? [["状态", "设备数据不可用"]]
    : [["已连接", onlineCount.value], ["未连接", offlineCount.value], ...(devicesStale.value ? [["状态", "显示上次成功数据"]] : [])];
  const pointMeta = devicesUnavailable.value
    ? [["状态", "设备数据不可用"]]
    : [["连接配置", deviceCount.value], ["上报属性", reportMetrics.value?.configured?.reportFieldPointCount ?? reportMetrics.value?.configured?.reportablePointCount ?? "-"], ...(devicesStale.value ? [["状态", "显示上次成功数据"]] : [])];
  const runningMeta = devicesUnavailable.value
    ? [["状态", "设备数据不可用"]]
    : [["缺失连接", offlineCount.value], ["通信已连接", onlineCount.value], ...(devicesStale.value ? [["状态", "显示上次成功数据"]] : [])];
  const alarmSubtext = alarmsUnavailable.value
    ? "告警数据暂不可用"
    : (alarmsStale.value ? "刷新失败，显示上次成功数据" : (recentAlarms.value.length ? "最近告警记录" : "本次未查到告警记录"));
  const cacheSubtext = cacheMetricState.value.status === "error" && runtimeCacheRatio !== null && !cacheMetrics.value
    ? "缓存独立指标不可用，使用运行状态快照"
    : (cacheUnavailable.value && cacheRatio === null ? "缓存指标不可用" : (cacheStale.value ? "刷新失败，显示上次成功数据" : "缓存访问指标"));
  const reportSubtext = reportUnavailable.value
    ? "上报监控数据不可用"
    : (reportStale.value ? "刷新失败，显示上次成功数据" : "上报状态已加载");
  return [
    { label: "采集器总数", value: devicesUnavailable.value ? "-" : deviceCount.value, meta: devicesMeta },
    { label: "点位总数", value: devicesUnavailable.value ? "-" : totalPointCount.value, meta: pointMeta },
    { label: "全局告警", value: alarmsUnavailable.value ? "-" : recentAlarms.value.length, subtext: alarmSubtext },
    { label: "运行设备", value: devicesUnavailable.value ? "-" : onlineCount.value, meta: runningMeta },
    { label: "缓存命中率", value: cacheRatio === null ? "-" : percentText(cacheRatio), ring: true, subtext: cacheSubtext },
    { label: "云上报链路", value: reportState.value, subtext: reportSubtext }
  ];
});

const collectorToneClass = computed(() => {
  const summary = riskSummary.value;
  if (!summary) return devicesStale.value ? "is-warn" : "is-muted";
  if (summary.highest === "error") return "is-error";
  if (summary.highest || incompleteScope.value) return "is-warn";
  return summary.counts.healthy ? "is-ok" : "is-muted";
});
const runningToneClass = computed(() => devicesUnavailable.value ? "is-muted" : (devicesStale.value ? "is-warn" : (onlineCount.value > 0 ? "is-ok" : "is-muted")));
const gatewayToneClass = computed(() => runtimeUnavailable.value ? "is-muted" : (runtimeStale.value ? "is-warn" : (runtimeStatus.value ? "is-ok" : "is-muted")));
const cacheToneClass = computed(() => {
  const hasRuntimeFallback = ratioFrom(runtimeStatus.value?.cache?.totalHitRate ?? null) !== null;
  if (cacheStale.value || (cacheMetricState.value.status === "error" && hasRuntimeFallback)) return "is-warn";
  if (cacheUnavailable.value && !hasRuntimeFallback) return "is-muted";
  return ratioFrom(cacheMetrics.value?.totalHitRate ?? runtimeStatus.value?.cache?.totalHitRate ?? null) === null ? "is-muted" : "is-ok";
});
const storageToneClass = computed(() => historyState.value === "可用" ? "is-ok" : historyState.value === "异常" || storageStale.value ? "is-warn" : "is-muted");
const cloudToneClass = computed(() => {
  if (reportUnavailable.value) return "is-muted";
  if (reportStale.value) return "is-warn";
  const status = String(reportMetrics.value?.status || "UNKNOWN").toUpperCase();
  if (["ERROR", "FAILED", "DOWN"].includes(status)) return "is-error";
  if (["WARN", "WARNING", "DEGRADED"].includes(status)) return "is-warn";
  return reportMetrics.value ? "is-ok" : "is-muted";
});
const collectorDetail = computed(() => devicesUnavailable.value ? "设备数据暂不可用" : `${onlineCount.value}/${deviceCount.value} 已连接${devicesStale.value ? "，显示上次成功数据" : ""}`);
const gatewayDetail = computed(() => runtimeUnavailable.value ? "运行状态不可用" : (runtimeStale.value ? "运行状态刷新失败，显示上次成功数据" : (runtimeStatus.value ? "处理指标已加载" : "处理性能数据不可用")));
const resourceGauges = computed(() => {
  const resource = systemResourceUnavailable.value ? null : systemResource.value;
  const cpu = ratioFrom(resource?.systemCpuLoad ?? resource?.processCpuLoad ?? null);
  const totalMemory = optionalNumber(resource?.totalPhysicalMemorySize ?? null);
  const freeMemory = optionalNumber(resource?.freePhysicalMemorySize ?? null);
  const memory = totalMemory !== null && freeMemory !== null && totalMemory > 0 ? 1 - freeMemory / totalMemory : null;
  const heapUsed = optionalNumber(resource?.heapUsed ?? null);
  const heapMax = optionalNumber(resource?.heapMax ?? null);
  const heap = heapUsed !== null && heapMax !== null && heapMax > 0 ? heapUsed / heapMax : null;
  return [
    { label: "CPU 使用率", tone: cpu === null ? "muted" : "blue", value: percentText(cpu), degrees: ratioDegrees(cpu) },
    { label: "内存使用率", tone: memory === null ? "muted" : "orange", value: percentText(memory), degrees: ratioDegrees(memory) },
    { label: "JVM 堆内存", tone: heap === null ? "muted" : "green", value: percentText(heap), degrees: ratioDegrees(heap) }
  ];
});
const resourceSummary = computed(() => {
  const resource = systemResourceUnavailable.value ? null : systemResource.value;
  const pools = resource?.threadPools || {};
  let activeThreads = 0;
  let maxThreads = 0;
  let queuedTasks = 0;
  let rejectedTasks = 0;
  for (const pool of Object.values(pools)) {
    activeThreads += numberValue(pool?.activeCount, 0);
    maxThreads += numberValue(pool?.maxPoolSize, 0);
    queuedTasks += numberValue(pool?.queueSize, 0);
    rejectedTasks += numberValue(pool?.rejectedCount, 0);
  }
  const executor = reportMetrics.value?.executor;
  if (maxThreads === 0 && executor) {
    activeThreads = numberValue(executor.activeCount, 0);
    maxThreads = numberValue(executor.maxPoolSize, 0);
    queuedTasks = numberValue(executor.queueSize, 0);
    rejectedTasks = numberValue(executor.rejectedCount, 0);
  }
  const perf = performanceUnavailable.value ? null : performanceDetail.value;
  if (maxThreads === 0 && perf) {
    rejectedTasks = numberValue(perf.batchDispatchRejectedCount, 0) + numberValue(perf.collectRejectedCount, 0) + numberValue(perf.processRejectedCount, 0);
  }
  const usage = maxThreads > 0 ? Math.max(0, Math.min(100, Math.round((activeThreads / maxThreads) * 100))) : 0;
  return {
    activeThreads: maxThreads > 0 ? String(activeThreads) : "-",
    maxThreads: maxThreads > 0 ? String(maxThreads) : "-",
    queuedTasks: maxThreads > 0 ? String(queuedTasks) : "-",
    threadUsage: `${usage}%`,
    title: maxThreads > 0 ? `累计拒绝 ${rejectedTasks || "-"} 次，JVM 线程 ${resource?.threadCount ?? "-"} 个` : "运行资源数据暂不可用"
  };
});

// 以下仅为只读呈现适配；不改变原始指标、请求、成功提交与生命周期。
const configuredPointsKnown = computed(() => deviceState.value.lastSuccessAt !== null && deviceStore.devices.every((device) => {
  const selected = typeof device.pointCount === "number" ? device.pointCount
    : Array.isArray(device.points) ? device.points.length
      : device["pointTotal"] ?? device["pointsCount"] ?? device["dataPointCount"];
  return typeof selected === "number" && Number.isFinite(selected) && selected >= 0;
}));
const deviceSnapshotRows = computed(() => deviceState.value.lastSuccessAt === null ? [] : deviceStore.devices.map((device) => {
  const quality = deviceQuality(device, !!riskSummary.value && !deviceStore.unverifiedDeviceIds.includes(device.normalizedId));
  const status = device.runtimeStale ? (device.runtime ? "STALE" : "UNKNOWN") : String(device.status || "UNKNOWN").toUpperCase();
  const labels: Record<string, string> = { ONLINE: "在线", CONNECTING: "连接中", ERROR: "异常", OFFLINE: "离线", DISABLED: "未启用", STALE: "上次状态", UNKNOWN: "状态未知" };
  return {
    id: device.normalizedId,
    name: device.displayName || device.normalizedId,
    protocol: device.displayProtocol,
    staleAt: device.runtimeStale ? device.runtime?.generatedAt : undefined,
    status: quality.stopped ? quality.phase : quality.fault || quality.healthy ? quality.health : labels[status] === "在线" ? "待核实" : labels[status] || "未知",
    tone: quality.healthy ? "is-ok" : quality.fault ? "is-error" : ["CONNECTING", "STALE"].includes(status) ? "is-warn" : "is-muted",
    detail: [quality.phase, quality.transport, `有效 / 应采 ${quality.valid}`, quality.advice].filter(Boolean).join(" · ")
  };
}));
const deviceHealthSegments = computed(() => {
  const summary = riskSummary.value;
  const segments = [
    { status: "HEALTHY", tone: "is-ok", count: summary?.counts.healthy ?? 0 },
    { status: "RISK", tone: "is-warn", count: summary?.total ?? 0 },
    { status: "OTHER", tone: "is-muted", count: deviceCount.value - (summary?.counts.healthy ?? 0) - (summary?.total ?? 0) }
  ];
  return segments.filter((segment) => segment.count > 0);
});
const outboxDisplay = computed(() => {
  const loaded = reportMetricState.value.lastSuccessAt !== null;
  const outbox = loaded ? reportMetrics.value?.outbox : undefined;
  const pending = typeof outbox?.pendingCount === "number" && Number.isFinite(outbox.pendingCount) && outbox.pendingCount >= 0 ? outbox.pendingCount : null;
  const isolated = typeof outbox?.isolatedCount === "number" && Number.isFinite(outbox.isolatedCount) && outbox.isolatedCount >= 0 ? outbox.isolatedCount : null;
  const sourceNote = reportStale.value ? " · 上次上报数据" : reportMetricState.value.status === "loading" && loaded ? " · 刷新中，上次上报数据" : "";
  const note = !loaded ? reportUnavailable.value ? "上报数据暂不可用" : "上报数据待确认"
    : `${outbox?.enabled === false ? "发件箱未启用 · " : ""}隔离消息 ${isolated ?? "未知"}${isolated === null ? "" : " 条"}${sourceNote}`;
  return { pending, isolated, note };
});
const pipelineStages = computed(() => [
  { label: "设备采集", text: deviceState.value.lastSuccessAt === null ? "运行快照未知" : collectorDetail.value, tone: collectorToneClass.value },
  { label: "遥测管线", text: "阶段指标未知", tone: "is-muted" },
  { label: "可靠发件箱", text: outboxDisplay.value.note, tone: outboxDisplay.value.isolated !== null && outboxDisplay.value.isolated > 0 ? "is-warn" : reportStale.value ? "is-warn" : "is-muted" },
  { label: "云端确认", text: "ACK 运行计数未知", tone: "is-muted" }
]);
const resourceDisplayRows = computed(() => {
  const resource = systemResourceState.value.lastSuccessAt === null ? null : systemResource.value;
  const values = [resource?.systemCpuLoad ?? resource?.processCpuLoad, resource?.totalPhysicalMemorySize, resource?.freePhysicalMemorySize, resource?.heapUsed, resource?.heapMax];
  const available = values.map((value) => typeof value === "number" && Number.isFinite(value) && value >= 0);
  const known = [available[0], available[1] && available[2] && Number(values[1]) > 0, available[3] && available[4] && Number(values[4]) > 0];
  return resourceGauges.value.map((gauge, index) => ({ ...gauge, known: known[index], value: known[index] ? gauge.value : "-" }));
});
const collectionPoolDisplay = computed(() => {
  const pool = systemResourceState.value.lastSuccessAt === null ? undefined : systemResource.value?.threadPools?.asyncCollectorExecutor;
  return typeof pool?.activeCount === "number" && Number.isFinite(pool.activeCount) && pool.activeCount >= 0
    && typeof pool.maxPoolSize === "number" && Number.isFinite(pool.maxPoolSize) && pool.maxPoolSize > 0
    ? `${pool.activeCount} / ${pool.maxPoolSize} 工作线程${systemResourceStale.value ? " · 上次数据" : ""}` : "未知";
});
const resourceSummaryDisplay = computed(() => {
  const resource = systemResourceUnavailable.value ? null : systemResource.value;
  const pools = Object.values(resource?.threadPools || {});
  const usesPools = pools.some((pool) => typeof pool.maxPoolSize === "number" && pool.maxPoolSize > 0);
  const selected = usesPools ? pools : reportMetrics.value?.executor ? [reportMetrics.value.executor] : [];
  const sourceKnown = usesPools ? systemResourceState.value.lastSuccessAt !== null : reportMetricState.value.lastSuccessAt !== null;
  const known = sourceKnown && selected.length > 0 && selected.every((pool) => [pool.activeCount, pool.maxPoolSize, pool.queueSize].every((value) => typeof value === "number" && Number.isFinite(value) && value >= 0));
  return known ? resourceSummary.value : { ...resourceSummary.value, activeThreads: "-", maxThreads: "-", queuedTasks: "-", title: "线程池字段缺失或来源未知；不以默认零表示使用量" };
});
const secondaryOverviewCards = computed(() => overviewCards.value.map((card) => {
  if (["采集器总数", "运行设备"].includes(card.label) && deviceState.value.lastSuccessAt === null) return { ...card, value: "未知", meta: undefined, subtext: devicesUnavailable.value ? "设备数据暂不可用" : "设备数据待确认" };
  if (card.label === "点位总数" && !configuredPointsKnown.value) return { ...card, value: "未知", meta: undefined, subtext: "配置点位数量未知" };
  if (card.label === "全局告警" && alarmHistoryDisabled.value) return { ...card, value: "未知", subtext: ALARM_HISTORY_DISABLED };
  if (card.label === "全局告警") return { ...card, value: alarmState.value.lastSuccessAt === null ? "未知" : card.value, subtext: alarmState.value.lastSuccessAt === null ? "最近告警数据未取得，不提供未确认总数" : `${card.subtext} · 仅最近 ${recentAlarms.value.length} 条，不是未确认总数` };
  if (card.label === "缓存命中率") {
    const selected = cacheMetrics.value?.totalHitRate ?? runtimeStatus.value?.cache?.totalHitRate;
    const sourceKnown = cacheMetrics.value?.totalHitRate != null ? cacheMetricState.value.lastSuccessAt !== null : runtimeMetricState.value.lastSuccessAt !== null;
    return { ...card, value: sourceKnown && typeof selected === "number" && Number.isFinite(selected) && selected >= 0 ? percentText(ratioFrom(selected)) : "未知" };
  }
  return card;
}));

onMounted(() => {
  void loadDashboard();
});

onBeforeUnmount(() => {
  dashboardRefreshCycle.invalidate();
  dashboardLoading.value = false;
});

async function refreshDashboard() {
  await loadDashboard();
}

async function loadDashboard() {
  const ticket = dashboardRefreshCycle.begin();
  dashboardLoading.value = true;
  dashboardError.value = "";
  try {
    await appStore.initialize();
    if (!dashboardRefreshCycle.isLatest(ticket)) {
      return;
    }
    const results = await Promise.all(dashboardSourceKeys.map((key) => runDashboardMetric({
      key,
      state: dashboardMetricStates[key],
      loader: () => loadDashboardMetric(key),
      commit: (value) => commitDashboardMetric(key, value),
      isLatest: () => dashboardRefreshCycle.isLatest(ticket)
    })));
    if (!dashboardRefreshCycle.isLatest(ticket)) {
      return;
    }
    const successKeys = results.filter((result) => result.status === "success").map((result) => result.key);
    const failedKeys = results.filter((result) => result.status === "error").map((result) => result.key);
    if (successKeys.length > 0) {
      lastRefresh.value = new Date();
    }
    if (failedKeys.length === dashboardSourceKeys.length) {
      dashboardError.value = buildDashboardFatalError(failedKeys.map((key) => sourceLabel(key)).join("、"));
      dashboardPartialWarning.value = "";
      return;
    }
    dashboardError.value = "";
    const failures = failedKeys.filter((key) => key !== "alarms" || !alarmHistoryDisabled.value);
    dashboardPartialWarning.value = [buildDashboardPartialWarning(failures), alarmHistoryDisabled.value ? ALARM_HISTORY_DISABLED : ""]
      .filter(Boolean).join("；");
  } catch (error) {
    if (dashboardRefreshCycle.isLatest(ticket)) {
      dashboardError.value = buildDashboardInitializeError(error);
      dashboardPartialWarning.value = "";
    }
  } finally {
    if (dashboardRefreshCycle.isLatest(ticket)) {
      dashboardLoading.value = false;
    }
  }
}

async function loadDashboardMetric(key: DashboardMetricKey): Promise<unknown> {
  switch (key) {
    case "devices":
      await deviceStore.refresh();
      if (deviceStore.error || deviceStore.catalogState !== "ready") {
        throw new Error(deviceStore.error || "设备清单尚未核实");
      }
      return deviceStore.devices;
    case "alarms":
      return normalizeAlarmHistoryRows(await getRecentAlarms({ limit: 8 })).slice(0, 8);
    case "report":
      return getCloudReportMetrics();
    case "runtime":
      return getRuntimeStatus();
    case "systemResource":
      return getSystemResources();
    case "cache":
      return getCacheMetrics();
    case "storage":
      return getStorageMetrics();
    case "performance":
      return getPerformanceDetail();
    default:
      return null;
  }
}

function commitDashboardMetric(key: DashboardMetricKey, value: unknown): void {
  switch (key) {
    case "alarms":
      recentAlarms.value = value as AlarmRow[];
      break;
    case "report":
      reportMetrics.value = value as CloudReportMetricsResponse;
      break;
    case "runtime":
      runtimeStatus.value = value as ConsoleRuntimeStatusSnapshot;
      break;
    case "systemResource":
      systemResource.value = value as SystemResourceSnapshot;
      break;
    case "cache":
      cacheMetrics.value = value as CacheMetricsSnapshot;
      break;
    case "storage":
      storageMetrics.value = value as StorageMetricsSnapshot;
      break;
    case "performance":
      performanceDetail.value = value as PerformanceStatsSnapshot;
      break;
    case "devices":
      break;
    default:
      break;
  }
}

function sourceLabel(key: DashboardMetricKey): string {
  return DASHBOARD_METRIC_LABELS[key];
}

async function openLocalEditor() {
  if (!protocolStore.protocols.length) {
    await protocolStore.refresh();
  }
  if (protocolStore.error) {
    ElMessage.error(protocolStore.error);
    return;
  }
  editingBundle.value = null;
  localEditorVisible.value = true;
}

async function handleLocalSaved(deviceId: string, outcome: LocalSaveOutcome) {
  if (!deviceId || outcome?.kind !== "saved" || outcome.deviceId !== deviceId || !localEditorVisible.value) return;
  // 回执、修订和弹窗生命周期由编辑器持有，父页只刷新清单及相关指标。
  await loadDashboard();
}

function goToDevice() {
  router.push("/device").catch(() => undefined);
}

function alarmMessage(alarm: AlarmRow): string {
  return String(alarm.content || alarm.message || alarm.alarmContent || alarm.ruleName || "告警触发");
}

function alarmListKey(alarm: AlarmRow, index: number): string {
  return buildAlarmIdentity(alarm) || String(alarm.timestamp || alarm.occurTime || alarm.message || alarm.content || index);
}

function alarmLevelText(level: unknown): string {
  switch (String(level || "").toUpperCase()) {
    case "CRITICAL":
    case "FATAL":
    case "HIGH":
      return "严重";
    case "ERROR":
      return "错误";
    case "WARN":
    case "WARNING":
    case "MEDIUM":
      return "警告";
    case "INFO":
      return "信息";
    default:
      return String(level || "未知");
  }
}

function alarmToneClass(alarm: AlarmRow): string {
  const level = String(alarm.level || alarm.alarmType || "").toUpperCase();
  if (["CRITICAL", "FATAL", "ERROR", "HIGH", "严重"].includes(level)) return "is-error";
  if (["WARN", "WARNING", "MEDIUM", "警告"].includes(level)) return "is-warn";
  return "is-info";
}

function numberValue(value: unknown, fallback = 0): number {
  const parsed = Number(value);
  return Number.isFinite(parsed) ? parsed : fallback;
}

function optionalNumber(value: unknown): number | null {
  const parsed = Number(value);
  return Number.isFinite(parsed) ? parsed : null;
}

function ratioFrom(value: unknown): number | null {
  const parsed = optionalNumber(value);
  if (parsed === null) return null;
  const normalized = parsed > 1 && parsed <= 100 ? parsed / 100 : parsed;
  return Math.max(0, Math.min(1, normalized));
}

function ratioDegrees(value: number | null): number {
  return value === null ? 0 : Math.round(Math.max(0, Math.min(1, value)) * 360);
}

function percentText(value: number | null): string {
  return value === null ? "-" : `${Math.round(value * 100)}%`;
}

function formatTime(value: unknown): string {
  if (!value) return "-";
  const date = typeof value === "number" ? new Date(value) : new Date(String(value));
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString();
}
</script>

<style scoped src="@/features/dashboard/styles/dashboard-view.css"></style>
<style scoped>
.quality-links { display: flex; flex-wrap: wrap; gap: 0 8px; }
</style>
