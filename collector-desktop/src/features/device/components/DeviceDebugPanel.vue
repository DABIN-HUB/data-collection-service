<template>
  <section class="device-debug" :aria-label="connectionOnly ? '连接草稿检查' : '通信检查与只读试读'">
    <header class="debug-line">
      <strong>{{ connectionOnly ? '连接草稿检查' : '通信检查与试读' }}</strong>
      <span class="muted">仅本次草稿 · 不保存、不启动采集</span>
    </header>
    <div v-if="!allowed" class="debug-line">
      <span role="status">{{ access.error || (disabled ? '当前草稿暂不可操作。' : '需要设备调试权限和管理员指定的独立目标。') }}</span>
      <el-button :loading="access.loading" :disabled="disabled" @click="access.refresh()">核对权限</el-button>
    </div>
    <p v-else-if="!context.target" role="alert" class="warning">{{ context.reason }}</p>
    <template v-else>
      <div class="debug-line target">
        <code>{{ targetDeviceId }}</code><span>{{ context.target.endpoint }}</span>
        <el-button :disabled="locked" @click="submit('CHECK')">校验参数</el-button>
      </div>
      <div class="debug-line">
        <el-checkbox v-model="confirmed" :disabled="locked">确认仅访问以上已授权、非独占目标</el-checkbox>
        <el-button :disabled="!ready" @click="submit('CONNECT')">测试连接</el-button>
      </div>
      <p class="muted">{{ protocolHint }} <template v-if="!connectionOnly">每批最多 {{ batchSize }} 点，</template>20 秒截止；取消不打断已开始的操作。</p>
      <div v-if="canBrowse" class="debug-line">
        <el-input v-model="rootNode" :disabled="locked" maxlength="160" aria-label="授权浏览起点" placeholder="输入授权的起始节点标识" />
        <el-button :disabled="!ready || !rootNode.trim()" @click="submit('BROWSE')">浏览一级节点</el-button>
      </div>
      <div v-if="!connectionOnly && points.length" class="debug-line">
        <el-select v-model="chosen" multiple filterable collapse-tags clearable :multiple-limit="selectionLimit" :disabled="locked"
          aria-label="选择只读试读点" placeholder="选择一个或多个可读点位" :filter-method="filterPoints" @visible-change="resetFilter">
          <el-option v-for="option in options" :key="option.id" :label="option.label" :value="option.id" />
        </el-select>
        <el-button :disabled="locked || !allReadable" @click="chooseAll">全选可读点（{{ readable.length }}）</el-button>
        <el-button type="primary" :disabled="!ready || !chosen.length" @click="submit('READ')">试读所选（{{ chosen.length }}）</el-button>
      </div>
      <p v-if="points.length && readable.length !== points.length" class="muted">只写、身份重复、归属或读取权限不明确的行不参与试读。</p>
      <p v-if="readable.length > batchSize" class="muted">
        每轮最多 {{ selectionLimit }} 点。{{ readable.length > selectionLimit ? '点表较大，请分轮选择。' : '' }}
        {{ chosen.length ? `本轮 ${Math.ceil(chosen.length / batchSize)} 批，逐批核权，5 分钟后不再发起新批。` : '' }}
        下拉框显示前 100 个匹配项，可按点名、地址或标识搜索。
      </p>
      <div v-if="locked || error" class="debug-line">
        <span v-if="submitting" role="status">正在提交，请稍候…</span>
        <span v-if="error" role="alert" class="warning">{{ error }}</span>
        <el-button v-if="busy || between" :disabled="cancelling || stopping" @click="cancelRemaining">取消后续操作</el-button>
        <el-button v-if="busy && error" :disabled="cancelling" @click="poll(false)">重新查询</el-button>
      </div>
      <template v-if="result">
        <div class="debug-line receipt" role="status" aria-live="polite">
          <strong>{{ result.total ? '当前批：' : '' }}{{ stateLabels[result.state] }}</strong>
          <span>{{ result.message }}</span>
          <span v-if="result.total">第 {{ batchNumber }} 批 · 本批已处理 {{ result.completed }} / {{ result.total }}</span>
          <span>{{ result.elapsedMs }} 毫秒</span>
          <span v-if="result.evidence">{{ evidenceLabels[result.evidence] }}</span>
          <span>{{ cleanupLabels[result.cleanup] }}</span>
        </div>
        <div v-if="allRows.length" class="debug-line" role="status">
          <span>本轮已结算 {{ settled }} / {{ allRows.length }} 点，读取成功 {{ successful }} 点</span>
          <span v-if="between">{{ stopping ? '已停止后续批次' : '等待下一批' }}</span>
          <progress :max="allRows.length" :value="settled" aria-label="整轮试读进度" />
        </div>
        <template v-if="result.action === 'BROWSE' && result.state === 'COMPLETE'">
          <p class="muted">仅显示首批 16 个引用中已获读授权的节点，不代表完整目录。</p>
        <p v-if="!result.nodes.length">本页未发现可展示的已授权节点。</p>
        <div v-for="node in result.browsePoints" :key="node.pointId" class="debug-line">
          <code>{{ node.address }}</code>
          <span>{{ node.pointId }} · 授权类型 {{ node.dataType }}</span>
          <span v-if="browseConflict(node)" class="muted">{{ browseConflict(node) }}</span>
          <el-button v-else :disabled="locked || !allowed" @click="add(node)">{{ fixedPoints ? '核对模板地址' : '加入只读草稿' }}</el-button>
        </div>
        </template>
        <template v-if="allRows.length">
          <div class="debug-line">
            <el-checkbox v-model="exceptionsOnly">仅看异常</el-checkbox>
            <el-button :disabled="locked || !failed.length" @click="chooseFailures">重选异常点（{{ failed.length }}）</el-button>
          </div>
          <div class="debug-table" tabindex="0" role="region" aria-label="逐点试读结果">
            <table>
              <thead><tr><th>点位 / 地址</th><th>类型</th><th>原值</th><th>工程值</th><th>质量 / 来源</th><th>时间 / 耗时</th><th>结果 / 原因</th><th>操作</th></tr></thead>
              <tbody>
                <tr v-for="row in visible" :key="row.pointId">
                  <td>{{ row.pointId }}<br /><code>{{ submitted.get(row.pointId)?.address }}</code></td>
                  <td>{{ submitted.get(row.pointId)?.dataType }}<br />字节序 {{ context.target.options.byteOrder || '不可核验' }}<br />比例 {{ submitted.get(row.pointId)?.scalingFactor ?? '未提供' }} · 偏移 {{ submitted.get(row.pointId)?.offset ?? '未提供' }} · 精度 {{ submitted.get(row.pointId)?.precision ?? '未指定' }}</td>
                  <td>{{ row.raw ?? '—' }}</td>
                  <td>{{ row.engineering ?? '—' }} {{ submitted.get(row.pointId)?.unit }}</td>
                  <td>{{ row.quality ? qualityLabels[row.quality] : '—' }}<br />{{ row.source ? sourceLabels[row.source] : '—' }}</td>
                  <td>源：{{ time(row.sourceAt) }}<br />接收：{{ time(row.receivedAt) }}<br />{{ row.elapsedMs }} 毫秒</td>
                  <td :class="{ warning: abnormal(row) }">{{ rowLabels[row.status] }}<br />{{ row.reason }}</td>
                  <td>
                    <el-button link type="primary" @click="locate(row.pointId)">定位</el-button>
                    <el-button link type="primary" :disabled="locked || row.status !== 'SUCCESS'" @click="preview(row)">现场预核</el-button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-if="exceptionsOnly && !visible.length" class="muted">当前没有已返回的异常行。</p>
          <FieldCheckForm v-if="sample" :key="sample.pointId" :sample="sample" preview @close="sample = undefined" />
        </template>
      </template>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from "vue";
