<template>
  <details class="pressure">
    <summary>采集压力与恢复 · 全局
      <span v-if="loading"> · 读取中</span>
      <span v-else-if="error" class="pressure-error"> · 读取失败</span>
      <span v-else-if="snapshot"> · {{ time(snapshot.generatedAt) }}
        <span v-if="needsReview" class="pressure-error"> · 需核对积压或未补偿任务</span>
      </span>
    </summary>
    <div class="pressure-actions">
      <button type="button" :disabled="!allowed || loading" @click="load">{{ loading ? "读取中…" : snapshot ? "刷新压力" : "读取压力" }}</button>
    </div>
    <p v-if="error" class="pressure-error" role="alert">{{ error }}</p>
    <template v-if="snapshot">
      <h3>入口暂存</h3>
      <p v-if="!snapshot.ingress">没有入口缓冲快照，无法判断本地积压。</p>
      <template v-else>
        <p :class="{ 'pressure-error': ingressRisk }">
          {{ snapshot.ingress.stopping ? "正在停机" : snapshot.ingress.enabled ? "已启用" : "未启用" }} ·
          本地待处理 {{ snapshot.ingress.queued }} / {{ snapshot.ingress.capacity }} 条 ·
          明确丢弃 {{ snapshot.ingress.dropped }} 条 · 上报隔离写入 {{ snapshot.ingress.isolated }} 条次
        </p>
        <p>Redis 待处理和隔离队列各限 {{ snapshot.ingress.redisLimit }} 条，非实时余量。
          暂存未确认 {{ snapshot.ingress.unconfirmed }} 条次，停机转存已接收 {{ snapshot.ingress.retained }} 条次。</p>
        <p v-if="ingressRisk" class="pressure-error" role="status">先核对 Redis 可用性、额度和隔离原件，再检查历史缺口与云端对账。不要整批重投。</p>
      </template>
      <h3>下游处理</h3>
      <p>累计数仅覆盖本次服务运行。补偿接收不等于入库或云端确认。停机转存超时、资源不足或异常退出可能造成重复或丢失。</p>
      <div class="pressure-scroll" tabindex="0" aria-label="阶段压力明细">
        <table>
          <thead><tr>
            <th>阶段</th><th>队列 / 容量</th><th>执行中</th><th>拒绝 / 异常</th>
            <th>补偿中 / 已接收</th><th>未补偿 / 停机拒绝</th><th>暂停</th><th>保护动作与建议</th>
          </tr></thead>
          <tbody>
            <tr v-for="s in snapshot.stages" :key="s.stage">
              <th scope="row">{{ labels[s.stage] }}</th>
              <td>{{ s.queued < 0 || s.capacity < 0 ? "—" : `${s.queued} / ${s.capacity}` }}</td>
              <td>{{ s.active < 0 ? "—" : s.active }}</td>
              <td>{{ s.rejected }} / {{ s.failed }}</td>
              <td>{{ s.compensating }} / {{ s.compensated }}</td>
              <td :class="{ 'pressure-error': s.uncompensated || s.shutdown }">{{ s.uncompensated }} / {{ s.shutdown }}</td>
              <td>{{ s.paused }}</td>
              <td class="pressure-note">
                <strong>{{ action(s) }}</strong>
                <div v-if="s.latest">
                  {{ time(s.latest.at) }} · {{ s.latest.reason }}
                  <div v-if="s.latest.deviceId">{{ s.latest.deviceId }} · {{ s.latest.pointId || "批次" }} · 代次 {{ s.latest.generation ?? "未知" }}</div>
                  <div v-if="s.latest.sampleAt > 0">样本 {{ time(s.latest.sampleAt) }}</div>
                </div>
                <div>{{ advice[s.stage] }}</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <h3>当前运行窗口 · {{ devices.length }} 台</h3>
      <p v-if="!devices.length">没有可核对的运行代次，不能据此判断设备健康。</p>
      <template v-else>
        <div class="pressure-scroll" tabindex="0" aria-label="设备压力明细">
          <table>
            <thead><tr>
              <th>设备 / 代次</th><th>本轮 / 上轮耗时</th><th>等待 / 让出</th><th>超时</th><th>最近受限</th>
              <th>重连与退避</th><th>最近有效提交</th><th>最近点位恢复</th>
            </tr></thead>
            <tbody>
              <tr v-for="{ dispatch: d, heartbeat } in visible" :key="d.deviceId">
                <th scope="row">{{ d.deviceId }} / {{ d.generation }}</th>
                <td>{{ d.busy ? `${d.elapsedMs} ms` : "空闲" }} / {{ d.lastDurationMs < 0 ? "—" : `${d.lastDurationMs} ms` }}</td>
                <td>{{ d.waiting }} / {{ d.yields }}</td><td>{{ d.timeouts }}</td>
                <td class="pressure-note">
                  <strong v-if="d.waiting">单设备限流，轮转等待</strong>
                  <div v-if="d.reason">{{ d.reason }} · {{ time(d.lastLimitAt) }}</div>
                  <span v-else-if="!d.waiting">—</span>
                </td>
                <td class="pressure-note">
                  <div v-if="d.reconnect">调度：{{ recovery(d.reconnect.active, d.reconnect) }} {{ d.reconnect.reason }}</div>
                  <div v-if="heartbeat">心跳：{{ recovery(heartbeat.reconnecting, heartbeat) }}</div>
                  <span v-if="!heartbeat && !d.reconnect">暂无记录</span>
                </td>
                <td>{{ time(d.lastValidAt) }}</td>
                <td class="pressure-note">
                  <template v-if="d.recovery">
                    <strong>{{ d.recovery.pointId }}</strong> · {{ d.recovery.durationMs }} ms
                    <div>检测 {{ time(d.recovery.detectedAt) }}</div>
                    <div>恢复 {{ time(d.recovery.recoveredAt) }}</div>
                    <span v-if="d.recovery.recoveredAt < d.recovery.detectedAt">服务时钟回拨，耗时按单调时钟计算</span>
                  </template>
                  <span v-else>暂无本代恢复证据</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="pages > 1" class="pressure-actions">
          <button type="button" :disabled="page <= 1" @click="page--">上一页</button>
          <span>{{ page }} / {{ pages }}</span>
          <button type="button" :disabled="page >= pages" @click="page++">下一页</button>
        </div>
        <p>点位恢复取本代故障后该点首次有效提交，不代表整台设备已恢复。重连成功只说明连接恢复。持续超时请检查链路和读取预算。</p>
      </template>
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, watch } from "vue";
import { getCollectionPressure, type CollectionPressure, type PressureLane, type StagePressure } from "@/api/collection-pressure.api";
import { useAppStore } from "@/stores/app.store";
import { useAccessStore } from "@/stores/access.store";
import { diagnosticTime as time } from "../utils/diagnostic-time";

