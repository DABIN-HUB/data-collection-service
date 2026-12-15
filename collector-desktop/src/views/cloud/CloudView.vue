<template>
  <section class="exact-page cloud-view" :data-state="cloudOperationalState.status" :data-read-state="metricsSourceState" :data-business-status="cloudRawStatusText">
    <div class="section-heading cloud-heading">
      <div>
        <div class="heading-title-line">
          <h1>云链路监控</h1>
          <span class="heading-online cloud-state" :title="cloudRawStatusText || cloudOperationalState.status"><i aria-hidden="true"></i>{{ cloudOperationalState.text }}</span>
        </div>

      </div>
      <div class="heading-actions">
        <button type="button" class="primary" :disabled="loading" @click="refreshCloud">{{ loading ? '刷新中…' : '刷新链路' }}</button>
        <span class="heading-note">各来源分别记录最近成功时间</span>
      </div>
    </div>

    <div class="exact-page-body cloud-body">
      <div v-if="cloudUnavailableText" class="cloud-error" role="alert">{{ cloudUnavailableText }}</div>
      <section class="cloud-summary-strip" aria-label="上报链路摘要">
        <div class="cloud-stat-row">
          <span v-for="item in cloudSummaryCards" :key="item.label" title="来源：上报链路指标"><b>{{ item.value }}</b>{{ item.label }}</span>
        </div>
      </section>

      <div class="cloud-workbench">
      <div class="cloud-primary">
      <section id="cloud-outbox" class="exact-surface cloud-outbox" tabindex="-1" aria-labelledby="cloud-outbox-title">
        <div class="exact-surface-head"><h2 id="cloud-outbox-title">可靠发件箱消息（Outbox）</h2><span>{{ outboxReadState === 'ready' ? `本页 ${outboxRows.length} 项` : '数量未知' }}</span></div>
        <OperationSourceStatus compact :state="outboxSourceState" source="可靠发件箱消息列表" :last-attempt-at="outboxLastAttemptAt" :last-success-at="outboxLastSuccess?.getTime()" :detail="outboxSourceDetail" />
        <div class="heading-actions cloud-filters">
          <label class="cloud-filter-field">
            <span>发件箱状态</span>
            <select v-model="outboxStatus" aria-label="可靠发件箱状态" @change="loadOutbox">
              <option value="">全部状态</option>
              <option v-for="status in outboxStatuses" :key="status" :value="status">{{ status }}</option>
            </select>
          </label>
          <label class="cloud-filter-field cloud-device-filter">
            <span>本地设备 ID</span>
            <input v-model="outboxDeviceId" aria-label="本地设备 ID" placeholder="本地设备 ID" @keyup.enter="loadOutbox" />
          </label>
          <button type="button" :disabled="outboxReadState === 'loading'" @click="loadOutbox">筛选</button>
        </div>
        <div v-if="!appStore.capabilities?.cloud.monitoringAvailable" class="cloud-error">{{ appStore.capabilities?.cloud.monitoringAvailable === false ? '当前监控能力未开放，未发起指标或队列请求。' : '监控能力未知，请检查接口访问权限或连接。' }}</div>
        <div v-else-if="outboxRows.length" class="cloud-table-scroll" tabindex="0" role="region" aria-label="可靠发件箱消息队列，可横向和纵向滚动">
          <table class="runtime-table cloud-table" aria-label="可靠发件箱消息">
            <colgroup><col class="cloud-col-message" /><col class="cloud-col-device" /><col class="cloud-col-status" /><col class="cloud-col-retry" /><col class="cloud-col-time" /><col class="cloud-col-time" /><col class="cloud-col-error" /><col class="cloud-col-actions" /></colgroup>
            <thead><tr><th scope="col">消息</th><th scope="col">设备</th><th scope="col">状态</th><th scope="col">重试</th><th scope="col">创建时间</th><th scope="col">下次尝试</th><th scope="col">错误</th><th scope="col">操作</th></tr></thead>
            <tbody>
              <tr v-for="row in outboxRows" :key="row.messageId">
                <td>{{ row.messageId }}</td><td>{{ row.localDeviceId || "-" }}</td><td><span class="cloud-row-state">{{ row.status ?? '未知' }}</span></td><td>{{ row.retryCount != null && row.retryCount >= 0 ? row.retryCount : '未知' }}</td><td>{{ formatTimestamp(row.createdAt) }}</td><td>{{ formatTimestamp(row.nextAttemptAt) }}</td><td class="cloud-message-error">{{ row.lastError || "-" }}</td>
                <td><div class="cloud-row-actions"><button type="button" @click="openDetail(row.messageId)">查看详情</button><button v-if="appStore.capabilities?.cloud.managementAvailable && row.status === 'ISOLATED'" type="button" class="cloud-risk-action" @click="replay(row.messageId)">重新发送</button></div></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else-if="outboxReadState !== 'loading'" class="cloud-empty">{{ outboxReadState === 'error' ? '队列读取失败，请刷新重试' : outboxLastSuccess ? '该次筛选下没有未完成或隔离消息，不代表历史上报成功。' : '请按当前条件筛选发件箱。' }}</div>
        <div v-if="actionError" class="cloud-error" role="alert">{{ actionError }}</div>
        <details class="cloud-management-tools">
          <summary>管理操作与链路测试</summary>
        <div class="cloud-management">
          <p class="cloud-operation-note">重新发送会再次投递；调度不代表云端确认。</p>
          <div class="heading-actions cloud-management-actions"><button v-if="appStore.capabilities?.cloud.managementAvailable" class="cloud-risk-action" @click="flush">调度到期消息</button><button v-if="appStore.capabilities?.cloud.managementAvailable" @click="testLink">测试云链路</button><span v-if="testResult" class="cloud-test-result">{{ testResult.message }}</span></div>
        </div>
        </details>
      </section>

      <section id="cloud-results" class="exact-surface cloud-results" :data-read-state="resultSourceState" tabindex="-1" aria-labelledby="cloud-results-title">
        <div class="exact-surface-head">
          <h2 id="cloud-results-title">独立上报结果（TDengine）</h2>
          <span>{{ resultHeaderText }}</span>
        </div>
        <OperationSourceStatus
          :state="resultSourceState"
          source="独立上报结果历史"
          :last-attempt-at="resultLastAttemptAt"
          :last-success-at="resultLastSuccess?.getTime()"
          :detail="resultSourceDetail"
        />
        <div class="heading-actions cloud-filters cloud-result-filters">
          <label class="cloud-filter-field cloud-result-device-filter">
            <span>本地设备 ID</span>
            <input v-model="resultDeviceId" aria-label="上报结果本地设备 ID" placeholder="全部设备" @keyup.enter="submitCloudResults" />
          </label>
          <label class="cloud-filter-field cloud-result-time-filter">
            <span>开始时间</span>
            <input v-model="resultStartTime" type="datetime-local" aria-label="上报结果开始时间" />
          </label>
          <label class="cloud-filter-field cloud-result-time-filter">
            <span>结束时间</span>
            <input v-model="resultEndTime" type="datetime-local" aria-label="上报结果结束时间" />
          </label>
          <label class="cloud-filter-field cloud-result-status-filter">
            <span>状态（当前页）</span>
            <select v-model="resultStatus" aria-label="上报结果状态">
              <option value="">全部状态</option>
              <option v-for="status in resultStatuses" :key="status" :value="status">{{ resultStatusText(status) }}（{{ status }}）</option>
            </select>
          </label>
          <button type="button" class="primary" :disabled="resultLoading" @click="submitCloudResults">{{ resultLoading ? '查询中…' : '查询结果' }}</button>
        </div>

        <div v-if="resultError" class="cloud-error" role="alert">{{ resultError }}</div>
        <div class="cloud-result-integrity" aria-label="上报结果完整性摘要">
          <span><b>{{ knownCountText(resultCounts.total) }}</b><small>范围内已落库总数</small></span>
          <span title="仅统计 ACK_CONFIRMED，按 messageId 去重；PUBLISHED 不计入 ACK"><b>{{ knownCountText(resultCounts.ackCount) }}</b><small>已落库业务确认数</small></span>
          <span><b>{{ knownCountText(resultCounts.pendingCount) }}</b><small>全局待补写</small></span>
          <span><b>{{ knownCountText(resultCounts.missingCount) }}</b><small>全局已知缺口</small></span>
        </div>
        <p class="cloud-result-coverage" :data-complete="resultCounts.complete" role="status">{{ resultCoverageText }}</p>
        <div v-if="resultLoading && !resultItems.length" class="cloud-empty">结果读取中…</div>
        <div v-else-if="resultVisibleItems.length" class="cloud-table-scroll" tabindex="0" role="region" aria-label="独立上报结果列表，可横向和纵向滚动">
          <table class="runtime-table cloud-table cloud-result-table" aria-label="独立上报结果">
            <colgroup><col class="cloud-result-col-message" /><col class="cloud-result-col-device" /><col class="cloud-result-col-cloud" /><col class="cloud-result-col-gateway" /><col class="cloud-result-col-status" /><col class="cloud-result-col-time" /><col class="cloud-result-col-time" /><col class="cloud-result-col-time" /><col class="cloud-result-col-attempts" /></colgroup>
            <thead><tr><th scope="col">消息 ID</th><th scope="col">本地设备</th><th scope="col">云端设备</th><th scope="col">网关设备</th><th scope="col">最后记录阶段</th><th scope="col">发布时间</th><th scope="col">ACK 时间</th><th scope="col">完成时间</th><th scope="col">调度尝试次数</th></tr></thead>
            <tbody>
              <tr v-for="row in resultVisibleItems" :key="row.messageId">
                <td>{{ row.messageId }}</td>
                <td>{{ formatDeviceIds(row.localDeviceIds) }}</td>
                <td>{{ row.cloudDeviceId || '-' }}</td>
                <td>{{ row.gatewayDeviceId || '-' }}</td>
                <td><span class="cloud-row-state cloud-result-status" :title="row.status" :data-result-status="row.status">{{ resultStatusText(row.status) }}</span></td>
                <td>{{ formatResultTimestamp(row.publishedAt) }}</td>
                <td>{{ formatAckTimestamp(row) }}</td>
                <td>{{ formatResultTimestamp(row.completedAt) }}</td>
                <td>{{ formatResultAttempts(row.attempts) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else-if="!resultLoading" class="cloud-empty">{{ resultEmptyText }}</div>
        <div class="cloud-result-pagination">
          <span>{{ resultPaginationText }}</span>
          <div class="cloud-result-page-actions">
            <button type="button" :disabled="resultLoading || resultPageNumber <= 1" @click="changeResultPage(-1)">上一页</button>
            <button type="button" :disabled="resultLoading || !resultHasNextPage" @click="changeResultPage(1)">下一页</button>
          </div>
        </div>
      </section>

      <CloudReconciliationPanel :device-id="resultDeviceId.trim()" :start-ts="parseDateTimeLocal(resultStartTime)"
                                :end-ts="parseDateTimeLocal(resultEndTime)" />

      <section id="cloud-metrics" class="exact-surface cloud-metrics" tabindex="-1" aria-labelledby="cloud-metrics-title">
        <div class="exact-surface-head">
          <h2 id="cloud-metrics-title">可靠发件箱 / 云端确认指标</h2>

        </div>
        <OperationSourceStatus compact id="cloud-metric-source" tabindex="-1" :state="metricsSourceState" source="上报链路指标" :last-attempt-at="metricsLastAttemptAt" :last-success-at="metricsLastSuccess?.getTime()" :detail="metricsSourceDetail" />
        <div class="modao-property-grid cloud-metric-rail">
          <div v-for="item in cloudOperationalRows" :key="item.label" class="modao-property-item"><span>{{ item.label }}</span><strong>{{ item.value }}</strong></div>
        </div>
      </section>
      </div>

      <aside class="cloud-aside" aria-label="策略与链路风险">
      <div class="cloud-risk-overview" :data-risk="cloudRisks.length ? 'known' : 'unknown'" aria-label="风险与只读下一步">
        <div><strong>{{ cloudRiskOverviewTitle }}</strong><p>{{ cloudRiskOverviewReason }}</p></div>
        <div class="cloud-read-links">
          <a v-if="cloudRisks.length" href="#cloud-risk-list" @click.prevent="scrollToCloudSection('#cloud-risk-list')">查看全部风险</a>
          <template v-if="cloudRisks.length"><RouterLink v-if="cloudRisks[0].to" :to="cloudRisks[0].to">{{ cloudRisks[0].entry }}</RouterLink><a v-else :href="cloudRisks[0].href" @click.prevent="scrollToCloudSection(cloudRisks[0].href)">{{ cloudRisks[0].entry }}</a></template>
          <RouterLink v-else to="/diagnostic">查看系统诊断</RouterLink>
          <a v-if="!cloudRisks.length" href="#cloud-metric-source" @click.prevent="scrollToCloudSection('#cloud-metric-source')">查看指标来源</a>
        </div>
      </div>

      <section class="exact-surface cloud-strategy">
        <div class="exact-surface-head"><h2 title="来源：上报链路指标">上报策略</h2></div>
        <div class="modao-property-grid cloud-strategy-grid">
          <div v-for="item in cloudStrategyRows" :key="item.label" class="modao-property-item"><span>{{ item.label }}</span><strong>{{ item.value }}</strong></div>
        </div>
      </section>


      <section id="cloud-risk-list" class="exact-surface cloud-risks" tabindex="-1" aria-labelledby="cloud-risk-title">
        <div class="exact-surface-head">
          <h2 id="cloud-risk-title">链路风险</h2>
          <span>{{ cloudRiskCountText }}</span>
        </div>

        <div class="modao-risk-list">
          <div v-for="(risk, index) in cloudRisks" :key="index" class="modao-risk-item"><strong>{{ risk.object }}</strong><div><p>{{ risk.reason }}</p><RouterLink v-if="risk.to" :to="risk.to">{{ risk.entry }}</RouterLink><a v-else :href="risk.href" @click.prevent="scrollToCloudSection(risk.href)">{{ risk.entry }}</a></div></div>
          <div v-if="!cloudRisks.length" class="modao-risk-item"><strong>{{ cloudRiskOverviewTitle }}</strong><div><a href="#cloud-metric-source" @click.prevent="scrollToCloudSection('#cloud-metric-source')">查看读取来源</a><RouterLink to="/diagnostic">查看系统诊断</RouterLink></div></div>
        </div>
      </section>

      <details class="exact-json-panel cloud-chain-detail">
        <summary>上报链路与读取说明</summary>
        <section class="exact-cloud-status">
          <div class="cloud-status-content">
            <strong class="cloud-status-title"><i aria-hidden="true"></i>{{ cloudOperationalState.text }}</strong>
            <small class="cloud-enabled-text">{{ cloudEnabledText }}</small>
            <small class="cloud-status-description">{{ cloudOperationalState.description }}</small>
            <small v-if="cloudOperationalState.disabledEvidence" class="cloud-disabled-evidence">禁用依据：{{ cloudOperationalState.disabledEvidence }}</small>
          </div>
          <div class="cloud-chain" aria-label="上报链路读取来源">
            <div class="cloud-chain-node"><span class="cloud-chain-index">01</span><div><strong>上报历史</strong><small>{{ resultHeaderText }}</small></div></div>
            <span class="cloud-chain-arrow" aria-hidden="true">→</span>
            <div class="cloud-chain-node"><span class="cloud-chain-index">02</span><div><strong>可靠发件箱</strong><small>{{ outboxReadState === 'ready' ? '列表已读取' : outboxReadState === 'loading' ? '读取中' : outboxReadState === 'error' ? '读取失败' : '状态未知' }}</small></div></div>
            <span class="cloud-chain-arrow" aria-hidden="true">→</span>
            <div class="cloud-chain-node"><span class="cloud-chain-index">03</span><div><strong>上报指标状态</strong><small>{{ cloudRawStatusText || '确认状态未知' }}</small></div></div>
          </div>
          <p class="cloud-operation-note">发送成功、业务确认与影子提交是不同阶段。空发件箱不代表上报成功；影子提交需单独核实。</p>
        </section>
      </details>

      <details class="exact-json-panel">
        <summary>查看原始上报链路 JSON</summary>
        <pre class="json-view" tabindex="0" aria-label="完整上报链路 JSON，可滚动查看">{{ prettyJson(reportMetrics) }}</pre>
      </details>
      </aside>
      </div>

      <el-drawer v-model="detailVisible" class="cloud-detail-drawer" :title="`可靠发件箱消息 ${selectedMessageId}`" size="min(720px, 90vw)">
        <div v-if="detailLoading">详情加载中…</div>
        <div v-else-if="detailError" class="cloud-error" role="alert">{{ detailError }}</div>
        <div v-else-if="!detail" class="cloud-empty">消息详情为空</div>
        <template v-else>
          <div class="modao-property-grid">
            <div v-for="item in detailFields" :key="item.label" class="modao-property-item"><span>{{ item.label }}</span><strong>{{ item.value }}</strong></div>
          </div>
          <details class="exact-json-panel"><summary>查看上报快照 JSON</summary><pre class="json-view" tabindex="0" aria-label="完整上报快照 JSON，可滚动查看">{{ prettyJson(detail.reportData) }}</pre></details>
          <details class="exact-json-panel"><summary>查看提交记录 JSON</summary><pre class="json-view" tabindex="0" aria-label="完整提交记录 JSON，可滚动查看">{{ prettyJson(detail.commits) }}</pre></details>
        </template>
      </el-drawer>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from "vue";
import { RouterLink } from "vue-router";
import { ElDrawer, ElMessage, ElMessageBox } from "element-plus";

import { getCloudReportMetrics } from "@/api/monitor.api";
import { flushCloudOutbox, getCloudOutboxDetail, listCloudOutbox, listCloudResults, replayCloudOutbox, testCloudLink } from "@/api/cloud.api";
import CloudReconciliationPanel from "@/features/cloud/components/CloudReconciliationPanel.vue";
import OperationSourceStatus from "@/components/ui/OperationSourceStatus.vue";
import {
  buildCloudEnabledText,
  buildCloudOperationalRows,
  buildCloudSummaryCards,
  classifyCloudOperationalState,
  historyCounts
} from "@/features/cloud/utils/cloud-report-utils";
import { useAppStore } from "@/stores/app.store";
import type { CloudReportMetricsResponse } from "@/types/monitor";
import type {
  CloudOutboxDetail,
  CloudOutboxListItem,
  CloudReportResultItem,
  CloudReportResultPage,
  CloudReportResultQueryParams,
  CloudReportResultStatus,
  CloudTestResponse
} from "@/types/cloud";

const appStore = useAppStore();
const reportMetrics = ref<CloudReportMetricsResponse | null>(null);
const initializationError = ref(false);
const outboxRows = ref<CloudOutboxListItem[]>([]);
const outboxStatuses = ["PENDING", "PUBLISHING", "WAITING_ACK", "WAITING_CONFIG", "ISOLATED"] as const;
const outboxStatus = ref("");
const outboxDeviceId = ref("");
const resultStatuses = ["PUBLISHED", "ACK_CONFIRMED", "FAILED"] as const;
const RESULT_PAGE_SIZE = 50;
const RESULT_MAX_PAGE = 10000;
const resultPageData = ref<CloudReportResultPage | null>(null);
const resultDeviceId = ref("");
const resultStartTime = ref(toDateTimeLocal(Date.now() - 24 * 60 * 60 * 1000));
const resultEndTime = ref(toDateTimeLocal(Date.now()));
const resultStatus = ref<"" | CloudReportResultStatus>("");
const resultPageNumber = ref(1);
const resultItems = ref<CloudReportResultItem[]>([]);
const resultError = ref("");
const resultLastSuccess = ref<Date | null>(null);
const resultLastAttemptAt = ref<number | null>(null);
const resultReadState = ref<ReadState | "disabled">("unknown");
const resultLoading = computed(() => resultReadState.value === "loading");
const testResult = ref<CloudTestResponse | null>(null);
const actionError = ref("");
const detailVisible = ref(false);
const selectedMessageId = ref("");
const detailLoading = ref(false);
const detailError = ref("");
const detail = ref<CloudOutboxDetail | null>(null);
const metricsLastSuccess = ref<Date | null>(null);
const outboxLastSuccess = ref<Date | null>(null);
type ReadState = "unknown" | "loading" | "ready" | "error";
type CloudResultRequest = CloudReportResultQueryParams & {
  startTs: number;
  endTs: number;
  page: number;
  limit: number;
};
const metricsLastAttemptAt = ref<number | null>(null);
const outboxLastAttemptAt = ref<number | null>(null);
const metricsReadState = ref<ReadState>("unknown");
const outboxReadState = ref<ReadState>("unknown");
const loading = computed(() => resultLoading.value || metricsReadState.value === "loading" || outboxReadState.value === "loading");
const monitoringAvailable = computed(() => appStore.capabilities?.cloud.monitoringAvailable === true);
let detailGeneration = 0;
let metricsLoadGeneration = 0;
let outboxLoadGeneration = 0;
let resultLoadGeneration = 0;
let disposed = false;
let initialized = false;
onUnmounted(() => {
  disposed = true;
  detailGeneration++;
  metricsLoadGeneration++;
  outboxLoadGeneration++;
  resultLoadGeneration++;
});

const detailFields = computed(() => detail.value ? [
  { label: "消息 ID", value: detail.value.summary.messageId },
  { label: "本地设备", value: detail.value.summary.localDeviceId || "-" },
  { label: "云端设备", value: detail.value.summary.cloudDeviceId || "-" },
  { label: "网关设备", value: detail.value.summary.gatewayDeviceId || "-" },
  { label: "状态", value: detail.value.summary.status || "-" },
  { label: "重试次数", value: String(detail.value.summary.retryCount != null && detail.value.summary.retryCount >= 0 ? detail.value.summary.retryCount : "未知") },
  { label: "创建时间", value: formatTimestamp(detail.value.summary.createdAt) },
  { label: "下次尝试", value: formatTimestamp(detail.value.summary.nextAttemptAt) },
  { label: "窗口开始", value: formatTimestamp(detail.value.windowStart) },
  { label: "窗口结束", value: formatTimestamp(detail.value.windowEnd) },
  { label: "影子版本", value: String(detail.value.shadowVersion ?? "-") },
  { label: "最后错误", value: detail.value.summary.lastError || "-" }
] : []);

const cloudRiskAssessmentKnown = computed(() => Boolean(metricsLastSuccess.value && reportMetrics.value && Array.isArray(reportMetrics.value.risks)));
const cloudRawStatusText = computed(() => reportMetrics.value ? String(reportMetrics.value.status ?? reportMetrics.value.state ?? "") : "");
const cloudOperationalState = computed(() => {
  const state = classifyCloudOperationalState(reportMetrics.value, metricsReadState.value === "error");
  if (!reportMetrics.value) return { ...state, text: metricsReadState.value === "error" ? "指标读取失败" : "链路状态未知", description: "指标尚未成功读取，不能判断链路健康；查看来源或系统诊断。" };
  if (metricsReadState.value !== "error" && ["ERROR", "FAILED", "DOWN"].includes(cloudRawStatusText.value.toUpperCase()) && state.status !== "DISABLED") return { ...state, text: "链路异常", description: `上报指标明确返回 ${cloudRawStatusText.value}；请只读查看系统诊断或相关指标。` };
  if (state.status === "READY") {
    const explicit = String(reportMetrics.value.status ?? reportMetrics.value.state ?? "").toUpperCase();
    if (!cloudRiskAssessmentKnown.value || !["OK", "UP", "ONLINE", "SUCCESS", "READY"].includes(explicit)) {
      return { ...state, status: "UNAVAILABLE", text: "指标已读取，链路状态未知", description: "已读取不等于连接或云端确认正常；缺少明确健康证据时保持未知。" };
    }
  }
  return state;
});
const cloudEnabledText = computed(() => buildCloudEnabledText(reportMetrics.value));
const localizeMetricRow = (item: { label: string; value: string }) => ({
  label: item.label.replace("待 ACK", "待云端确认（ACK）").replace("ACK 成功", "云端确认成功").replace("ACK 失败", "云端确认失败").replace("ACK 提交点", "云端确认提交点").replace("ACK 超时", "云端确认超时"),
  value: !metricsLastSuccess.value || item.value === "-" || /^-\d/.test(item.value) ? "未知" : item.value
});
const cloudSummaryCards = computed(() => buildCloudSummaryCards(reportMetrics.value).map(localizeMetricRow));
const cloudOperationalRows = computed(() => buildCloudOperationalRows(reportMetrics.value).map(localizeMetricRow));
const cloudStrategyRows = computed(() => {
  const report = reportMetrics.value;
  const configured = report?.configured;
  const batch = report?.batch;
  const ack = report?.ack;
  const outbox = report?.outbox;
  const providerKey = report?.cloudProvider != null ? "cloudProvider" : "provider";
  return [
    { label: "总开关", value: displayEnabled(report, "enabled") },
    { label: "上报模式", value: displayField(report, "mode") },
    { label: "云服务商", value: displayField(report, providerKey) },
    { label: "可上报点位", value: `${displayField(configured, "reportablePointCount")} / ${displayField(configured, "pointCount")}` },
    { label: "批量聚合", value: batch?.enabled === true ? `已启用，最多 ${displayField(batch, "maxPropertiesPerPack")} 属性` : displayEnabled(batch, "enabled") },
    { label: "云端确认提交点", value: displayField(ack, "commitOn") },
    { label: "云端确认超时", value: displayField(ack, "timeoutMs", " ms") },
    { label: "可靠发件箱（Outbox）", value: displayEnabled(outbox, "enabled") }
  ];
});
const cloudRisks = computed(() => cloudRiskAssessmentKnown.value
  ? (reportMetrics.value?.risks ?? []).filter((risk) => risk !== "未发现已知上报风险").map((reason) => {
    if (/隔离|ISOLATED|发件箱|outbox|待发送/i.test(reason)) return { object: "可靠发件箱", reason, href: "#cloud-outbox", to: "", entry: "查看消息队列" };
    if (/ACK|确认/i.test(reason)) return { object: "云端确认", reason, href: "#cloud-metrics", to: "", entry: "查看确认指标" };
    if (/日志|log/i.test(reason)) return { object: "上报链路", reason, href: "", to: "/log", entry: "查看运行日志" };
    return { object: "上报链路", reason, href: "", to: "/diagnostic", entry: "查看系统诊断" };
  }) : []);
const cloudRiskCountText = computed(() => !cloudRiskAssessmentKnown.value ? "尚未评估" : `${cloudRisks.value.length} 项已知风险${metricsSourceState.value === "degraded" ? "（上次成功数据）" : ""}`);
const cloudRiskOverviewTitle = computed(() => cloudRisks.value.length ? `${cloudRisks.value[0].object}需关注${metricsSourceState.value === "degraded" ? "（上次成功数据）" : ""}` : cloudRiskAssessmentKnown.value ? metricsSourceState.value === "degraded" ? "上次成功响应未列出已知风险" : "未发现已知上报风险" : "风险尚未评估");
const cloudRiskOverviewReason = computed(() => cloudRisks.value.length
  ? `${metricsSourceState.value === "degraded" ? "上次成功指标：" : ""}${cloudRisks.value[0].reason}`
  : !metricsLastSuccess.value || !reportMetrics.value ? "指标未成功读取，请使用“刷新链路”重试，或只读查看系统诊断。"
    : !cloudRiskAssessmentKnown.value ? "指标响应未提供风险列表，风险仍未知；已读取不代表链路健康。"
      : metricsSourceState.value === "degraded" ? "本轮指标未成功重读；上次成功响应未列出已知风险，不代表当前无风险。" : "成功指标响应未列出已知风险；缺失字段仍显示未知，不作为连接或云端确认健康证明。"
);
const cloudUnavailableText = computed(() => {
  if (initializationError.value) return "监控初始化失败，请检查接口访问权限或连接。";
  const errors: string[] = [];
  if (metricsReadState.value === "error") errors.push(metricsLastSuccess.value ? "指标读取失败，显示上次成功指标。" : "指标读取失败，链路状态未知。");
  if (outboxReadState.value === "error") errors.push(outboxLastSuccess.value ? "发件箱读取失败，保留同一条件的上次列表。" : "发件箱读取失败，消息数量未知。");
  return errors.join("");
});
const metricsSourceState = computed(() => metricsReadState.value === "error" && metricsLastSuccess.value ? "degraded" : metricsReadState.value);
const outboxSourceState = computed(() => {
  if (outboxReadState.value === "error" && outboxLastSuccess.value) return "degraded";
  if (outboxReadState.value === "ready" && !outboxRows.value.length) return "empty";
  return outboxReadState.value;
});
const metricsSourceDetail = computed(() => {
  if (!monitoringAvailable.value) return "监控能力未确认可用，未发起指标请求。";
  if (metricsReadState.value === "error") return "指标读取失败，最近成功时间未更新。";
  return "仅表示运行指标的读取情况，不证明消息投递或业务确认成功。";
});
const outboxSourceDetail = computed(() => {
  if (!monitoringAvailable.value) return "监控能力未确认可用，未发起发件箱请求。";
  if (outboxReadState.value === "error") return "发件箱读取失败，最近成功时间未更新。";
  return `${outboxStatus.value || "全部状态"} / ${outboxDeviceId.value.trim() || "全部设备"}，最多 50 条未完成或隔离消息。`;
});

const resultVisibleItems = computed(() => resultStatus.value
  ? resultItems.value.filter((item) => item.status === resultStatus.value)
  : resultItems.value);
const resultCounts = computed(() => historyCounts(resultPageData.value));
const resultSourceState = computed<ReadState | "disabled" | "empty" | "degraded">(() => {
  if (resultReadState.value === "error" && resultLastSuccess.value) return "degraded";
  if (resultReadState.value === "ready" && resultCounts.value.total === 0) return "empty";
  return resultReadState.value;
});
const resultHeaderText = computed(() => {
  switch (resultReadState.value) {
    case "loading": return "读取中";
    case "error": return "本次读取失败";
    case "disabled": return "历史存储未启用";
    case "ready":
      if (resultCounts.value.total === 0) return "当前范围已落库 0 条";
      if (resultCounts.value.hasGaps) return "读取成功，历史不完整";
      return resultCounts.value.complete ? "读取成功" : "读取成功，历史完整性未确认";
    default: return resultLastAttemptAt.value ? "读取状态未确认" : "尚未查询";
  }
});
const resultCoverageText = computed(() => {
  if (resultLoading.value) return "正在读取上报历史，已有记录不代表本次查询结果。";
  if (resultReadState.value === "disabled") return "当前服务未启用历史存储，不能据此判断是否已上报。";
  if (resultReadState.value !== "ready") {
    if (resultLastSuccess.value && resultItems.value.length) return "下表保留同一范围上次成功读取的记录，不能当作本次确认。";
    if (resultItems.value.length) return "读取状态未确认，下表仅供查看，不能据此推断统计结果。";
    return "当前范围的记录及业务确认总数未知。";
  }
  const { total, hasGaps, complete } = resultCounts.value;
  if (total === 0) return "仅表示当前查询范围没有已落库记录，不证明未发送消息或历史完整。";
  if (hasGaps) {
    return "存在待补写结果或已知缺口，落库和业务确认总数暂时未知。";
  }
  if (total === null) return "历史完整性或计数未确认，不能按当前页条数推算总数。";
  return `${complete ? "" : "历史完整性未获证实。"}仅统计范围内已落库记录，发送成功不等于业务确认。`;
});
const resultEmptyText = computed(() => {
  if (resultStatus.value && resultItems.value.length) return "当前页没有匹配该状态的记录。";
  if (resultReadState.value === "error") return "未取得本次查询结果，请重新查询。";
  if (resultReadState.value === "disabled") return "无可查看的历史来源。";
  if (resultReadState.value !== "ready") return resultLastAttemptAt.value ? "未取得可核实的历史记录。" : "请按当前条件查询。";
  return resultCounts.value.total === 0 ? "查询成功，本次没有已落库结果。" : "本页未返回记录，不代表整个查询范围没有记录。";
});
const resultHasNextPage = computed(() => {
  if (resultReadState.value !== "ready" || resultPageNumber.value >= RESULT_MAX_PAGE) return false;
  const total = resultCounts.value.total;
  return total === null ? resultItems.value.length >= RESULT_PAGE_SIZE : resultPageNumber.value * RESULT_PAGE_SIZE < total;
});
const resultPaginationText = computed(() => {
  const total = resultCounts.value.total;
  if (total === null) return `第 ${resultPageNumber.value} 页 · 总数未知`;
  if (total === 0) return "当前范围已落库 0 条";
  return `第 ${resultPageNumber.value} / ${Math.ceil(total / RESULT_PAGE_SIZE)} 页 · 已落库 ${total} 条`;
});
const resultSourceDetail = computed(() => {
  if (resultReadState.value === "error") return "本次历史读取失败，最近成功时间未更新。";
  if (resultReadState.value === "disabled") return "后端确认历史存储未启用。";
  if (!resultLastAttemptAt.value) return "默认查询最近 24 小时，每页最多 50 条。";
  const scope = `${resultDeviceId.value.trim() || "全部设备"}，${resultStartTime.value.replace("T", " ")} 至 ${resultEndTime.value.replace("T", " ")}`;
  return `${scope}，第 ${resultPageNumber.value} 页。`;
});

function displayField(source: Record<string, unknown> | null | undefined, key: string, suffix = ""): string {
  if (!metricsLastSuccess.value || !source || !Object.hasOwn(source, key)) return "未知";
  const value = source[key];
  if (value == null || value === "" || typeof value === "number" && (!Number.isFinite(value) || value < 0)) return "未知";
  return `${String(value)}${suffix}`;
}

function displayEnabled(source: Record<string, unknown> | null | undefined, key: string): string {
  if (!metricsLastSuccess.value || !source || !Object.hasOwn(source, key)) return "未知";
  return source[key] === true ? "已启用" : source[key] === false ? "未启用" : "未知";
}

function scrollToCloudSection(anchor: string) {
  // Hash Router 保持当前路由；只滚动并聚焦本页只读区域。
  const target = document.getElementById(anchor.replace(/^#/, ""));
  target?.scrollIntoView({ block: "start" });
  target?.focus({ preventScroll: true });
}

function knownCountText(value: number | null | undefined): string {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0 ? String(value) : "未知";
}

function toDateTimeLocal(timestamp: number): string {
  const date = new Date(timestamp);
  const pad = (value: number) => String(value).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function parseDateTimeLocal(value: string): number | null {
  if (!value) return null;
  const timestamp = new Date(value).getTime();
  return Number.isFinite(timestamp) ? timestamp : null;
}

function buildCloudResultQuery(): CloudResultRequest | null {
  const startTs = parseDateTimeLocal(resultStartTime.value);
  const endTs = parseDateTimeLocal(resultEndTime.value);
  if (startTs === null || endTs === null || startTs <= 0) {
    resultError.value = "请输入有效的结果查询时间范围";
    return null;
  }
  if (endTs < startTs) {
    resultError.value = "结果查询结束时间不能早于开始时间";
    return null;
  }
  if (endTs - startTs > 31 * 24 * 60 * 60 * 1000) {
    resultError.value = "单次结果查询的时间范围不能超过 31 天";
    return null;
  }
  if (endTs > Date.now() + 60_000) {
    resultError.value = "结果查询结束时间不能晚于当前时间";
    return null;
  }
  return {
    deviceId: resultDeviceId.value.trim() || undefined,
    startTs,
    endTs,
    page: Math.max(1, resultPageNumber.value),
    limit: RESULT_PAGE_SIZE
  };
}

// 只保留同一查询范围的行；本次计数与保留行分开，失败时不回填旧统计。
function resetHistory() {
  resultLoadGeneration++;
  resultItems.value = [];
  resultPageData.value = null;
  resultLastSuccess.value = null;
  resultLastAttemptAt.value = null;
  resultReadState.value = "unknown";
  resultError.value = "";
}

watch([() => resultDeviceId.value.trim(), resultStartTime, resultEndTime], () => {
  if (resultPageNumber.value === 1) resetHistory();
  else resultPageNumber.value = 1;
}, { flush: "sync" });
watch(resultPageNumber, resetHistory, { flush: "sync" });

async function loadCloudResults() {
  const generation = ++resultLoadGeneration;
  resultError.value = "";
  resultPageData.value = null;
  const query = buildCloudResultQuery();
  if (!query) {
    resultReadState.value = "unknown";
    return;
  }
  resultLastAttemptAt.value = Date.now();
  resultReadState.value = "loading";
  try {
    const page = await listCloudResults(query);
    if (generation !== resultLoadGeneration) return;
    if (page.readStatus === "UNAVAILABLE") {
      resultPageData.value = page;
      resultReadState.value = "error";
      resultError.value = "上报历史暂不可用，请稍后重试。";
      return;
    }
    if (page.readStatus === "DISABLED") {
      resultReadState.value = "disabled";
      resultItems.value = [];
      return;
    }
    if (page.readStatus !== "SUCCESS") {
      resultReadState.value = "unknown";
      if (!resultLastSuccess.value && page.items.length) resultItems.value = page.items;
      return;
    }
    resultPageData.value = page;
    resultItems.value = page.items;
    resultLastSuccess.value = new Date();
    resultReadState.value = "ready";
  } catch {
    if (generation !== resultLoadGeneration) return;
    resultReadState.value = "error";
    resultError.value = "上报历史读取失败，请检查查询条件、访问权限或连接。";
  }
}

function submitCloudResults() {
  resultPageNumber.value = 1;
  void loadCloudResults();
}

function changeResultPage(delta: number) {
  const nextPage = resultPageNumber.value + delta;
  if (nextPage < 1 || (delta > 0 && !resultHasNextPage.value)) return;
  resultPageNumber.value = nextPage;
  void loadCloudResults();
}

function resultStatusText(status?: string): string {
  if (status === "PUBLISHED") return "已发送，未确认";
  if (status === "ACK_CONFIRMED") return "业务已确认";
  if (status === "FAILED") return "失败并隔离";
  return status || "未知";
}

function formatDeviceIds(deviceIds?: string[]): string {
  return Array.isArray(deviceIds) && deviceIds.length ? deviceIds.join("、") : "-";
}

function formatResultTimestamp(timestamp?: number): string {
  return timestamp != null && timestamp > 0 ? formatTimestamp(timestamp) : "-";
}

function formatAckTimestamp(row: CloudReportResultItem): string {
  if (row.status !== "ACK_CONFIRMED") return "未确认";
  return row.ackAt != null && row.ackAt > 0 ? formatTimestamp(row.ackAt) : "时间未知";
}

function formatResultAttempts(attempts?: number): string {
  return knownCountText(attempts);
}

function resetOutbox() {
  outboxLoadGeneration++;
  outboxRows.value = [];
  outboxLastAttemptAt.value = null;
  outboxLastSuccess.value = null;
  outboxReadState.value = "unknown";
  detailGeneration++;
  detailVisible.value = false;
  detail.value = null;
  detailLoading.value = false;
}

function resetMonitoring() {
  metricsLoadGeneration++;
  reportMetrics.value = null;
  metricsLastAttemptAt.value = null;
  metricsLastSuccess.value = null;
  metricsReadState.value = "unknown";
  resetOutbox();
}

watch([outboxStatus, () => outboxDeviceId.value.trim()], resetOutbox, { flush: "sync" });
watch([() => appStore.serverUrl, () => appStore.currentUser, () => appStore.hasCredential, () => appStore.sessionEpoch], () => {
  resetHistory();
  resetMonitoring();
}, { flush: "sync" });
watch(monitoringAvailable, available => {
  if (!available) resetMonitoring();
  else if (initialized) void loadCloud();
}, { flush: "sync" });

onMounted(() => { void refreshCloud(); });

async function loadMetrics() {
  const generation = ++metricsLoadGeneration;
  metricsLastAttemptAt.value = Date.now();
  metricsReadState.value = "loading";
  try {
    const metrics = await getCloudReportMetrics();
    if (generation !== metricsLoadGeneration) return;
    if (!metrics || typeof metrics !== "object" || Array.isArray(metrics) || !Object.keys(metrics).length) {
      metricsReadState.value = "error";
      return;
    }
    reportMetrics.value = metrics;
    metricsLastSuccess.value = new Date();
    metricsReadState.value = "ready";
  } catch {
    if (generation === metricsLoadGeneration) metricsReadState.value = "error";
  }
}

async function loadOutbox() {
  if (disposed || !monitoringAvailable.value) return;
  const generation = ++outboxLoadGeneration;
  outboxLastAttemptAt.value = Date.now();
  outboxReadState.value = "loading";
  try {
    const rows = await listCloudOutbox({
      status: outboxStatus.value || undefined,
      deviceId: outboxDeviceId.value.trim() || undefined,
      limit: 50
    });
    if (generation !== outboxLoadGeneration) return;
    if (!Array.isArray(rows) || rows.some(row => typeof row?.messageId !== "string" || !row.messageId.trim())) {
      outboxReadState.value = "error";
      return;
    }
    outboxRows.value = rows;
    outboxLastSuccess.value = new Date();
    outboxReadState.value = "ready";
  } catch {
    if (generation === outboxLoadGeneration) outboxReadState.value = "error";
  }
}

async function loadCloud() {
  if (disposed || !monitoringAvailable.value) return;
  await Promise.all([loadMetrics(), loadOutbox()]);
}

async function refreshCloud() {
  if (!initialized) {
    try {
      await appStore.initialize();
    } catch {
      if (!disposed) initializationError.value = true;
      return;
    }
    if (disposed || initialized) return;
    initializationError.value = false;
    initialized = true;
  }
  await Promise.all([loadCloud(), loadCloudResults()]);
}

async function openDetail(messageId: string) {
  const generation = ++detailGeneration;
  selectedMessageId.value = messageId;
  detailVisible.value = true;
  detail.value = null;
  detailError.value = "";
  detailLoading.value = true;
  try {
    const result = await getCloudOutboxDetail(messageId);
    if (generation === detailGeneration) detail.value = result;
  } catch (err) {
    if (generation === detailGeneration) detailError.value = errorMessage(err, "消息详情加载失败");
  } finally {
    if (generation === detailGeneration) detailLoading.value = false;
  }
}

function errorMessage(err: unknown, fallback: string): string {
  if (err && typeof err === "object" && "machineCode" in err
    && (err as { machineCode?: unknown }).machineCode === "CLOUD_OUTBOX_STATE_CONFLICT") {
    return "消息状态已发生变化，请刷新列表后重试";
  }
  return err instanceof Error ? err.message : fallback;
}

function formatTimestamp(timestamp?: number): string {
  return timestamp == null ? "-" : new Date(timestamp).toLocaleString();
}

async function replay(messageId: string) {
  try {
    await ElMessageBox.confirm("该操作会重新进入云端发送链路，可能再次向云平台发送消息。", "确认 Replay", { type: "warning" });
  } catch { return; }
  actionError.value = "";
  try {
    await replayCloudOutbox(messageId);
    await loadCloud();
    ElMessage.success("消息已重新进入发送队列");
  } catch (err) {
    actionError.value = `消息 ${messageId} 重放失败：${errorMessage(err, "请求失败")}`;
  }
}

async function flush() {
  try {
    await ElMessageBox.confirm("将立即触发当前到期 Outbox 消息的调度，不代表云端已经确认。", "确认 Flush", { type: "warning" });
  } catch { return; }
  actionError.value = "";
  try {
    await flushCloudOutbox();
    await loadCloud();
  } catch (err) {
    actionError.value = `Outbox 调度失败：${errorMessage(err, "请求失败")}`;
  }
}

async function testLink() {
  actionError.value = "";
  testResult.value = null;
  try {
    testResult.value = await testCloudLink();
  } catch (err) {
    actionError.value = `云链路测试失败：${errorMessage(err, "请求失败")}`;
  }
}

function prettyJson(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2);
}
</script>

<style scoped src="@/features/cloud/styles/cloud-view.css"></style>
