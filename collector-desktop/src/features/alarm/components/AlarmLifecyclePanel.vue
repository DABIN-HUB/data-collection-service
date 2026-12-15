<template>
  <section class="alarm-lifecycle" aria-label="告警生命周期">
    <div class="line">
      <h2>告警生命周期</h2>
      <label>状态
        <select v-model="filter" @change="load">
          <option value="">全部</option>
          <option value="ACTIVE">活动未确认</option>
          <option value="ACKED">已确认未恢复</option>
          <option value="RECOVERED">已恢复</option>
          <option value="UNKNOWN">质量未知</option>
          <option value="SUPPRESSED">维护抑制</option>
        </select>
      </label>
      <button type="button" :disabled="busy || loading" @click="load">刷新状态</button>
      <span>{{ query.deviceId || '全部设备' }} · 最近 {{ query.hours }} 小时内触发，最多 {{ Math.min(query.limit, 200) }} 条</span>
    </div>
    <p v-if="feedback" role="status">{{ feedback }}</p>
    <p v-if="limited" class="risk" role="status">已到返回或扫描上限，仅显示本批匹配项。请缩短时间范围或指定设备后重查。</p>
    <p v-if="loading" role="status">正在核对生命周期和通知状态…</p>
    <p v-else-if="failure" class="risk" role="alert">{{ failure }}</p>
    <p v-else-if="disabled">告警历史存储未启用，无法查询历史生命周期。</p>
    <p v-else-if="!rows.length">{{ limited ? '已读取的记录中无匹配项，其余记录未核实。' : '本次查询范围内没有匹配的告警事件。' }}</p>
    <template v-else>
      <div class="scroll" role="region" aria-label="告警生命周期记录" tabindex="0">
        <table>
          <thead><tr><th>状态</th><th>设备 / 点位</th><th>级别 / 规则</th><th>触发与持续</th><th>确认</th><th>恢复</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="(item, index) in visible" :key="item.alarmId || index">
              <td>
                <strong :class="item.lifecycleState === 'RECOVERED' ? 'ok' : 'risk'">{{ labels[item.lifecycleState] }}</strong>
                <span v-if="item.qualityUnknown" class="risk">质量未知 · 未核实恢复</span>
                <span v-if="item.stateWriteRisk" class="risk">{{ writeRisks[item.stateWriteRisk] || '状态持久化未知' }}</span>
                <span v-if="item.suppressed">维护抑制中</span>
                <span v-if="item.delivery === 'SUPPRESSED'">触发时已静默</span>
                <span v-else-if="item.delivery === 'AGGREGATED' || item.delivery === 'SUMMARY'">触发时并入风暴</span>
              </td>
              <td>{{ item.deviceName || item.deviceId }}<span>{{ item.pointCode || item.pointId }}</span></td>
              <td>{{ alarmLevelText(item.level) }} · {{ item.ruleName || item.ruleId || '未命名' }}<span>{{ item.message }}</span></td>
              <td>{{ time(item.occurredAt) }}<span>持续 {{ duration(item.durationMillis) }}</span><span>最后命中 {{ time(item.lastOccurredAt) }}</span></td>
              <td>{{ item.acknowledged ? item.acknowledgedBy || '已确认' : '未确认' }}<span v-if="item.acknowledged">{{ time(item.acknowledgedAt) }}</span></td>
              <td>{{ item.recoveredAt ? time(item.recoveredAt) : item.recoverySince ? '恢复条件计时中' : '尚未恢复' }}
                <span v-if="item.lastSampleAt">末次样本 {{ time(item.lastSampleAt) }}</span>
              </td>
              <td>
                <button v-if="!item.acknowledged && access.can('ALARM_ACK')" type="button" :disabled="!actionable(item)" @click="open('ack', item)">确认告警</button>
                <button v-if="item.canMaintain && mayMaintain" type="button" :disabled="!actionable(item)" @click="open('start', item)">维护抑制</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="pages > 1" class="line">
        <button type="button" :disabled="page === 1" @click="page--">上一页</button>
        <span>{{ page }} / {{ pages }} · 共 {{ rows.length }} 条</span>
        <button type="button" :disabled="page === pages" @click="page++">下一页</button>
      </div>
    </template>
    <p v-if="noticeError" class="risk" role="alert">{{ noticeError }}</p>
    <template v-if="overview">
      <div class="line">
        <h2>维护与风暴</h2>
        <span>服务时间 {{ time(overview.serverTime) }} · 按设备统计当前分钟，普通事件超过 {{ overview.threshold }} 条合并，严重和错误单发</span>
      </div>
      <p v-if="overview.status !== 'success'" class="risk">{{ overview.status === 'disabled' ? '未启用告警状态持久化，维护不可用。' : '维护状态无法核实，通知不静默。' }}</p>
      <details :open="overview.windows.some(w => w.grouped > 0)">
        <summary>本进程通知快照（按原始事件数取前 100 台）</summary>
        <div class="scroll">
          <p v-if="!overview.windows.length">本窗口尚无告警触发或恢复事件。</p>
          <p v-for="win in overview.windows" :key="win.deviceId">
            {{ win.deviceId }} · 原始 {{ win.raw }} · 关键 {{ win.critical }} · 抑制 {{ win.suppressed }} · 聚合 {{ win.grouped }} · 摘要 {{ win.summaries }}
          </p>
        </div>
      </details>
      <details v-if="overview.status === 'success'" :open="overview.leases.some(active)">
        <summary>维护记录 · {{ overview.leases.length }} 条（按服务快照判断到期）</summary>
        <div class="scroll">
          <p v-for="lease in overview.leases" :key="lease.id">
            <strong>{{ lease.cancelledAt ? '已撤销' : active(lease) ? '抑制中' : '已到期' }}</strong>
            {{ lease.deviceId }} / {{ lease.pointId }} / {{ lease.ruleId }} · {{ lease.reason }} · {{ lease.actor }}（{{ lease.permission }}）
            {{ time(lease.createdAt) }} 至 {{ time(lease.expiresAt) }}
            <span v-if="lease.cancelledAt">{{ lease.cancelledBy }} 于 {{ time(lease.cancelledAt) }} 撤销</span>
            <button v-if="mayMaintain && active(lease)" type="button" :disabled="busy" @click="open('cancel', lease)">撤销抑制</button>
          </p>
        </div>
      </details>
    </template>
    <el-dialog :model-value="!!target" :title="target?.action === 'ack' ? '确认告警' : target?.action === 'start' ? '维护抑制' : '撤销抑制'"
      width="min(520px, 94vw)" append-to-body @close="target = null">
      <div v-if="target" class="maintenance-form">
        <strong>{{ target.deviceId }} / {{ target.pointId }} / {{ target.ruleId || '未命名规则' }}</strong>
        <span>原告警：{{ target.alarmId }}</span>
        <p v-if="target.action === 'ack'">确认只记入处理人和时间，不会恢复告警。</p>
        <p v-else-if="target.action === 'start'">仅静默此点位的该条普通规则，包括期限内再次触发及恢复。保留原始记录，不会解除告警。</p>
        <p v-else>撤销后该规则将恢复通知。原原因：{{ target.reason }}</p>
        <label v-if="target.action === 'start'">有效分钟（1–1440）<input v-model.number="minutes" type="number" min="1" max="1440" /></label>
        <label v-if="target.action !== 'cancel'">{{ target.action === 'start' ? '维护原因（必填）' : '确认说明' }}
          <input v-model="reason" :maxlength="target.action === 'start' ? 160 : 500" />
        </label>
      </div>
      <template #footer>
        <button type="button" @click="target = null">取消</button>
        <button type="button" class="primary" :disabled="!allowed" @click="submit">确认提交</button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { getAlarmLifecycles, getAlarmNotifications, updateAlarmMaintenance } from "@/api/alarm.api";
