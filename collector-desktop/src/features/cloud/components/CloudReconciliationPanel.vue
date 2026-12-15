<template>
  <section class="exact-surface reconciliation" aria-labelledby="reconciliation-heading">
    <div class="controls">
      <h2 id="reconciliation-heading">区间对账</h2>
      <button type="button" :disabled="loading || !canRead" @click="load">{{ loading ? '核对中…' : '核对区间' }}</button>
      <button type="button" :disabled="!report || !canRead || exporting || report.truncated" @click="download">导出对账 JSON</button>
    </div>
    <p>使用上方设备和时间，不限历史页或状态。含开始、不含结束；聚合消息按消息 ID 计一次，最多 500 个身份。</p>
    <p>上报入口拒绝、准备异常只记决策引用，不算入队。缺少目标的记录不能证明指定目标无差异。</p>
    <div class="controls">
      <label>网关 ID<input v-model.trim="gateway" maxlength="256" placeholder="全部网关" @keyup.enter="load" /></label>
      <label>云端设备 ID<input v-model.trim="cloud" maxlength="256" placeholder="全部目标" @keyup.enter="load" /></label>
    </div>
    <div v-if="!canRead" class="controls">
      <span class="warning">{{ access.error || '请先确认当前会话的查看权限。' }}</span>
      <button type="button" :disabled="access.loading || app.sessionChanges > 0" @click="access.refresh()">核对权限</button>
    </div>
    <p v-if="error" role="alert" class="warning">{{ error }}</p>
    <template v-if="report">
      <p role="status" :class="{ warning: !report.complete }">
        <strong>{{ report.complete ? '已封闭，证据一致' : report.closed ? '已封闭，存在差异或无法确认' : '未能确认区间封闭' }}</strong>
        · {{ report.scope.deviceId || '全部设备' }} · {{ time(report.scope.startTs) }} 至 {{ time(report.scope.endTs) }}
      </p>
      <p>独立证据：{{ evidenceLabel[report.evidenceState] || '未知' }} · 期初检查点 {{ time(report.firstCheckpoint) }} · 期末检查点 {{ time(report.lastCheckpoint) }}</p>
      <p>结果历史：{{ historyLabel[report.readStatus] || '未知' }} · 全局待补写 {{ report.pendingCount ?? '未知' }} · 全局缺口标记 {{ report.missingCount ?? '未知' }}</p>
      <p v-for="warning in report.warnings" :key="warning" class="warning">{{ warning }}</p>
      <p>已观察身份：期初积压 {{ count('opening') }} · 区间入队 {{ count('added') }} · 期末未完成 {{ count('closing') }} · 去重终态 {{ count('terminal') }} · 已归档 {{ count('archived') }}</p>
      <div class="controls">
        <label><input v-model="differencesOnly" type="checkbox" />只看差异（{{ differences.length }}）</label>
        <span>导出包含所有已核对身份及证据状态，不含上报正文。</span>
      </div>
      <div v-if="visible.length" class="rows" role="region" tabindex="0" aria-label="对账明细，可横向滚动">
        <table class="runtime-table">
          <thead><tr><th>消息 ID / 决策引用</th><th>设备 · 网关 · 云端目标</th><th>边界与阶段</th><th>终态 / 归档</th><th>差集与异常</th></tr></thead>
          <tbody>
            <tr v-for="row in visible" :key="row.messageId">
              <td>{{ row.messageId }}</td>
              <td>{{ row.devices.join('、') || '未知' }} · {{ row.gateway || '未知' }} · {{ row.cloud || '未知' }}</td>
              <td>{{ stages(row) }}</td>
              <td>{{ row.terminal ? status[row.terminal] : '未见' }} / {{ row.archived ? status[row.archived] : '未见' }}</td>
              <td :class="{ warning: row.differences.length }">{{ row.differences.join('；') || (report.complete ? '一致' : '未见差异') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else>{{ differencesOnly ? '当前已观察身份中未见差异。' : '未见可列出的身份，请结合证据状态判断。' }}</p>
      <div v-if="filtered.length > pageSize" class="controls">
        <button type="button" :disabled="page === 1" @click="page--">上一页</button>
        <span>第 {{ page }} / {{ Math.ceil(filtered.length / pageSize) }} 页</span>
        <button type="button" :disabled="page * pageSize >= filtered.length" @click="page++">下一页</button>
      </div>
      <p v-if="exportNote" role="status">{{ exportNote }}</p>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { getAccess } from "@/api/access.api";
import { reconcileCloudResults } from "@/api/cloud.api";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";
import type { CloudReconciliationReport, CloudReconciliationRow } from "@/types/cloud";

const props = defineProps<{ deviceId: string; startTs: number | null; endTs: number | null }>();
const access = useAccessStore();
const app = useAppStore();
const canRead = computed(() => access.can("VIEW"));
const gateway = ref("");
const cloud = ref("");
const loading = ref(false);
const exporting = ref(false);
const error = ref("");
const exportNote = ref("");
const report = shallowRef<CloudReconciliationReport | null>(null);
const pageSize = 25;
const page = ref(1);
const differencesOnly = ref(false);
const differences = computed(() => report.value?.items.filter(row => row.differences.length) ?? []);
const filtered = computed(() => differencesOnly.value ? differences.value : report.value?.items ?? []);
const visible = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize));
const evidenceLabel = { READY: "可读", STARTING: "准备中", DISABLED: "未启用", UNAVAILABLE: "不可用" };
const historyLabel = { SUCCESS: "可读", DISABLED: "未启用", UNAVAILABLE: "不可用" };
const status = { PUBLISHED: "仅发布", ACK_CONFIRMED: "业务确认已提交", FAILED: "已隔离" };
const labels: Record<string, string> = {
  REPORT_REJECTED: "上报入口拒绝", PREPARATION_UNKNOWN: "上报准备结果不明",
  FILTERED: "空快照已过滤", NOT_STAGED: "未入队", EXPECTED: "应上报", AGGREGATED: "聚合应报", STAGE_UNKNOWN: "入队不明",
  QUEUED: "已入队", REPLAY: "重新入队", PUBLISHED: "已发布", ACK: "有效业务确认", LATE_ACK: "迟到确认",
  IGNORED_ACK: "未采纳确认", SHADOW_COMMITTED: "影子提交完成", ISOLATED: "隔离", STAGING_FAILED: "暂存失败",
  HISTORY_PENDING: "待补写", HISTORY_MISSING: "历史缺口", ARCHIVED: "已落库", BACKFILLED: "已补写"
};
let generation = 0;

