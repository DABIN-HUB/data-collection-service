<template>
  <section class="exact-page realtime-view">
    <div class="realtime-heading">
      <div>
        <div class="realtime-title-line">
          <h1>实时数据查询</h1>
        </div>
      </div>
      <div class="realtime-heading-actions">
        <button v-if="returnLabel" type="button" @click="router.back()">{{ returnLabel }}</button>
        <button v-if="realtimeDeviceId && !scopeError" type="button" :disabled="navigating" @click="openQualityPage('/device/workbench')">设备工作台</button>
        <button v-else-if="!scopeError" type="button" :disabled="navigating" @click="openQualityPage('/device')">设备清单</button>
        <button type="button" :disabled="loading || !initialized" @click="refreshRealtime">立即刷新</button>
      </div>
    </div>

    <div class="exact-page-body realtime-body">
      <div class="realtime-query-toolbar">
        <div class="realtime-filters">
          <label class="realtime-field">
            <span>设备范围</span>
          <select v-model="realtimeDeviceId" :disabled="!initialized" class="realtime-device-filter" aria-label="实时数据设备" @change="handleRealtimeDeviceChange">
            <option v-if="scopeError" value="" disabled>请重新选择范围</option>
            <option v-else value="">全部设备</option>
            <option v-for="device in deviceStore.devices" :key="device.normalizedId" :value="device.normalizedId">
              {{ device.displayName || device.normalizedId }}
            </option>
          </select>
          </label>
          <label class="realtime-field">
            <span>质量状态</span>
            <select v-model="realtimeQualityFilter" class="realtime-quality-filter" aria-label="实时数据质量状态" @change="resetPage">
              <option v-for="(label, type) in qualityOptions" :key="type" :value="type">{{ label }}</option>
            </select>
          </label>
          <label class="realtime-field realtime-keyword-field">
            <span>点位搜索</span>
          <input v-model="realtimeKeyword" class="realtime-search" type="search" aria-label="搜索点位" placeholder="搜索点位名称、编码或地址" @input="resetPage" />
          </label>
        </div>
        <div class="realtime-auto-group">
          <button type="button" class="realtime-auto" :class="{ 'is-active': realtimeAuto }" :aria-pressed="realtimeAuto" @click="realtimeAuto = !realtimeAuto">
            <span class="realtime-toggle-track" aria-hidden="true"><i></i></span>自动刷新
          </button>
          <small>每 5 秒</small>
        </div>
      </div>

      <div v-if="scopeError || pointRouteError" class="realtime-notice realtime-notice-error" role="alert">
        {{ scopeError || pointRouteError }}
        <button v-if="scopeError" type="button" @click="realtimeDeviceId = ''; handleRealtimeDeviceChange()">查看全部设备</button>
      </div>
      <div v-if="realtimeError" class="realtime-notice realtime-notice-error" role="alert">
        <strong>实时数据刷新失败</strong>
        <span>{{ realtimeError }}</span>
        <span>{{ realtimeRows.length || deviceHealthSnapshot || allDeviceHealth.length ? '显示上次数据，不能据此判断当前状态。' : '请检查服务后重试' }}</span>
      </div>
      <div v-else-if="loading" class="realtime-notice" role="status">
        <template v-if="realtimeRows.length || deviceHealthSnapshot || allDeviceHealth.length || realtimeDeltaState.cursor">
          正在刷新实时数据，当前显示已有记录与最近完整健康快照。
        </template>
        <template v-else>正在加载实时数据，等待完整快照。</template>
      </div>
      <div v-else-if="!realtimeRows.length && !deviceHealthSnapshot && !allDeviceHealth.length && !realtimeDeltaState.cursor" class="realtime-notice" role="status">
        等待实时数据完整快照，记录数暂未知。
      </div>
      <div v-else-if="realtimeSummary.bad > 0" class="realtime-notice realtime-notice-warning">
        部分点位异常、未知或仍显示旧值，详情见表格。
      </div>

      <div v-if="realtimeDeviceId && deviceHealthSnapshot?.deviceHealth" class="realtime-health-strip">
        <span class="realtime-health-title">设备健康<small>最近完整快照</small></span>
        <div class="realtime-device-health">
          <strong :class="{ 'realtime-good': deviceHealthSnapshot.deviceHealth === 'ONLINE_HEALTHY', 'realtime-warning': ['ONLINE_PARTIAL', 'DEGRADED'].includes(deviceHealthSnapshot.deviceHealth) }">
            {{ deviceHealthSnapshot.deviceHealth === 'UNKNOWN' ? '未知' : realtimeDeviceHealthText(deviceHealthSnapshot.deviceHealth) }}
          </strong>
          <span>传输：{{ realtimeLayerStateText(deviceHealthSnapshot.transportState) }}</span>
          <span>协议：{{ realtimeLayerStateText(deviceHealthSnapshot.protocolState) }}</span>
          <span>采集：{{ realtimeLayerStateText(deviceHealthSnapshot.acquisitionState) }}</span>
          <span>最近尝试：{{ formatTime(deviceHealthSnapshot.lastAttemptAt) }}</span>
          <span>最近有效值：{{ formatTime(deviceHealthSnapshot.lastValueAt) }}</span>
        </div>
      </div>
      <div v-else-if="!realtimeDeviceId && allDeviceHealth.length" class="realtime-health-strip">
        <span class="realtime-health-title">设备健康<small>最近完整快照</small></span>
        <div class="realtime-health-levels">
          <span v-for="health in deviceHealthLevels" :key="health" :class="{ 'realtime-good': health === 'ONLINE_HEALTHY', 'realtime-warning': ['ONLINE_PARTIAL', 'DEGRADED'].includes(health) }">
            {{ health === 'UNKNOWN' ? '未知' : realtimeDeviceHealthText(health) }} <b>{{ allDeviceHealth.filter((device) => device.deviceHealth === health).length }}</b>
          </span>
        </div>
      </div>
      <div v-else class="realtime-health-strip">
        <span class="realtime-health-title">设备健康<small>最近完整快照</small></span>
        <span class="realtime-health-unavailable">{{ realtimeError ? '健康快照不可用' : loading ? '正在读取完整健康快照' : '暂无完整健康快照' }}</span>
      </div>

      <div class="realtime-summary" aria-label="当前筛选结果的点位质量摘要">
        <template v-if="!realtimeRows.length && !deviceHealthSnapshot && !allDeviceHealth.length && !realtimeDeltaState.cursor">
          <div><span>实时记录</span><strong>—</strong></div>
          <div><span>质量正常</span><strong>—</strong></div>
          <div><span>异常/未知</span><strong>—</strong></div>
        </template>
        <template v-else>
          <div><span>实时记录</span><strong>{{ realtimeSummary.total }}</strong></div>
          <div><span>质量正常</span><strong class="realtime-good">{{ realtimeSummary.good }}</strong></div>
          <div><span>异常/未知</span><strong :class="{ 'realtime-warning': realtimeSummary.bad > 0 }">{{ realtimeSummary.bad }}</strong></div>
        </template>
      </div>

      <div v-if="realtimeSummary.total" class="realtime-health-strip" role="status">
        <span>筛选内：失败 {{ realtimeSummary.failed }} · 旧值 {{ realtimeSummary.old }} · 未评估 {{ realtimeSummary.unknown }}</span>
        <span>最近有效采样 {{ qualityTime(realtimeSummary.last) }}</span>
        <span v-if="realtimeQualityFilter === 'DISCONNECTED'">通信以最近完整快照为准</span>
      </div>

      <section class="realtime-panel realtime-table-panel" aria-labelledby="realtime-records-title" :aria-busy="loading">
        <div class="realtime-panel-head">
          <h2 id="realtime-records-title">点位实时记录</h2>
          <span v-if="historyReason" class="realtime-history-reason" role="status">查看趋势不可用：{{ historyReason }}</span>
          <span v-else>当前值、质量、状态与处理耗时</span>
        </div>
        <div v-if="filteredRealtimeRows.length > 0" class="realtime-table-scroll" tabindex="0" role="region" aria-label="点位实时记录，可纵向及横向滚动">
          <table class="realtime-data-table">
            <colgroup>
              <col class="realtime-col-point" />
              <col class="realtime-col-device" />
              <col class="realtime-col-type" />
              <col class="realtime-col-address" />
              <col class="realtime-col-access" />
              <col class="realtime-col-scale" />
              <col class="realtime-col-value" />
              <col class="realtime-col-unit" />
              <col class="realtime-col-time" />
              <col class="realtime-col-quality" />
              <col class="realtime-col-status" />
              <col class="realtime-col-cost" />
              <col class="realtime-col-action" />
            </colgroup>
            <thead>
              <tr>
                <th scope="col">点位名称</th>
                <th scope="col">设备名称</th>
                <th scope="col">数据类型</th>
                <th scope="col">寄存器地址</th>
                <th scope="col">读写</th>
                <th scope="col">缩放</th>
                <th scope="col">当前值</th>
                <th scope="col">单位</th>
                <th scope="col">采集时间</th>
                <th scope="col">质量</th>
                <th scope="col">状态说明</th>
                <th scope="col">处理耗时</th>
                <th scope="col">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="({ row, target }, index) in realtimeActions" :key="`${row.deviceId || realtimeDeviceId}-${pointKey(row)}-${index}`" :class="{ 'realtime-row-warning': row.stale === true }">
                <td class="realtime-point-name">
                  <strong>{{ row.pointName || row.pointCode || '-' }}</strong>
                  <small v-if="row.pointCode">{{ row.pointCode }}</small>
                </td>
                <td>{{ row.deviceName || deviceDisplayName(String(row.deviceId || realtimeDeviceId)) }}</td>
                <td class="realtime-mono">{{ row.dataType || '-' }}</td>
                <td><code>{{ realtimeAddress(row) }}</code></td>
                <td>{{ row.readWrite || '-' }}</td>
                <td class="realtime-mono">{{ realtimeScale(row) }}</td>
                <td class="realtime-value realtime-mono" :class="{ 'realtime-warning': row.stale === true }"><strong>{{ realtimeValueText(row) }}</strong></td>
                <td>{{ row.unit || '-' }}</td>
                <td class="realtime-time realtime-mono">{{ formatTime(row.lastUpdateTime || row.collectTime) }}</td>
                <td><span class="quality-badge" :class="realtimeQualityClass(row)"><i aria-hidden="true"></i>{{ realtimeQualityText(row) }}</span></td>
                <td class="realtime-point-status" :class="{ 'realtime-warning': row.stale === true }">
                  <span :title="realtimeErrorText(row)">{{ realtimeStatusText(row) }}</span>
                  <small v-if="realtimeErrorText(row) !== realtimeStatusText(row)">{{ realtimeErrorText(row) }}</small>
                </td>
                <td class="realtime-mono">{{ realtimeProcessingText(row) }}</td>
                <td>
                  <div class="realtime-point-actions">
                    <button type="button" class="realtime-point-action" :disabled="!target" @click="pickRealtimePoint(row)">查单点</button>
                    <button type="button" class="realtime-point-action" :disabled="!target || !!historyReason || navigating"
                      :title="historyReason || (target ? '查看此点位的历史趋势' : '设备或点位标识缺失或不唯一')"
                      @click="target && openHistory(target)">查看趋势</button>
                  </div>
                  <small v-if="!target" class="realtime-history-reason">标识缺失或不唯一</small>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="realtime-empty" role="status">
          <template v-if="realtimeError">
            <strong>实时数据暂不可用</strong>
          </template>
          <template v-else-if="!realtimeRows.length && !deviceHealthSnapshot && !allDeviceHealth.length && !realtimeDeltaState.cursor">
            <strong>{{ loading ? '正在加载点位数据' : '等待点位数据' }}</strong>
            <p>完整快照尚未加载，记录数暂未知。</p>
          </template>
          <template v-else-if="realtimeKeyword.trim()">
            <strong>没有匹配的点位</strong>
          </template>
          <template v-else>
            <strong>当前没有实时记录</strong>
          </template>
        </div>
        <div class="realtime-pagination">
          <div class="realtime-page-count">
            <template v-if="!realtimeRows.length && !deviceHealthSnapshot && !allDeviceHealth.length && !realtimeDeltaState.cursor">
              <span>{{ realtimeError ? '记录数暂不可用' : '记录数暂未知' }}</span>
            </template>
            <template v-else>
              <span>共 {{ realtimePageWindow.total }} 条</span>
              <small v-if="realtimePageWindow.total > 0">显示 {{ realtimePageWindow.startIndex }}–{{ realtimePageWindow.endIndex }} 条</small>
            </template>
          </div>
          <div class="realtime-page-actions">
            <span v-if="realtimeError || (!realtimeRows.length && !deviceHealthSnapshot && !allDeviceHealth.length && !realtimeDeltaState.cursor)">页数暂未知</span>
            <span v-else>第 {{ realtimePageWindow.totalPages === 0 ? 0 : realtimePageWindow.page }} / {{ realtimePageWindow.totalPages }} 页</span>
            <select v-model.number="realtimePageSize" aria-label="每页条数" @change="handleRealtimePageSizeChange">
              <option v-for="pageSize in REALTIME_PAGE_SIZE_OPTIONS" :key="pageSize" :value="pageSize">每页 {{ pageSize }}</option>
            </select>
            <button type="button" :disabled="realtimePageWindow.totalPages === 0 || realtimePageWindow.page <= 1" @click="goToFirstRealtimePage">首页</button>
            <button type="button" :disabled="realtimePageWindow.totalPages === 0 || realtimePageWindow.page <= 1" @click="goToPreviousRealtimePage">上一页</button>
            <button type="button" :disabled="realtimePageWindow.totalPages === 0 || realtimePageWindow.page >= realtimePageWindow.totalPages" @click="goToNextRealtimePage">下一页</button>
            <button type="button" :disabled="realtimePageWindow.totalPages === 0 || realtimePageWindow.page >= realtimePageWindow.totalPages" @click="goToLastRealtimePage">末页</button>
          </div>
        </div>
      </section>

      <div class="realtime-source-context" :class="{ 'is-stale': realtimeError || scopeError }" role="note">
        <strong>读取来源：实时缓存</strong>
        <span>{{ scopeError ? '范围未确认' : realtimeDeviceId ? deviceDisplayName(realtimeDeviceId) : '全部设备' }} · 自动刷新{{ realtimeAuto ? '开启' : '关闭' }}</span>
        <span v-if="realtimePageWindow.totalPages">第 {{ realtimePageWindow.page }} 页</span>
        <span>完整快照 / 增量轮询，健康状态以最近完整快照为准。</span>
      </div>

      <details class="realtime-panel realtime-single-panel" aria-labelledby="realtime-single-title" :aria-busy="singleLoading" :open="singleLoading || Boolean(realtimeSingleResult) || Boolean(singleRealtimeError)">
        <summary class="realtime-panel-head">
          <h2 id="realtime-single-title">单点实时查询</h2>
        </summary>
        <div class="realtime-single-body">
          <div class="realtime-single-form">
            <label class="realtime-field">
              <span>设备</span>
              <select v-model="realtimeSingleDeviceId">
                <option value="">选择设备</option>
                <option v-for="device in deviceStore.devices" :key="device.normalizedId" :value="device.normalizedId">
                  {{ device.displayName || device.normalizedId }}
                </option>
              </select>
            </label>
            <label class="realtime-field">
              <span>点位引用</span>
              <input v-model="realtimeSinglePointId" type="text" placeholder="pointId 或点位编码" />
            </label>
            <button type="button" class="primary" :disabled="singleRealtimeSubmitDisabled" @click="loadSingleRealtime">
              查询单点
            </button>
            <div v-if="singleRealtimeError" class="realtime-notice realtime-notice-error realtime-single-error" role="alert">
              {{ singleRealtimeError }}
            </div>
          </div>
          <pre class="realtime-single-result" tabindex="0" aria-label="单点实时查询完整结果">{{ prettyJson(realtimeSingleResult) }}</pre>
        </div>
      </details>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { useRoute, useRouter } from "vue-router";

