<template>
  <section class="exact-page log-view">
    <div class="section-heading log-heading">
      <div>
        <div class="heading-title-line">
          <h1>日志</h1>
          <span class="log-result-badge">{{ hasDisplayedLogs ? `${filteredLogs.length} 条 · 错误 ${logSummary.error}` : '数量未知 · 当前条件尚未成功读取' }}</span>
        </div>
      </div>
      <div class="heading-actions">
        <OperationAuditDrawer />
        <button type="button" class="log-auto-refresh" :class="{ 'is-active': logAutoRefresh }" :aria-pressed="logAutoRefresh" @click="toggleAutoRefresh">
          <span class="log-toggle-track" aria-hidden="true"><i></i></span>
          {{ logAutoRefresh ? '停止自动刷新' : '自动刷新' }} · 5 秒
        </button>
        <button type="button" :disabled="loading || !ready" @click="refreshLogs">刷新日志</button>
      </div>
    </div>

    <div class="exact-page-body log-body">
      <section class="exact-surface log-query-panel" aria-labelledby="log-query-title">
        <div class="log-panel-heading">
          <h2 id="log-query-title">查询条件</h2>
        </div>
        <div class="log-query-fields">
          <div class="log-field log-field-level">
            <label for="log-level">日志级别</label>
            <select id="log-level" v-model="draft.level" @change="applyLevel(draft.level)">
              <option value="">全部级别</option>
              <option value="ERROR">错误</option>
              <option value="WARN">警告</option>
              <option value="INFO">信息</option>
              <option value="DEBUG">调试</option>
            </select>
          </div>
          <div class="log-field log-field-device">
            <label for="log-device">设备（当前结果）</label>
            <select id="log-device" v-model="draft.deviceId">
              <option value="">当前结果内全部设备</option>
              <option v-if="draft.deviceId && !deviceStore.devices.some(device => device.normalizedId === draft.deviceId)" :value="draft.deviceId">{{ draft.deviceId }}</option>
              <option v-for="device in deviceStore.devices" :key="device.normalizedId" :value="device.normalizedId">
                {{ device.displayName || device.normalizedId }}
              </option>
            </select>
          </div>
          <div class="log-field log-field-keyword">
            <label for="log-keyword">关键字</label>
            <input id="log-keyword" v-model="draft.keyword" type="search" placeholder="消息、请求标识、记录器或线程" @keydown.enter="submitLogs" />
          </div>
          <button type="button" class="primary" :disabled="logQueryDisabled" @click="submitLogs">查询</button>
        </div>
        <details class="log-more-filters">
          <summary>更多筛选{{ draft.logger || draft.thread || draft.limit !== 100 ? '（已设置）' : '' }}</summary>
          <div class="log-query-fields">
            <div class="log-field log-field-logger">
              <label for="log-logger">记录器名称</label>
              <input id="log-logger" v-model="draft.logger" type="text" placeholder="记录器名称 logger" @keydown.enter="submitLogs" />
            </div>
            <div class="log-field log-field-thread">
              <label for="log-thread">线程（当前结果）</label>
              <input id="log-thread" v-model="draft.thread" type="text" placeholder="当前结果内线程名" />
            </div>
            <div class="log-field log-field-limit">
              <label for="log-limit">返回数量（条）</label>
              <input id="log-limit" v-model.number="draft.limit" type="number" min="1" max="1000" step="1" @keydown.enter="submitLogs" />
            </div>
          </div>
        </details>
        <p v-if="draftNotice" class="log-draft-notice" role="status">{{ draftNotice }}</p>
        <div class="log-secondary-actions">
          <div class="log-action-group" role="group" aria-label="异常定位">
            <button type="button" :disabled="!ready" @click="applyLevel('ERROR')">错误日志快速定位</button>
            <button type="button" :disabled="!ready || exceptionLoading || pendingChange" @click="searchLatestExceptionLogs">{{ exceptionLoading ? '正在查找异常…' : '最近异常定位' }}</button>
            <button v-if="visibleContext.thread" type="button" :disabled="pendingChange" @click="prepareLocalPreview('thread')">仅放宽线程</button>
          </div>
          <div class="log-action-group" role="group" aria-label="导出当前结果">
            <button type="button" :disabled="!canExportLogs" :title="logExportNote" :aria-description="logExportNote" @click="downloadLogs('txt')">导出文本</button>
            <button type="button" :disabled="!canExportLogs" :title="logExportNote" :aria-description="logExportNote" @click="downloadLogs('json')">导出 JSON</button>
          </div>
        </div>
        <div v-if="lookupNotice || preview || undoSelection || changeError" class="log-lookup" role="status">
          <p v-if="lookupNotice" class="log-draft-notice">{{ lookupNotice }}</p>
          <div v-if="lookupNotice && !preview" class="log-recovery-actions">
            <button v-if="offerGlobal" type="button" @click="previewGlobalException">切换到全局异常（预览）</button>
            <RouterLink to="/diagnostic">返回运行状态</RouterLink>
          </div>
          <template v-if="preview">
            <strong>{{ previewSummary }}</strong>
            <p>查询预览：{{ describeLogQuery(localPreview ? submittedLogServerContext : preview) }} · {{ describeLogFilters(preview) }}</p>
            <p v-if="previewChanges" class="log-draft-notice">{{ previewChanges }}</p>
            <div class="log-action-group">
              <button v-if="!localPreview && preview.thread" type="button" :disabled="pendingChange" @click="releasePreviewFilter('thread')">取消线程限制</button>
              <button v-if="!localPreview && preview.level" type="button" :disabled="pendingChange" @click="releasePreviewFilter('level')">取消级别限制</button>
              <button v-if="!localPreview && preview.logger" type="button" :disabled="pendingChange" @click="releasePreviewFilter('logger')">取消记录器限制</button>
              <button type="button" class="primary" :disabled="pendingChange || (!localPreview && !validLimit)" @click="applyLogChange(false)">{{ localPreview ? '应用本地筛选' : '按预览查询' }}</button>
              <button type="button" @click="invalidateLookup">取消预览</button>
            </div>
          </template>
          <p v-if="pendingChange && pendingLogQueryContext">正在读取：{{ describeLogQuery(pendingLogQueryContext) }}，成功后切换展示范围。</p>
          <p v-if="changeError" class="log-draft-notice">{{ changeError }}</p>
          <div v-if="undoSelection" class="log-action-group">
            <span>原条件：{{ describeLogQuery(undoSelection.server) }} · {{ describeLogFilters(undoSelection.form) }}</span>
            <button type="button" :disabled="pendingChange" @click="applyLogChange(true)">撤销并恢复原条件</button>
          </div>
        </div>
        <p v-if="canExportLogs && (draftNotice || hasCurrentLogError || loading || preview)" class="log-export-note">仅导出当前展示的上次成功结果，不包含未应用的条件。</p>
      </section>
      <el-alert v-if="logReadStatusText" class="log-read-status" :title="logReadStatusText" :type="logReadStatusType" :closable="false" show-icon>
        <div class="log-recovery-actions">
          <button v-if="hasCurrentLogError" type="button" :disabled="loading || !ready" @click="refreshLogs">重试读取</button>
          <RouterLink to="/diagnostic">查看接口 / 权限状态</RouterLink>
        </div>
      </el-alert>
      <div class="log-source-block">
      <OperationSourceStatus
        compact
        class="log-source-status"
        :state="logSourceState"
        :source="logSourceText"
        :last-attempt-at="logDisplayedLastAttemptAt"
        :last-success-at="hasDisplayedLogs ? logLastSuccessAt : null"
        :detail="logSourceDetail"
      />
      </div>

      <details class="log-summary-details">
        <summary>当前结果统计</summary>
      <div class="exact-diagnostic-cards log-summary-cards" :class="{ 'is-unknown': !hasDisplayedLogs }" aria-label="当前条件的可见日志摘要">
        <div class="exact-diagnostic-card"><span>当前结果</span><strong>{{ hasDisplayedLogs ? logSummary.total : '未知' }}</strong></div>
        <div class="exact-diagnostic-card log-summary-error"><span>错误日志</span><strong>{{ hasDisplayedLogs ? logSummary.error : '未知' }}</strong></div>
        <div class="exact-diagnostic-card log-summary-warn"><span>警告日志</span><strong>{{ hasDisplayedLogs ? logSummary.warn : '未知' }}</strong></div>
        <div class="exact-diagnostic-card"><span>日志器 / 线程</span><strong>{{ hasDisplayedLogs ? `${logSummary.loggerCount} / ${logSummary.threadCount}` : '未知' }}</strong></div>
      </div>
      </details>

      <section class="exact-surface modao-log-panel" aria-labelledby="log-stream-title">
        <div class="log-panel-heading log-stream-heading">
          <h2 id="log-stream-title">运行日志</h2>
          <span v-if="lastSuccessfulLogServerContext">当前展示：{{ describeLogQuery(lastSuccessfulLogServerContext) }} · 返回 {{ logs.length }} 条</span>
          <span v-else>查询：{{ describeLogQuery(submittedLogServerContext) }}</span>
          <span>结果内筛选：{{ describeLogFilters(displayedContext) }}{{ hasDisplayedLogs ? ` · 可见 ${filteredLogs.length} 条` : '' }}</span>
        </div>
        <div class="log-stream-scroll" tabindex="0" role="region" aria-label="运行日志列表，可横向和纵向滚动">
          <div class="log-stream-table" role="table" aria-label="当前可见运行日志">
            <div class="log-column-head" role="row">
              <span role="columnheader">时间</span>
              <span role="columnheader">级别</span>
              <span role="columnheader">本地设备</span>
              <span role="columnheader">记录器</span>
              <span role="columnheader">线程</span>
              <span role="columnheader">日志消息</span>
            </div>
            <div v-for="(log, index) in filteredLogs" :key="`${log.timestamp || log.time || index}-${log.logger || '-'}-${log.thread || '-'}-${index}`" class="modao-log-row" role="row">
              <span class="modao-log-time" role="cell">{{ formatTime(log.timestamp || log.time) }}</span>
              <strong class="modao-log-level" :class="String(log.level || '未知').toUpperCase()" role="cell">{{ log.level || '未知' }}</strong>
              <span class="modao-log-device" role="cell">{{ logDeviceIdentity(log) || '未标明' }}</span>
              <span class="modao-log-name" :title="String(log.logger || '-')" role="cell">{{ shortLoggerName(log.logger) }}</span>
              <span class="modao-log-thread" :title="String(log.thread || '-')" role="cell">{{ log.thread || '-' }}</span>
              <span class="modao-log-message" :title="String(log.message || log.content || '-')" role="cell">{{ log.message || log.content || '-' }}</span>
            </div>
          </div>
          <div v-if="filteredLogs.length === 0" class="empty-state compact log-empty">{{ logEmptyText }}</div>
        </div>
      </section>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { RouterLink, useRoute } from "vue-router";