import { ApiRequestError } from "@/api/http";
import { debugPoint, debugTarget, deviceDebug, type BrowsePoint, type DebugAddition, type DebugAction, type DebugDevice, type DebugPoint,
  type DebugRow, type DebugSnapshot, type DebugTarget, type DebugTicket } from "@/api/device-debug.api";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";
import FieldCheckForm from "@/features/acceptance/FieldCheckForm.vue";
import type { FieldSample } from "@/features/acceptance/field-check";
import type { DataPoint } from "@/types/point";
import type { ProtocolSchema } from "@/types/protocol";

const props = defineProps<{
  device: DebugDevice;
  schema: ProtocolSchema | null;
  connection: Record<string, unknown>;
  points: readonly DataPoint[];
  targetDeviceId: string;
  draftId: string;
  disabled?: boolean;
  connectionOnly?: boolean;
  fixedPoints?: boolean;
  current?: () => boolean;
}>();
const emit = defineEmits<{
  locate: [context: { deviceId: string; draftId: string; pointId: string }];
  add: [context: DebugAddition];
}>();

const stateLabels = { VALIDATED: "校验通过", QUEUED: "等待执行", CONNECTING: "连接中", READING: "读取中", CLOSING: "清理中",
  COMPLETE: "已结束", PARTIAL: "部分完成", FAILED: "失败", TIMEOUT: "超时", CANCELLED: "已取消" };