import { ApiRequestError } from "@/api/http";
import { getPointRealtimeData } from "@/api/data.api";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import { resolveOperationTarget } from "@/features/device/utils/resolve-operation-target";
import { historyUnavailableReason, indexDevicePoints, pointKey, pointLocation, readPointTarget, type PointTarget } from "@/router/point-navigation";
import { qualityOptions, qualityFilter, qualityTime, type QualityFilter } from "@/features/realtime/utils/acquisition-quality";
import { readRealtimeFilters, realtimePointIndexes, realtimePointTarget } from "@/features/realtime/utils/realtime-navigation";
import type { CompactAllDeviceRealtimeDataResponse, CompactDeviceRealtimeDataResponse, CompactRealtimeDeviceStatus, RealtimePointRow } from "@/types/monitor";
import {
  buildRealtimeSummary,
  failureGroup,
  isOldValue,
  normalizeSinglePointRealtimeRow,
  realtimeAddress,
  realtimeProcessingText,
  realtimeQualityClass,
  realtimeQualityText,
  realtimeScale,
  realtimeValueText,
  realtimeStatusText,
  realtimeErrorText,
  realtimeDeviceHealthText
} from "@/features/realtime/utils/realtime-utils";
import { loadRealtimeDeltaResponseByContext, loadRealtimeFullResponseByContext } from "@/features/realtime/utils/realtime-load-strategy";
import {
  applyFullRealtimeSnapshot,
  applyRealtimeDelta,
  emptyRealtimeDeltaState,
  resetRealtimeDeltaState,
  shouldRequestFullRealtimeSnapshot,
  type RealtimeLoadSource
} from "@/features/realtime/utils/realtime-delta";
import {
  DEFAULT_REALTIME_PAGE_SIZE,
  REALTIME_PAGE_SIZE_OPTIONS,
  buildRealtimeDeviceNameLookup,
  buildRealtimePageWindow,
  filterRealtimeRows,
  getPagedRealtimeRows,
  normalizeRealtimePageSize,
  resolveRealtimeDeviceName
} from "@/features/realtime/utils/realtime-table-window";
import {
  createLatestRealtimeRequestOwner,
  shouldDisableRealtimeSubmit,
  type RealtimeRequestContext
} from "@/features/realtime/utils/realtime-request-lifecycle";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const route = useRoute();
const router = useRouter();
const initialized = ref(false);
const navigating = ref(false);
const scopeError = ref("");
const pointRouteError = ref("");
const historyReason = computed(() => historyUnavailableReason(appStore.capabilities?.history, appStore.capabilitiesError));
let active = true;
let waitingForCatalog = false;
let pendingPage = 1;
let pendingPoint: PointTarget | null = null;

