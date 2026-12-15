<template>
  <section class="exact-page alarm-view">
    <div class="section-heading">
      <div class="heading-title-line">
        <h1>告警历史中心</h1>
        <button v-if="fromDiagnostic" type="button" @click="router.back()">返回故障时间线</button>
        <span class="alarm-result-label">{{ alarmScopeText }} · {{ alarmHistoryCountText }} · 已确认 {{ alarmSummaryDisplay.acknowledged }}</span>
      </div>
      <div class="heading-actions">
        <button type="button" :disabled="!canReadAck || ackStatusLoading || pendingAckIds.size > 0 || Boolean(ackTarget)" @click="refreshAlarmAcknowledgements">确认状态批量查询</button>
        <button type="button" :disabled="loading || !ready || invalidWindow" @click="loadAlarms(submittedAlarmQueryContext)">刷新告警历史</button>
      </div>
    </div>

    <div class="exact-page-body">
      <el-alert v-if="invalidWindow" type="warning" :closable="false" title="诊断时间窗或设备无效，未发起查询。请返回时间线重新选择。" />
      <div v-else-if="fixedEnd != null" class="alarm-query-scope" role="status">
        故障调查 · 固定时间窗 {{ formatTime(fixedEnd - alarmHours * 3600000) }} 至 {{ formatTime(fixedEnd) }}，刷新不会移动窗口。
        <button type="button" @click="releaseWindow">切换到最近时段</button>
      </div>

      <div class="exact-toolbar">
        <div class="exact-toolbar-group exact-toolbar-filters">
          <label class="alarm-filter-field">
            <span>设备范围</span>
          <select v-model="alarmDeviceId" :disabled="invalidWindow || fixedEnd != null" @change="applyAlarmField('deviceId')">
            <option value="">全部设备最近告警</option>
            <option v-if="alarmDeviceId && !deviceStore.devices.some(device => device.normalizedId === alarmDeviceId)" :value="alarmDeviceId">{{ alarmDeviceId }}</option>
            <option v-for="device in deviceStore.devices" :key="device.normalizedId" :value="device.normalizedId">
              {{ device.displayName || device.normalizedId }}
            </option>
          </select>
          </label>
          <label class="alarm-filter-field">
            <span>告警级别</span>
          <select v-model="alarmLevelFilter" @change="applyAlarmField('level')">
            <option value="">全部级别</option>
            <option value="CRITICAL">严重</option>
            <option value="ERROR">错误</option>
            <option value="WARNING">警告</option>
            <option value="INFO">提示</option>
          </select>
          </label>
          <label class="alarm-filter-field">
            <span>时间范围</span>
          <span v-if="fixedEnd != null">调查窗口 · {{ alarmHours }} 小时</span>
          <select v-else v-model.number="alarmHours" :disabled="invalidWindow" @change="applyAlarmField('hours')">
            <option v-if="![24, 72, 168].includes(alarmHours)" :value="alarmHours">最近 {{ alarmHours }} 小时</option>
            <option :value="24">最近 24 小时</option>
            <option :value="72">最近 3 天</option>
            <option :value="168">最近 7 天</option>
          </select>
          </label>
          <label class="alarm-filter-field alarm-keyword-field">
            <span>在本次结果中查找</span>
          <input v-model="alarmKeyword" type="search" placeholder="点位编码或规则 ID" @keydown.enter="refreshAlarms" />
          </label>
          <label class="alarm-filter-field alarm-limit-field">
            <span>返回上限</span>
          <input v-model.number="alarmLimit" type="number" min="10" max="500" step="10" @keydown.enter="refreshAlarms" />
          </label>
          <button type="button" class="primary" :disabled="alarmQueryDisabled" @click="refreshAlarms">查询</button>
        </div>
      </div>

      <div class="alarm-query-scope" role="status">
        <strong v-if="alarmDraftText">{{ alarmDraftText }}</strong>
        <span v-if="pendingAlarmQueryContext">正在查询：{{ describeAlarmScope(pendingAlarmQueryContext) }}</span>
        <span v-else-if="error">未成功读取：{{ describeAlarmScope(submittedAlarmQueryContext) }}</span>
        <span v-if="lastSuccessfulAlarmQueryContext">当前展示：{{ describeAlarmScope(lastSuccessfulAlarmQueryContext) }} · 返回 {{ alarmReturned }} 条，显示 {{ alarms.length }} 条</span>
        <span v-else>尚无成功展示的告警历史</span>
      </div>
      <el-alert v-if="ackReceipt" :title="ackReceipt" type="success" :closable="false" />
      <el-alert v-if="alarmReadStatusText" :title="alarmReadStatusText" :type="alarmReadStatusType" :closable="false" />
      <el-alert v-if="ackStatusWarning" :title="ackStatusWarning" type="warning" :closable="false" />

      <el-alert v-if="access.error" :title="access.error" type="warning" :closable="false" />
      <button v-if="!access.can('VIEW')" type="button" :disabled="access.loading" @click="readAccess">重新核对权限</button>
      <AlarmLifecyclePanel v-if="ready && !invalidWindow && access.can('VIEW')" :query="submittedAlarmQueryContext" :refresh="lifecycleRefresh"
        @acknowledged="refreshAlarmAcknowledgements" />

      <div class="alarm-workspace">
      <div class="alarm-primary">
      <section class="exact-table-card alarm-ack-table">
        <div class="alarm-records-head"><h2>告警历史记录</h2><span v-if="alarmLastSuccessAt">上次读取成功 {{ formatTime(alarmLastSuccessAt) }}</span></div>
        <div v-if="alarms.length" class="alarm-table-scroll" tabindex="0" role="region" aria-label="告警历史记录，可横向和纵向滚动">
        <table>
          <thead>
            <tr>
              <th>级别</th>
              <th>发生时间</th>
              <th>设备</th>
              <th>点位</th>
              <th>规则/内容</th>
              <th>当前值</th>
              <th>确认状态</th>
              <th>恢复状态</th>
              <th>确认信息</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(alarm, index) in alarms" :key="`${buildAlarmIdentity(alarm)}-${index}`">
              <td>{{ alarmLevelText(alarm.level || alarm.alarmType) }}</td>
              <td>{{ formatTime(alarm.timestamp || alarm.occurTime) }}</td>
              <td>{{ alarm.deviceName || alarm.deviceId || '-' }}</td>
              <td>{{ alarm.pointName || alarm.pointCode || alarm.pointId || '-' }}</td>
              <td>{{ alarm.content || alarm.message || alarm.alarmContent || alarm.ruleName || alarm.ruleId || '-' }}</td>
              <td>{{ alarmCurrentValue(alarm) }}</td>
              <td>
                <span class="status-badge" :class="alarmAckStatusClass(alarm)">{{ alarmAckStatusText(alarm) }}</span>
              </td>
              <td>{{ (alarm.eventType || alarm.alarm_event_type || alarm.event_type) === 'ALARM_RECOVERED' ? '恢复事件' : '未核实' }}</td>
              <td>
                <span class="alarm-ack-detail" :title="alarmAckDetailText(alarm)">{{ alarmAckDetailText(alarm) }}</span>
              </td>
              <td>
                <div class="alarm-action-row">
                  <button v-if="!alarm.acknowledged" type="button" :disabled="!canConfirmAlarm(alarm)" @click="openAlarmAcknowledgementDialog(alarm)">
                    {{ pendingAckIds.has(buildAlarmIdentity(alarm)) ? '确认中' : '确认告警' }}
                  </button>
                  <button type="button" @click="locateAlarmLogs(alarm)">定位日志</button>
                  <button type="button" @click="diagnoseAlarmNetwork(alarm)">网络检测</button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
        </div>
        <div v-else class="alarm-empty-state" role="status">{{ alarmEmptyText }}</div>
      </section>
      <section class="alarm-context-panel alarm-trace-panel">
        <div class="alarm-records-head"><h2>确认记录</h2><span>当前列表，不是操作历史</span></div>
        <p class="alarm-context-note">{{ alarmScopeText }} · 确认不代表告警恢复。</p>
        <div class="alarm-trace-list" tabindex="0" role="region" aria-label="当前列表的确认记录，可独立滚动">
          <div v-for="(alarm, index) in alarms" :key="`${buildAlarmIdentity(alarm)}-${index}`" class="alarm-trace-row">
            <strong :title="buildAlarmIdentity(alarm)">{{ alarm.deviceName || alarm.deviceId || '-' }} / {{ alarm.pointCode || alarm.pointId || '-' }}</strong>
            <span class="status-badge" :class="alarmAckStatusClass(alarm)">{{ alarmAckStatusText(alarm) }}</span>
            <p :title="alarmAckDetailText(alarm)">{{ alarmAckDetailText(alarm) }}</p>
          </div>
          <p v-if="alarms.length === 0" class="alarm-context-note">{{ alarmEmptyText }}；没有可展示的确认记录。</p>
        </div>
      </section>
      </div>
      <aside class="alarm-aside" aria-label="告警风险与读取上下文">
        <section class="alarm-context-panel">
          <div class="alarm-records-head"><h2>风险摘要</h2><span>不代表服务健康</span></div>
          <div class="exact-diagnostic-cards alarm-summary-cards" aria-label="当前告警历史摘要">
            <div class="exact-diagnostic-card"><span>告警总数</span><strong>{{ alarmSummaryDisplay.total }}</strong></div>
            <div class="exact-diagnostic-card"><span>未确认</span><strong>{{ alarmSummaryDisplay.active }}</strong></div>
            <div class="exact-diagnostic-card"><span>已确认</span><strong>{{ alarmSummaryDisplay.acknowledged }}</strong></div>
            <div class="exact-diagnostic-card"><span>严重</span><strong>{{ alarmSummaryDisplay.critical }}</strong></div>
            <div class="exact-diagnostic-card"><span>警告</span><strong>{{ alarmSummaryDisplay.warning }}</strong></div>
          </div>
        </section>
        <section class="alarm-context-panel">
          <div class="alarm-records-head"><h2>读取上下文</h2></div>
          <dl class="alarm-context-list">
            <div><dt>展示设备</dt><dd>{{ alarmScopeText }}</dd></div>
            <template v-if="lastSuccessfulAlarmQueryContext">
              <div><dt>级别</dt><dd>{{ lastSuccessfulAlarmQueryContext.level ? alarmLevelText(lastSuccessfulAlarmQueryContext.level) : '全部级别' }}</dd></div>
              <div><dt>时间范围</dt><dd>{{ formatTime(alarmWindowStart) }} 至 {{ formatTime(alarmWindowEnd) }}</dd></div>
              <div><dt>已查询上限</dt><dd>{{ lastSuccessfulAlarmQueryContext.limit }} 条</dd></div>
              <div><dt>结果内查找</dt><dd>{{ lastSuccessfulAlarmQueryContext.keyword || '不限' }}</dd></div>
            </template>
            <div><dt>历史读取</dt><dd>{{ alarmReadStatusText || (alarmLastSuccessAt === null ? '尚无成功读取' : '已取得历史记录') }}</dd></div>
            <div><dt>最后成功</dt><dd>{{ alarmLastSuccessAt === null ? '未知' : new Date(alarmLastSuccessAt).toLocaleString() }}</dd></div>
            <div><dt>确认状态读取</dt><dd>{{ ackStatusLoading ? '查询中' : ackStatusUnavailable ? '读取不完整' : ackStatusInitialized ? '已查询' : '尚未查询' }}</dd></div>
          </dl>
        </section>
      </aside>
      </div>

      <div v-if="ackTarget" class="alarm-ack-backdrop" role="dialog" aria-modal="true" aria-labelledby="alarmAckTitle" @click.self="closeAlarmAcknowledgementDialog" @keydown.esc="closeAlarmAcknowledgementDialog">
        <section class="alarm-ack-dialog">
          <div class="alarm-ack-dialog-head">
            <div>
              <h2 id="alarmAckTitle">确认告警</h2>
            </div>
            <button type="button" @click="closeAlarmAcknowledgementDialog">关闭</button>
          </div>
          <div class="alarm-ack-target">
            <div>设备：{{ ackTarget.row.deviceName }}（{{ ackTarget.row.deviceId }}）</div>
            <div>点位：{{ ackTarget.row.pointName || ackTarget.row.pointCode || '未提供' }} · {{ ackTarget.row.pointId || ackTarget.row.pointCode || '未提供' }}</div>
            <div>告警：{{ ackTarget.row.ruleName || ackTarget.row.content || ackTarget.row.ruleId || '未提供' }} · {{ ackTarget.id }}</div>
            <div>发生时间：{{ formatTime(ackTarget.row.timestamp) }}</div>
            <div>原查询：{{ describeAlarmScope(ackTarget.context) }}</div>
            <strong>仅记录确认，不代表告警恢复。</strong>
          </div>
          <label for="alarmAckNoteInput">处理说明</label>
          <textarea id="alarmAckNoteInput" v-model="alarmAckNote" :disabled="pendingAckIds.has(ackTarget.id)" maxlength="500" placeholder="填写确认原因或后续处理计划"></textarea>
          <div class="alarm-ack-idempotency">
            <span>幂等标识</span>
            <code>{{ buildAlarmAckPayload(alarmAckNote, ackTarget.id).idempotencyKey }}</code>
          </div>
          <div class="heading-actions">
            <button type="button" :disabled="!canConfirmAlarm(ackTarget.row)" class="primary" @click="submitAlarmAcknowledgement">
              {{ pendingAckIds.has(ackTarget.id) ? '提交中' : '提交确认' }}
            </button>
          </div>
        </section>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { ElMessage } from "element-plus";