import { ApiRequestError } from "@/api/http";
import { getExceptionStats } from "@/api/monitor.api";
import { getOpsLogs, normalizeLogRows } from "@/api/ops.api";
import OperationSourceStatus from "@/components/ui/OperationSourceStatus.vue";
import OperationAuditDrawer from "@/features/log/components/OperationAuditDrawer.vue";
import {
  buildLogExportFilename,
  buildLogQueryParams,
  buildLogSearchFromException,
  describeLogFilters,
  describeLogQuery,
  exceptionLogKeyword,
  latestExceptionInScope,
  logDeviceIdentity,
  exportLogRowsAsJson,
  exportLogRowsAsText,
  filterLogRows,
  summarizeLogRows
} from "@/features/log/utils/log-utils";
import {
  buildLogServerQueryContext,
  buildLogVisibleQueryContext,
  isSameLogServerQueryContext,
  isSameLogVisibleQueryContext,
  shouldDisableLogSubmit,
  shouldSkipLogTimerTick,
  type LogVisibleQueryContext,
  type LogServerQueryContext
} from "@/features/log/utils/log-request-lifecycle";
import { buildContextualReadStatus, hasLastGoodForContext, shouldClearLastGoodForRequest } from "@/features/request/utils/context-last-good";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import type { ExceptionSummary, LogRow } from "@/types/monitor";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const route = useRoute();