const realtimeAuto = ref(true);
const realtimeDeviceId = ref("");
const realtimeKeyword = ref("");
const realtimeQualityFilter = ref<QualityFilter>("ALL");
const origin = router.options.history.state.qualityFrom;
const returnLabel = origin === "dashboard" ? "返回概览" : origin === "device" ? "返回清单" : origin === "workbench" ? "返回工作台" : "";
const realtimeRows = ref<RealtimePointRow[]>([]);
const deviceHealthSnapshot = ref<CompactDeviceRealtimeDataResponse | null>(null);
const allDeviceHealth = ref<CompactRealtimeDeviceStatus[]>([]);
const deviceHealthLevels = ["OFFLINE", "ONLINE_NO_DATA", "ONLINE_PARTIAL", "ONLINE_HEALTHY", "DEGRADED", "UNKNOWN"];
const realtimePage = ref(1);
const realtimePageSize = ref(DEFAULT_REALTIME_PAGE_SIZE);
const realtimeSingleDeviceId = ref("");
const realtimeSinglePointId = ref("");
const realtimeSingleResult = ref<unknown>({ message: "选择设备和点位后查询单点实时数据" });
const loading = ref(false);
const singleLoading = ref(false);
const realtimeError = ref("");
const singleRealtimeError = ref("");
const pendingSingleRealtimeContext = ref<RealtimeRequestContext | null>(null);
let realtimeTimer: number | null = null;
let realtimeDeltaState = emptyRealtimeDeltaState();
const realtimeRequestOwner = createLatestRealtimeRequestOwner();
const singleRealtimeRequestOwner = createLatestRealtimeRequestOwner();
const deviceDisplayNameLookup = computed(() => buildRealtimeDeviceNameLookup(deviceStore.devices));