import { useRoute, useRouter } from "vue-router";

import AlarmLifecyclePanel from "@/features/alarm/components/AlarmLifecyclePanel.vue";
import { useAccessStore } from "@/stores/access.store";
import { ApiRequestError } from "@/api/http";
import { getDeviceAlarmHistory, getRecentAlarms } from "@/api/data.api";
import { acknowledgeAlarm, queryAlarmAcknowledgements } from "@/api/ops.api";
import {
  buildAckStatusWarning,
  buildAlarmAcknowledgementPresentation,
  buildAlarmSummaryDisplay
} from "@/features/alarm/utils/alarm-partial-failure";
import {
  buildAlarmAcknowledgementRefreshContext,
  buildAlarmQueryContext,
  describeAlarmScope,
  readAlarmResult,
  isSameAlarmAcknowledgementRefreshContext,
  isSameAlarmQueryContext,
  shouldDisableAlarmSubmit,
  type AlarmQueryContext
} from "@/features/alarm/utils/alarm-request-lifecycle";
import {
  alarmCurrentValue,
  alarmLevelText,
  applyAlarmAcknowledgement,
  buildAlarmAckPayload,
  buildAlarmIdentity,
  buildAlarmTroubleshootTarget,
  mergeAlarmAcknowledgementStates,
  normalizeAlarmAcknowledgementMap
} from "@/features/alarm/utils/alarm-utils";
import { buildAlarmHistoryQuery, summarizeAlarmHistory } from "@/features/alarm/utils/alarm-history-utils";
import { buildContextualReadStatus, hasLastGoodForContext, shouldClearLastGoodForRequest } from "@/features/request/utils/context-last-good";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import type { AlarmRow } from "@/types/monitor";
import type { AlarmAcknowledgement } from "@/types/ops";

