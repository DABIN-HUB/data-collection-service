<template>
  <div class="control-workbench">
    <el-dialog v-if="review" :model-value="true" title="核对设备操作" width="min(860px, 94vw)" append-to-body
      :close-on-click-modal="false" @update:model-value="onReviewVisibility">
      <div class="control-review">
        <strong>{{ review.preview.actorId }} · {{ review.preview.deviceId }} · {{ review.preview.protocol }}</strong>
        <p>配置修订 {{ review.preview.revision.persistedRevision }} · 运行版本 {{ review.preview.revision.configVersion }} · 代次 {{ review.preview.revision.generation }}</p>
        <p v-if="review.preview.command">连接诊断 · 从站 {{ review.preview.unitId }} · 仅执行预定诊断，不写入点位。</p>
        <template v-else>
          <p class="tone-danger">将改变设备值。当前值来自缓存，可能已过期。批量操作不能回滚，结果不明时请先核实现场。</p>
          <div class="review-scroll">
            <table class="control-history-table">
              <thead><tr><th>点位 ID / 类型</th><th>站号 / 地址</th><th>缓存值 / 采样时间</th><th>质量</th><th>拟写值</th><th>读回</th></tr></thead>
              <tbody>
                <tr v-for="row in review.preview.points" :key="row.pointId">
                  <td>{{ row.pointId }}<br />{{ row.dataType }}</td><td>{{ row.unitId }} / {{ row.address }}</td>
                  <td>{{ row.currentValue ?? '未知' }}<br />{{ row.sampledAt ? formatActionTime(row.sampledAt) : '时间未知' }}</td>
                  <td :class="{ 'tone-warning': row.stale }">{{ row.quality }}{{ row.stale ? ' · 非可靠当前值' : '' }}</td>
                  <td><strong>{{ row.requestedValue }}</strong></td><td>{{ row.readback ? '只读比对' : '不支持' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <p>操作号：{{ review.preview.operationId }}</p>
        <p>本次确认短时有效，仅可提交一次。设备、权限或修订发生变化时需重新核对。</p>
      </div>
      <template #footer>
        <el-button @click="cancelReview()">取消</el-button>
        <el-button type="danger" :disabled="busy || !canControl" :loading="busy" @click="confirmControl">
          {{ review?.preview.command ? '确认诊断' : '确认写入' }}
        </el-button>
      </template>
    </el-dialog>
    <section class="control-risk" aria-label="设备控制风险" role="note">
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m12 3 10 18H2L12 3Zm0 5v6m0 3v1" /></svg>
      <div class="control-risk-copy">
        <strong>写入与命令会影响真实设备，不等于查询</strong>
        <p v-if="activeMode === 'single'">写入会改变设备值。协议回执与读回比对分别展示。</p>
        <p v-else-if="activeMode === 'batch'">批量写入不可回滚，请逐项核实返回结果。</p>
        <p v-else>仅允许站点授权的固定连接诊断，禁止原始命令与地址写入。</p>
      </div>
    </section>
    <div class="control-grid">
      <div class="control-main-column">
      <section class="operation-panel">
        <header class="operation-head"><h3>命令编辑</h3><span class="muted operation-target">目标：<code :title="deviceId">{{ deviceId || '未选择设备' }}</code></span></header>
        <nav class="operation-tabs" aria-label="控制操作类型">
          <button v-for="mode in operationModes" :key="mode.key" type="button" :class="{ active: activeMode === mode.key }" :aria-pressed="activeMode === mode.key" :disabled="busy" @click="activeMode = mode.key">{{ mode.label }}</button>
        </nav>

        <div v-show="activeMode === 'single'" class="mode-pane">
          <div class="mode-heading">
            <div><h3>单点写入</h3><p>填写准确的点位 ID 和目标值，以设备配置类型为准。</p></div>
            <span class="control-badge">单次操作</span>
          </div>

          <div class="single-form">
            <label>点位 ID<input :disabled="busy" v-model="singlePointRef" maxlength="128" type="text" placeholder="不接受编码或别名" /></label>
            <label>值格式
              <select :disabled="busy" v-model="singleDataType">
                <option value="NUMBER">数值</option><option value="BOOLEAN">布尔值</option>
              </select>
            </label>
            <label class="wide-field">写入值<input :disabled="busy" v-model="singleValue" type="text" placeholder="填写目标值" /></label>
          </div>
          <p class="single-help">预检不会下发。确认时请核对站号、地址、缓存质量与拟写值。</p>
        </div>

        <div v-show="activeMode === 'batch'" class="mode-pane">
          <div class="batch-editor-grid">
            <div class="editor-column">
              <div class="editor-head">
                <label for="control-batch-json">写入内容 · JSON</label>
                <div class="editor-actions">
                  <button type="button" class="text-button" :disabled="busy" @click="fillBatchTemplate">套用模板</button>
                  <button type="button" class="text-button" :disabled="busy" @click="formatJsonDraft('batch')">格式化</button>
                </div>
              </div>
              <textarea :disabled="busy" id="control-batch-json" v-model="batchPayload" class="json-editor" spellcheck="false"></textarea>
              <p class="json-validation" :class="batchPreview.error ? 'tone-warning' : 'tone-success'">{{ batchPreview.error || 'JSON 格式有效' }}</p>
            </div>
            <div class="editor-column">
              <div class="editor-head"><h4>提交预览</h4><span class="muted">{{ batchPreview.rows.length }} 个条目</span></div>
              <div class="preview-table">
                <table>
                  <colgroup><col class="reference-column" /><col /><col class="preview-status-column" /></colgroup>
                  <thead><tr><th>点位 ID</th><th>写入值</th><th>状态</th></tr></thead>
                  <tbody>
                    <tr v-for="row in visiblePreviewRows" :key="row.pointRef"><td><code class="cell-value" :title="row.pointRef">{{ row.pointRef }}</code></td><td><code class="cell-value" :title="displayValue(row.value)">{{ displayValue(row.value) }}</code></td><td class="muted">待提交</td></tr>
                    <tr v-if="!visiblePreviewRows.length"><td colspan="3" class="table-empty">{{ batchPreview.error ? '请检查写入内容' : '尚无写入条目' }}</td></tr>
                  </tbody>
                </table>
              </div>
              <p class="preview-note muted">只读预览 · 非执行结果</p>
              <div v-if="previewPageCount > 1" class="page-controls">
                <span>第 {{ currentPreviewPage }} / {{ previewPageCount }} 页</span>
                <button type="button" class="secondary compact" :disabled="currentPreviewPage <= 1" @click="previewPage = currentPreviewPage - 1">上一页</button>
                <button type="button" class="secondary compact" :disabled="currentPreviewPage >= previewPageCount" @click="previewPage = currentPreviewPage + 1">下一页</button>
              </div>
            </div>
          </div>
          <p class="preview-note muted">提交前逐项核对点位 ID和目标值。</p>
        </div>

        <div v-show="activeMode === 'command'" class="mode-pane">
          <div class="editor-head">
            <label for="control-command-json">命令与参数 · JSON</label>
            <div class="editor-actions">
              <button type="button" class="text-button" :disabled="busy" @click="fillCommandTemplate">套用模板</button>
              <button type="button" class="text-button" :disabled="busy" @click="formatJsonDraft('command')">格式化</button>
            </div>
          </div>
          <textarea :disabled="busy" id="control-command-json" v-model="commandPayload" class="json-editor command-editor" spellcheck="false"></textarea>
          <div class="code-hint"><span>仅支持固定连接诊断，参数保持为空</span><span :class="commandJsonError ? 'tone-warning' : 'muted'">{{ commandJsonError || '提交前核对命令能力' }}</span></div>
        </div>

        <footer class="operation-footer">
          <p :class="{ 'tone-warning': !canControl }">{{ canControl ? '先预检，再人工核对目标和值。' : '当前运行态不允许预检。' }}</p>
          <button type="button" class="primary" :disabled="!canControl || busy || !!review || !!unresolved" @click="prepareControl">
            {{ busy ? (pendingTargets.length ? '等待回执' : '核对中') : '预检并确认' }}
          </button>
        </footer>
        <p v-if="notice" class="result-error" role="alert">{{ notice }}</p>
        <div v-if="unresolved" class="pending-notice" role="alert">
          <strong>操作 {{ unresolved }} 尚需核实，禁止直接重发。</strong>
          <p>请先核对现场和审计记录。确认已核实后将清空草稿，不会执行或重试。</p>
          <button type="button" class="secondary" :disabled="busy" @click="acknowledgeReview">已核实，清空草稿</button>
        </div>
      </section>

      <section class="control-history-panel" aria-labelledby="control-history-title">
        <header class="operation-head"><h3 id="control-history-title">最近完成记录</h3><span class="muted">仅当前面板最近一条</span></header>
        <div class="control-history-scroll">
          <table class="control-history-table">
            <thead><tr><th scope="col">完成时间</th><th scope="col">操作</th><th scope="col">提交目标</th><th scope="col">返回状态</th></tr></thead>
            <tbody>
              <tr v-if="actionResult"><td>{{ formatActionTime(actionResult.completedAt) }}</td><td>{{ actionLabel(actionResult.target.action) }}</td><td><code :title="actionResult.target.deviceId || actionResult.target.target">{{ actionResult.target.deviceId || actionResult.target.target }}</code></td><td :class="`tone-${resultStatus.tone}`">{{ resultStatus.label }}</td></tr>
              <tr v-else><td colspan="4" class="control-history-empty">尚无已完成操作；不会自动执行写入或命令。</td></tr>
            </tbody>
          </table>
        </div>
      </section>
      </div>

      <div class="control-side-column">
      <section class="control-conditions-panel" aria-labelledby="control-conditions-title">
        <header class="operation-head"><h3 id="control-conditions-title">执行条件</h3><span class="control-badge" :class="{ 'tone-warning': !canControl }">{{ canControl ? '可预检' : '不可预检' }}</span></header>
        <dl class="control-conditions-list">
          <div><dt>当前设备</dt><dd><code :title="deviceId">{{ deviceId || '未选择设备' }}</code></dd></div>
          <div><dt>生命周期</dt><dd>{{ deviceStore.runtimeMap[deviceId]?.phase || '未知' }}</dd></div>
          <div><dt>传输连接</dt><dd>{{ deviceStore.runtimeMap[deviceId]?.connected === true ? '已连接' : deviceStore.runtimeMap[deviceId]?.connected === false ? '未连接' : '未知' }}</dd></div>
          <div><dt>协议就绪</dt><dd>{{ deviceStore.runtimeMap[deviceId]?.ready === true ? '就绪' : deviceStore.runtimeMap[deviceId]?.ready === false ? '未就绪' : '未知' }}</dd></div>
          <div><dt>执行确认</dt><dd>提交前人工确认</dd></div>
        </dl>
        <p class="control-conditions-note">来源：当前设备运行快照。“可预检”仅表示运行条件满足，不证明协议支持命令，也不代表设备已接受。</p>
      </section>
      <aside class="result-panel" aria-label="执行结果">
        <header class="result-head"><h3>执行回执</h3><span class="control-badge" :class="`tone-${resultStatus.tone}`">{{ resultStatus.label }}</span></header>
        <div class="result-body" :class="{ 'has-result': actionResult || pendingTargets.length }">
          <div v-if="pendingTargets.length" class="pending-notice" role="status">
            <strong>正在执行，等待返回</strong>
            <div v-for="target in pendingTargets" :key="target.action" class="pending-target"><span>{{ actionLabel(target.action) }}</span><code>{{ target.deviceId || target.target }}</code><small>提交于 {{ formatActionTime(target.submittedAt) }}</small></div>
            <p v-if="actionResult">以下为最近完成的结果。</p>
          </div>
          <template v-if="actionResult">
            <dl class="result-target">
              <div><dt>目标设备</dt><dd><code :title="actionResult.target.deviceId || actionResult.target.target">{{ actionResult.target.deviceId || actionResult.target.target }}</code></dd></div>
              <div><dt>动作</dt><dd>{{ actionLabel(actionResult.target.action) }}</dd></div>
              <div v-if="actionResult.target.pointRef"><dt>点位</dt><dd :title="actionResult.target.pointRef"><code>{{ actionResult.target.pointRef }}</code></dd></div>
              <div><dt>提交时间</dt><dd>{{ formatActionTime(actionResult.target.submittedAt) }}</dd></div>
              <div><dt>完成时间</dt><dd>{{ formatActionTime(actionResult.completedAt) }}</dd></div>
            </dl>
            <div class="result-summary" :class="`tone-${resultStatus.tone}`" role="status"><strong>{{ resultStatus.label }}</strong><p>{{ resultStatus.description }}</p></div>
            <p v-if="actionResult.error" class="result-error">{{ actionResult.error }}</p>
            <p v-else-if="singleResult?.error || singleResult?.message" class="result-message">{{ singleResult.error || singleResult.message }}</p>
            <dl class="result-steps">
              <div><dt>操作 ID</dt><dd :title="actionResult.result?.operationId || lastOperationId"><code>{{ actionResult.result?.operationId || lastOperationId || '未返回' }}</code></dd></div>
              <template v-if="actionResult.target.action === 'single-write'">
                <div><dt>写入结果</dt><dd :class="`tone-${writeState.tone}`">{{ writeState.label }}</dd></div>
                <div><dt>读回验证</dt><dd :class="`tone-${readbackState.tone}`">{{ readbackState.label }}</dd></div>
                <div v-if="singleResult?.requestedValue !== undefined"><dt>请求值</dt><dd :title="displayValue(singleResult.requestedValue)"><code>{{ displayValue(singleResult.requestedValue) }}</code></dd></div>
                <div v-if="singleResult?.readbackValue !== undefined"><dt>读回值</dt><dd :title="displayValue(singleResult.readbackValue)"><code>{{ displayValue(singleResult.readbackValue) }}</code></dd></div>
              </template>
              <template v-else-if="batchResult">
                <div><dt>回执无异常 / 总数</dt><dd>{{ batchResult.success ?? '未返回' }} / {{ batchResult.total ?? '未返回' }}</dd></div>
                <div><dt>匹配点位数</dt><dd>{{ batchResult.mapped ?? '未返回' }}</dd></div>
                <div><dt>读回验证</dt><dd>请查看逐项结果</dd></div>
              </template>
              <template v-else-if="commandResult">
                <div><dt>命令</dt><dd :title="commandResult.command || ''"><code>{{ commandResult.command || '未返回' }}</code></dd></div>
                <div><dt>执行状态</dt><dd>{{ resultStatus.label }}</dd></div>
              </template>
            </dl>
            <section v-if="batchResult" class="field-results">
              <div class="field-results-head"><h4>逐项结果</h4><span>{{ batchFieldRows.length }} 个点位</span></div>
              <div class="field-results-list">
                <details v-for="row in visibleFieldRows" :key="row.pointRef" class="field-result">
                  <summary><code :title="row.pointRef">{{ row.pointRef }}</code><span :class="`tone-${fieldState(row.result).tone}`">{{ fieldState(row.result).label }}</span></summary>
                  <dl class="field-meta">
                    <div v-if="row.result.pointId || row.result.pointCode"><dt>点位</dt><dd :title="row.result.pointId || row.result.pointCode">{{ row.result.pointId || row.result.pointCode }}</dd></div>
                    <div><dt>映射</dt><dd>{{ row.result.mapped === true ? '已匹配' : row.result.mapped === false ? '未匹配' : '未返回' }}</dd></div>
                    <div><dt>读回尝试</dt><dd>{{ row.result.readbackAttempted ? '已尝试' : '未尝试' }}</dd></div>
                    <div v-if="row.result.readbackValue != null"><dt>读回值</dt><dd>{{ row.result.readbackValue }}</dd></div>
                    <div v-if="row.result.value !== undefined"><dt>拟写值</dt><dd :title="displayValue(row.result.value)"><code>{{ displayValue(row.result.value) }}</code></dd></div>
                  </dl>
                  <p v-if="row.result.error" class="result-error">{{ row.result.error }}</p>
                  <pre class="raw-json">{{ formatControlJson(row.result) }}</pre>
                </details>
                <p v-if="!batchFieldRows.length" class="muted">未取得可核实的逐项回执，以下仅列提交目标。</p>
                <p v-for="id in unconfirmedPoints" :key="id"><code>{{ id }}</code>：{{ resultStatus.label }}</p>
              </div>
              <div v-if="fieldPageCount > 1" class="page-controls">
                <span>{{ currentFieldPage }} / {{ fieldPageCount }}</span>
                <button type="button" class="secondary compact" :disabled="currentFieldPage <= 1" @click="fieldPage = currentFieldPage - 1">上一页</button>
                <button type="button" class="secondary compact" :disabled="currentFieldPage >= fieldPageCount" @click="fieldPage = currentFieldPage + 1">下一页</button>
              </div>
            </section>
            <details v-if="actionResult.target.payloadSummary" class="raw-result"><summary>提交摘要</summary><p class="payload-summary">{{ actionResult.target.payloadSummary }}</p></details>
            <details class="raw-result"><summary>查看原始返回内容</summary><pre class="raw-json">{{ completedResultText }}</pre></details>
          </template>
          <div v-else class="result-empty">
            <svg class="empty-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M14 3H5v18h14V8zM14 3v5h5M8 12h8m-8 4h8" /></svg>
            <strong>{{ pendingTargets.length ? '等待设备返回' : '尚未提交控制操作' }}</strong>
            <p>请求完成不等于写入成功。</p>
            <dl class="idle-context">
              <div><dt>写入结果</dt><dd>-</dd></div>
              <div><dt>读回验证</dt><dd>-</dd></div>
              <div><dt>返回状态</dt><dd>未知 / 无实际返回</dd></div>
            </dl>
          </div>
        </div>
      </aside>
      </div>
    </div>
    <p class="operation-note">切换操作标签保留草稿和结果；切换设备时清除草稿、待确认操作和旧结果。</p>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";

import { cancelDeviceControl, checkDeviceControl, executeDeviceCommand, previewDeviceControl, writeDevicePoint, writeDevicePoints } from "@/api/control.api";
import { ApiRequestError } from "@/api/http";
import {
  buildActionExecutionView, formatActionTime, safeActionErrorMessage,
  type ActionExecutionTarget, type ActionExecutionView
} from "@/features/action/utils/action-result-context";
import {
  buildBatchControlTemplate, buildControlActionTarget, buildCommandTemplate,
  buildSinglePointControlPayload, formatControlJson, matchesReceipt, parseBatchControl, parseControlCommand
} from "@/features/control/utils/control-utils";
import { useAccessStore } from "@/stores/access.store";
import { useDeviceStore } from "@/stores/device.store";
import type {
  BatchPointWriteFieldResponse, BatchPointWriteResponse, ControlDraft, ControlOutcome,
  ControlPreview, ControlResultResponse, DeviceCommandResponse, PointWriteResultResponse
} from "@/types/control";

interface Review {
  owner: number;
  accessGeneration: number;
  draft: ControlDraft;
  preview: ControlPreview;
  deadline: number;
}

type OperationMode = "single" | "batch" | "command";
type DisplayTone = "muted" | "success" | "warning" | "danger";
interface DisplayState {
  label: string;
  tone: DisplayTone;
  description?: string;
}
interface BatchPreviewRow {
  pointRef: string;
  value: unknown;
}

const operationModes: { key: OperationMode; label: string }[] = [
  { key: "single", label: "单点写入" },
  { key: "batch", label: "批量写点位" },
  { key: "command", label: "协议命令" }
];
const activeMode = ref<OperationMode>("batch");
const pageSize = 12;
const previewPage = ref(1);
const fieldPage = ref(1);

const props = defineProps<{ deviceId: string; isCurrent: (id: string) => boolean }>();
const deviceStore = useDeviceStore();

const access = useAccessStore();
const singlePointRef = ref("");
const singleDataType = ref("NUMBER");
const singleValue = ref("");
const batchPayload = ref(formatControlJson(buildBatchControlTemplate()));
const commandPayload = ref(formatControlJson(buildCommandTemplate()));
const actionResult = shallowRef<ActionExecutionView<ControlResultResponse> | null>(null);
const pendingTargets = shallowRef<ActionExecutionTarget[]>([]);
const lastOperationId = ref("");
const unresolved = ref("");
const unconfirmedPoints = shallowRef<string[]>([]);
const notice = ref("");
const busy = ref(false);
const review = shallowRef<Review | null>(null);
const runtime = computed(() => deviceStore.runtimeMap[props.deviceId]);
const canControl = computed(() => {
  const id = props.deviceId;
  const state = runtime.value;
  return props.isCurrent(id) && access.can("DEVICE_WRITE") && !deviceStore.isDeviceOperating(id) && !deviceStore.runtimeErrors[id]
    && state?.deviceId === id && state.phase === "ONLINE" && state.running === true && state.ready === true
    && state.connected === true && state.reconnecting === false && Number.isSafeInteger(state.generation)
    && Number.isSafeInteger(state.configVersion) && Number.isSafeInteger(state.runtimeStartedAt)
    && (state.generation ?? 0) > 0 && (state.configVersion ?? 0) > 0 && (state.runtimeStartedAt ?? 0) > 0;
});
const completedResultText = computed(() => formatControlJson(actionResult.value?.result ?? { error: actionResult.value?.error }));
const singleResult = computed(() => actionResult.value?.target.action === "single-write" ? actionResult.value.result as PointWriteResultResponse | undefined : undefined);
const batchResult = computed(() => actionResult.value?.target.action === "batch-write" ? actionResult.value.result as BatchPointWriteResponse | undefined : undefined);
const commandResult = computed(() => actionResult.value?.target.action === "command" ? actionResult.value.result as DeviceCommandResponse | undefined : undefined);
const batchPreview = computed<{ rows: BatchPreviewRow[]; error: string }>(() => {
  try {
    const { values } = parseBatchControl(batchPayload.value);
    return { rows: Object.entries(values ?? {}).map(([pointRef, value]) => ({ pointRef, value })), error: "" };
  } catch (error) {
    return { rows: [], error: safeActionErrorMessage(error, "格式错误") };
  }
});
const commandJsonError = computed(() => {
  try {
    parseControlCommand(commandPayload.value);
    return "";
  } catch (error) {
    return safeActionErrorMessage(error, "命令格式错误");
  }
});
const previewPageCount = computed(() => Math.max(1, Math.ceil(batchPreview.value.rows.length / pageSize)));
const currentPreviewPage = computed(() => Math.min(previewPage.value, previewPageCount.value));
const visiblePreviewRows = computed(() => batchPreview.value.rows.slice((currentPreviewPage.value - 1) * pageSize, currentPreviewPage.value * pageSize));
const batchFieldRows = computed(() => Object.entries(batchResult.value?.fields || {}).map(([pointRef, fieldResult]) => ({ pointRef, result: fieldResult })));
const fieldPageCount = computed(() => Math.max(1, Math.ceil(batchFieldRows.value.length / pageSize)));
const currentFieldPage = computed(() => Math.min(fieldPage.value, fieldPageCount.value));
const visibleFieldRows = computed(() => batchFieldRows.value.slice((currentFieldPage.value - 1) * pageSize, currentFieldPage.value * pageSize));

const outcomes: Record<ControlOutcome, DisplayState> = {
  REJECTED: { label: "未下发", tone: "danger", description: "已拒绝或前序操作未核实。" },
  FAILED: { label: "协议返回失败", tone: "danger" },
  UNKNOWN: { label: "结果未知", tone: "warning", description: "请先核对现场与设备记录，不要直接重发。" },
  ACKNOWLEDGED: { label: "仅协议回执", tone: "warning", description: "未全部读回，不证明现场动作已生效。" },
  MATCHED: { label: "读回一致", tone: "success", description: "只代表本次读回值一致，不代表现场动作已生效。" },
  MISMATCH: { label: "读回不一致", tone: "danger", description: "已收到协议回执，请核对实际设备。" },
  READBACK_UNKNOWN: { label: "读回未确认", tone: "warning", description: "已收到协议回执，读回值无法核实。" },
  PARTIAL: { label: "逐项结果不同", tone: "warning", description: "请逐项核实，不要重发整批。" },
  COMPLETED: { label: "诊断正常", tone: "success" }
};
const writeState = computed<DisplayState>(() => {
  if (singleResult.value?.writeSuccess === true) return { label: "收到协议回执", tone: "muted" };
  return outcomes[singleResult.value?.outcome ?? "UNKNOWN"];
});
const readbackState = computed<DisplayState>(() => {
  const result = singleResult.value;
  if (!result || result.outcome === "UNKNOWN") return outcomes.UNKNOWN;
  if (result.readbackAttempted) return outcomes[result.outcome];
  return { label: "未尝试", tone: "muted" };
});
const resultStatus = computed<DisplayState>(() => {
  const completed = actionResult.value;
  if (!completed) return { label: pendingTargets.value.length ? "执行中" : "未执行", tone: "muted" };
  return outcomes[completed.result?.outcome ?? "UNKNOWN"];
});

function actionLabel(action: string): string {
  return ({ "single-write": "单点写入", "batch-write": "批量写点位", command: "协议命令" } as Record<string, string>)[action] || action;
}

function displayValue(value: unknown): string {
  return value === undefined ? "未返回" : JSON.stringify(value) ?? String(value);
}

function fieldState(field: BatchPointWriteFieldResponse): DisplayState {
  return outcomes[field.outcome] ?? outcomes.UNKNOWN;
}

function formatJsonDraft(mode: "batch" | "command") {
  try {
    if (mode === "batch") batchPayload.value = formatControlJson(parseBatchControl(batchPayload.value));
    else commandPayload.value = formatControlJson(parseControlCommand(commandPayload.value));
    notice.value = "";
  } catch (error) {
    notice.value = safeActionErrorMessage(error, "请核对格式");
  }
}

function fillBatchTemplate() {
  batchPayload.value = formatControlJson(buildBatchControlTemplate());
}

function fillCommandTemplate() {
  commandPayload.value = formatControlJson(buildCommandTemplate());
}

function captureDraft(): ControlDraft {
  if (activeMode.value === "command") return { action: "COMMAND", body: parseControlCommand(commandPayload.value) };
  if (activeMode.value === "batch") return { action: "BATCH", body: parseBatchControl(batchPayload.value) };
  const pointId = singlePointRef.value;
  if (!pointId || pointId.trim() !== pointId || [".", ".."].includes(pointId)) throw new Error("请填写准确的点位 ID");
  return { action: "SINGLE", pointId, body: buildSinglePointControlPayload(singleValue.value, singleDataType.value) };
}

let generation = 0;
let expiration: ReturnType<typeof setTimeout> | undefined;
let poll: ReturnType<typeof setTimeout> | undefined;

// 不能向新服务或新会话发送旧凭据。撤销请求失败时仍然立即关闭，本地不再使用旧票。
async function revoke(preview: ControlPreview, accessGeneration: number, owner: number) {
  if (access.generation !== accessGeneration || !access.can("DEVICE_WRITE") || preview?.actorId !== access.actorId) return;
  try {
    await cancelDeviceControl(preview.deviceId, preview.confirmation);
  } catch {
    if (generation === owner && access.generation === accessGeneration && props.deviceId === preview.deviceId
      && props.isCurrent(preview.deviceId) && !review.value && !busy.value) {
      notice.value = "已关闭确认，服务端撤销未确认。旧票短时过期，请勿复用。";
    }
  }
}

function clearReview(revokeTicket = true) {
  const previous = review.value;
  clearTimeout(expiration);
  clearTimeout(poll);
  review.value = null;
  if (previous && revokeTicket) void revoke(previous.preview, previous.accessGeneration, generation);
}

function onReviewVisibility(open: boolean) {
  if (!open) cancelReview();
}

function cancelReview(message = "") {
  if (!review.value) return;
  generation += 1;
  clearReview();
  busy.value = false;
  notice.value = message;
}

function current(owner: number, id: string) {
  return owner === generation && props.deviceId === id && props.isCurrent(id) && canControl.value;
}

function matchesPreview(preview: ControlPreview, draft: ControlDraft, id: string): boolean {
  const state = runtime.value;
  const revision = preview?.revision;
  if (!state || !revision || !access.actorId || preview.actorId !== access.actorId || preview.deviceId !== id || preview.action !== draft.action
    || typeof preview.protocol !== "string" || !preview.protocol.trim()
    || ![preview.operationId, preview.confirmation].every(key => typeof key === "string"
      && /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(key)) || preview.operationId === preview.confirmation
    || !Number.isSafeInteger(preview.validForMs) || preview.validForMs <= 0
    || preview.validForMs > 45000 || typeof revision.persistedRevision !== "string" || !/^\d+$/.test(revision.persistedRevision) || !Array.isArray(preview.points)
    || revision.configVersion !== String(state.configVersion) || revision.generation !== String(state.generation)
    || revision.runtimeStartedAt !== String(state.runtimeStartedAt)) return false;
  if (draft.action === "COMMAND") return preview.command === draft.body.command && preview.points.length === 0
    && validStation(preview.unitId);
  if (preview.command != null || preview.unitId != null) return false;
  const values = draft.action === "SINGLE" ? [[draft.pointId, draft.body.value]] : Object.entries(draft.body.values ?? {});
  return values.length > 0 && values.length === preview.points.length && preview.points.every((row, index) =>
    row.pointId === values[index][0] && row.requestedValue === values[index][1] && validStation(row.unitId)
    && [row.address, row.dataType, row.quality].every(value => typeof value === "string" && !!value.trim())
    && typeof row.stale === "boolean" && typeof row.readback === "boolean"
    && (row.currentValue == null ? row.stale : typeof row.currentValue === "boolean" || Number.isFinite(row.currentValue))
    && (row.stale || (Number.isSafeInteger(row.sampledAt) && (row.sampledAt ?? 0) > 0)));
}

function validStation(value: number | null | undefined) {
  return typeof value === "number" && Number.isInteger(value) && value > 0 && value <= 247;
}

async function prepareControl() {
  if (busy.value || review.value || unresolved.value || !canControl.value) return;
  const id = props.deviceId;
  const owner = ++generation;
  const accessGeneration = access.generation;
  busy.value = true;
  notice.value = "";
  let requested = false;
  try {
    const draft = captureDraft();
    const start = performance.now();
    requested = true;
    const preview = await previewDeviceControl(id, draft);
    if (!current(owner, id) || !matchesPreview(preview, draft, id) || performance.now() - start >= preview.validForMs) {
      if (preview?.deviceId === id && preview.confirmation) void revoke(preview, accessGeneration, owner);
      if (!current(owner, id)) return;
      notice.value = "预检目标、会话或修订不一致，请刷新设备后重新核对。";
      return;
    }
    const state = { owner, accessGeneration, preview, draft, deadline: start + preview.validForMs };
    review.value = state;
    expiration = setTimeout(() => {
      if (review.value === state) cancelReview("确认已过期，请重新预检。");
    }, state.deadline - performance.now());
    scheduleCheck(state);
  } catch (error) {
    if (current(owner, id)) notice.value = !requested ? safeActionErrorMessage(error, "请检查输入")
      : error instanceof ApiRequestError && error.machineCode === "CONTROL_REJECTED" ? "预检被拒绝，未下发。请核对站点授权、配置、点位和值。" : "预检不可用，未下发。";
  } finally {
    if (generation === owner) busy.value = false;
  }
}

async function checkReview(state: Review) {
  const { preview, owner, deadline } = state;
  if (review.value !== state || !current(owner, preview.deviceId) || performance.now() >= deadline) return false;
  try {
    const operation = await checkDeviceControl(preview.deviceId, preview.confirmation);
    return operation === preview.operationId && review.value === state && current(owner, preview.deviceId)
      && performance.now() < deadline && matchesPreview(preview, state.draft, preview.deviceId);
  } catch {
    return false;
  }
}

// 弹窗存续时只复核原票，确认按钮仍会独立复核；定时器从不发起写入。
function scheduleCheck(state: Review) {
  poll = setTimeout(async () => {
    if (busy.value || review.value !== state) return;
    const valid = await checkReview(state);
    if (busy.value || review.value !== state) return;
    if (!valid) cancelReview("目标、权限或修订无法核实，已撤销确认。");
    else scheduleCheck(state);
  }, 5000);
}

function dispatch(id: string, draft: ControlDraft, key: string): Promise<ControlResultResponse> {
  switch (draft.action) {
    case "SINGLE": return writeDevicePoint(id, draft.pointId, draft.body, key);
    case "BATCH": return writeDevicePoints(id, draft.body, key);
    case "COMMAND": return executeDeviceCommand(id, draft.body, key);
  }
}

async function confirmControl() {
  const state = review.value;
  if (!state || busy.value || unresolved.value || state.accessGeneration !== access.generation) return;
  busy.value = true;
  const { owner, draft, preview } = state;
  const id = preview.deviceId;
  const valid = await checkReview(state);
  if (review.value !== state) return;
  if (!valid || !current(owner, id) || performance.now() >= state.deadline) {
    cancelReview("确认失效，未下发。请重新核对权限和配置。");
    return;
  }
  clearReview(false);
  const target = buildControlActionTarget({
    deviceId: id, action: draft.action === "COMMAND" ? "command" : draft.action === "BATCH" ? "batch-write" : "single-write",
    pointRef: draft.action === "SINGLE" ? draft.pointId : undefined, payload: draft.body
  });
  actionResult.value = null;
  unconfirmedPoints.value = [];
  lastOperationId.value = preview.operationId;
  pendingTargets.value = [target];
  try {
    if (!current(owner, id)) return;
    const result = await dispatch(id, draft, preview.confirmation);
    if (!current(owner, id)) return;
    if (!matchesReceipt(result, preview)) throw new Error("回执不完整");
    actionResult.value = buildActionExecutionView(target, result);
    if (["UNKNOWN", "PARTIAL", "READBACK_UNKNOWN", "MISMATCH"].includes(result.outcome)) unresolved.value = preview.operationId;
  } catch (error) {
    if (!current(owner, id)) return;
    const rejected = error instanceof ApiRequestError && (error.httpStatus === undefined || error.httpStatus === 200)
      && error.machineCode === "CONTROL_REJECTED" && (error.code === 1000 || error.code === 1003)
      && error.body && typeof error.body === "object" && !("success" in error.body && error.body.success !== false)
      && !("data" in error.body && error.body.data != null);
    if (!rejected) unresolved.value = preview.operationId;
    if (draft.action === "BATCH") unconfirmedPoints.value = preview.points.map(point => point.pointId);
    const fallback: ControlResultResponse = {
      deviceId: id, operationId: preview.operationId, outcome: rejected ? "REJECTED" : "UNKNOWN"
    };
    actionResult.value = buildActionExecutionView(target, fallback,
      rejected ? "本次请求已拒绝，未下发。" : "未取得原操作的完整回执，请先核实现场，勿重发。");
  } finally {
    if (generation === owner) {
      pendingTargets.value = [];
      busy.value = false;
    }
  }
}

function invalidate() {
  generation += 1;
  if (pendingTargets.value.length) unresolved.value = lastOperationId.value;
  notice.value = "";
  unconfirmedPoints.value = [];
  clearReview();
  actionResult.value = null;
  lastOperationId.value = "";
  pendingTargets.value = [];
  busy.value = false;
}

watch(batchPayload, () => { previewPage.value = 1; });
watch(actionResult, () => { fieldPage.value = 1; });
watch([canControl, () => access.generation, () => runtime.value?.generation, () => runtime.value?.configVersion,
  () => runtime.value?.runtimeStartedAt], invalidate, { flush: "sync" });
function acknowledgeReview() {
  if (busy.value || !unresolved.value) return;
  resetDrafts();
  unresolved.value = "";
  notice.value = "已清空草稿；现场核对不会改写原操作的回执。";
}

function resetDrafts() {
  singlePointRef.value = "";
  singleValue.value = "";
  singleDataType.value = "NUMBER";
  fillBatchTemplate();
  fillCommandTemplate();
}

watch(() => props.deviceId, () => {
  invalidate();
  unresolved.value = "";
  resetDrafts();
}, { flush: "sync" });
watch([activeMode, singlePointRef, singleDataType, singleValue, batchPayload, commandPayload], () => {
  if (review.value) cancelReview("内容已变更，请重新预检。");
  else if (busy.value && !pendingTargets.value.length) invalidate();
}, { flush: "sync" });
onBeforeUnmount(() => {
  invalidate();
  generation += 1;
});
</script>

<style scoped>
.control-review {
  overflow-wrap: anywhere;
  line-height: 1.6;
}

.review-scroll {
  max-height: 42vh;
  overflow: auto;
}

.review-scroll td {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.review-scroll th {
  position: sticky;
  top: 0;
}

.control-workbench {
  min-width: 0;
  container-type: inline-size;
  color: var(--console-text-secondary);
  font-size: var(--app-font-size-body);
}

.control-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.9fr) minmax(280px, 1fr);
  align-items: start;
  gap: 14px;
}

.control-main-column,
.control-side-column {
  display: grid;
  min-width: 0;
  align-content: start;
  gap: 14px;
}

.control-conditions-note {
  margin: 10px 0 0;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.7;
  overflow-wrap: anywhere;
}

.control-history-scroll {
  max-height: 220px;
  overflow: auto;
}

.control-history-table {
  width: 100%;
  min-width: 550px;
  border-collapse: collapse;
  font-size: var(--app-font-size-body);
}

.control-history-table th,
.control-history-table td {
  height: var(--app-table-row-height);
  padding: 8px 13px;
  border-bottom: 1px solid var(--console-border-soft);
  text-align: left;
}

.control-history-table th {
  height: var(--app-table-header-height);
  color: var(--console-text-primary);
  background: var(--console-bg-soft);
  font-weight: 600;
}

.control-history-table code {
  display: block;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.control-history-table .control-history-empty {
  height: 64px;
  color: var(--console-text-muted);
  text-align: center;
  white-space: normal;
}

.control-history-table:has(.control-history-empty) {
  min-width: 0;
}

.control-conditions-list {
  display: grid;
  margin: 0;
  font-size: var(--app-font-size-secondary);
}

.control-conditions-list > div,
.idle-context > div {
  display: grid;
  min-width: 0;
  min-height: var(--app-control-height);
  padding: 7px 0;
  grid-template-columns: auto minmax(0, 1fr);
  align-items: center;
  gap: 12px;
}

.control-conditions-list > div + div,
.idle-context > div + div {
  border-top: 1px solid var(--console-border-soft);
}

.control-conditions-list dt {
  color: var(--console-text-muted);
}

.control-conditions-list dd {
  min-width: 0;
  margin: 0;
  color: var(--console-text-primary);
  overflow-wrap: anywhere;
  text-align: right;
}

.control-risk {
  display: flex;
  min-height: 42px;
  margin-bottom: 14px;
  padding: 9px 14px;
  align-items: center;
  gap: 12px;
  color: var(--console-warning-text);
  border: 1px solid var(--console-border-soft);
  border-left: 3px solid var(--console-warning);
  border-radius: var(--console-radius-panel);
  background: var(--app-color-warning-soft);
  line-height: 1.6;
}

.control-risk svg {
  width: 18px;
  height: 18px;
  flex-shrink: 0;
  fill: none;
  stroke: currentColor;
  stroke-linecap: round;
  stroke-linejoin: round;
  stroke-width: 1.5;
}

.control-risk-copy {
  display: flex;
  min-width: 0;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 12px;
  overflow-wrap: anywhere;
}

.control-risk strong {
  font-size: var(--app-font-size-body);
  font-weight: 600;
}

.control-risk p {
  margin: 0;
  color: var(--console-text-secondary);
  font-size: var(--app-font-size-secondary);
}

.operation-panel,
.result-panel,
.control-conditions-panel,
.control-history-panel {
  min-width: 0;
  padding: 16px;
  overflow: hidden;
  border: 0;
  border-radius: var(--console-radius-panel);
  background: var(--console-panel);
}

.operation-tabs {
  display: flex;
  min-height: 40px;
  align-items: stretch;
  gap: 6px;
  overflow-x: auto;
  border-bottom: 1px solid var(--console-border-soft);
}

.control-workbench .operation-tabs button {
  min-height: var(--app-control-height);
  padding: 0 12px;
  flex-shrink: 0;
  color: var(--console-text-muted);
  border: 0;
  border-bottom: 2px solid transparent;
  border-radius: 0;
  background: transparent;
}

.control-workbench .operation-tabs button.active {
  color: var(--console-info-text);
  border-bottom-color: var(--console-primary);
  font-weight: 600;
}

.control-workbench .operation-tabs button:hover:not(:disabled, .active) {
  color: var(--console-text-primary);
  background: var(--console-input-bg-hover);
}


.control-badge {
  display: inline-flex;
  min-height: 26px;
  padding: 1px 8px;
  flex-shrink: 0;
  align-items: center;
  color: var(--console-info-text);
  border: 1px solid color-mix(in srgb, currentColor 42%, transparent);
  border-radius: var(--console-radius-sm);
  background: color-mix(in srgb, currentColor 8%, transparent);
  font-size: var(--app-font-size-secondary);
  line-height: 1.4;
}

.control-badge::before {
  width: 6px;
  height: 6px;
  margin-right: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: currentColor;
  content: "";
}

.mode-pane {
  padding: 16px 0;
  box-sizing: border-box;
}

.mode-heading,
.operation-head,
.result-head,
.field-results-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.mode-heading {
  margin-bottom: 12px;
}

.mode-heading h3,
.operation-head h3,
.result-head h3,
.field-results-head h4 {
  margin: 0;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-section);
  font-weight: 600;
}

.mode-heading p {
  margin: 5px 0 0;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}


.single-form {
  display: grid;
  margin: 16px 0;
  grid-template-columns: minmax(0, 1fr) 170px;
  gap: 17px;
}

.single-form label {
  display: flex;
  min-width: 0;
  flex-direction: column;
  gap: 8px;
  color: var(--console-text-secondary);
}

.wide-field {
  grid-column: 1 / -1;
}

.control-workbench .single-form input,
.control-workbench .single-form select {
  width: 100%;
  min-width: 0;
  height: var(--app-control-height);
  padding: 7px 11px;
  box-sizing: border-box;
  color: var(--console-input-text);
  border: 1px solid var(--console-input-border);
  border-radius: var(--app-radius-md);
  background: var(--console-input-bg);
  font: inherit;
}

.single-help {
  margin: 18px 0 0;
  padding-top: 12px;
  color: var(--console-text-muted);
  border-top: 1px solid var(--console-border-soft);
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.batch-editor-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.05fr) minmax(0, 1fr);
  align-items: start;
  gap: 14px;
}

