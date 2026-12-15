<template>
  <section class="monitor-panel alarm-workbench">
    <div class="panel-toolbar">
      <div class="table-actions alarm-filter-bar">
        <el-select v-model="level" placeholder="级别" clearable class="mini-filter">
          <el-option label="严重" value="CRITICAL" />
          <el-option label="重要" value="MAJOR" />
          <el-option label="一般" value="MINOR" />
          <el-option label="提醒" value="WARNING" />
        </el-select>
        <el-select v-model="statusFilter" placeholder="状态" clearable class="mini-filter">
          <el-option label="告警中" value="ACTIVE" />
          <el-option label="已确认" value="ACKED" />
          <el-option label="已恢复" value="RECOVERED" />
        <el-option label="质量未知" value="UNKNOWN" />
        <el-option label="维护抑制" value="SUPPRESSED" />
        </el-select>
        <el-input v-model="keyword" placeholder="筛选本批设备、点位或内容" clearable class="compact-select" />
        <el-date-picker v-model="timeRange" type="datetimerange" range-separator="至" start-placeholder="开始" end-placeholder="结束" />
        <el-button :disabled="acking" :loading="loading" @click="load()">刷新</el-button>
        <el-button v-if="access.can('ALARM_ACK')" type="primary" plain :disabled="!selectedRows.some(canAck)" @click="openBatchAck">批量确认</el-button>
      </div>
    </div>

    <p v-if="receipt" role="status">{{ receipt }}</p>
    <p v-if="limited" role="status">已达读取上限，仅统计本批匹配记录。请缩短查询范围。</p>
    <p v-if="disabled">告警历史存储未启用。</p>
    <div v-else-if="!loading && !error" class="alarm-stat-list">
      <article class="alarm-stat-card info"><span>告警总数</span><strong>{{ summary.total }}</strong><small>当前查询结果</small></article>
      <article class="alarm-stat-card danger"><span>活动中</span><strong>{{ summary.active }}</strong><small>含已确认但未恢复</small></article>
      <article class="alarm-stat-card warning"><span>已恢复</span><strong>{{ summary.recovered }}</strong><small>已记录恢复事件</small></article>
      <article class="alarm-stat-card success"><span>已确认</span><strong>{{ summary.acknowledged }}</strong><small>不代表恢复</small></article>
    </div>

    <el-alert v-if="error" :title="error" type="warning" :closable="false" />
    <el-table v-if="!disabled && !error" v-loading="loading" :data="filteredRows"
      :empty-text="loading ? '正在读取告警…' : limited ? '本批无匹配项，其余未核实' : '本次查询范围内无匹配告警'" height="420" border @selection-change="selectedRows = $event">
      <el-table-column type="selection" width="44" :selectable="canAck" />
      <el-table-column label="级别" width="110"><template #default="{ row }"><el-tag :type="levelType(row.level)" effect="light">{{ levelText(row.level) }}</el-tag></template></el-table-column>
      <el-table-column label="设备名称" min-width="160"><template #default="{ row }"><span class="cell-ellipsis" :title="String(row.deviceName || row.deviceId || '-')">{{ row.deviceName || row.deviceId || '-' }}</span></template></el-table-column>
      <el-table-column label="点位名称" min-width="150"><template #default="{ row }"><span class="cell-ellipsis" :title="String(row.pointCode || row.pointId || '-')">{{ row.pointCode || row.pointId || '-' }}</span></template></el-table-column>
      <el-table-column label="告警内容" min-width="220"><template #default="{ row }"><span class="cell-ellipsis" :title="alarmContent(row)">{{ alarmContent(row) }}</span></template></el-table-column>
      <el-table-column label="开始时间" min-width="160"><template #default="{ row }">{{ formatTime(row.startedAt) }}</template></el-table-column>
      <el-table-column label="最近发生" min-width="160"><template #default="{ row }">{{ formatTime(row.lastOccurredAt) }}</template></el-table-column>
      <el-table-column label="恢复时间" min-width="160"><template #default="{ row }">{{ formatTime(row.recoveredAt) }}</template></el-table-column>
      <el-table-column label="状态" min-width="190"><template #default="{ row }">{{ alarmStatusText(row) }}</template></el-table-column>
      <el-table-column label="操作" width="150" fixed="right"><template #default="{ row }"><el-button link @click="detail = row">详情</el-button><el-button type="primary" link v-if="access.can('ALARM_ACK')" :disabled="!canAck(row)" @click="openAck(row)">确认</el-button></template></el-table-column>
    </el-table>

    <el-dialog v-model="ackDialogVisible" :title="ackTargetRows.length > 1 ? '批量确认告警' : '确认告警'" width="min(520px, 92vw)">
      <el-alert :title="`设备 ${deviceId} · 待确认 ${ackTargetRows.length} 条，确认不代表恢复`" type="info" :closable="false" />
      <ul class="confirmation-list"><li v-for="item in ackTargetRows" :key="item.alarmId">{{ item.pointCode || item.pointId }} · {{ item.ruleName || item.ruleId }} · {{ formatTime(item.startedAt) }} · {{ item.alarmId }}</li></ul>
      <el-input v-model="ackNote" maxlength="500" type="textarea" :rows="4" placeholder="确认说明，例如：现场已处理 / 已通知值班人员" />
      <template #footer>
        <el-button @click="ackDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="acking" :disabled="!ackTargetRows.length || !ackTargetRows.every(canAck)" @click="confirmAck">确认</el-button>
      </template>
    </el-dialog>
    <el-drawer :model-value="Boolean(detail)" title="告警详情" size="min(620px, 90vw)" @close="detail = null">
      <div v-if="detail">
        <p>标识：{{ detail.alarmId || '-' }}</p>
        <p>设备：{{ detail.deviceName || detail.deviceId || '-' }}</p>
        <p>点位：{{ detail.pointCode || detail.pointId || '-' }}</p>
        <p>规则：{{ detail.ruleName || detail.ruleId || '-' }}</p>
        <p>级别：{{ levelText(detail.level) }}</p>
        <p>状态：{{ alarmStatusText(detail) }}</p>
        <p>内容：{{ detail.message || '-' }}</p>
        <p>开始：{{ formatTime(detail.startedAt) }}</p>
        <p>首次发生：{{ formatTime(detail.occurredAt) }}</p>
        <p>最近发生：{{ formatTime(detail.lastOccurredAt) }}</p>
        <p>恢复：{{ formatTime(detail.recoveredAt) }}</p>
        <p>持续：{{ detail.durationMillis == null ? '-' : `${detail.durationMillis} ms` }}</p>
        <p>数值：{{ detail.value ?? '-' }} {{ detail.unit || '' }}</p>
        <p>确认人：{{ detail.acknowledgedBy || '未确认' }}</p>
        <p>确认时间：{{ formatTime(detail.acknowledgedAt) }}</p>
        <p>说明：{{ detail.acknowledgementNote || '-' }}</p>
      </div>
    </el-drawer>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElDrawer } from "element-plus";