const appStore = useAppStore();
const access = useAccessStore();
const lifecycleRefresh = ref(0);
const deviceStore = useDeviceStore();
const route = useRoute();
const router = useRouter();

const alarms = ref<AlarmRow[]>([]);
const alarmAcknowledgements = ref<Record<string, AlarmAcknowledgement>>({});
interface AlarmAckTarget {
  id: string;
  row: AlarmRow;
  context: AlarmQueryContext;
  generation: number;
}
const ackTarget = shallowRef<AlarmAckTarget | null>(null);
const ackReceipt = ref("");
const pendingAckIds = ref(new Set<string>());
const alarmAckNote = ref("");
const ready = ref(false);
let mounted = false;
let queryGeneration = 0;
let sessionGeneration = 0;
const alarmDeviceId = ref("");
const alarmLevelFilter = ref("");
const alarmKeyword = ref("");
const alarmHours = ref(24);
const fixedEnd = ref<number>();
const fromDiagnostic = ref(false);
const invalidWindow = ref(false);
const alarmLimit = ref(50);
const submittedAlarmQueryContext = ref<AlarmQueryContext>(currentAlarmQueryContext());
const alarmWindowStart = ref<number | null>(null);
const alarmWindowEnd = ref<number | null>(null);
const alarmReturned = ref(0);
const loading = ref(false);
const ackStatusLoading = ref(false);
const ackStatusUnavailable = ref(false);
const ackStatusWarning = ref("");
const ackStatusInitialized = ref(false);
const error = ref("");
const pendingAlarmQueryContext = ref<AlarmQueryContext | null>(null);
const lastSuccessfulAlarmQueryContext = ref<AlarmQueryContext | null>(null);
const alarmLastSuccessAt = ref<number | null>(null);

const alarmQueryOwner = createLatestRequestOwner(isSameAlarmQueryContext);
const alarmAckRefreshOwner = createLatestRequestOwner(isSameAlarmAcknowledgementRefreshContext);