type LogForm = Required<LogVisibleQueryContext>;
interface LogSelection {
  form: LogForm;
  server: LogServerQueryContext;
}
interface LogChange {
  selection: LogSelection;
  restoring: boolean;
}

const logs = ref<LogRow[]>([]);
const draft = ref<LogForm>({ level: "", logger: "", keyword: "", limit: 100, deviceId: "", thread: "" });
const submittedLogServerContext = ref(buildLogServerQueryContext(draft.value));
const ready = ref(false);
const preview = ref<LogForm | null>(null);
const previewSummary = ref("");
const lookupNotice = ref("");
const globalCandidate = ref<ExceptionSummary | null>(null);
const offerGlobal = ref(false);
const localPreview = ref(false);
const undoSelection = ref<LogSelection | null>(null);
const pendingChange = ref(false);
const changeError = ref("");
const logAutoRefresh = ref(false);
const loading = ref(false);
const error = ref("");
const exceptionLoading = ref(false);
const pendingLogQueryContext = ref<LogServerQueryContext | null>(null);
const pendingLogAttemptAt = ref<number | null>(null);
const lastSuccessfulLogServerContext = ref<LogServerQueryContext | null>(null);
const logLastSuccessAt = ref<number | null>(null);
// 仅供呈现：尝试时间与访问分类也受原请求所有权约束，不另建日志缓存。
const lastAttemptedLogServerContext = ref<LogServerQueryContext | null>(null);
const logLastAttemptAt = ref<number | null>(null);
const logFailureHttpStatus = ref<number | null>(null);
let logTimer: number | null = null;
let isViewMounted = false;