const disconnectedIds = computed(() => {
  const devices = deviceHealthSnapshot.value ? [deviceHealthSnapshot.value] : allDeviceHealth.value;
  return new Set(devices.filter(device => device.transportState === "DISCONNECTED")
    .map(device => device.deviceId || realtimeDeviceId.value).filter(Boolean));
});
const displayRealtimeRows = computed(() => realtimeRows.value.map(enrichRealtimeRowWithRuntime));
const filteredRealtimeRows = computed(() => {
  const keyword = realtimeKeyword.value.trim().toLowerCase();
  const rows = keyword
    ? filterRealtimeRows(displayRealtimeRows.value, keyword, deviceDisplayNameLookup.value, realtimeDeviceId.value)
    : displayRealtimeRows.value;
  if (realtimeQualityFilter.value === "ALL") {
    return rows;
  }
  return rows.filter((row) => {
    switch (realtimeQualityFilter.value) {
      case "STALE": return isOldValue(row);
      case "WAITING": return row.realtimeStatus === "WAITING";
      case "FAILED": return !!failureGroup(row);
      case "READ": case "PROCESS": return failureGroup(row) === realtimeQualityFilter.value;
      case "DISCONNECTED": return row.realtimeStatus === "DISCONNECTED" || disconnectedIds.value.has(row.deviceId || realtimeDeviceId.value);
    }
    const qualityClass = realtimeQualityClass(row);
    const group = qualityClass === "is-good" ? "GOOD" : qualityClass === "is-bad" ? "BAD" : "UNKNOWN";
    return group === realtimeQualityFilter.value;
  });
});