import { getAlarmLifecycles } from "@/api/alarm.api";
import { acknowledgeAlarm } from "@/api/ops.api";
import { buildAlarmAckPayload, writeRisks } from "@/features/alarm/utils/alarm-utils";
import { useAccessStore } from "@/stores/access.store";
import type { AlarmLifecycleItem, AlarmLifecycleQuery } from "@/types/alarm";

const props = defineProps<{
  deviceId: string;
  isCurrent: (id: string) => boolean;
}>();

const access = useAccessStore();
const current = computed(() => props.isCurrent(props.deviceId) && access.can("VIEW"));
const limited = ref(false);
const disabled = ref(false);
const receipt = ref("");
let disposed = false;

const loading = ref(false);
const acking = ref(false);
const error = ref("");
const rows = ref<AlarmLifecycleItem[]>([]);
const selectedRows = ref<AlarmLifecycleItem[]>([]);
const ackTargetRows = ref<AlarmLifecycleItem[]>([]);
const detail = ref<AlarmLifecycleItem | null>(null);
const statusFilter = ref<AlarmLifecycleQuery["state"] | "">("");
let generation = 0;
const level = ref("");
const keyword = ref("");
const timeRange = ref<[Date, Date] | null>(null);
const ackNote = ref("");
const ackDialogVisible = ref(false);

const filteredRows = computed(() => {
  const value = keyword.value.trim().toLowerCase();
  return rows.value.filter((row) => (!value || [row.deviceId, row.deviceName, row.pointId, row.pointCode, alarmContent(row)]
      .some((item) => String(item || "").toLowerCase().includes(value))));
});
const summary = computed(() => ({
  total: filteredRows.value.length,
  active: filteredRows.value.filter((row) => row.lifecycleState !== "RECOVERED").length,
  recovered: filteredRows.value.filter((row) => row.lifecycleState === "RECOVERED").length,
  acknowledged: filteredRows.value.filter((row) => row.acknowledged).length
}));

function clearConfirmation() {
  ackDialogVisible.value = false;
  ackTargetRows.value = [];
  ackNote.value = "";
}