const logQueryOwner = createLatestRequestOwner(isSameLogServerQueryContext);
const exceptionLookupOwner = createLatestRequestOwner(isSameLogVisibleQueryContext);

const logExportOwner = createLatestRequestOwner(isSameLogVisibleQueryContext);
const visibleContext = computed(() => buildLogVisibleQueryContext(draft.value));
const validLimit = computed(() => Number.isInteger(draft.value.limit) && draft.value.limit >= 1 && draft.value.limit <= 1000);
const draftNotice = computed(() => {
  const changed = [];
  const server = submittedLogServerContext.value;
  if (server.keyword !== visibleContext.value.keyword) changed.push("关键字");
  if (server.logger !== visibleContext.value.logger) changed.push("记录器");
  if (!validLimit.value) changed.push("返回数量须为 1 至 1000 的整数");
  else if (server.limit !== visibleContext.value.limit) changed.push("返回数量");
  return changed.length ? `${changed.join("、")} 尚未提交，刷新不应用草稿` : "";
});
const displayedContext = computed(() => buildLogVisibleQueryContext({
  ...lastSuccessfulLogServerContext.value, deviceId: draft.value.deviceId, thread: draft.value.thread
}));
const filteredLogs = computed(() => filterLogRows(logs.value, {
  deviceId: displayedContext.value.deviceId, thread: displayedContext.value.thread
}));
const logSummary = computed(() => summarizeLogRows(filteredLogs.value));
const logQueryDisabled = computed(() => !ready.value || !validLimit.value || shouldDisableLogSubmit(
  loading.value, pendingLogQueryContext.value, visibleContext.value
));
const hasDisplayedLogs = computed(() => hasLastGoodForContext(lastSuccessfulLogServerContext.value, submittedLogServerContext.value, isSameLogServerQueryContext));
const hasCurrentLogAttempt = computed(() => isSameLogServerQueryContext(lastAttemptedLogServerContext.value, submittedLogServerContext.value));
const isCurrentLogLoading = computed(() => loading.value && !pendingChange.value);
const logDisplayedLastAttemptAt = computed(() => isCurrentLogLoading.value ? pendingLogAttemptAt.value : hasCurrentLogAttempt.value ? logLastAttemptAt.value : null);
const hasCurrentLogError = computed(() => hasCurrentLogAttempt.value && Boolean(error.value));
const logSafeFailureText = computed(() => {
  if (logFailureHttpStatus.value === 401 || logFailureHttpStatus.value === 403) {
    return `权限不足（HTTP ${logFailureHttpStatus.value}），请检查接口访问权限`;
  }
  return "接口读取失败，请检查接口访问权限或连接";
});
const logReadStatusText = computed(() => buildContextualReadStatus({
  loading: isCurrentLogLoading.value,
  error: hasCurrentLogError.value ? logSafeFailureText.value : "",
  lastSuccessfulContext: lastSuccessfulLogServerContext.value,
  currentContext: submittedLogServerContext.value,
  isSameContext: isSameLogServerQueryContext,
  loadingText: "日志加载中...",
  refreshingText: "日志刷新中 · 当前显示上次成功日志",
  staleText: "日志刷新失败 · 显示上次数据",
  initialErrorPrefix: "日志加载失败"
}));
const logReadStatusType = computed(() => isCurrentLogLoading.value ? "info" : hasDisplayedLogs.value ? "warning" : "error");
const logEmptyText = computed(() => {
  if (!hasDisplayedLogs.value) {
    return isCurrentLogLoading.value ? "当前条件的日志加载中" : "当前条件尚未成功加载日志";
  }
  return logs.value.length === 0 ? "本次成功查询暂无日志记录" : "当前结果中没有匹配设备或线程等筛选条件的日志";
});
const canExportLogs = computed(() => hasDisplayedLogs.value && filteredLogs.value.length > 0);
const logExportNote = computed(() => {
  if (!hasDisplayedLogs.value) return "当前条件尚未成功读取，无当前可导出日志。";
  if (!filteredLogs.value.length) return "当前可见结果为空，暂无可导出日志。";
  if (hasCurrentLogError.value || isCurrentLogLoading.value) return "导出显示中的上次成功结果，仅包含当前本地筛选后的日志。";
  return "导出当前可见结果，仅包含当前本地筛选后的日志。";
});
const logSourceState = computed<"unknown" | "empty" | "loading" | "ready" | "degraded" | "error">(() => {
  if (isCurrentLogLoading.value) return "loading";
  if (hasCurrentLogError.value) return hasDisplayedLogs.value ? "degraded" : "error";
  if (!hasDisplayedLogs.value) return "unknown";
  return logs.value.length === 0 ? "empty" : "ready";
});
const logSourceText = computed(() => `运行日志 · ${describeLogQuery(submittedLogServerContext.value)}`);
const logSourceDetail = computed(() => {
  if (!hasDisplayedLogs.value) {
    return logs.value.length ? "当前服务端条件尚未成功读取；此前返回的可见行不代表当前条件的查询结果。" : "当前服务端条件尚未成功读取，日志数量与级别分布未知。";
  }
  if (hasCurrentLogError.value || isCurrentLogLoading.value) return "当前显示同一服务端条件的上次成功数据；设备与线程仍只筛选这些返回结果。";
  return "时间属于当前服务端条件的成功读取；设备与线程为本地筛选，自动刷新 5 秒是设置间隔，不是数据更新时间。";
});