const evidenceLabels = { TRANSPORT_ONLY: "仅传输可达", SESSION: "协议会话已建立", SUBSCRIBED: "已确认订阅",
  HTTP_RESPONSE: "已收到 HTTP 响应", READ_RESPONSE: "已收到读取响应" };
const cleanupLabels = { NOT_OPENED: "未建会话", PENDING: "待清理", CLOSE_RETURNED: "关闭调用已返回", UNCONFIRMED: "清理未确认" };
const rowLabels = { PENDING: "等待", SUCCESS: "已读取", READ_FAILED: "读取失败", CONVERSION_FAILED: "转换失败",
  UNEVALUATED: "未评估", TIMEOUT: "超时", NOT_EXECUTED: "未执行", CANCELLED: "已取消" };
const qualityLabels = { GOOD: "正常", BAD: "坏质量", UNCERTAIN: "不确定", UNKNOWN: "未提供" };
const sourceLabels = { RESPONSE: "协议响应", EVENT: "订阅消息", RETAINED: "保留消息", JSON_FIELD: "响应字段" };
const access = useAccessStore();
const app = useAppStore();
const allowed = computed(() => !props.disabled && access.can("DEVICE_DEBUG") && (!props.current || props.current()));
function isolation(key: string) {
  if (!props.schema || props.schema.protocol !== props.device.protocolType) return undefined;
  const entries = props.schema.capabilityMatrix?.entries;
  if (!Array.isArray(entries)) return undefined;
  const matches = entries.filter(entry => entry?.key === key);
  return matches.length === 1 ? matches[0] : undefined;
}
const isolatedRead = computed(() => isolation("isolatedRead"));
const protocolHint = computed(() => isolatedRead.value?.detail);
const canBrowse = computed(() => !props.connectionOnly && isolation("isolatedBrowse")?.state === "RUNTIME_DEPENDENT");
const context = computed<{ target: DebugTarget | null; reason: string }>(() => {
  try {
    if (isolatedRead.value?.state !== "RUNTIME_DEPENDENT") {
      return { target: null, reason: protocolHint.value || "无法核实当前协议的隔离试读能力，请刷新协议配置。" };
    }
    return { target: debugTarget(props.device, props.connection, props.targetDeviceId, props.draftId), reason: "" };
  } catch (cause) {
    return { target: null, reason: cause instanceof Error ? cause.message : "请核对连接草稿。" };
  }
});
const readable = computed(() => {
  const seen = new Set<string>();
  const duplicates = new Set<string>();
  for (const { pointId } of props.points) if (pointId) {
    if (seen.has(pointId)) duplicates.add(pointId);
    seen.add(pointId);
  }
  return props.points.flatMap(point => {
    const id = point.pointId;
    if (!id || duplicates.has(id) || (point.readWrite !== "R" && point.readWrite !== "RW")
      || (point.deviceId && point.deviceId !== props.targetDeviceId)) return [];
    return [{ id, point, label: [point.pointName, id, point.address].filter(Boolean).join(" · ") }];
  });
});
const search = ref("");
const options = computed(() => readable.value.filter(item => item.label.toLowerCase().includes(search.value)).slice(0, 100));
const filterPoints = (text: string) => { search.value = text.trim().toLowerCase(); };
function resetFilter(open: boolean) { if (!open) search.value = ""; }
const batchSize = computed(() => {
  const limit = props.schema?.capabilityMatrix?.batchPolicy?.maxBatchSize;
  return limit && Number.isSafeInteger(limit) && limit > 0 ? Math.min(16, limit) : 1;
});
const selectionLimit = computed(() => batchSize.value * 8);
const allReadable = computed(() => readable.value.length > 0 && readable.value.length <= selectionLimit.value);
const chosen = ref<string[]>([]);
const rootNode = ref("");
const confirmed = ref(false);
const submitting = ref(false);
const cancelling = ref(false);
const error = ref("");
const exceptionsOnly = ref(false);
const result = shallowRef<DebugSnapshot>();
const submitted = shallowRef(new Map<string, DebugPoint>());
const sample = shallowRef<FieldSample>();
function preview(row: DebugRow) {
  const point = submitted.value.get(row.pointId);
  if (!point || !allowed.value || locked.value || !allRows.value.includes(row)) return;
  sample.value = { pointId: row.pointId, address: point.address, dataType: point.dataType,
    byteOrder: context.value.target?.options.byteOrder ?? "", precision: point.precision, scale: point.scalingFactor, offset: point.offset,
    unit: point.unit ?? "", raw: row.raw ?? "", engineering: row.engineering ?? "", sampleAt: row.sourceAt ?? row.receivedAt ?? undefined,
    usable: row.status === "SUCCESS" && row.quality === "GOOD" && !!row.source && row.source !== "RETAINED" };
}
const busy = computed(() => !!result.value && ["QUEUED", "CONNECTING", "READING", "CLOSING"].includes(result.value.state));
// 已结算批次、当前票据、尚未下发的点分开保存；不把最后一批的回执当作整表结果。
const preceding = shallowRef<DebugRow[]>([]);
const remaining = shallowRef<DebugPoint[]>([]);
const tail = shallowRef<DebugRow[]>([]);
const between = ref(false);
const stopping = ref(false);
const batchNumber = ref(1);
let activeIds = new Set<string>();
let roundDeadline = 0;
let roundConfirmed = false;
const allRows = computed(() => [...preceding.value, ...(result.value?.rows ?? []), ...tail.value]);
const settled = computed(() => allRows.value.filter(row => row.status !== "PENDING").length);
const successful = computed(() => allRows.value.filter(row => row.status === "SUCCESS").length);
const locked = computed(() => between.value || busy.value || submitting.value || cancelling.value);
const ready = computed(() => !locked.value && allowed.value && confirmed.value && !!context.value.target);
const abnormal = (row: DebugRow) => row.status !== "SUCCESS" && row.status !== "PENDING";
const failed = computed(() => allRows.value.filter(abnormal));
const visible = computed(() => exceptionsOnly.value ? failed.value : allRows.value);
const time = (stamp?: number | null) => stamp == null ? "—" : new Date(stamp).toLocaleString("zh-CN", { hour12: false });
function chooseAll() { if (allReadable.value) chosen.value = readable.value.map(item => item.id); }
function chooseFailures() { chosen.value = failed.value.map(row => row.pointId); }