async function load(keepReceipt = false) {
  const ticket = ++generation;
  const deviceId = props.deviceId;
  clearConfirmation();
  detail.value = null;
  rows.value = selectedRows.value = [];
  disabled.value = limited.value = loading.value = false;
  if (!keepReceipt) receipt.value = "";
  if (!deviceId?.trim() || deviceId.trim() !== deviceId || !current.value) {
    error.value = "请先核实设备和查看权限。";
    return;
  }
  loading.value = true;
  error.value = "";
  try {
    const params: AlarmLifecycleQuery = { deviceId, level: level.value || undefined,
      state: statusFilter.value || undefined, limit: 200 };
    if (timeRange.value) {
      params.startTs = timeRange.value[0].getTime();
      params.endTs = timeRange.value[1].getTime();
      if (!Number.isSafeInteger(params.startTs) || !Number.isSafeInteger(params.endTs) || params.startTs >= params.endTs) {
        error.value = "请选择有效的起止时间。";
        return;
      }
    }
    const response = await getAlarmLifecycles(params);
    if (ticket !== generation || disposed || !current.value) return;
    if (response?.status === "disabled") {
      disabled.value = true;
      return;
    }
    if (response?.status !== "success" || !Array.isArray(response.items) || response.count !== response.items.length
      || !response.items.every(row => row?.deviceId === deviceId && typeof row.acknowledged === "boolean"
        && ["ACTIVE", "ACKED", "RECOVERED"].includes(row.lifecycleState)
        && typeof row.qualityUnknown === "boolean" && typeof row.suppressed === "boolean")) {
      error.value = "告警记录不完整或设备不匹配，请重新读取。";
      return;
    }
    limited.value = response.limitReached === true || response.count >= 200;
    rows.value = response.items;
  } catch {
    if (ticket === generation) error.value = "告警数据加载失败，请核对服务、历史存储及权限。";
  } finally {
    if (ticket === generation) loading.value = false;
  }
}

function canAck(row: AlarmLifecycleItem): boolean {
  return !disposed && !acking.value && !loading.value && !error.value && !disabled.value
    && current.value && access.can("ALARM_ACK") && row.deviceId === props.deviceId
    && !row.acknowledged && !!row.pointId && typeof row.alarmId === "string" && !!row.alarmId.trim()
    && row.alarmId.trim() === row.alarmId && filteredRows.value.includes(row)
    && rows.value.filter(item => item.alarmId === row.alarmId).length === 1;
}

function openAck(row: AlarmLifecycleItem) {
  if (!canAck(row)) return;
  ackTargetRows.value = [row];
  ackNote.value = "";
  ackDialogVisible.value = true;
}

function openBatchAck() {
  ackTargetRows.value = selectedRows.value.filter(canAck);
  ackNote.value = "";
  ackDialogVisible.value = ackTargetRows.value.length > 0;
}

async function confirmAck() {
  if (!ackDialogVisible.value || !ackTargetRows.value.length || !ackTargetRows.value.every(canAck)) return;
  const ticket = generation;
  const ids = [...new Set(ackTargetRows.value.map(row => row.alarmId))];
  const note = ackNote.value;
  clearConfirmation();
  acking.value = true;
  let confirmed = 0;
  try {
    // 每次只发一个确认。切换会话或目标后不再提交后续事件，未知回执不能重试。
    for (const id of ids) {
      if (disposed || ticket !== generation || !current.value || !access.can("ALARM_ACK")) return;
      const result = await acknowledgeAlarm(id, buildAlarmAckPayload(note, id));
      if (result?.alarmId !== id || !Number.isSafeInteger(result.acknowledgedAt) || Number(result.acknowledgedAt) <= 0) throw new Error("确认回执不匹配");
      confirmed++;
    }
    if (ticket === generation) receipt.value = `已核实 ${confirmed} 条确认记录，未改变恢复状态。`;
  } catch {
    if (ticket === generation) receipt.value = `已确认 ${confirmed} 条，另有 1 条结果待核实（${ids[confirmed]}），${ids.length - confirmed - 1} 条未提交。请核对回读结果。`;
  } finally {
    if (!disposed) {
      acking.value = false;
      if (ticket === generation) void load(true);
    }
  }
}

function alarmContent(row: AlarmLifecycleItem): string {
  return row.message || "-";
}

function levelType(levelValue?: string | null): "danger" | "warning" | "info" {
  if (["CRITICAL", "严重", "MAJOR", "重要"].includes(levelValue || "")) {
    return "danger";
  }
  if (["MINOR", "一般", "WARNING", "提醒"].includes(levelValue || "")) {
    return "warning";
  }
  return "info";
}