function clearLogResult() {
  logs.value = [];
  logLastSuccessAt.value = null;
  lastSuccessfulLogServerContext.value = null;
  logExportOwner.invalidate();
}

function releaseLogRead() {
  loading.value = false;
  pendingChange.value = false;
  pendingLogQueryContext.value = null;
  pendingLogAttemptAt.value = null;
}

function invalidateLookup() {
  exceptionLookupOwner.invalidate();
  exceptionLoading.value = false;
  preview.value = null;
  previewSummary.value = "";
  lookupNotice.value = "";
  globalCandidate.value = null;
  offerGlobal.value = false;
  localPreview.value = false;
  changeError.value = "";
  // 定位查询暂不修改表单。其间的新输入必须同时撤销这次查询的回写权。
  if (pendingChange.value) {
    logQueryOwner.invalidate();
    releaseLogRead();
  }
}

function captureSelection(): LogSelection {
  return { form: { ...draft.value }, server: { ...submittedLogServerContext.value } };
}

function commitChange(change: LogChange) {
  const previous = change.restoring ? null : captureSelection();
  submittedLogServerContext.value = change.selection.server;
  draft.value = { ...change.selection.form };
  undoSelection.value = previous;
}

async function loadLogs(input: LogServerQueryContext, change?: LogChange) {
  if (!isViewMounted || !ready.value) return;
  const requestContext = buildLogServerQueryContext(input);
  const ticket = logQueryOwner.begin(requestContext);
  const attemptAt = Date.now();
  pendingChange.value = Boolean(change);
  // 预览与撤销只在新查询成功后一次性替换原条件、筛选和成功时间。
  if (!change) {
    submittedLogServerContext.value = requestContext;
    if (shouldClearLastGoodForRequest(lastSuccessfulLogServerContext.value, requestContext, isSameLogServerQueryContext)) clearLogResult();
    error.value = "";
  }
  loading.value = true;
  if (change) changeError.value = "";
  pendingLogQueryContext.value = requestContext;
  pendingLogAttemptAt.value = attemptAt;
  const canCommit = () => logQueryOwner.canCommit(ticket, pendingLogQueryContext.value ?? submittedLogServerContext.value);
  try {
    const response = await getOpsLogs(buildLogQueryParams(requestContext));
    if (!canCommit()) return;
    if (![response.items, response.logs, response.records, response.rows].some(Array.isArray)) throw new Error("缺少运行日志列表");
    const nextLogs = normalizeLogRows(response);
    if (!Array.isArray(nextLogs) || nextLogs.some(row => !row || typeof row !== "object")) throw new Error("运行日志格式不正确");
    if (change) {
      pendingChange.value = false;
      commitChange(change);
    }
    logExportOwner.invalidate();
    logs.value = nextLogs;
    lastSuccessfulLogServerContext.value = requestContext;
    logLastSuccessAt.value = Date.now();
    error.value = "";
    logFailureHttpStatus.value = null;
  } catch (caught) {
    if (!canCommit()) return;
    const status = caught instanceof ApiRequestError ? caught.httpStatus : null;
    if (status === 401 || status === 403) {
      pendingChange.value = false;
      invalidateLookup();
      clearLogResult();
      undoSelection.value = null;
    } else if (change) {
      changeError.value = `${change.restoring ? "恢复原条件" : "异常定位查询"}失败，未切换原查询${hasDisplayedLogs.value ? "，仍展示上次成功结果" : ""}。`;
      return;
    }
    error.value = "运行日志加载失败";
    logFailureHttpStatus.value = status ?? null;
  } finally {
    if (logQueryOwner.isLatest(ticket)) {
      if (!change || !changeError.value) {
        lastAttemptedLogServerContext.value = submittedLogServerContext.value;
        logLastAttemptAt.value = attemptAt;
      }
      releaseLogRead();
    }
  }
}