import { ApiRequestError } from "@/api/http";
import { acknowledgeAlarm } from "@/api/ops.api";
import type { AlarmQueryContext } from "@/features/alarm/utils/alarm-request-lifecycle";
import { alarmLevelText, buildAlarmAckPayload, writeRisks } from "@/features/alarm/utils/alarm-utils";
import { useAccessStore } from "@/stores/access.store";
import type { AlarmLifecycleItem, AlarmLifecycleQuery, AlarmMaintenance, AlarmNotifications } from "@/types/alarm";

const props = defineProps<{ query: AlarmQueryContext; refresh: number }>();
const emit = defineEmits<{ acknowledged: [] }>();
const access = useAccessStore();
const labels = { ACTIVE: "活动", ACKED: "已确认 · 仍活动", RECOVERED: "已恢复" };
const filter = ref<AlarmLifecycleQuery["state"] | "">("");
const rows = shallowRef<AlarmLifecycleItem[]>([]);
const overview = shallowRef<AlarmNotifications | null>(null);
const page = ref(1);
const pages = computed(() => Math.ceil(rows.value.length / 20));
const visible = computed(() => rows.value.slice((page.value - 1) * 20, page.value * 20));
const loading = ref(false);
const busy = ref(false);
const disabled = ref(false);
const limited = ref(false);
const failure = ref("");
const noticeError = ref("");
const feedback = ref("");
const reason = ref("");
const minutes = ref(30);
const mayMaintain = computed(() => access.can("ALARM_ACK") && access.can("CONFIG_MANAGE") && access.can("VIEW")
  && overview.value?.status === "success" && !!overview.value.revision);