const alarmHistorySummary = computed(() => summarizeAlarmHistory(alarms.value));
const hasAlarmLastGoodForCurrentContext = computed(() => hasLastGoodForContext(lastSuccessfulAlarmQueryContext.value, submittedAlarmQueryContext.value, isSameAlarmQueryContext));
const alarmSummaryDisplay = computed(() => {
  const summary = buildAlarmSummaryDisplay(alarmHistorySummary.value, {
    ackStatusUnavailable: ackStatusUnavailable.value,
    ackStatusInitialized: ackStatusInitialized.value
  });
  if (lastSuccessfulAlarmQueryContext.value) {
    return summary;
  }
  return {
    ...summary,
    total: "—",
    active: "—",
    acknowledged: "—",
    critical: "—",
    warning: "—"
  };
});
const alarmHistoryCountText = computed(() => alarmSummaryDisplay.value.total === "—" ? "数量未知" : `${alarmSummaryDisplay.value.total} 条`);
const alarmScopeText = computed(() => {
  const context = lastSuccessfulAlarmQueryContext.value;
  if (!context) return "尚无成功记录";
  if (!context.deviceId) return "全部设备";
  const name = deviceNameOf(context.deviceId);
  return name === context.deviceId ? context.deviceId : `${name}（${context.deviceId}）`;
});
const validLimit = computed(() => Number.isInteger(alarmLimit.value) && alarmLimit.value >= 10 && alarmLimit.value <= 500);
const alarmDraftText = computed(() => {
  const submitted = submittedAlarmQueryContext.value;
  const fields = [];
  if (alarmKeyword.value.trim() !== submitted.keyword) fields.push(alarmKeyword.value.trim() ? `查找“${alarmKeyword.value.trim()}”` : "清空查找条件");
  if (!validLimit.value) fields.push("返回上限须为 10 至 500 的整数");
  else if (alarmLimit.value !== submitted.limit) fields.push(`返回上限 ${alarmLimit.value}`);
  return fields.length ? `${fields.join("、")} 尚未提交，点击查询应用` : "";
});
const alarmQueryDisabled = computed(() => invalidWindow.value || !ready.value || !validLimit.value || shouldDisableAlarmSubmit(
  loading.value, pendingAlarmQueryContext.value, currentAlarmQueryContext()
));
const canReadAck = computed(() => !loading.value && hasAlarmLastGoodForCurrentContext.value && alarms.value.length > 0);
const alarmReadStatusText = computed(() => buildContextualReadStatus({
  loading: loading.value,
  error: error.value,
  lastSuccessfulContext: lastSuccessfulAlarmQueryContext.value,
  currentContext: submittedAlarmQueryContext.value,
  isSameContext: isSameAlarmQueryContext,
  loadingText: lastSuccessfulAlarmQueryContext.value ? "正在查询新范围，仍展示原范围结果" : "正在加载告警历史",
  refreshingText: "告警历史刷新中 · 当前显示上次成功数据",
  staleText: "告警历史刷新失败 · 显示上次数据",
  initialErrorPrefix: "告警历史加载失败",
  lastSuccessAt: alarmLastSuccessAt.value
}));
const alarmReadStatusType = computed(() => loading.value ? "info" : hasAlarmLastGoodForCurrentContext.value ? "warning" : "error");
const alarmEmptyText = computed(() => {
  if (!lastSuccessfulAlarmQueryContext.value) return error.value || (loading.value ? "告警历史读取中" : "尚未读取告警历史");
  return alarmReturned.value ? "本次返回的告警中未找到匹配的点位编码或规则 ID" : "上次成功查询未返回告警历史";
});

function clearAlarmResult() {
  alarms.value = [];
  alarmAcknowledgements.value = {};
  lastSuccessfulAlarmQueryContext.value = null;
  alarmLastSuccessAt.value = null;
  alarmWindowStart.value = null;
  alarmWindowEnd.value = null;
  alarmReturned.value = 0;
  ackStatusUnavailable.value = false;
  ackStatusWarning.value = "";
  ackStatusInitialized.value = false;
}

async function loadAlarms(input: AlarmQueryContext) {
  const requestContext = buildAlarmQueryContext(input);
  if (!isSameAlarmQueryContext(submittedAlarmQueryContext.value, requestContext)) ackReceipt.value = "";
  submittedAlarmQueryContext.value = requestContext;
  if (!mounted || !ready.value || invalidWindow.value) return;
  const ticket = alarmQueryOwner.begin(requestContext);
  queryGeneration++;
  lifecycleRefresh.value++;
  closeAlarmAcknowledgementDialog();
  alarmAckRefreshOwner.invalidate();
  ackStatusLoading.value = false;
  loading.value = true;
  error.value = "";
  pendingAlarmQueryContext.value = requestContext;
  try {
    // 点位编码、规则 ID 在后端是两个精确条件；通用关键词只匹配本次返回的记录。
    const { level, hours, limit, deviceId } = requestContext;
    const params = buildAlarmHistoryQuery({ level, hours, limit }, requestContext.endTs);
    const response = deviceId ? await getDeviceAlarmHistory(deviceId, params) : await getRecentAlarms(params);
    if (!alarmQueryOwner.canCommit(ticket, submittedAlarmQueryContext.value)) return;
    const result = readAlarmResult(response, requestContext);
    const prior: Record<string, AlarmAcknowledgement> = hasAlarmLastGoodForCurrentContext.value ? alarmAcknowledgements.value : {};
    const ids = buildAlarmAcknowledgementRefreshContext(result.rows).alarmIds;
    alarmAcknowledgements.value = Object.fromEntries(ids.filter(id => Object.hasOwn(prior, id)).map(id => [id, prior[id]]));
    alarms.value = mergeAlarmAcknowledgementStates(result.rows, alarmAcknowledgements.value);
    alarmReturned.value = result.returned;
    lastSuccessfulAlarmQueryContext.value = requestContext;
    alarmWindowStart.value = Number(params.startTs);
    alarmWindowEnd.value = Number(params.endTs);
    alarmLastSuccessAt.value = Date.now();
    ackStatusUnavailable.value = false;
    ackStatusWarning.value = "";
    ackStatusInitialized.value = !alarms.value.length;
    if (alarms.value.length) void refreshAlarmAcknowledgementsInternal("automatic", [...alarms.value]);
  } catch (caught) {
    if (!alarmQueryOwner.canCommit(ticket, submittedAlarmQueryContext.value)) return;
    const denied = caught instanceof ApiRequestError && (caught.httpStatus === 401 || caught.httpStatus === 403);
    if (denied || shouldClearLastGoodForRequest(lastSuccessfulAlarmQueryContext.value, requestContext, isSameAlarmQueryContext)) {
      clearAlarmResult();
    }
    error.value = denied ? "无权读取告警历史" : buildAlarmHistoryErrorMessage(caught);
  } finally {
    if (alarmQueryOwner.isLatest(ticket)) {
      loading.value = false;
      pendingAlarmQueryContext.value = null;
    }
  }
}

function applyAlarmField(field: "deviceId" | "level" | "hours") {
  void loadAlarms({ ...submittedAlarmQueryContext.value, [field]: currentAlarmQueryContext()[field] });
}