function submitLogs() {
  if (logQueryDisabled.value) return;
  invalidateLookup();
  undoSelection.value = null;
  void loadLogs(visibleContext.value);
}

function refreshLogs() {
  invalidateLookup();
  void loadLogs(submittedLogServerContext.value);
}

function applyLevel(level: string) {
  invalidateLookup();
  draft.value.level = level;
  const context = { ...submittedLogServerContext.value, level };
  submittedLogServerContext.value = context;
  void loadLogs(context);
}

function toggleAutoRefresh() {
  logAutoRefresh.value = !logAutoRefresh.value;
}

function previewGlobalException() {
  if (!offerGlobal.value) return;
  offerGlobal.value = false;
  if (globalCandidate.value) {
    prepareException(globalCandidate.value, true);
    return;
  }
  prepareLocalPreview("deviceId");
  lookupNotice.value = "本次返回的全局异常摘要为空，未替换关键字。";
}

function prepareException(candidate: ExceptionSummary, global: boolean) {
  const keyword = exceptionLogKeyword(candidate);
  const deviceId = typeof candidate.deviceId === "string" ? candidate.deviceId.trim() : "";
  lookupNotice.value = deviceId ? "" : "这条异常缺少设备标识，不能归属到具体设备。";
  if (!keyword) {
    if (global) prepareLocalPreview("deviceId");
    lookupNotice.value += "这条异常缺少可用的检索词，未修改原查询。";
    return;
  }
  const level = typeof candidate.level === "string" ? candidate.level.toUpperCase() : "";
  const thread = typeof candidate.thread === "string" ? candidate.thread.trim() : "";
  // 摘要中的级别和线程是可选字段。没有证据时保留原限制，由用户逐项放宽。
  preview.value = {
    ...draft.value,
    deviceId: global ? "" : visibleContext.value.deviceId || deviceId,
    keyword,
    level: ["ERROR", "WARN", "INFO", "DEBUG"].includes(level) ? level : draft.value.level,
    thread: thread || draft.value.thread
  };
  previewSummary.value = `最近异常 · ${formatTime(candidate.timestamp)} · ${buildLogSearchFromException(candidate) || keyword}`;
  globalCandidate.value = null;
}