function time(value?: number | null) {
  return value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "未知";
}

function stages(row: CloudReconciliationRow) {
  return [row.opening && "期初积压", ...row.stages.map(key => labels[key] ?? "未知阶段"), row.closing && "期末未完成"]
    .filter(Boolean).join("、") || "未见阶段证据";
}

function count(key: "opening" | "added" | "closing" | "terminal" | "archived") {
  const data = report.value;
  if (!data || data.truncated || !data.closed || data.readStatus !== "SUCCESS" || data.pendingCount !== 0
      || data.missingCount !== 0 || data.warnings.length) return "未知";
  return data.items.filter(row => row[key]).length;
}

function reset() {
  generation++;
  report.value = null;
  error.value = "";
  exportNote.value = "";
  loading.value = false;
  exporting.value = false;
  page.value = 1;
}

watch([() => props.deviceId, () => props.startTs, () => props.endTs, gateway, cloud, canRead,
  () => app.sessionEpoch, () => app.serverUrl, () => access.generation], reset, { flush: "sync" });
watch(differencesOnly, () => { page.value = 1; });
onBeforeUnmount(reset);

async function load() {
  if (!canRead.value || loading.value) return;
  reset();
  const ticket = generation;
  const { startTs, endTs, deviceId } = props;
  if (!startTs || !endTs || startTs >= endTs || endTs > Date.now() || endTs - startTs > 31 * 86400000 || deviceId.length > 128) {
    error.value = "请核对设备 ID 和上方时间，结束时间须晚于开始且不晚于当前，跨度最多 31 天。";
    return;
  }
  loading.value = true;
  try {
    const result = await reconcileCloudResults({ deviceId: deviceId || undefined, gatewayDeviceId: gateway.value || undefined,
      cloudDeviceId: cloud.value || undefined, startTs, endTs });
    if (ticket === generation && canRead.value) report.value = result;
  } catch {
    if (ticket === generation) error.value = "未取得可信对账结果，请检查服务版本、权限和查询范围。";
  } finally {
    if (ticket === generation) loading.value = false;
  }
}

async function download() {
  const data = report.value;
  const ticket = generation;
  if (!data || data.truncated || !canRead.value || exporting.value) return;
  exporting.value = true;
  exportNote.value = "";
  try {
    // 焦点复核可能尚在进行，下载必须等待本次权限响应。
    const actor = access.actorId;
    const fresh = await getAccess().catch(() => null);
    if (ticket !== generation || data !== report.value || !canRead.value) return;
    if (!fresh || fresh.actorId !== actor || !fresh.scopes.includes("VIEW")
      || fresh.scopes.length !== access.snapshot?.scopes.length
      || fresh.scopes.some(scope => !access.snapshot?.scopes.includes(scope))) {
      access.invalidate("无法确认原对账主体与权限，已撤销导出。请重新核对。");
      return;
    }
    const payload = JSON.stringify({ interval: "[startTs,endTs)", ...data }, null, 2);
    const url = URL.createObjectURL(new Blob([payload], { type: "application/json" }));
    try {
      const link = document.createElement("a");
      link.href = url;
      link.download = `cloud-reconciliation-${data.scope.startTs}-${data.scope.endTs}.json`;
      link.click();
      exportNote.value = "已请求下载当前快照，请检查下载目录。";
    } finally {
      window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    }
  } catch {
    if (ticket === generation) exportNote.value = "导出失败，请确认权限和下载设置后重试。";
  } finally {
    if (ticket === generation) exporting.value = false;
  }
}
</script>

<style scoped>
.reconciliation {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
}

.reconciliation h2,
.reconciliation p {
  margin: 0;
  overflow-wrap: anywhere;
}

.reconciliation h2 {
  font-size: 18px;
  margin-right: auto;
}

.controls,
.controls label {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.controls input,
.controls button {
  max-width: 100%;
  min-height: 36px;
  padding: 6px 10px;
  color: var(--cloud-text);
  background: var(--app-color-panel);
  border: 1px solid var(--cloud-line);
  border-radius: var(--app-radius-control, 6px);
}

.controls button:not(:disabled) {
  cursor: pointer;
}

.controls button:disabled {
  color: var(--cloud-muted);
}

.rows {
  min-width: 0;
  overflow: auto;
  max-height: 420px;
}

.rows table {
  width: 100%;
  min-width: 860px;
  table-layout: fixed;
}

.rows td,
.rows th {
  padding: 10px;
  text-align: left;
  white-space: normal;
  overflow-wrap: anywhere;
  border-bottom: 1px solid var(--cloud-line-soft);
}

.warning {
  color: var(--cloud-warning);
}
</style>