function refreshAlarms() {
  if (!alarmQueryDisabled.value) void loadAlarms(currentAlarmQueryContext());
}

async function fetchAlarmAcknowledgements(rows: AlarmRow[]): Promise<Record<string, AlarmAcknowledgement>> {
  const { alarmIds } = buildAlarmAcknowledgementRefreshContext(rows);
  const response = await queryAlarmAcknowledgements(alarmIds);
  const records = normalizeAlarmAcknowledgementMap(response);
  const requested = new Set(alarmIds);
  if (!response || Array.isArray(response) || typeof response !== "object"
    || Object.keys(response).some(id => !requested.has(id) || !Object.hasOwn(records, id))) {
    throw new Error("确认状态返回的告警标识不匹配");
  }
  return records;
}

async function refreshAlarmAcknowledgements() {
  if (!canReadAck.value || ackStatusLoading.value || pendingAckIds.value.size || ackTarget.value) return;
  await refreshAlarmAcknowledgementsInternal("manual", [...alarms.value]);
}

const uniqueAlarms = computed(() => {
  const rows = new Map<string, AlarmRow | null>();
  for (const alarm of alarms.value) {
    const id = buildAlarmIdentity(alarm);
    rows.set(id, rows.has(id) ? null : alarm);
  }
  return rows;
});

function canConfirmAlarm(alarm: AlarmRow) {
  const id = buildAlarmIdentity(alarm);
  return access.can("ALARM_ACK") && access.can("VIEW") && !error.value && !ackStatusUnavailable.value
    && canReadAck.value && !ackStatusLoading.value && !alarm.acknowledged && Boolean(alarm.deviceId)
    && !pendingAckIds.value.has(id) && uniqueAlarms.value.get(id) === alarm;
}

function openAlarmAcknowledgementDialog(alarm: AlarmRow) {
  const context = lastSuccessfulAlarmQueryContext.value;
  if (!context || !canConfirmAlarm(alarm)) return;
  ackTarget.value = { id: buildAlarmIdentity(alarm), row: alarm, context: { ...context }, generation: queryGeneration };
  alarmAckNote.value = "";
}

function closeAlarmAcknowledgementDialog() {
  ackTarget.value = null;
  alarmAckNote.value = "";
}

function matchesAckTarget(target: AlarmAckTarget) {
  return target.generation === queryGeneration && isSameAlarmQueryContext(target.context, lastSuccessfulAlarmQueryContext.value)
    && isSameAlarmQueryContext(target.context, submittedAlarmQueryContext.value)
    && uniqueAlarms.value.get(target.id) === target.row;
}

async function submitAlarmAcknowledgement() {
  const target = ackTarget.value;
  if (!target || !matchesAckTarget(target) || !canConfirmAlarm(target.row)) return;
  const { id, row, context } = target;
  const session = sessionGeneration;
  const payload = buildAlarmAckPayload(alarmAckNote.value, id);
  const label = `设备 ${row.deviceId} · 告警 ${id}`;
  pendingAckIds.value.add(id);
  try {
    const acknowledgement = await acknowledgeAlarm(id, payload);
    if (!mounted || session !== sessionGeneration) return;
    if (acknowledgement?.alarmId !== id) throw new Error("确认回执不匹配");
    const receipt = `${label} 已确认，不代表告警恢复`;
    if (!matchesAckTarget(target)) {
      ElMessage.success(receipt);
      return;
    }
    alarmAcknowledgements.value = { ...alarmAcknowledgements.value, [id]: acknowledgement };
    alarms.value = applyAlarmAcknowledgement(alarms.value, id, acknowledgement);
    ackReceipt.value = receipt;
    if (ackTarget.value === target) closeAlarmAcknowledgementDialog();
    // 回执已生效，后续读取独立处理失败；不要用新草稿刷新，也不要打断另一行操作。
    if (!ackTarget.value && pendingAckIds.value.size === 1) void loadAlarms(context);
  } catch {
    if (mounted && session === sessionGeneration && matchesAckTarget(target)) {
      closeAlarmAcknowledgementDialog();
      ackStatusUnavailable.value = true;
      ackStatusWarning.value = `${label} 未取得有效确认回执，请查询确认状态后再操作`;
      lifecycleRefresh.value++;
    }
  } finally {
    if (mounted && session === sessionGeneration) pendingAckIds.value.delete(id);
  }
}

function locateAlarmLogs(alarm: AlarmRow) {
  const target = buildAlarmTroubleshootTarget(alarm);
  router.push({ path: "/log", query: { deviceId: target.deviceId || undefined, keyword: alarm.pointCode || alarm.pointId || undefined } }).catch(() => undefined);
  ElMessage.info("已按告警信息填充日志搜索条件");
}

function diagnoseAlarmNetwork(alarm: AlarmRow) {
  const deviceId = String(alarm.deviceId || "");
  const device = deviceStore.devices.find((item) => item.normalizedId === deviceId);
  const target = buildAlarmTroubleshootTarget(alarm, device || {});
  if (!target.networkTarget) {
    ElMessage.warning("当前告警缺少可用于网络检测的设备地址");
    return;
  }
  router.push({
    path: "/network",
    query: {
      target: target.networkTarget,
      port: target.networkPort !== undefined ? String(target.networkPort) : undefined
    }
  }).catch(() => undefined);
  ElMessage.info("已从告警带入网络检测目标");
}

function releaseWindow() {
  void router.replace({ path: "/alarm", query: { deviceId: alarmDeviceId.value, hours: String(alarmHours.value),
    level: alarmLevelFilter.value || undefined, keyword: alarmKeyword.value || undefined, limit: String(alarmLimit.value) },
    state: { fromDiagnostic: false } });
}