async function searchLatestExceptionLogs() {
  if (!ready.value || exceptionLoading.value || pendingChange.value) return;
  invalidateLookup();
  const requestContext = visibleContext.value;
  const ticket = exceptionLookupOwner.begin(requestContext);
  exceptionLoading.value = true;
  try {
    const root = await getExceptionStats();
    if (!exceptionLookupOwner.canCommit(ticket, visibleContext.value)) return;
    if (!Array.isArray(root.recent)) throw new Error("缺少最近异常摘要");
    const candidate = latestExceptionInScope(root.recent, requestContext.deviceId);
    if (!candidate) {
      const scope = requestContext.deviceId ? `设备 ${requestContext.deviceId} 的` : "";
      const unknown = root.recent.some(item => typeof item?.deviceId !== "string" || !item.deviceId.trim());
      lookupNotice.value = `本次返回范围内未找到${scope}最近异常，不代表设备没有故障。${unknown ? "部分摘要缺少设备标识，不能归属。" : ""}`;
      if (requestContext.deviceId) {
        offerGlobal.value = true;
        globalCandidate.value = latestExceptionInScope(root.recent, "") ?? null;
      }
      return;
    }
    prepareException(candidate, false);
  } catch {
    if (exceptionLookupOwner.canCommit(ticket, visibleContext.value)) lookupNotice.value = "最近异常读取失败，未修改原查询。";
  } finally {
    if (exceptionLookupOwner.isLatest(ticket)) exceptionLoading.value = false;
  }
}

const previewChanges = computed(() => {
  const next = preview.value;
  if (!next) return "";
  const before = { ...submittedLogServerContext.value, deviceId: visibleContext.value.deviceId, thread: visibleContext.value.thread };
  const changes = [];
  if (before.deviceId && !next.deviceId) changes.push(`设备 ${before.deviceId} → 全部设备`);
  if (before.thread && before.thread !== next.thread) changes.push(`线程 ${before.thread} → ${next.thread || "不限"}`);
  if (localPreview.value) return `将放宽：${changes.join("；")}`;
  if (before.level && before.level !== next.level) changes.push(`级别 ${before.level} → ${next.level || "不限"}`);
  if (before.logger && before.logger !== next.logger) changes.push(`记录器 ${before.logger} → ${next.logger || "不限"}`);
  if (before.keyword && before.keyword !== next.keyword) changes.push(`替换关键字“${before.keyword}”`);
  if (before.limit && next.limit > before.limit) changes.push(`上限 ${before.limit} → ${next.limit} 条`);
  return changes.length ? `将放宽或替换：${changes.join("；")}` : "";
});

function prepareLocalPreview(field: "deviceId" | "thread") {
  invalidateLookup();
  localPreview.value = true;
  preview.value = { ...draft.value, [field]: "" };
  previewSummary.value = field === "thread" ? "仅放宽线程限制，设备范围不变" : "切换至全部设备，保留线程限制";
}

function releasePreviewFilter(field: "level" | "thread" | "logger") {
  if (preview.value && !pendingChange.value) preview.value[field] = "";
}

function applyLogChange(restoring: boolean) {
  if (pendingChange.value || !ready.value) return;
  if (restoring) invalidateLookup();
  let selection = undoSelection.value;
  if (!restoring) {
    if (!preview.value || (!localPreview.value && !validLimit.value)) return;
    selection = {
      form: { ...preview.value },
      server: localPreview.value ? { ...submittedLogServerContext.value } : buildLogServerQueryContext(preview.value)
    };
  }
  if (!selection) return;
  const change = { selection, restoring };
  if (isSameLogServerQueryContext(selection.server, submittedLogServerContext.value)
    && (localPreview.value || restoring || hasDisplayedLogs.value)) {
    commitChange(change);
    return;
  }
  void loadLogs(selection.server, change);
}

function downloadLogs(type: "json" | "txt") {
  if (!canExportLogs.value || !logLastSuccessAt.value) return;
  const ticket = logExportOwner.begin(displayedContext.value);
  const rows = filteredLogs.value;
  const successAt = logLastSuccessAt.value;
  let url: string | undefined;
  try {
    const content = type === "json" ? exportLogRowsAsJson(rows) : exportLogRowsAsText(rows);
    const mime = type === "json" ? "application/json;charset=utf-8" : "text/plain;charset=utf-8";
    url = URL.createObjectURL(new Blob([content], { type: mime }));
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = buildLogExportFilename(type, successAt);
    if (logExportOwner.canCommit(ticket, displayedContext.value)) anchor.click();
  } catch {
    if (logExportOwner.canCommit(ticket, displayedContext.value)) ElMessage.error("当前可见日志导出失败");
  } finally {
    if (url) URL.revokeObjectURL(url);
  }
}