const labels: Record<PressureLane, string> = {
  ENTRY: "入口", CACHE: "实时缓存", STREAM: "实时流", HISTORY: "历史", REPORT: "云上报", REPLAY: "入口回放"
};
const advice: Record<PressureLane, string> = {
  ENTRY: "核查 Redis 连接和暂存额度。", CACHE: "核对缓存写入与有效采样。", STREAM: "检查实时流写入积压。",
  HISTORY: "检查存储可用性和磁盘余量。", REPORT: "拒绝后仅限原代次移交，核对发件箱与业务确认。", REPLAY: "先恢复下游，再核对待处理与隔离队列。"
};
const app = useAppStore();
const access = useAccessStore();
const allowed = computed(() => app.initialized && access.can("VIEW"));
const snapshot = ref<CollectionPressure | null>(null);
const ingressRisk = computed(() => {
  const row = snapshot.value?.ingress;
  return row != null && (row.queued > 0 || row.dropped > 0 || row.unconfirmed > 0 || row.isolated > 0 || row.stopping);
});
const needsReview = computed(() => ingressRisk.value || snapshot.value?.stages.some(stage => stage.uncompensated > 0
  || stage.shutdown > 0 || stage.failed > 0 || stage.paused > 0 || (stage.capacity > 0 && stage.queued >= stage.capacity)));
const error = ref("");
const loading = ref(false);
const page = ref(1);
const pageSize = 12;
const devices = computed(() => [...(snapshot.value?.devices ?? [])].sort((a, b) =>
  b.dispatch.elapsedMs - a.dispatch.elapsedMs || b.dispatch.lastLimitAt - a.dispatch.lastLimitAt
  || a.dispatch.deviceId.localeCompare(b.dispatch.deviceId)));
const pages = computed(() => Math.ceil(devices.value.length / pageSize));
const visible = computed(() => devices.value.slice((page.value - 1) * pageSize, page.value * pageSize));
let revision = 0;


function recovery(active: boolean, row: { failures: number; nextRetryAt: number; connectedAt: number }) {
  if (active) return "正在尝试";
  if (row.failures) return `连续失败 ${row.failures} 次，最早重试 ${time(row.nextRetryAt)}`;
  return row.connectedAt ? `最近连接 ${time(row.connectedAt)}` : "无重连记录";
}

function action(row: StagePressure) {
  if (row.compensating) return "异步限额处理";
  if (row.stage === "REPLAY") return "分批回放，下游拥堵时让出";
  if (row.capacity <= 0 || row.queued < 0) return "队列状态未知";
  if (row.queued >= row.capacity) return "队列已满";
  if (row.queued * 2 >= row.capacity) return "队列已过半";
  return "—";
}

function clear() {
  revision++;
  snapshot.value = null;
  error.value = "";
  loading.value = false;
  page.value = 1;
}

async function load() {
  if (!allowed.value || loading.value) return;
  clear();
  const ticket = revision;
  loading.value = true;
  try {
    const result = await getCollectionPressure();
    if (ticket === revision && allowed.value) snapshot.value = result;
  } catch {
    if (ticket === revision) error.value = "压力快照不可用，请核对服务连接和查看权限后重试。";
  } finally {
    if (ticket === revision) loading.value = false;
  }
}

watch(() => [app.sessionEpoch, app.sessionChanges, app.serverUrl, app.hasCredential, access.generation, access.actorId, allowed.value], clear, { flush: "sync" });
onDeactivated(clear);
onBeforeUnmount(clear);
</script>

<style scoped>
.pressure {
  min-width: 0;
  padding: 12px 0;
  border-top: 1px solid var(--app-color-border);
  color: var(--app-color-text-primary);
}

summary {
  cursor: pointer;
  font-weight: 600;
}

.pressure-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
}

.pressure-scroll {
  max-width: 100%;
  overflow-x: auto;
}

table {
  width: 100%;
  border-collapse: collapse;
  font-variant-numeric: tabular-nums;
}

th, td {
  padding: 10px;
  border-bottom: 1px solid var(--app-color-border);
  text-align: left;
  white-space: nowrap;
}

.pressure-note, th[scope="row"] {
  min-width: 9em;
  max-width: 24em;
  overflow-wrap: anywhere;
  white-space: normal;
}

p, .pressure-actions {
  color: var(--app-color-text-muted);
}

.pressure-error {
  color: var(--app-color-danger);
}
</style>