function applyRouteQuery() {
  const { diagFrom, diagTo, deviceId } = route.query;
  fromDiagnostic.value = router.options.history.state.fromDiagnostic === true;
  invalidWindow.value = false;
  fixedEnd.value = undefined;
  if (diagFrom !== undefined || diagTo !== undefined || fromDiagnostic.value) {
    const millis = (value: unknown) => typeof value === "string" && /^[1-9]\d{0,14}$/.test(value) ? Number(value) : NaN;
    const start = millis(diagFrom);
    const end = millis(diagTo);
    if (typeof deviceId !== "string" || !deviceId.trim() || deviceId.trim() !== deviceId
      || ![1, 6, 24, 72, 168].includes((end - start) / 3600000)) {
      invalidWindow.value = true;
      invalidateAlarmView();
      return;
    }
    fixedEnd.value = end;
  }
  alarmDeviceId.value = normalizeRouteQuery(route.query.deviceId);
  alarmLevelFilter.value = normalizeRouteQuery(route.query.level);
  alarmKeyword.value = normalizeRouteQuery(route.query.keyword || route.query.pointCode || route.query.ruleId);
  const hours = Number(normalizeRouteQuery(route.query.hours));
  const limit = Number(normalizeRouteQuery(route.query.limit));
  alarmHours.value = fixedEnd.value == null ? (Number.isSafeInteger(hours) && hours > 0 ? hours : 24)
    : (fixedEnd.value - Number(diagFrom)) / 3600000;
  alarmLimit.value = Number.isInteger(limit) && limit >= 10 && limit <= 500 ? limit : 50;
  void loadAlarms(currentAlarmQueryContext());
}

function deviceNameOf(deviceId: string): string {
  return deviceStore.devices.find((device) => device.normalizedId === deviceId)?.displayName || deviceId;
}

function alarmAckPresentation(alarm: AlarmRow) {
  return buildAlarmAcknowledgementPresentation(alarm, {
    ackStatusUnavailable: ackStatusUnavailable.value,
    ackStatusInitialized: ackStatusInitialized.value
  });
}

function alarmAckStatusText(alarm: AlarmRow): string {
  return alarmAckPresentation(alarm).statusText;
}

function alarmAckStatusClass(alarm: AlarmRow): string {
  return alarmAckPresentation(alarm).toneClass;
}

function alarmAckDetailText(alarm: AlarmRow): string {
  return alarmAckPresentation(alarm).detailText;
}

async function refreshAlarmAcknowledgementsInternal(
  source: "automatic" | "manual",
  rowsSnapshot: AlarmRow[]
) {
  const requestContext = buildAlarmAcknowledgementRefreshContext(rowsSnapshot);
  if (!requestContext.alarmIds.length) {
    ackStatusLoading.value = false;
    ackStatusUnavailable.value = false;
    ackStatusWarning.value = "";
    ackStatusInitialized.value = true;
    return;
  }
  const ticket = alarmAckRefreshOwner.begin(requestContext);
  ackStatusLoading.value = true;
  try {
    const acknowledgements = await fetchAlarmAcknowledgements(rowsSnapshot);
    if (!alarmAckRefreshOwner.canCommit(ticket, currentAlarmAcknowledgementRefreshContext())) {
      return;
    }
    alarmAcknowledgements.value = { ...alarmAcknowledgements.value, ...acknowledgements };
    alarms.value = mergeAlarmAcknowledgementStates(alarms.value, acknowledgements);
    ackStatusUnavailable.value = false;
    ackStatusWarning.value = "";
    ackStatusInitialized.value = true;
    if (source === "manual") {
      lifecycleRefresh.value++;
      ElMessage.success("确认状态批量查询完成");
    }
  } catch {
    if (!alarmAckRefreshOwner.canCommit(ticket, currentAlarmAcknowledgementRefreshContext())) {
      return;
    }
    ackStatusUnavailable.value = true;
    ackStatusWarning.value = buildAckStatusWarning();
    ackStatusInitialized.value = false;
    if (source === "manual") {
      ElMessage.warning("确认状态批量查询失败");
    }
  } finally {
    if (alarmAckRefreshOwner.isLatest(ticket)) {
      ackStatusLoading.value = false;
    }
  }
}

function buildAlarmHistoryErrorMessage(caught: unknown): string {
  if (caught instanceof ApiRequestError) return "请检查连接和访问权限";
  return caught instanceof Error && caught.message ? caught.message : "未能取得告警历史";
}

function normalizeRouteQuery(value: unknown): string {
  if (Array.isArray(value)) {
    return value.length > 0 ? String(value[0] ?? "") : "";
  }
  return value === undefined || value === null ? "" : String(value);
}

function formatTime(value: unknown): string {
  if (!value) {
    return "-";
  }
  const date = typeof value === "number" ? new Date(value) : new Date(String(value));
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString();
}

async function readAccess() {
  const current = await access.refresh();
  if (mounted && current && ready.value) void loadAlarms(submittedAlarmQueryContext.value);
}

async function initializeAlarmView() {
  try {
    await appStore.initialize();
    if (!mounted) return;
    if (!access.snapshot && !access.loading) await readAccess();
    if (!mounted) return;
    await deviceStore.refresh();
    if (!mounted) return;
    ready.value = true;
    void loadAlarms(submittedAlarmQueryContext.value);
  } catch {
    if (mounted) error.value = "初始化告警查询失败，请重新进入页面";
  }
}

function invalidateAlarmView() {
  sessionGeneration++;
  alarmQueryOwner.invalidate();
  alarmAckRefreshOwner.invalidate();
  closeAlarmAcknowledgementDialog();
  clearAlarmResult();
  pendingAckIds.value.clear();
  ackReceipt.value = "";
  loading.value = false;
  ackStatusLoading.value = false;
  pendingAlarmQueryContext.value = null;
  error.value = "";
}

onMounted(() => {
  mounted = true;
  applyRouteQuery();
  void initializeAlarmView();
});

onBeforeUnmount(() => {
  mounted = false;
  invalidateAlarmView();
});

watch([() => appStore.sessionEpoch, () => access.generation, () => appStore.serverUrl, () => appStore.token, () => appStore.hasCredential], invalidateAlarmView, { flush: "sync" });
watch(() => route.fullPath, () => {
  if (mounted && route.path === "/alarm") applyRouteQuery();
  else invalidateAlarmView();
}, { flush: "sync" });

function currentAlarmQueryContext() {
  return buildAlarmQueryContext({
    deviceId: alarmDeviceId.value,
    level: alarmLevelFilter.value,
    keyword: alarmKeyword.value,
    hours: alarmHours.value,
    endTs: fixedEnd.value,
    limit: alarmLimit.value
  });
}