function levelText(levelValue?: string | null): string {
  const value = String(levelValue || "").toUpperCase();
  return {
    CRITICAL: "严重",
    MAJOR: "重要",
    MINOR: "一般",
    WARNING: "提醒"
  }[value] || levelValue || "未知";
}

function alarmStatusText(row: AlarmLifecycleItem): string {
  const state = row.lifecycleState === "RECOVERED" ? `已恢复 / ${row.acknowledged ? "已确认" : "未确认"}`
    : row.lifecycleState === "ACKED" ? "已确认 / 未恢复" : "告警中 / 未确认";
  return [state, row.qualityUnknown && "质量未知", row.suppressed && "维护抑制中",
    row.stateWriteRisk && (writeRisks[row.stateWriteRisk] || "状态持久化未知")].filter(Boolean).join(" · ");
}

function formatTime(value: unknown): string {
  if (typeof value === "number" && value > 0) {
    return new Date(value).toLocaleString();
  }
  return value ? String(value) : "-";
}

watch([() => props.deviceId, () => access.generation, current, level, statusFilter,
  () => timeRange.value?.[0]?.getTime(), () => timeRange.value?.[1]?.getTime()], () => { void load(); },
{ immediate: true, flush: "sync" });
watch(keyword, clearConfirmation, { flush: "sync" });
onBeforeUnmount(() => { disposed = true; generation++; });
</script>

<style scoped>
.confirmation-list {
  max-height: 30vh;
  padding-inline-start: 20px;
  overflow: auto;
  overflow-wrap: anywhere;
}

.alarm-workbench,
.monitor-panel {
  display: flex;
  min-width: 0;
  min-height: 0;
  padding: 0;
  flex-direction: column;
  gap: 12px;
  border: 0;
  background: transparent;
}

.panel-toolbar {
  display: flex;
  min-height: 42px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.table-actions,
.panel-toolbar {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 6px;
  flex-wrap: nowrap;
  overflow-x: auto;
  overflow-y: visible;
  white-space: nowrap;
}

.alarm-filter-bar {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  overflow: visible;
}

.alarm-filter-bar :deep(.el-date-editor) {
  flex: 1 1 280px;
  width: clamp(280px, 34vw, 360px);
  max-width: 100%;
}

.alarm-stat-list {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  padding: 14px 0;
  gap: 0;
  border-top: 1px solid var(--console-border-soft);
  border-bottom: 1px solid var(--console-border-soft);
}

.alarm-stat-card {
  display: grid;
  min-width: 0;
  min-height: 0;
  padding: 0 16px;
  gap: 5px;
  border: 0;
  border-right: 1px solid var(--console-border-soft);
  border-radius: 0;
  background: transparent;
}

.alarm-stat-card:first-child { padding-left: 0; }
.alarm-stat-card:last-child { border-right: 0; }

.alarm-stat-card span,
.alarm-stat-card small {
  color: var(--console-text-muted);
  font-size: 11px;
}

.alarm-stat-card strong {
  color: var(--console-text-primary);
  font-size: 20px;
  line-height: 1.1;
  font-weight: 550;
  font-variant-numeric: tabular-nums;
}

.alarm-stat-card.danger strong {
  color: var(--console-danger);
}

.alarm-stat-card.warning strong {
  color: var(--console-warning);
}

.alarm-stat-card.success strong {
  color: var(--console-success);
}

.cell-ellipsis {
  display: block;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

@media (max-width: 1280px) {
  .alarm-stat-list {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    row-gap: 16px;
  }
  .alarm-stat-card:nth-child(even) { border-right: 0; }
  .alarm-stat-card:nth-child(3) { padding-left: 0; }
}

.alarm-workbench :deep(.el-table) { border-radius: 6px; }
.alarm-workbench :deep(.el-table__header th) { height: 40px; }
.alarm-workbench :deep(.el-table__body td) { height: 53px; }

@media (max-width: 600px) {
  .panel-toolbar { overflow: visible; }
  .alarm-filter-bar {
    width: 100%;
    align-items: stretch;
  }
  .alarm-filter-bar :deep(.el-select),
  .alarm-filter-bar :deep(.el-input) { width: 100%; }
  .alarm-filter-bar :deep(.el-date-editor) {
    width: 100%;
    min-width: 0;
    flex-basis: 100%;
  }
  .alarm-filter-bar :deep(.el-button + .el-button) { margin-left: 0; }
  .alarm-stat-card { padding-inline: 12px; }
}
</style>