let epoch = 0;
let query = 0;
let timer: ReturnType<typeof setTimeout> | undefined;
let pollUntil = 0;
// 只向提交时的同一服务和授权主体撤销原票据，不用变化后的表单重建请求。
function captureOwner() {
  return { server: app.serverUrl, session: app.sessionEpoch, generation: access.generation };
}
let taskOwner: ReturnType<typeof captureOwner> | undefined;
function releaseTask(origin: ReturnType<typeof captureOwner>, ticket: DebugTicket) {
  if (app.sessionChanges || app.sessionEpoch !== origin.session || app.serverUrl !== origin.server
    || access.generation !== origin.generation || !access.can("DEVICE_DEBUG")) return;
  // 离页不接收清理回执；通信失败时由服务端截止时间接管，不重试、不影响新面板。
  void deviceDebug.cancel(ticket).catch(() => undefined);
}
function valid(owner: number) { return epoch === owner && allowed.value; }
function invalidate() {
  const pending = busy.value && !cancelling.value ? result.value?.ticket : undefined;
  const origin = taskOwner;
  taskOwner = undefined;
  epoch++;
  query++;
  clearTimeout(timer);
  confirmed.value = false;
  chosen.value = [];
  rootNode.value = "";
  search.value = "";
  result.value = undefined;
  submitted.value = new Map();
  preceding.value = [];
  remaining.value = [];
  tail.value = [];
  activeIds = new Set();
  roundConfirmed = false;
  stopping.value = between.value = false;
  sample.value = undefined;
  submitting.value = false;
  cancelling.value = false;
  error.value = "";
  exceptionsOnly.value = false;
  if (origin && pending) releaseTask(origin, pending);
}
watch([() => props.device, () => props.connection, () => props.points, () => props.targetDeviceId,
  () => props.schema, () => props.draftId, () => app.serverUrl, () => app.sessionEpoch, () => access.generation, allowed], invalidate, { deep: true, flush: "sync" });