const realtimePageWindow = computed(() => buildRealtimePageWindow({
  total: filteredRealtimeRows.value.length,
  page: realtimePage.value,
  pageSize: realtimePageSize.value
}));

const pagedRealtimeRows = computed(() => getPagedRealtimeRows(filteredRealtimeRows.value, realtimePageWindow.value));
const realtimeActions = computed(() => {
  const scope = realtimeDeviceId.value;
  const indexes = realtimePointIndexes(realtimeRows.value, pagedRealtimeRows.value, scope);
  return pagedRealtimeRows.value.map(row => ({ row, target: realtimePointTarget(row, scope, indexes) }));
});

const realtimeSummary = computed(() => {
  const rows = filteredRealtimeRows.value;
  let old = 0, failed = 0, unknown = 0, last = 0;
  for (const row of rows) {
    if (isOldValue(row)) old++;
    if (failureGroup(row)) failed++;
    if (!realtimeQualityClass(row)) unknown++;
    if (row.lastValueAt && row.lastValueAt > last) last = row.lastValueAt;
  }
  return { ...buildRealtimeSummary(rows), old, failed, unknown, last };
});
const singleRealtimeSubmitDisabled = computed(() => {
  const liveContext = currentSingleRealtimeContext();
  return !liveContext.deviceId
    || !liveContext.pointId
    || shouldDisableRealtimeSubmit(singleLoading.value, pendingSingleRealtimeContext.value, liveContext);
});

async function loadRealtime(source: RealtimeLoadSource = "manual") {
  if (!active || !initialized.value || waitingForCatalog || scopeError.value || (source === "timer" && loading.value)) {
    return;
  }
  const requestContext = currentMainRealtimeContext();
  const requestTicket = realtimeRequestOwner.begin(requestContext);
  loading.value = true;
  realtimeError.value = "";
  try {
    if (shouldRequestFullRealtimeSnapshot(source, realtimeDeltaState)) {
      const response = await loadRealtimeFullResponseByContext(requestContext);
      if (!realtimeRequestOwner.isCurrent(requestTicket, currentMainRealtimeContext())) {
        return;
      }
      commitFullSnapshot(response, requestContext);
      return;
    }

    const cursor = realtimeDeltaState.cursor;
    if (!cursor) {
      return;
    }
    const deltaResponse = await loadRealtimeDeltaResponseByContext(requestContext, cursor);
    if (!realtimeRequestOwner.isCurrent(requestTicket, currentMainRealtimeContext())) {
      return;
    }
    if ((deltaResponse.scope && deltaResponse.scope !== requestContext.mode)
      || (requestContext.mode === "device" && deltaResponse.deviceId && deltaResponse.deviceId !== requestContext.deviceId)) {
      resetRealtimeDeltaState(realtimeDeltaState);
      throw new Error("增量记录的设备范围不匹配，等待重新读取完整快照。");
    }
    const deltaResult = applyRealtimeDelta(realtimeRows.value, realtimeDeltaState, deltaResponse, requestContext);
    if (!deltaResult.needsFullResync) {
      realtimeDeltaState.cursor = deltaResult.cursor;
      realtimeDeltaState.successfulDeltaCycles = deltaResult.successfulDeltaCycles;
      return;
    }

    const fullResponse = await loadRealtimeFullResponseByContext(requestContext);
    if (!realtimeRequestOwner.isCurrent(requestTicket, currentMainRealtimeContext())) {
      return;
    }
    commitFullSnapshot(fullResponse, requestContext);
  } catch (error) {
    if (!realtimeRequestOwner.isCurrent(requestTicket, currentMainRealtimeContext())) {
      return;
    }
    // 保留只读筛选，不沿用失败前的绿色健康、点值或增量游标。
    pendingPage = Math.max(pendingPage, realtimePageWindow.value.page);
    realtimeRows.value = [];
    allDeviceHealth.value = [];
    deviceHealthSnapshot.value = null;
    resetRealtimeDeltaState(realtimeDeltaState);
    realtimeError.value = "实时数据刷新失败，请核对连接与查看权限后重试。";
    logRealtimeRequestError(error);
  } finally {
    if (realtimeRequestOwner.isLatest(requestTicket)) {
      loading.value = false;
    }
  }
}