function currentAlarmAcknowledgementRefreshContext() {
  return buildAlarmAcknowledgementRefreshContext(alarms.value);
}
</script>

<style scoped>
.exact-page.alarm-view {
  display: block;
  padding: 18px 20px 24px;
  overflow: auto;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-body);
  line-height: 1.55;
  scrollbar-gutter: stable;
}

.alarm-view .section-heading {
  min-height: 0;
  padding: 0;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 16px;
  border: 0;
}

.alarm-view .section-heading h1 {
  font-size: var(--app-font-size-title);
  font-weight: 650;
  line-height: 1.35;
}

.alarm-view .heading-title-line,
.alarm-view .heading-actions { flex-wrap: wrap; }

.alarm-view .alarm-result-label {
  color: var(--console-text-secondary);
  overflow-wrap: anywhere;
  font-size: 12px;
  font-weight: 600;
}

.alarm-query-scope {
  display: grid;
  gap: 4px;
  padding: 0 14px;
  color: var(--console-text-secondary);
  font-size: var(--app-font-size-secondary);
  overflow-wrap: anywhere;
}

.alarm-query-scope strong,
.alarm-ack-target strong { color: var(--console-warning); }

.alarm-view .exact-page-body {
  min-height: auto;
  gap: 14px;
  overflow: visible;
}
.alarm-view .exact-page-body > * { flex-shrink: 0; }

.alarm-view .exact-toolbar {
  padding: 10px 14px;
  overflow: visible;
  border-radius: var(--app-radius-md);
  box-shadow: var(--app-surface-shadow);
}

.alarm-view .exact-toolbar-filters {
  width: 100%;
  align-items: flex-end;
  flex-wrap: wrap;
  gap: 15px;
  overflow: visible;
}

.alarm-view .alarm-filter-field {
  display: flex;
  width: 170px;
  min-width: 0;
  max-width: 100%;
  flex-direction: column;
  gap: 7px;
}

.alarm-view .alarm-filter-field > span {
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}
.alarm-view .alarm-keyword-field { width: 250px; }
.alarm-view .alarm-limit-field { width: 105px; }
.alarm-view .alarm-filter-field input,
.alarm-view .alarm-filter-field select {
  width: 100%;
  min-width: 0;
}

.alarm-view .alarm-summary-cards {
  display: grid;
  padding: 2px 0 4px;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px 28px;
}

.alarm-view .alarm-summary-cards .exact-diagnostic-card {
  display: grid;
  min-width: 0;
  min-height: 0;
  padding: 0;
  align-content: start;
  gap: 6px;
  border: 0;
  border-radius: 0;
  background: transparent;
  box-shadow: none;
}

.alarm-view .alarm-summary-cards span {
  color: var(--console-text-muted);
  font-size: 12px;
}