watch([chosen, rootNode], () => { confirmed.value = false; }, { deep: true, flush: "sync" });
watch(rootNode, () => {
  if (result.value?.action === "BROWSE" && !locked.value) result.value = undefined;
}, { flush: "sync" });
onBeforeUnmount(invalidate);
onDeactivated(invalidate);

function validBrowse(next: DebugSnapshot) {
  const nodes = next.browsePoints ?? [];
  if (!Array.isArray(nodes) || nodes.length !== next.nodes.length) return false;
  if (!nodes.length) return true;
  // 老服务只给地址、或在关闭前返回结果，均不得按默认类型另造身份。
  if (next.action !== "BROWSE" || next.state !== "COMPLETE" || next.cleanup !== "CLOSE_RETURNED"
    || context.value.target?.protocol !== "OPC_UA" || new Set(next.nodes).size !== nodes.length) return false;
  const seen = new Set<string>();
  for (const [index, node] of nodes.entries()) {
    if (!node || typeof node.pointId !== "string" || !/^[A-Za-z0-9_.:-]{1,96}$/.test(node.pointId) || seen.has(node.pointId)
      || typeof node.address !== "string" || !node.address || node.address !== node.address.trim() || node.address.length > 160
      || node.address !== next.nodes[index] || !props.schema?.dataTypes?.includes(node.dataType)
      || !node.options || typeof node.options !== "object" || Array.isArray(node.options) || Object.keys(node.options).length) return false;
    seen.add(node.pointId);
  }
  return true;
}

function validate(next: DebugSnapshot, action: DebugAction, ticket?: DebugTicket) {
  if (!next?.ticket?.taskId || next.ticket.deviceId !== props.targetDeviceId || next.ticket.draftId !== props.draftId
    || next.action !== action || (ticket && next.ticket.taskId !== ticket.taskId) || !Object.hasOwn(stateLabels, next.state)
    || !Object.hasOwn(cleanupLabels, next.cleanup) || !Number.isInteger(next.completed)
    || next.completed < 0 || next.completed > next.total || !Array.isArray(next.rows) || !Array.isArray(next.nodes) || next.nodes.length > 16
    || !validBrowse(next)
    || next.rows.length !== activeIds.size || next.total !== next.rows.length
    || new Set(next.rows.map(row => row.pointId)).size !== next.rows.length
    || next.rows.some(row => !activeIds.has(row.pointId) || !Object.hasOwn(rowLabels, row.status))) {
    throw new Error("任务响应与本次草稿不符。");
  }
}

function accept(next: DebugSnapshot, action: DebugAction, ticket?: DebugTicket) {
  validate(next, action, ticket);
  result.value = next;
  error.value = "";
  if (busy.value) {
    if (performance.now() < pollUntil) timer = setTimeout(() => { void poll(false); }, 650);
    else {
      error.value = "任务结束或清理状态未确认，已停止自动查询。";
      endTail("NOT_EXECUTED", "前批清理未确认，未下发。");
    }
  } else if (remaining.value.length) {
    if (stopping.value || next.state === "CANCELLED") endTail("CANCELLED", "已取消，未下发。");
    else if (next.cleanup !== "CLOSE_RETURNED" || !["COMPLETE", "PARTIAL"].includes(next.state)
      || next.rows.some(row => ["PENDING", "TIMEOUT", "NOT_EXECUTED", "CANCELLED"].includes(row.status))) {
      endTail("NOT_EXECUTED", "前批中断或清理未确认，未下发。");
    } else {
      between.value = true;
      const owner = epoch;
      timer = setTimeout(() => { void nextBatch(owner); }, 1200);
    }
  }
}

function endTail(status: DebugRow["status"], reason: string, uncertain = 0) {
  tail.value = remaining.value.map(({ pointId }, index) => ({ pointId, elapsedMs: 0,
    status: index < uncertain ? "UNEVALUATED" : status, reason: index < uncertain ? "本批受理状态不明，请勿直接重试。" : reason }));
  remaining.value = [];
  between.value = false;
}