function commitFullSnapshot(response: CompactAllDeviceRealtimeDataResponse | CompactDeviceRealtimeDataResponse, context: RealtimeRequestContext) {
  if (context.mode === "device" && ((response.deviceId != null && response.deviceId !== context.deviceId)
    || response.rows?.some(row => row.deviceId && row.deviceId !== context.deviceId))) {
    throw new Error("实时快照与指定设备不一致，请重新选择设备。");
  }
  const { rows, ...state } = applyFullRealtimeSnapshot(response, context);
  updateDeviceHealth(response, context.mode);
  if (disconnectedIds.value.size) {
    for (const row of rows) {
      if (disconnectedIds.value.has(row.deviceId || context.deviceId) && row.value != null && !row.stale) {
        if (!row.failureType && failureGroup(row)) row.failureType = row.realtimeStatus;
        row.stale = true;
        row.realtimeStatus = "STALE";
      }
    }
  }
  realtimeRows.value = rows;
  realtimeDeltaState = state;
  // 必须等完整记录按当前条件筛选完毕，不能在空表初始化时吞掉返回页码。
  if (pendingPage > 1) realtimePage.value = Math.max(1, Math.min(pendingPage, realtimePageWindow.value.totalPages));
  pendingPage = 1;
  if (!pendingPoint || pendingPoint.deviceId !== context.deviceId) return;
  const match = indexDevicePoints(rows).resolve(pendingPoint);
  pendingPoint = null;
  if (!match) {
    pointRouteError.value = match === null ? "该设备下点位引用不唯一，未查询单点。" : "当前设备快照中未找到指定点位，未查询单点。";
    return;
  }
  pickRealtimePoint(match);
}

function resetPage() {
  pendingPage = 1;
  realtimePage.value = 1;
}

watch(realtimePageWindow, (nextWindow) => {
  if (nextWindow.page !== realtimePage.value) {
    realtimePage.value = nextWindow.page;
  }
}, { immediate: true });

async function loadSingleRealtime() {
  if (!realtimeSingleDeviceId.value || !realtimeSinglePointId.value.trim()) {
    ElMessage.warning("请先选择设备并填写点位引用");
    return;
  }
  const requestContext = currentSingleRealtimeContext();
  const requestTicket = singleRealtimeRequestOwner.begin(requestContext);
  singleLoading.value = true;
  singleRealtimeError.value = "";
  realtimeSingleResult.value = { message: "查询中" };
  pendingSingleRealtimeContext.value = requestContext;
  try {
    const response = await getPointRealtimeData(requestContext.deviceId, requestContext.pointId || "");
    if (!singleRealtimeRequestOwner.isCurrent(requestTicket, currentSingleRealtimeContext())) {
      return;
    }
    realtimeSingleResult.value = normalizeSinglePointRealtimeRow(response) || response;
  } catch (error) {
    if (!singleRealtimeRequestOwner.isCurrent(requestTicket, currentSingleRealtimeContext())) {
      return;
    }
    singleRealtimeError.value = "单点实时查询失败，请核对点位、连接与查看权限。";
    logRealtimeRequestError(error);
  } finally {
    if (singleRealtimeRequestOwner.isLatest(requestTicket)) {
      singleLoading.value = false;
      pendingSingleRealtimeContext.value = null;
    }
  }
}

function pickRealtimePoint(row: RealtimePointRow) {
  realtimeSingleDeviceId.value = String(row.deviceId || realtimeDeviceId.value || "");
  realtimeSinglePointId.value = pointKey(row);
  if (realtimeSingleDeviceId.value && realtimeSinglePointId.value) {
    void loadSingleRealtime();
  }
}

function currentFilters() {
  return { deviceId: realtimeDeviceId.value, quality: realtimeQualityFilter.value, keyword: realtimeKeyword.value,
    page: realtimePageWindow.value.page, pageSize: realtimePageSize.value, auto: realtimeAuto.value };
}

async function openQualityPage(path: "/device/workbench" | "/device") {
  if (navigating.value || scopeError.value || !initialized.value) return;
  const realtimeFilters = currentFilters();
  const { deviceId, quality } = realtimeFilters;
  const epoch = appStore.sessionEpoch;
  navigating.value = true;
  try {
    const failure = await router.replace({ path: route.path, query: route.query, hash: route.hash, force: true, state: { realtimeFilters } });
    if (failure || !active || epoch !== appStore.sessionEpoch || deviceId !== realtimeDeviceId.value) return;
    if (path === "/device/workbench" && !resolveOperationTarget(deviceId, deviceStore.catalogState, deviceStore.devices,
      deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable).device) {
      ElMessage.warning("当前清单无法核实设备，请刷新后重试。");
      return;
    }
    await router.push({ path, query: { deviceId: deviceId || undefined, quality }, state: { qualityFrom: "realtime" } });
  } catch {
    if (active) ElMessage.error("打开质量视图失败，请重试。");
  } finally {
    if (active) navigating.value = false;
  }
}