.alarm-view .alarm-summary-cards strong {
  color: var(--console-text-primary);
  font-size: var(--app-font-size-metric);
  font-weight: 550;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.alarm-view .alarm-summary-cards > div:nth-child(2) strong,
.alarm-view .alarm-summary-cards > div:nth-child(5) strong { color: var(--console-warning); }
.alarm-view .alarm-summary-cards > div:nth-child(3) strong { color: var(--console-success); }
.alarm-view .alarm-summary-cards > div:nth-child(4) strong { color: var(--console-danger); }

.alarm-view .alarm-ack-table {
  padding: 0;
  overflow: hidden;
  border-radius: var(--app-radius-md);
  box-shadow: var(--app-surface-shadow);
}

.alarm-view .alarm-records-head {
  display: flex;
  min-height: 46px;
  padding: 10px 14px;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  border-bottom: 1px solid var(--console-border);
}

.alarm-view .alarm-records-head h2 {
  margin: 0;
  font-size: var(--app-font-size-section);
  font-weight: 600;
}
.alarm-view .alarm-records-head span {
  color: var(--console-text-muted);
  font-size: 11px;
}

.alarm-view .alarm-table-scroll {
  min-width: 0;
  max-width: 100%;
  max-height: 500px;
  overflow: auto;
  overscroll-behavior: contain;
}

.alarm-view .alarm-ack-table table {
  width: 100%;
  min-width: 1320px;
  border-collapse: collapse;
  text-align: left;
}

.alarm-view .alarm-ack-table th,
.alarm-view .alarm-ack-table td {
  height: var(--app-table-row-height);
  padding: 8px 12px;
  border-bottom: 1px solid var(--console-border-soft);
  font-size: var(--app-font-size-secondary);
  vertical-align: middle;
  white-space: nowrap;
}

.alarm-view .alarm-ack-table th {
  position: sticky;
  z-index: 1;
  top: 0;
  height: var(--app-table-header-height);
  color: var(--console-text-secondary);
  background: var(--app-color-bg-soft);
  font-weight: 600;
}

.alarm-view .alarm-ack-table td:first-child { font-weight: 600; }
.alarm-view .alarm-ack-table td:nth-child(5) {
  min-width: 210px;
  max-width: 340px;
  white-space: normal;
  overflow-wrap: anywhere;
}
.alarm-view .alarm-ack-table td:nth-child(6) { font-variant-numeric: tabular-nums; }

.alarm-view .alarm-ack-table th:last-child,
.alarm-view .alarm-ack-table td:last-child {
  position: sticky;
  right: 0;
  border-left: 1px solid var(--console-border);
  background: var(--console-panel);
}

.alarm-view .alarm-ack-table th:last-child {
  z-index: 2;
  background: var(--app-color-bg-soft);
}
.alarm-view .alarm-ack-table tbody tr:hover td { background: var(--console-input-bg-hover); }
.alarm-view .alarm-ack-table tbody tr:last-child td { border-bottom: 0; }

/* 空态不在宽表中央，窄屏横滚起点仍可读到原来的状态说明。 */
.alarm-view .alarm-ack-table td.exact-empty { display: none; }
.alarm-view .alarm-empty-state {
  padding: 40px 20px;
  color: var(--console-text-muted);
  text-align: center;
}

.alarm-view .alarm-ack-table td:nth-child(9) {
  min-width: 220px;
}

.alarm-view .alarm-ack-detail {
  display: inline-block;
  max-width: 260px;
  overflow: hidden;
  color: var(--exact-muted);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.alarm-view .alarm-action-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.alarm-view .alarm-action-row button {
  min-height: 28px;
  padding: 0 8px;
  font-size: 12px;
}

.alarm-view .alarm-ack-backdrop {
  position: fixed;
  inset: 0;
  z-index: 1200;
  display: grid;
  place-items: center;
  padding: 24px;
  overflow: auto;
  background: var(--app-overlay-mask);
}

.alarm-view .alarm-ack-dialog {
  width: min(560px, 100%);
  max-height: min(720px, calc(100dvh - 48px));
  padding: 22px 24px;
  overflow: auto;
  border: 1px solid var(--console-overlay-border);
  border-radius: var(--app-radius-panel);
  color: var(--console-text-primary);
  background: var(--console-overlay-bg);
  box-shadow: var(--console-overlay-shadow);
}

.alarm-view .alarm-ack-dialog-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
  padding-bottom: 16px;
  border-bottom: 1px solid var(--console-border);
}

.alarm-view .alarm-ack-dialog-head h2 {
  margin: 2px 0 0;
  color: var(--console-text-primary);
  font-size: 20px;
}

.alarm-view .alarm-ack-target {
  margin: 0 0 14px;
  padding: 10px 12px;
  border: 0;
  border-radius: 6px;
  color: var(--console-text-secondary);
  background: var(--console-panel-soft);
  overflow-wrap: anywhere;
}

.alarm-view .alarm-ack-dialog label {
  display: block;
  margin-bottom: 8px;
  color: var(--console-text-muted);
  font-size: 13px;
  font-weight: 500;
}

.alarm-view .alarm-ack-dialog textarea {
  width: 100%;
  min-height: 130px;
  max-height: 260px;
  padding: 10px 12px;
  border: 1px solid var(--console-input-border);
  border-radius: 6px;
  color: var(--console-text-primary);
  background: var(--console-input-bg);
  font: inherit;
  resize: vertical;
}

.alarm-view .alarm-ack-idempotency {
  display: grid;
  gap: 6px;
  margin: 12px 0 16px;
}

.alarm-view .alarm-ack-idempotency span {
  color: var(--exact-muted);
  font-size: 12px;
}

.alarm-view .alarm-ack-idempotency code {
  display: block;
  padding: 8px 10px;
  border: 1px solid var(--console-code-border);
  border-radius: 6px;
  color: var(--console-code-text);
  background: var(--console-code-bg);
  font-family: var(--app-font-family);
  overflow-wrap: anywhere;
}

.alarm-view .alarm-ack-dialog > .heading-actions {
  padding-top: 14px;
  border-top: 1px solid var(--console-border);
}

.alarm-view button:focus-visible,
.alarm-view input:focus-visible,
.alarm-view select:focus-visible,
.alarm-view textarea:focus-visible,
.alarm-view [tabindex="0"]:focus-visible {
  outline: 2px solid var(--console-input-border-focus);
  outline-offset: 2px;
}

.alarm-workspace {
  display: grid;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr) minmax(290px, 0.43fr);
  align-items: start;
  gap: 14px;
}
.alarm-primary,
.alarm-aside {
  display: grid;
  min-width: 0;
  align-content: start;
  gap: 14px;
}
.alarm-context-panel {
  min-width: 0;
  overflow: hidden;
  border: 0;
  border-radius: var(--app-radius-md);
  background: var(--console-panel);
  box-shadow: var(--app-surface-shadow);
}
.alarm-view .alarm-aside .alarm-summary-cards {
  margin: 0;
  padding: 18px;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px;
  border: 0;
}
.alarm-context-list {
  display: grid;
  margin: 0;
  padding: 0 18px;
}
.alarm-context-list > div {
  display: grid;
  padding: 13px 0;
  grid-template-columns: 90px minmax(0, 1fr);
  gap: 12px;
  border-bottom: 1px solid var(--console-border);
  font-size: 12px;
}
.alarm-context-list dt { color: var(--console-text-muted); }
.alarm-context-list dd {
  min-width: 0;
  margin: 0;
  color: var(--console-text-primary);
  overflow-wrap: anywhere;
}
.alarm-context-note {
  margin: 0;
  padding: 14px 18px;
  color: var(--console-text-muted);
  font-size: 12px;
  line-height: 1.7;
}
.alarm-trace-list {
  max-height: 220px;
  padding: 0 18px;
  overflow: auto;
  overscroll-behavior: contain;
}
.alarm-trace-row {
  display: grid;
  padding: 12px 0;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 8px 14px;
  border-top: 1px solid var(--console-border);
  font-size: 12px;
}
.alarm-trace-row strong {
  overflow: hidden;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.alarm-trace-row p {
  margin: 0;
  grid-column: 1 / -1;
  color: var(--console-text-muted);
  overflow-wrap: anywhere;
}

@media (max-width: 1280px) {
  .exact-page.alarm-view { padding: 18px 20px 24px; }
}

@media (max-width: 1000px) {
  .alarm-workspace { grid-template-columns: minmax(0, 1fr); }
}

@media (max-width: 600px) {
  .exact-page.alarm-view { padding: 20px 14px; }
  .alarm-view .section-heading h1 { font-size: var(--app-font-size-title); }
  .alarm-view .heading-title-line {
    align-items: flex-start;
    flex-direction: column;
    gap: 8px;
  }
  .alarm-view .heading-actions { justify-content: flex-start; }
  .alarm-view .exact-toolbar { padding: 15px; }
  .alarm-view .alarm-filter-field { width: 100%; }
  .alarm-view .alarm-limit-field { width: 105px; }
  .alarm-view .alarm-summary-cards { gap: 12px 20px; }
  .alarm-view .alarm-records-head {
    padding: 13px 15px;
    flex-wrap: wrap;
  }
  .alarm-view .alarm-action-row { flex-direction: column; }
  .alarm-view .alarm-table-scroll { max-height: 420px; }
  .alarm-view .alarm-ack-backdrop { padding: 14px; }
  .alarm-view .alarm-ack-dialog {
    max-height: calc(100dvh - 28px);
    padding: 16px;
  }
}
</style>