function cancelRemaining() {
  stopping.value = true;
  if (busy.value) void poll(true);
  else if (between.value && !submitting.value) {
    clearTimeout(timer);
    endTail("CANCELLED", "已取消，未下发。");
  }
}

async function nextBatch(owner: number) {
  const target = context.value.target;
  const previous = result.value;
  if (!valid(owner) || !between.value || !target || !previous) return;
  const group = remaining.value.slice(0, batchSize.value);
  let sent = false;
  submitting.value = true;
  try {
    await access.recheck();
    if (!valid(owner)) return;
    if (context.value.target !== target) return endTail("NOT_EXECUTED", "目标已变化，未下发。");
    if (stopping.value) return endTail("CANCELLED", "已取消，未下发。");
    if (performance.now() >= roundDeadline) return endTail("NOT_EXECUTED", "超过整轮发起期限，未下发。");
    const origin = captureOwner();
    sent = true;
    const next = await deviceDebug.submit(target, "READ", group, roundConfirmed);
    if (!valid(owner)) {
      if (next?.action === "READ" && next.ticket?.taskId && next.ticket.deviceId === target.deviceId
        && next.ticket.draftId === target.draftId) releaseTask(origin, next.ticket);
      return;
    }
    activeIds = new Set(group.map(item => item.pointId));
    validate(next, "READ");
    taskOwner = origin;
    preceding.value = [...preceding.value, ...previous.rows];
    batchNumber.value++;
    between.value = false;
    remaining.value = remaining.value.slice(group.length);
    tail.value = tail.value.slice(group.length);
    pollUntil = performance.now() + 30000;
    accept(next, "READ");
    if (stopping.value && busy.value) void poll(true);
  } catch (cause) {
    if (!valid(owner)) return;
    const denied = cause instanceof ApiRequestError && cause.code === 400;
    endTail("NOT_EXECUTED", "本轮已中止，未下发。", sent && !denied ? group.length : 0);
    error.value = denied ? cause.message : "后续批次未能确认，已保留此前结果，请核对目标。";
  } finally {
    if (owner === epoch) submitting.value = false;
  }
}

async function submit(action: DebugAction) {
  const target = context.value.target;
  if (!target || locked.value || !allowed.value || (action !== "CHECK" && !ready.value)) return;
  if (props.connectionOnly && action !== "CHECK" && action !== "CONNECT") return;
  if (action === "BROWSE" && !canBrowse.value) return;
  const points: DebugPoint[] = [];
  if (action === "READ") {
    try {
      if (!chosen.value.length || chosen.value.length > selectionLimit.value || new Set(chosen.value).size !== chosen.value.length) return;
      for (const id of chosen.value) {
        const item = readable.value.find(option => option.id === id);
        if (!item) throw new Error("所选点已变化，请重新选择。");
        points.push(debugPoint(item.point, target));
      }
    } catch (cause) {
      error.value = cause instanceof Error ? cause.message : "请核对点位。";
      return;
    }
  }
  const node = action === "BROWSE" ? rootNode.value : undefined;
  const consent = confirmed.value;
  sample.value = undefined;
  const owner = ++epoch;
  submitting.value = true;
  confirmed.value = false;
  error.value = "";
  try {
    await access.recheck();
    if (!valid(owner) || context.value.target !== target) return;
    const origin = captureOwner();
    const group = points.slice(0, batchSize.value);
    const started = performance.now();
    const next = await deviceDebug.submit(target, action, group, consent, node);
    if (!valid(owner)) {
      if (action !== "CHECK" && next?.action === action && next.ticket?.taskId
        && next.ticket.deviceId === target.deviceId && next.ticket.draftId === target.draftId) {
        releaseTask(origin, next.ticket);
      }
      return;
    }
    activeIds = new Set(group.map(point => point.pointId));
    validate(next, action);
    taskOwner = origin;
    submitted.value = new Map(points.map(point => [point.pointId, point]));
    preceding.value = [];
    remaining.value = points.slice(group.length);
    tail.value = remaining.value.map(({ pointId }) => ({ pointId, status: "PENDING", elapsedMs: 0, reason: "等待分批下发" }));
    batchNumber.value = 1;
    stopping.value = false;
    roundConfirmed = consent;
    roundDeadline = started + 300000;
    exceptionsOnly.value = false;
    pollUntil = performance.now() + 30000;
    accept(next, action);
  } catch (cause) {
    if (!valid(owner)) return;
    const detail = cause instanceof ApiRequestError && cause.code === 400 ? cause.message : "受理状态未确认，请勿自动重试。";
    error.value = result.value ? `${detail} 下方保留的是上次结果。` : detail;
  } finally {
    if (owner === epoch) submitting.value = false;
  }
}