async function openHistory(target: PointTarget) {
  const location = pointLocation("/history", target);
  if (!location || historyReason.value || navigating.value) return;
  const realtimeFilters = currentFilters();
  navigating.value = true;
  try {
    // 只回写当前历史项，既不在地址栏暴露搜索内容，也不额外增加一次返回。
    const failure = await router.replace({ path: route.path, query: route.query, hash: route.hash, force: true, state: { realtimeFilters } });
    if (failure || !active || historyReason.value || realtimeFilters.deviceId !== realtimeDeviceId.value) return;
    await router.push({ ...location, state: { fromRealtime: true } });
  } catch {
    if (active) ElMessage.error("无法打开历史趋势，请重试。");
  } finally {
    if (active) navigating.value = false;
  }
}

function refreshRealtime() {
  if (!appStore.capabilities) void appStore.refreshCapabilities();
  if (scopeError.value) void initializeRealtimeView();
  else void loadRealtime("manual");
}

function logRealtimeRequestError(error: unknown) {
  if (isExpectedRealtimeRequestFailure(error)) {
    return;
  }
  console.error(error);
}

function isExpectedRealtimeRequestFailure(error: unknown): boolean {
  if (!(error instanceof ApiRequestError || error instanceof Error)) {
    return false;
  }
  const message = error.message || "";
  return /fetch failed|network error|connection refused|请求采集服务超时|无法连接采集服务/i.test(message);
}

function clearRealtimeScope() {
  realtimeRequestOwner.invalidate();
  loading.value = false;
  realtimeError.value = "";
  scopeError.value = "";
  resetPage();
  realtimeRows.value = [];
  deviceHealthSnapshot.value = null;
  allDeviceHealth.value = [];
  resetRealtimeDeltaState(realtimeDeltaState);
  realtimeSingleDeviceId.value = "";
  realtimeSinglePointId.value = "";
  resetSinglePoint();
}

function resetSinglePoint() {
  pendingPoint = null;
  singleRealtimeRequestOwner.invalidate();
  pendingSingleRealtimeContext.value = null;
  singleLoading.value = false;
  singleRealtimeError.value = "";
  pointRouteError.value = "";
  realtimeSingleResult.value = { message: "选择设备和点位后查询单点实时数据" };
}

function handleRealtimeDeviceChange() {
  waitingForCatalog = false;
  clearRealtimeScope();
  void loadRealtime("device-change");
}

function updateDeviceHealth(response: CompactAllDeviceRealtimeDataResponse | CompactDeviceRealtimeDataResponse, mode: RealtimeRequestContext["mode"]) {
  if (mode === "all") {
    deviceHealthSnapshot.value = null;
    const aggregate = response as CompactAllDeviceRealtimeDataResponse;
    allDeviceHealth.value = (aggregate.devices || []).map((device) => ({
      ...device,
      deviceHealth: device.deviceHealth || "UNKNOWN"
    }));
    return;
  }
  const snapshot = response as CompactDeviceRealtimeDataResponse;
  deviceHealthSnapshot.value = snapshot.deviceHealth || snapshot.transportState ? snapshot : null;
  allDeviceHealth.value = [];
}

function realtimeLayerStateText(state?: string): string {
  const labels: Record<string, string> = {
    UNKNOWN: "未知", CONNECTING: "连接中", CONNECTED: "已连接", DISCONNECTED: "已断开",
    STOPPED: "已停止", NEGOTIATING: "协商中", READY: "就绪", ERROR: "异常",
    IDLE: "空闲", WAITING: "等待", ACTIVE: "活跃", PARTIAL: "部分有效",
    STALE: "旧值", FAILED: "失败"
  };
  return state ? labels[state] || state : "未知";
}

function handleRealtimePageSizeChange() {
  realtimePageSize.value = normalizeRealtimePageSize(realtimePageSize.value);
  resetPage();
}

function goToRealtimePage(page: number) {
  if (realtimePageWindow.value.totalPages === 0) {
    return;
  }
  const nextWindow = buildRealtimePageWindow({
    total: filteredRealtimeRows.value.length,
    page,
    pageSize: realtimePageSize.value
  });
  realtimePage.value = nextWindow.page;
}

function goToFirstRealtimePage() {
  goToRealtimePage(1);
}

function goToPreviousRealtimePage() {
  goToRealtimePage(realtimePageWindow.value.page - 1);
}

function goToNextRealtimePage() {
  goToRealtimePage(realtimePageWindow.value.page + 1);
}

function goToLastRealtimePage() {
  goToRealtimePage(realtimePageWindow.value.totalPages);
}

function syncTimer() {
  if (realtimeTimer) {
    clearInterval(realtimeTimer);
    realtimeTimer = null;
  }
  if (active && initialized.value && realtimeAuto.value) {
    realtimeTimer = window.setInterval(() => {
      void deviceStore.refresh();
      void loadRealtime("timer");
    }, 5000);
  }
}

