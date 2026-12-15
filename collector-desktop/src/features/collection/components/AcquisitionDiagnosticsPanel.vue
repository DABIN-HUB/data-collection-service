<template>
  <details class="acquisition" @toggle="toggle">
    <summary>采集质量、周期与阶段诊断<span v-if="snapshot">{{ rows.length }} 台运行设备 · {{ time(snapshot.generatedAt) }}</span></summary>
    <div class="toolbar">
      <button type="button" :disabled="loading || !available" @click="refresh">{{ loading ? "读取中…" : "刷新诊断" }}</button>
      <label>排序
        <select v-model="order">
          <option value="late">达标率从低到高</option>
          <option value="read">批读 P95 从高到低</option>
          <option value="queue">排队 P95 从高到低</option>
          <option value="id">设备标识</option>
        </select>
      </label>
      <label>质量范围
        <select v-model.number="windowMinutes">
          <option :value="0">当前</option>
          <option v-for="minutes in [1, 5, 15]" :key="minutes" :value="minutes">过去 {{ minutes }} 分钟留样</option>
        </select>
      </label>
      <span>{{ deviceId ? '当前设备' : '运行设备' }} · 本地时间（{{ zone }}）</span>
    </div>
    <p v-if="error" role="alert" class="warning">{{ error }}</p>
    <p v-else-if="!available" role="status">正在核实服务会话</p>
    <p v-else-if="!snapshot" role="status">{{ loading ? "正在读取运行窗口…" : "尚未读取诊断" }}</p>
    <p v-else-if="!snapshot.enabled" role="status">采集诊断未启用</p>
    <template v-else>
      <p v-if="!rows.length" role="status">暂无可核实的运行窗口。停采和配置切换中的设备不参与统计。</p>
      <template v-else>
        <p v-if="rows.some(row => row.cadenceIncomplete)" role="status" class="warning">部分设备的周期观测有缺口，对应达标率不作评价。</p>
        <p>每点最近 {{ snapshot.intervalWindowSize }} 个发起间隔，按达标率最低的点展示。仅统计启用的周期读点，至少两个完整间隔后评估。1 秒 = 1,000 毫秒。</p>
        <div class="scroll" role="region" aria-label="运行设备周期达标率" tabindex="0">
          <table>
            <thead><tr>
              <th>设备 / 代次</th><th>协议</th><th>未达标 / 已评估 / 轮询点</th><th>最慢点</th>
              <th>配置 / 当前（毫秒）</th><th>发起 / 有效值 P95（毫秒）</th><th>实际发起 / 应发</th><th>按时达标率</th><th>批读 P95（毫秒）</th>
            </tr></thead>
            <tbody>
              <tr v-for="row in rows" :key="row.deviceId" :class="{ selected: selected === row }">
                <th scope="row"><button type="button" :aria-pressed="selected === row" @click="selectedId = row.deviceId">{{ row.deviceId }} / {{ row.generation }}</button></th>
                <td>{{ row.protocolType || "未知" }}</td>
                <td>{{ row.cadenceIncomplete ? "观测有缺口" : `${row.latePoints} / ${row.evaluatedPoints} / ${row.periodicPoints}` }}</td>
                <td>{{ row.worstPoint?.pointId ?? "无周期点" }}</td>
                <td>{{ number(row.worstPoint?.configuredMs) }} / {{ number(row.worstPoint?.effectiveMs) }}</td>
                <td>{{ number(row.worstPoint?.startP95Ms) }} / {{ number(row.worstPoint?.validP95Ms) }}</td>
                <td>{{ row.worstPoint ? `${row.worstPoint.executed} / ${row.worstPoint.expected}` : "—" }}</td>
                <td :class="{ warning: row.latePoints > 0 }">{{ rate(row) }}</td>
                <td>{{ number(readP95(row)) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <section v-if="selected" aria-label="设备时间证据和阶段耗时">
        <h3>{{ selected.deviceId }} · 代次 {{ selected.generation }} · 运行配置版本 {{ selected.configVersion }}</h3>
        <p>进程 {{ snapshot.runtimeId }} · 窗口建立 {{ time(selected.evidence.openedAt) }}</p>
        <p v-if="selected.evidence.start?.operation">实际启动 {{ selected.evidence.start.operation.operationId }} · 受理 {{ time(selected.evidence.start.operation.acceptedAt) }} · 应用修订 {{ selected.evidence.start.persistedRevision }}</p>
        <p v-else>未关联显式启动凭证，不能凭窗口时间认领某次启动。</p>
        <template v-if="quality && quality.observations > 0 && quality.expected > 0">
          <p><strong>{{ windowMinutes ? `过去 ${windowMinutes} 分钟留样` : '当前质量' }}</strong>
            · 正常 / 应采 {{ quality.valid }} / {{ quality.expected }} {{ windowMinutes ? '点次' : '点' }}
            · 有效率 {{ ratio(quality.valid) }} · 失败率 {{ ratio(quality.failed) }} · 过期率 {{ ratio(quality.stale) }}
          </p>
          <p>读取失败 {{ quality.readFailed }} · 处理或质量失败 {{ quality.processFailed }} · 等待评估 {{ quality.unassessed }}
            · 最近有效采样 {{ time(quality.lastValidAt) }}</p>
          <p>观测 {{ quality.observations }} 次 · {{ time(quality.fromAt) }} 至 {{ time(quality.throughAt) }}</p>
        </template>
        <p v-else role="status">质量未评估：{{ windowMinutes ? '本代在所选时间窗内没有可用的历史留样' : '没有可核实的应采点' }}。</p>
        <p>仅在查询诊断时留样，每 5 秒最多一次。回看不含本次，按留样中的应采点次统计，不代表连续采集记录。失败点保留旧值时也计过期。</p>
        <p v-if="slowStage">执行 P95 最高：{{ stageNames[slowStage.stage] }} {{ number(slowStage.p95Ms) }} 毫秒（{{ slowStage.samples }} 次）。
          <template v-if="queueStage">排队 P95 最高：{{ stageNames[queueStage.stage] }} {{ number(queueStage.queueP95Ms) }} 毫秒。</template>
        </p>
        <p v-else>阶段耗时未评估。</p>
        <p v-if="selected.evidence.clockIssue" role="status" class="warning">
          采样时间异常：{{ issues[selected.evidence.clockIssue] }} · 样本时间 {{ time(selected.evidence.rejectedSampleAt) }} · 发现于 {{ time(selected.evidence.clockIssueAt) }}。请核对设备与服务时钟。
        </p>
        <p v-for="item in evidence" :key="item.label">
          <strong>{{ item.label }}</strong>
          <template v-if="item.value">
            {{ item.value.pointId }} · {{ origins[item.value.origin] }} · 样本时间 {{ time(item.value.sampleAt) }} → 流水线接收 {{ time(item.value.pipelineReceivedAt) }} → 核心提交 {{ time(item.value.committedAt) }}
            <small>{{ item.value.timeSource === 'COLLECTION_METADATA' ? '来源：采集元数据。' : '' }}{{ item.value.timeNote || '采集时间来源未细分' }}</small>
          </template>
          <template v-else> 尚无有效样本</template>
        </p>
        <p>调度等待、入库、发送与业务确认如无独立回执则未评估，不使用入口时间替代。</p>
        <p v-if="point && point.startGapMs != null">
          {{ point.pointId }} · {{ time(point.fromAt) }} 至 {{ time(snapshot.generatedAt) }} · 发起 / 有效值间隔样本 {{ point.intervalSamples }} / {{ point.validSamples }} · 超期 {{ point.overdue }} · 连续失败 {{ point.consecutiveFailures }} · 距上次发起 / 有效值 {{ number(point.startGapMs) }} / {{ number(point.validGapMs) }} 毫秒
        </p>
        <p>周期统一用毫秒（1 秒 = 1000 毫秒），自适应目标变化后单独计窗。从首次发起后计数，按经过的完整周期计算应执行次数，含已到期未发起的尾段。发起间隔不超过当前目标才算按时。达标率为按时次数除以应发次数；超期包含迟发和漏发，不代表读值失败。</p>
        <div class="scroll" role="region" aria-label="阶段耗时明细" tabindex="0">
          <table>
            <thead><tr><th>阶段</th><th>请求 / 在途</th><th>完成 / 失败</th><th>拒绝 / 取消</th><th>样本</th><th>排队 P95</th><th>P50 / P95</th><th>最近耗时</th><th>最近结果及时间</th></tr></thead>
            <tbody>
              <tr v-for="stage in selected.stages" :key="stage.stage">
                <th scope="row">{{ stageNames[stage.stage] }}</th>
                <td v-if="!stage.requests" colspan="8">未评估</td>
                <template v-else>
                  <td>{{ stage.requests }} / {{ stage.inFlight }}</td>
                  <td :class="{ warning: stage.failed > 0 }">{{ stage.completed }} / {{ stage.failed }}</td>
                  <td :class="{ warning: stage.rejected > 0 }">{{ stage.rejected }} / {{ stage.cancelled }}</td>
                  <td>{{ stage.samples }}</td><td>{{ number(stage.queueP95Ms) }}</td>
                  <td>{{ number(stage.p50Ms) }} / {{ number(stage.p95Ms) }}</td><td>{{ number(stage.latestMs) }}</td>
                  <td>{{ stage.latestOutcome ? outcomes[stage.latestOutcome] : "未完成" }} {{ time(stage.latestAt) }}</td>
                </template>
              </tr>
            </tbody>
          </table>
        </div>
        <p>耗时单位为毫秒，分位取最近 {{ snapshot.stageWindowSize }} 次执行，计数覆盖本代。调度等待从批次提交至读取线程开始执行，包含两级排队和交接，不代表发出报文。批读含同步处理，各阶段不可相加。历史和云入口完成不代表入库、发送或业务确认。</p>
      </section>
      <details class="pools">
        <summary>服务执行器负载</summary>
        <p v-if="!pools.length" class="warning">执行器指标不可用</p>
        <div v-else class="scroll" role="region" aria-label="服务执行器负载" tabindex="0">
          <table>
            <thead><tr><th>执行器</th><th>活跃 / 上限</th><th>排队 / 容量</th><th>累计完成</th><th>累计拒绝</th></tr></thead>
            <tbody><tr v-for="[name, pool] in pools" :key="name">
              <th scope="row">{{ name }}</th><td>{{ number(pool.activeCount) }} / {{ number(pool.maxPoolSize) }}</td>
              <td>{{ number(pool.queueSize) }} / {{ number(pool.queueCapacity) }}</td>
              <td>{{ number(pool.completedTaskCount) }}</td><td>{{ number(pool.rejectedCount) }}</td>
            </tr></tbody>
          </table>
        </div>
      </details>
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { getAcquisitionDiagnostics, type AcquisitionDetail, type AcquisitionDevice, type StageTiming } from "@/api/acquisition-diagnostics.api";
import { useAppStore } from "@/stores/app.store";

const props = defineProps<{ deviceId?: string }>();
const windowMinutes = ref(0);
const app = useAppStore();
const available = computed(() => app.initialized && app.sessionChanges === 0);
const detail = shallowRef<AcquisitionDetail | null>(null);
const snapshot = computed(() => detail.value?.acquisition);
const pools = computed(() => Object.entries(detail.value?.executors ?? {}));
const opened = ref(false);
const loading = ref(false);
const error = ref("");
const selectedId = ref("");
const order = ref<"late" | "read" | "queue" | "id">("late");
const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
const stageNames: Record<StageTiming["stage"], string> = {
  DISPATCH: "批次调度等待", CONNECT: "初次建连", READ: "批量读取", CONVERT: "转换", QUALITY: "同步质量处理", CACHE: "实时缓存",
  STREAM: "实时流入口", HISTORY: "历史入口", REPORT: "云上报入口", STORE: "入库确认", SEND: "云端发送", ACK: "业务确认"
};
const outcomes = { COMPLETED: "完成", FAILED: "失败", REJECTED: "拒绝", CANCELLED: "取消" };
const issues = { MISSING_TIME: "缺失", FUTURE_TIME: "晚于服务时间", BEFORE_WINDOW: "早于本代窗口", OUT_OF_ORDER: "点位样本乱序" };
const origins = { POLLING: "轮询采样记录", PUSH: "推送采样记录", OTHER: "其他采样记录" };
let revision = 0;

function readP95(row: AcquisitionDevice) {
  return row.stages.find(stage => stage.stage === "READ")?.p95Ms;
}

function peak(row: AcquisitionDevice | undefined, key: "p95Ms" | "queueP95Ms") {
  return row?.stages.reduce<StageTiming | undefined>((highest, stage) => {
    const value = stage[key];
    return stage.samples > 0 && value != null && Number.isFinite(value) && value >= 0 && value > (highest?.[key] ?? -1)
      ? stage : highest;
  }, undefined);
}

const rows = computed(() => (snapshot.value?.devices ?? []).filter(row => props.deviceId === undefined || row.deviceId === props.deviceId).sort((left, right) => {
  const byId = left.deviceId.localeCompare(right.deviceId);
  if (order.value === "id") return byId;
  if (order.value === "queue") return (peak(right, "queueP95Ms")?.queueP95Ms ?? -1) - (peak(left, "queueP95Ms")?.queueP95Ms ?? -1) || byId;
  if (order.value === "read") return (readP95(right) ?? -1) - (readP95(left) ?? -1) || byId;
  return (left.cadenceIncomplete ? 101 : left.worstPoint?.compliancePct ?? 101)
    - (right.cadenceIncomplete ? 101 : right.worstPoint?.compliancePct ?? 101) || byId;
}));
const selected = computed(() => rows.value.find(row => row.deviceId === selectedId.value) ?? rows.value[0]);
const point = computed(() => selected.value?.worstPoint);
const slowStage = computed(() => peak(selected.value, "p95Ms"));
const queueStage = computed(() => peak(selected.value, "queueP95Ms"));
const quality = computed(() => {
  const row = selected.value;
  const report = row && detail.value?.quality?.[row.deviceId];
  if (!row || !report || report.generation !== row.generation || report.configVersion !== row.configVersion) return;
  return windowMinutes.value === 0 ? report.current : report.windows?.find(item => item.minutes === windowMinutes.value);
});

function ratio(count: number) {
  const expected = quality.value?.expected;
  return expected && Number.isSafeInteger(count) && count >= 0 && count <= expected ? `${number(count * 100 / expected)}%` : "未评估";
}
const evidence = computed(() => [
  { label: "本代首次有效", value: selected.value?.evidence.first },
  { label: "最近有效提交", value: selected.value?.evidence.latest }
]);

function number(value?: number | null): string {
  if (value == null || !Number.isFinite(value) || value < 0) return "—";
  if (value > 0 && value < 0.01) return "<0.01";
  return value.toLocaleString("zh-CN", { maximumFractionDigits: 2 });
}

function rate(row: AcquisitionDevice): string {
  const pct = row.worstPoint?.compliancePct;
  if (row.cadenceIncomplete || pct == null) return "未评估";
  return `${pct < 100 && pct >= 99.995 ? "<100" : number(pct)}%${row.evaluatedPoints < row.periodicPoints ? "（部分）" : ""}`;
}

function time(value?: number | null): string {
  if (!value || value <= 0 || !Number.isFinite(new Date(value).getTime())) return "—";
  const date = new Date(value);
  return `${date.toLocaleString("zh-CN", { hour12: false })}.${String(date.getMilliseconds()).padStart(3, "0")}`;
}

function toggle(event: Event) {
  if (event.target === event.currentTarget && event.currentTarget instanceof HTMLDetailsElement) {
    opened.value = event.currentTarget.open;
  }
}

async function refresh() {
  if (!available.value || !opened.value) return;
  const ticket = ++revision;
  loading.value = true;
  error.value = "";
  detail.value = null;
  try {
    const next = await getAcquisitionDiagnostics();
    if (ticket === revision) detail.value = next;
  } catch {
    if (ticket === revision) error.value = "采集诊断读取失败，请核对连接和查看权限后重试。";
  } finally {
    if (ticket === revision) loading.value = false;
  }
}

watch([opened, available, () => props.deviceId, () => app.sessionEpoch, () => app.serverUrl], () => {
  ++revision;
  detail.value = null;
  loading.value = false;
  error.value = "";
  selectedId.value = "";
  windowMinutes.value = 0;
  if (available.value && opened.value) void refresh();
}, { flush: "sync" });
onBeforeUnmount(() => { ++revision; });
</script>

<style scoped>
.acquisition {
  min-width: 0;
  padding: 12px 16px;
  color: var(--app-color-text-secondary);
  background: var(--app-color-panel);
  font-variant-numeric: tabular-nums;
}

summary, h3 {
  color: var(--app-color-text-primary);
  font-size: var(--app-font-size-section);
  font-weight: 600;
  overflow-wrap: anywhere;
}

summary { cursor: pointer; }
summary span { margin-inline-start: 12px; font-size: var(--app-font-size-secondary); font-weight: 400; }
.toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; margin-block: 12px; }
select { margin-inline-start: 6px; padding: 6px; border: 1px solid var(--app-color-border); background: var(--app-control-bg); color: inherit; }
small { display: block; color: var(--app-color-text-secondary); font-size: var(--app-font-size-secondary); }
p { margin-block: 8px; overflow-wrap: anywhere; }
.scroll { overflow: auto; max-height: 320px; }
table { width: 100%; white-space: nowrap; border-collapse: collapse; }
th, td { padding: 8px 12px; text-align: right; border-bottom: 1px solid var(--app-color-border-soft); }
th:first-child { text-align: left; }
thead th { position: sticky; top: 0; background: var(--app-color-panel-muted); }
.selected { background: var(--app-color-panel-soft); }
.selected button { color: var(--app-color-info-text); }
.warning { color: var(--app-color-warning-text); }
.pools { margin-top: 14px; }
.pools summary { font-size: var(--app-font-size-body); }
</style>