.editor-column {
  min-width: 0;
}

.editor-head,
.editor-actions {
  display: flex;
  min-height: var(--app-control-height);
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
}

.editor-head {
  margin-bottom: 8px;
  justify-content: space-between;
  font-size: var(--app-font-size-secondary);
}

.editor-head label,
.editor-head h4 {
  margin: 0;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-body);
  font-weight: 600;
}

.control-workbench textarea.json-editor {
  display: block;
  width: 100%;
  min-height: 140px;
  height: 168px;
  padding: 9px 12px;
  box-sizing: border-box;
  color: var(--console-code-text);
  border: 1px solid var(--console-input-border);
  border-radius: var(--app-radius-md);
  background: var(--console-input-bg);
  font-family: var(--app-font-family);
  font-size: var(--app-font-size-body);
  line-height: 1.7;
  overflow: auto;
  resize: vertical;
  tab-size: 2;
}

.control-workbench textarea.command-editor {
  height: 190px;
}

.preview-table {
  max-height: 216px;
  overflow: auto;
  border: 0;
  border-radius: var(--console-radius-sm);
}

.preview-table table {
  width: 100%;
  border-collapse: collapse;
  table-layout: fixed;
  text-align: left;
}

.reference-column {
  width: 50%;
}

.preview-status-column {
  width: 80px;
}