function applyRouteQuery() {
  clearRealtimeScope();
  realtimeDeviceId.value = "";
  const { target, error } = readPointTarget(route.query);
  const filters = readRealtimeFilters(router.options.history.state.realtimeFilters);
  const id = filters?.deviceId ?? target?.deviceId ?? "";
  waitingForCatalog = !!id && deviceStore.catalogState === "loading";
  if (waitingForCatalog) return;
  if (error || (id && !resolveOperationTarget(id, deviceStore.catalogState, deviceStore.devices,
    deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable).device)) {
    scopeError.value = error || (deviceStore.catalogState !== "ready" ? "设备清单暂不可用，请重新刷新。" : "指定设备已失效或无法核实，未改选其他设备。");
    return;
  }
  realtimeDeviceId.value = id;
  realtimeQualityFilter.value = filters?.quality ?? qualityFilter(route.query.quality);
  realtimeKeyword.value = filters?.keyword ?? "";
  realtimePageSize.value = filters?.pageSize ?? DEFAULT_REALTIME_PAGE_SIZE;
  realtimeAuto.value = filters?.auto ?? true;
  pendingPage = filters?.page ?? 1;
  if (!filters && (target?.pointId || target?.pointRef)) pendingPoint = target;
  void loadRealtime("init");
}

function enrichRealtimeRowWithRuntime(row: RealtimePointRow): RealtimePointRow {
  // 完整响应的通信证据与该批点位同源；增量记录保留服务端随行的新鲜度。
  if (row.realtimeStatus === "STALE" && row.stale !== true) return { ...row, stale: true };
  if (row.failureType !== undefined || row.lastAttemptAt !== undefined || row.lastValueAt !== undefined ||
      ["WAITING", "CONFIG_ERROR", "COMM_ERROR", "MAPPING_ERROR", "DECODE_ERROR"].includes(String(row.realtimeStatus))) {
    return row;
  }
  const runtime = row.deviceId ? deviceStore.runtimeMap[row.deviceId] : undefined;
  if (!runtime) {
    return row;
  }
  const hasValue = row.value !== undefined && row.value !== null
    || row.currentValue !== undefined && row.currentValue !== null
    || row.rawValue !== undefined && row.rawValue !== null;
  if (runtime.starting || runtime.reconnecting) {
    return { ...row, realtimeStatus: "CONNECTING", errorMessage: "正在建立或恢复连接", stale: hasValue };
  }
  if (runtime.connected === false) {
    return { ...row, realtimeStatus: hasValue ? "STALE" : "DISCONNECTED", errorMessage: "连接已断开", stale: hasValue };
  }
  if (Number(runtime.consecutiveFailures || 0) > 0 || runtime.degradedReason) {
    return { ...row, realtimeStatus: hasValue ? "STALE" : "COLLECT_ERROR", errorMessage: runtime.degradedReason || "最近连续采集失败", stale: hasValue };
  }
  return row;
}

function deviceDisplayName(deviceId: string): string {
  return resolveRealtimeDeviceName(deviceDisplayNameLookup.value, deviceId);
}

function formatTime(value: unknown): string {
  if (typeof value === "number") {
    if (value <= 0) return "-";
    return qualityTime(value);
  }
  if (!value) {
    return "-";
  }
  const date = new Date(String(value));
  return Number.isNaN(date.getTime()) ? "未知" : qualityTime(date.getTime());
}

function prettyJson(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2);
}

onMounted(() => {
  void initializeRealtimeView();
});

let initialization = 0;
watch([() => appStore.sessionEpoch, () => appStore.sessionChanges, () => appStore.serverUrl], () => {
  if (!appStore.initialized && !appStore.sessionChanges) return;
  ++initialization;
  initialized.value = false;
  waitingForCatalog = false;
  syncTimer();
  clearRealtimeScope();
  if (!appStore.sessionChanges && active && appStore.initialized) void initializeRealtimeView();
}, { flush: "sync" });

async function initializeRealtimeView() {
  if (appStore.sessionChanges) return;
  const ticket = ++initialization;
  initialized.value = false;
  syncTimer();
  await appStore.initialize();
  if (!active || initialization !== ticket) return;
  if (!appStore.capabilities) void appStore.refreshCapabilities();
  await deviceStore.refresh();
  if (!active || initialization !== ticket) return;
  initialized.value = true;
  applyRouteQuery();
  syncTimer();
}

onBeforeUnmount(() => {
  active = false;
  realtimeRequestOwner.invalidate();
  singleRealtimeRequestOwner.invalidate();
  resetRealtimeDeltaState(realtimeDeltaState);
  loading.value = false;
  singleLoading.value = false;
  pendingSingleRealtimeContext.value = null;
  if (realtimeTimer) {
    clearInterval(realtimeTimer);
    realtimeTimer = null;
  }
});

function currentMainRealtimeContext(): RealtimeRequestContext {
  const deviceId = realtimeDeviceId.value.trim();
  return {
    mode: deviceId ? "device" : "all",
    deviceId
  };
}

function currentSingleRealtimeContext(): RealtimeRequestContext {
  return {
    mode: "single",
    deviceId: realtimeSingleDeviceId.value.trim(),
    pointId: realtimeSinglePointId.value.trim()
  };
}

watch(() => realtimeAuto.value, syncTimer);
watch([realtimeSingleDeviceId, realtimeSinglePointId], resetSinglePoint, { flush: "sync" });
watch(() => deviceStore.catalogState, state => {
  if (waitingForCatalog && state !== "loading" && route.path === "/realtime") applyRouteQuery();
});
watch(() => route.fullPath, () => {
  if (initialized.value && route.path === "/realtime") applyRouteQuery();
});
</script>

<style scoped src="@/features/realtime/styles/realtime-view.css"></style>