function syncLogTimer() {
  if (logTimer !== null) clearInterval(logTimer);
  logTimer = null;
  if (logAutoRefresh.value && isViewMounted) {
    logTimer = window.setInterval(() => {
      const context = submittedLogServerContext.value;
      if (pendingChange.value || shouldSkipLogTimerTick(loading.value, pendingLogQueryContext.value, context)) return;
      void loadLogs(context);
    }, 5000);
  }
}

let previousRouteServer: LogServerQueryContext | null = null;
function applyRouteQuery(initial = false) {
  invalidateLookup();
  undoSelection.value = null;
  const query = route.query;
  const limit = Number(normalizeRouteQuery(query.limit));
  const form = {
    level: normalizeRouteQuery(query.level).toUpperCase(),
    logger: normalizeRouteQuery(query.logger),
    keyword: normalizeRouteQuery(query.keyword),
    limit: Number.isInteger(limit) && limit > 0 ? Math.min(limit, 1000) : 100,
    deviceId: normalizeRouteQuery(query.deviceId),
    thread: normalizeRouteQuery(query.thread)
  };
  const server = buildLogServerQueryContext(form);
  // 路由仅更新本地过滤时，既不回退已提交的查询，也不吞掉未提交的输入。
  if (!initial && isSameLogServerQueryContext(previousRouteServer, server)) {
    draft.value = { ...draft.value, deviceId: form.deviceId, thread: form.thread };
    return;
  }
  previousRouteServer = server;
  const changed = !isSameLogServerQueryContext(server, submittedLogServerContext.value);
  draft.value = form;
  submittedLogServerContext.value = server;
  if (!initial && changed) void loadLogs(server);
}

function shortLoggerName(logger: unknown): string {
  const value = String(logger || "-");
  const parts = value.split(".").filter(Boolean);
  return parts.length > 2 ? parts.slice(-2).join(".") : value;
}

function formatTime(value: unknown): string {
  if (!value) {
    return "-";
  }
  const date = typeof value === "number" ? new Date(value) : new Date(String(value));
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString();
}

function normalizeRouteQuery(value: unknown): string {
  if (Array.isArray(value)) {
    return value.length > 0 ? String(value[0] ?? "") : "";
  }
  return value === undefined || value === null ? "" : String(value);
}

async function initializeLogView() {
  try {
    await appStore.initialize();
    if (!isViewMounted) return;
    await deviceStore.refresh();
    if (!isViewMounted) return;
    ready.value = true;
    void loadLogs(submittedLogServerContext.value);
  } catch {
    if (isViewMounted) lookupNotice.value = "初始化日志查询失败，请重新进入页面";
  }
}

function invalidateLogView() {
  logQueryOwner.invalidate();
  releaseLogRead();
  invalidateLookup();
  clearLogResult();
  undoSelection.value = null;
  lastAttemptedLogServerContext.value = null;
  logLastAttemptAt.value = null;
  logFailureHttpStatus.value = null;
  error.value = "";
  logAutoRefresh.value = false;
  syncLogTimer();
}

onMounted(() => {
  isViewMounted = true;
  applyRouteQuery(true);
  void initializeLogView();
});

onBeforeUnmount(() => {
  isViewMounted = false;
  invalidateLogView();
});

watch(logAutoRefresh, syncLogTimer);
// 立即失效也覆盖 A→B→A 和输入空格后规范化值仍相同的情况。
watch(draft, () => {
  invalidateLookup();
  undoSelection.value = null;
}, { deep: true, flush: "sync" });
watch([() => appStore.serverUrl, () => appStore.token, () => appStore.hasCredential], invalidateLogView, { flush: "sync" });
watch(() => route.fullPath, () => {
  if (isViewMounted && route.path === "/log") applyRouteQuery();
  else invalidateLogView();
}, { flush: "sync" });
</script>

<style scoped src="@/features/log/styles/log-view.css"></style>