.preview-table th,
.preview-table td {
  height: var(--app-table-row-height);
  padding: 0 12px;
  border-bottom: 1px solid var(--console-border-soft);
}

.preview-table th {
  position: sticky;
  top: 0;
  z-index: 1;
  height: var(--app-table-header-height);
  color: var(--console-text-primary);
  border-top: 0;
  background: var(--console-bg-soft);
  font-weight: 600;
}

.cell-value {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.table-empty {
  color: var(--console-text-muted);
  text-align: center;
}

.json-validation,
.preview-note {
  margin: 8px 0 0;
  overflow-wrap: anywhere;
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.code-hint,
.page-controls {
  display: flex;
  margin-top: 12px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.code-hint > span:last-child {
  min-width: 0;
  overflow-wrap: anywhere;
  text-align: right;
}

.page-controls {
  justify-content: flex-end;
  flex-wrap: wrap;
}

.page-controls > span {
  margin-right: auto;
}

.operation-footer {
  display: flex;
  min-height: 48px;
  padding: 12px 0 0;
  box-sizing: border-box;
  align-items: center;
  justify-content: space-between;
  gap: 15px;
  border-top: 1px solid var(--console-border-soft);
}

.operation-footer p {
  margin: 0;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.operation-footer p.tone-warning {
  color: var(--console-warning-text);
}

.control-workbench :where(button) {
  max-width: 100%;
  cursor: pointer;
  font: inherit;
}

.control-workbench button.secondary,
.control-workbench button.primary {
  height: var(--app-control-height);
  padding: 0 13px;
  flex-shrink: 0;
  color: var(--console-input-text);
  border: 1px solid var(--console-input-border);
  border-radius: var(--app-radius-md);
  background: var(--console-input-bg);
  white-space: nowrap;
}

.control-workbench button.secondary:hover:not(:disabled) {
  background: var(--console-input-bg-hover);
}

.control-workbench button.compact {
  height: var(--app-control-height);
  padding: 0 10px;
  font-size: var(--app-font-size-secondary);
}

.control-workbench button.primary {
  max-width: 60%;
  overflow: hidden;
  color: var(--app-color-error);
  border-color: color-mix(in srgb, var(--app-color-error) 38%, var(--console-border-soft));
  background: var(--app-color-error-soft);
  text-overflow: ellipsis;
}

.control-workbench button.primary:hover:not(:disabled) {
  border-color: var(--app-color-error);
  background: color-mix(in srgb, var(--app-color-error) 18%, var(--console-panel));
}

.control-workbench button.text-button {
  height: var(--app-control-height);
  padding: 0 2px;
  color: var(--console-info-text);
  border: 0;
  background: transparent;
  font-size: var(--app-font-size-secondary);
}

.control-workbench button.text-button:hover:not(:disabled) {
  color: var(--console-text-primary);
  background: transparent;
}

.control-workbench button:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.control-workbench :is(button, input, select, textarea, summary):focus-visible {
  outline: 2px solid var(--console-input-border-focus);
  outline-offset: 2px;
}

.control-workbench .operation-tabs button:focus-visible {
  outline-offset: -2px;
}

.operation-head,
.result-head {
  min-height: 26px;
  margin-bottom: 12px;
  box-sizing: border-box;
  flex-wrap: wrap;
  font-size: var(--app-font-size-secondary);
}

.operation-target {
  min-width: 0;
  overflow-wrap: anywhere;
}

.result-body {
  box-sizing: border-box;
}

.result-body.has-result {
  max-height: min(620px, 70vh);
  overflow: auto;
  scrollbar-width: thin;
}

.idle-context {
  display: grid;
  width: 100%;
  margin: 8px 0 0;
  font-size: var(--app-font-size-secondary);
  text-align: left;
}

.result-target,
.result-steps,
.field-meta {
  display: grid;
  margin: 0;
  gap: 10px;
  font-size: var(--app-font-size-secondary);
}

.result-target {
  padding-bottom: 17px;
  border-bottom: 1px solid var(--console-border-soft);
}

.result-target > div,
.result-steps > div,
.field-meta > div {
  display: flex;
  min-width: 0;
  justify-content: space-between;
  gap: 8px;
}

.result-panel dt {
  flex-shrink: 0;
  color: var(--console-text-muted);
}

.result-panel dd {
  min-width: 0;
  margin: 0;
  overflow: hidden;
  text-align: right;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.result-panel dd code {
  font-size: inherit;
}

.result-summary {
  display: flex;
  padding: 14px 0;
  box-sizing: border-box;
  flex-direction: column;
  justify-content: center;
  gap: 9px;
  text-align: left;
}

.result-summary strong {
  font-size: var(--app-font-size-body);
  font-weight: 600;
}

.result-summary p,
.result-empty p {
  margin: 0;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.8;
}

.result-steps {
  padding-top: 16px;
  border-top: 1px solid var(--console-border-soft);
  gap: 13px;
}

.result-empty {
  display: flex;
  padding-top: 8px;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  text-align: center;
}

.result-empty strong {
  font-size: var(--app-font-size-body);
  font-weight: 500;
}

.empty-icon {
  width: 32px;
  height: 32px;
  color: var(--console-text-muted);
  fill: none;
  stroke: currentColor;
  stroke-linecap: round;
  stroke-linejoin: round;
  stroke-width: 1.5;
}

.pending-notice {
  margin-bottom: 16px;
  padding: 10px;
  color: var(--console-info-text);
  border: 1px solid var(--console-border-soft);
  border-radius: var(--console-radius-sm);
  background: var(--console-bg-soft);
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.pending-target {
  display: grid;
  margin-top: 8px;
  gap: 3px;
  overflow-wrap: anywhere;
}

.pending-target small,
.pending-notice p {
  margin: 6px 0 0;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.result-error,
.result-message {
  margin: 0 0 14px;
  overflow-wrap: anywhere;
  color: var(--console-danger-text);
  font-size: var(--app-font-size-secondary);
  line-height: 1.7;
}

.result-message {
  color: var(--console-text-muted);
}

.field-results {
  margin-top: 18px;
}

.field-results-head {
  margin-bottom: 9px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.field-results-head h4 {
  font-size: var(--app-font-size-body);
}

.field-results-list {
  max-height: 280px;
  overflow: auto;
  border: 0;
  border-radius: var(--console-radius-sm);
}

.field-result + .field-result {
  border-top: 1px solid var(--console-border-soft);
}

.field-result summary {
  display: flex;
  min-height: 36px;
  padding: 0 10px;
  align-items: center;
  gap: 8px;
  cursor: pointer;
}

.field-result summary::before {
  color: var(--console-text-muted);
  content: "+";
}

.field-result[open] summary::before {
  content: "−";
}

.field-result summary code {
  min-width: 0;
  overflow: hidden;
  flex: 1;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--app-font-size-secondary);
}

.field-result summary span {
  flex-shrink: 0;
  font-size: var(--app-font-size-secondary);
}

.field-meta {
  padding: 6px 10px 10px;
}

.field-result .result-error {
  padding: 0 10px;
}

.field-results-list > p {
  margin: 0;
  padding: 12px;
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.raw-result {
  margin-top: 16px;
  overflow: hidden;
  border: 0;
  border-radius: var(--console-radius-sm);
  background: var(--console-code-bg);
}

.raw-result summary {
  padding: 9px 11px;
  color: var(--console-text-muted);
  cursor: pointer;
  font-size: var(--app-font-size-secondary);
}

.raw-json {
  max-height: 280px;
  margin: 0;
  padding: 0 11px 12px;
  overflow: auto;
  color: var(--console-code-text);
  font-family: var(--app-font-family);
  font-size: var(--app-font-size-secondary);
  line-height: 1.8;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.payload-summary {
  margin: 0;
  padding: 0 11px 12px;
  overflow-wrap: anywhere;
  color: var(--console-code-text);
  font-size: var(--app-font-size-secondary);
  line-height: 1.7;
}

.operation-note {
  margin: 0;
  padding: 13px 1px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.7;
}

.muted,
.tone-muted {
  color: var(--console-text-muted);
}

.tone-success {
  color: var(--console-success-text);
}

.tone-warning {
  color: var(--console-warning-text);
}

.tone-danger {
  color: var(--console-danger-text);
}

@container (max-width: 1000px) {
  .control-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@container (max-width: 680px) {
  .batch-editor-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@container (max-width: 480px) {
  .operation-tabs {
    gap: 4px;
  }

  .operation-panel,
  .result-panel,
  .control-conditions-panel,
  .control-history-panel {
    padding: 12px;
  }


  .mode-pane {
    min-height: 0;
    padding: 15px 0;
  }

  .single-form {
    grid-template-columns: minmax(0, 1fr);
  }

  .operation-footer {
    flex-wrap: wrap;
  }

  .control-workbench .operation-footer button.primary {
    max-width: 100%;
    margin-left: auto;
  }

  .code-hint {
    align-items: flex-start;
    flex-direction: column;
  }

  .code-hint > span:last-child {
    text-align: left;
  }
}
</style>