async function poll(cancel: boolean) {
  const previous = result.value;
  if (!previous || !allowed.value || !busy.value || cancelling.value) return;
  clearTimeout(timer);
  const owner = epoch;
  const turn = ++query;
  cancelling.value = cancel;
  try {
    const next = await (cancel ? deviceDebug.cancel(previous.ticket) : deviceDebug.progress(previous.ticket));
    if (valid(owner) && turn === query) accept(next, previous.action, previous.ticket);
  } catch (cause) {
    if (!valid(owner) || turn !== query) return;
    error.value = "任务进度或取消结果未确认，显示上次回执。请重新查询，不要重复提交。";
    endTail(stopping.value ? "CANCELLED" : "NOT_EXECUTED", "前批进度未确认，未下发。");
    if (cause instanceof ApiRequestError && cause.code === 400) {
      error.value = "任务已过期或不可访问，未完成行不代表已读取。";
      result.value = { ...previous, state: "FAILED", message: error.value, cleanup: "UNCONFIRMED",
        rows: previous.rows.map(row => row.status === "PENDING" ? { ...row, status: "UNEVALUATED", reason: error.value } : row) };
    }
  } finally {
    if (owner === epoch && turn === query) cancelling.value = false;
  }
}
function locate(pointId: string) {
  if (allowed.value && result.value && submitted.value.has(pointId)) {
    emit("locate", { deviceId: props.targetDeviceId, draftId: props.draftId, pointId });
  }
}
function browseConflict(node: BrowsePoint) {
  const matching = props.points.filter(row => row.pointId === node.pointId);
  if (props.fixedPoints) {
    if (matching.length !== 1 || matching[0].dataType !== node.dataType || !["R", "RW"].includes(matching[0].readWrite ?? "")) {
      return "模板身份固定，未匹配同标识、同类型的可读点。";
    }
  } else if (matching.length) return "此标识已在草稿中，请核对原行。";
  return props.points.some(row => [row.address, row.additionalConfig?.nodeId, row.additionalConfig?.id].includes(node.address))
    ? "此地址已在草稿中。" : "";
}
function add(node: BrowsePoint) {
  const snapshot = result.value;
  if (!allowed.value || locked.value || !snapshot || !snapshot.browsePoints?.includes(node)
    || !validBrowse(snapshot) || browseConflict(node) || snapshot.ticket.deviceId !== props.targetDeviceId
    || snapshot.ticket.draftId !== props.draftId) return;
  emit("add", { deviceId: snapshot.ticket.deviceId, draftId: snapshot.ticket.draftId, pointId: node.pointId,
    dataType: node.dataType, address: node.address, options: { ...node.options } });
}
</script>

<style scoped>
.device-debug {
  display: grid;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
  padding-block: 16px;
  color: var(--el-text-color-primary);
  font-size: 14px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.debug-line {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 16px;
  align-items: center;
}

.debug-line :is(.el-input, .el-select) {
  flex: 1 1 240px;
  min-width: 0;
}

.device-debug p { margin: 0; }
.device-debug .el-button { margin: 0; }
.device-debug .el-checkbox {
  height: auto;
  white-space: normal;
}
.muted { color: var(--el-text-color-regular); }
.warning { color: var(--el-color-danger); }
.target {
  padding-block: 8px;
  border-block: 1px solid var(--el-border-color-lighter);
}
.receipt {
  background: var(--el-fill-color-light);
  padding: 10px 12px;
}
.device-debug progress {
  width: 100%;
  accent-color: var(--el-color-primary);
}
.debug-table {
  max-height: 340px;
  overflow: auto;
}
.debug-table table {
  width: 100%;
  min-width: 850px;
  border-collapse: collapse;
  font-variant-numeric: tabular-nums;
}
.debug-table :is(th, td) {
  max-width: 210px;
  padding: 8px;
  border-bottom: 1px solid var(--el-border-color-lighter);
  text-align: left;
}
.debug-table th {
  position: sticky;
  top: 0;
  background: var(--el-bg-color);
}
</style>