let generation = 0;
let disposed = false;
interface ActionTarget {
  action: "ack" | "start" | "cancel";
  alarmId: string;
  deviceId: string;
  pointId: string;
  ruleId: string;
  reason: string;
  cancelId: string;
  revision: string;
  ticket: number;
}
const target = shallowRef<ActionTarget | null>(null);
const allowed = computed(() => {
  const t = target.value;
  if (!t || busy.value || loading.value || t.ticket !== generation || !access.can("ALARM_ACK") || !access.can("VIEW")) return false;
  if (t.action === "ack") return true;
  return mayMaintain.value && overview.value?.revision === t.revision && (t.action === "cancel"
    || (!!reason.value.trim() && Number.isInteger(minutes.value) && minutes.value >= 1 && minutes.value <= 1440));
});
function time(value?: number) {
  return value && value > 0 ? new Date(value).toLocaleString() : "—";
}
function duration(value?: number) {
  return value == null ? "未知" : `${Math.floor(value / 60000)} 分 ${Math.floor(value / 1000) % 60} 秒`;
}
function active(lease: AlarmMaintenance) {
  const now = overview.value?.serverTime;
  return !!now && !lease.cancelledAt && lease.createdAt <= now && now < lease.expiresAt;
}
function actionable(item: AlarmLifecycleItem) {
  return !busy.value && !loading.value && !!item.deviceId && !!item.pointId && !!item.alarmId
    && rows.value.filter(row => row.alarmId === item.alarmId).length === 1;
}
function open(action: ActionTarget["action"], item: AlarmLifecycleItem | AlarmMaintenance) {
  if (busy.value || loading.value || !item.deviceId || !item.pointId || !item.alarmId) return;
  if ("id" in item) {
    if (!active(item) || !overview.value?.leases.includes(item) || action !== "cancel") return;
  } else if (!actionable(item) || !rows.value.includes(item) || (action === "start" && !item.canMaintain)) return;
  target.value = { action, ticket: generation, deviceId: item.deviceId, pointId: item.pointId, ruleId: item.ruleId || "",
    alarmId: item.alarmId, revision: overview.value?.revision || "", cancelId: "id" in item ? item.id : "",
    reason: "reason" in item ? item.reason : "" };
  reason.value = "";
  minutes.value = 30;
}
async function load() {
  const ticket = ++generation;
  target.value = null;
  page.value = 1;
  loading.value = true;
  disabled.value = limited.value = false;
  failure.value = noticeError.value = "";
  rows.value = [];
  overview.value = null;
  const { deviceId, level, hours, keyword, limit } = props.query;
  const endTs = props.query.endTs ?? Date.now();
  const [history, notices] = await Promise.allSettled([
    getAlarmLifecycles({ deviceId: deviceId || undefined, level: level || undefined, state: filter.value || undefined,
      startTs: endTs - hours * 3600000, endTs, limit: Math.min(limit, 200) }),
    getAlarmNotifications(deviceId || undefined)
  ]);
  if (ticket !== generation || disposed || !access.can("VIEW")) return;
  loading.value = false;
  if (history.status === "fulfilled" && history.value?.status === "disabled") disabled.value = true;
  else if (history.status === "fulfilled" && history.value?.status === "success" && Array.isArray(history.value.items)
    && history.value.count === history.value.items.length && history.value.items.every(item => item && Object.hasOwn(labels, item.lifecycleState)
      && (!deviceId || item.deviceId === deviceId) && typeof item.acknowledged === "boolean"
      && typeof item.qualityUnknown === "boolean" && typeof item.suppressed === "boolean")) {
    limited.value = history.value.limitReached === true || history.value.count >= Math.min(limit, 200);
    rows.value = history.value.items.filter(item => !keyword || [item.ruleId, item.pointCode]
      .some(value => typeof value === "string" && value.toLowerCase().includes(keyword.toLowerCase())));
  } else failure.value = "生命周期读取失败，请核对服务、历史存储与权限。";
  if (notices.status === "fulfilled" && ["success", "disabled", "unavailable"].includes(notices.value?.status)
    && Number.isFinite(notices.value.serverTime) && Array.isArray(notices.value.windows) && Array.isArray(notices.value.leases)
    && notices.value.windows.every(w => w && (!deviceId || w.deviceId === deviceId))
    && notices.value.leases.every(l => l && !!l.id && (!deviceId || l.deviceId === deviceId))) overview.value = notices.value;
  else noticeError.value = "维护及风暴状态无法读取，请刷新核对。";
}
async function submit() {
  const t = target.value;
  if (!t || !allowed.value || t.ticket !== generation || !access.can("VIEW") || disposed) return;
  busy.value = true;
  const note = reason.value.trim();
  const durationMinutes = minutes.value;
  target.value = null;
  feedback.value = "";
  try {
    if (t.action === "ack") {
      const ack = await acknowledgeAlarm(t.alarmId, buildAlarmAckPayload(note, t.alarmId));
      if (ack?.alarmId !== t.alarmId || !ack.acknowledgedAt) throw new Error("回执不匹配");
    } else {
      const result = await updateAlarmMaintenance(t.action === "cancel" ? { revision: t.revision, cancelId: t.cancelId }
        : { revision: t.revision, alarmId: t.alarmId, deviceId: t.deviceId, pointId: t.pointId,
          ruleId: t.ruleId, reason: note, minutes: durationMinutes });
      if (result?.alarmId !== t.alarmId || result.deviceId !== t.deviceId || result.pointId !== t.pointId || result.ruleId !== t.ruleId
        || (t.action === "cancel" ? result.id !== t.cancelId || !result.cancelledAt : !result.id || !result.expiresAt)) throw new Error("回执不匹配");
    }
    if (t.ticket !== generation || disposed) return;
    feedback.value = `${t.deviceId} / ${t.pointId} · ${t.action === "ack" ? "已确认，未改变恢复状态" : "维护状态已更新"}`;
    if (t.action === "ack") emit("acknowledged");
  } catch (error) {
    if (t.ticket !== generation || disposed) return;
    feedback.value = error instanceof ApiRequestError && error.httpStatus === 409
      ? "维护版本或目标已变化，请重新核对。" : "未取得有效回执，请核对回读结果，不要重复提交。";
  } finally {
    if (!disposed) {
      busy.value = false;
      if (t.ticket === generation && access.can("VIEW")) void load();
    }
  }
}
watch(() => props.refresh, () => { feedback.value = ""; void load(); }, { immediate: true });
watch(() => access.generation, () => {
  generation++;
  loading.value = limited.value = disabled.value = false;
  feedback.value = noticeError.value = failure.value = reason.value = "";
  target.value = overview.value = null;
  rows.value = [];
}, { flush: "sync" });
onBeforeUnmount(() => { disposed = true; generation++; });
</script>

<style scoped>
.alarm-lifecycle {
  display: grid;
  min-width: 0;
  padding: 14px;
  gap: 10px;
  background: var(--console-panel);
  border-radius: var(--app-radius-md);
  overflow-wrap: anywhere;
}
.line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
h2 {
  margin: 0;
  font-size: var(--app-font-size-section);
}
span, p, summary { color: var(--console-text-secondary); }
p { margin: 6px 0; }
summary { cursor: pointer; }
.scroll {
  overflow: auto;
  max-height: 360px;
}
table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
}
th, td {
  min-width: 120px;
  padding: 10px;
  border-bottom: 1px solid var(--console-border-soft);
}
th {
  position: sticky;
  top: 0;
  background: var(--app-color-bg-soft);
}
td span { display: block; }
td button { margin: 3px; }
.risk { color: var(--console-warning); }
.ok { color: var(--console-success); }
.maintenance-form, .maintenance-form label {
  display: grid;
  gap: 10px;
  overflow-wrap: anywhere;
}
.maintenance-form input {
  width: 100%;
  min-width: 0;
}
</style>
