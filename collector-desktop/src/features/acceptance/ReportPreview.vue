<template>
  <section class="acceptance" aria-label="冻结报告预览">
    <strong>{{ report.title }} · {{ report.actor }} · {{ localTime(report.generatedAt) }}</strong>
    <p :class="{ warning: stale || invalid }" role="status">{{ stale || invalid || '仅适用于冻结快照，导出前重新核对当前权限、范围和版本。' }}</p>
    <dl>
      <template v-for="[label, value] in report.facts" :key="label"><dt>{{ label }}</dt><dd>{{ value }}</dd></template>
    </dl>
    <details v-for="device in devices" :key="device.deviceId">
      <summary>回查 {{ device.deviceId }} · {{ device.verdict }} · 应采 {{ device.expected }} / 正常 {{ device.good }} / 失败 {{ device.failed }}</summary>
      <dl>
        <template v-for="[label, value] in device.facts" :key="label"><dt>{{ label }}</dt><dd>{{ value }}</dd></template>
      </dl>
      <template v-for="kind in evidenceKinds" :key="kind">
        <details v-if="device.trace[kind].length" @toggle="toggleTrace($event, device.deviceId, kind)">
          <summary>{{ kind === 'history' ? '历史抽查' : '云对账' }} · 本轮返回 {{ device.trace[kind].length }} 条（仅面板回查）</summary>
          <ol v-if="expanded.has(traceKey(device.deviceId, kind))" class="scroll" tabindex="0">
            <li v-for="(line, i) in device.trace[kind]" :key="i">{{ line }}</li>
          </ol>
        </details>
      </template>
    </details>
    <div class="line">
      <el-input v-model="filter" :disabled="pending" clearable maxlength="128" :placeholder="devices.length ? '查找设备、点位、状态或核对结论' : '按明细首列检索'" aria-label="筛选报告明细" />
      <span>匹配 {{ filtered.length }} / {{ report.rows.length }} · 摘要按冻结全量统计</span>
    </div>
    <section v-if="trace && owner" aria-label="点位证据回查">
      <div class="line">
        <strong>冻结证据 · {{ trace[0] }} / {{ trace[1] }}</strong>
        <el-button link type="primary" @click="trace = undefined">收起回查</el-button>
      </div>
      <p>以下为原报告留存的脱敏结果，不以当前实时值替换。历史和云结果限所列抽查范围。</p>
      <dl>
        <template v-for="(label, i) in report.headers" :key="label"><dt>{{ label }}</dt><dd>{{ trace[i] || '未提供' }}</dd></template>
        <template v-for="[label, value] in owner.facts" :key="`device-${label}`"><dt>{{ label }}</dt><dd>{{ value }}</dd></template>
      </dl>
    </section>
    <div class="scroll" role="region" aria-label="报告明细" tabindex="0">
      <table>
        <thead><tr><th v-if="devices.length">证据</th><th v-for="header in report.headers" :key="header">{{ header }}</th></tr></thead>
        <tbody><tr v-for="(row, i) in visible" :key="i">
          <td v-if="devices.length"><el-button link type="primary" @click="trace = row">回查</el-button></td>
          <td v-for="(value, j) in row" :key="j">{{ value }}</td>
        </tr></tbody>
      </table>
    </div>
    <el-pagination v-model:current-page="page" :page-size="20" :total="filtered.length" layout="prev, pager, next" :pager-count="5" />
    <div class="line">
      <span v-if="parts > 1">Excel 每卷 {{ PART_SIZE }} 条，共 {{ parts }} 卷</span>
      <el-input-number v-if="parts > 1" v-model="part" :min="1" :max="parts" :disabled="pending" aria-label="Excel 卷号" />
      <el-button :disabled="disabled || pending" @click="exportReport('xlsx')">导出 Excel 明细</el-button>
      <el-button :disabled="disabled || pending || filtered.length > 2000" @click="exportReport('print')">打印 / 另存 PDF（最多 2000 行）</el-button>
      <el-button :disabled="disabled || pending" @click="exportReport('list')">脱敏清单</el-button>
    </div>
    <p v-if="feedback" role="status">{{ feedback }}</p>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, watch } from "vue";
import { useAccessStore } from "@/stores/access.store";
import { localTime } from "./field-check";
import { verifyActor, type Report } from "./evidence";
import { isDelivery } from "./project-report";
import { output, PART_SIZE } from "./report-output";

const props = defineProps<{ report: Report; invalid?: string; disabled?: boolean; current: () => boolean;
  validate: (owns: () => boolean) => Promise<string> }>();
const access = useAccessStore();
const filter = ref("");
const pending = ref(false);
const stale = ref("");
const feedback = ref("");
const page = ref(1);
const part = ref(1);
const devices = computed(() => isDelivery(props.report) ? props.report.devices : []);
const evidenceKinds = ["history", "cloud"] as const;
const expanded = ref(new Set<string>());
const traceKey = (id: string, kind: string) => JSON.stringify([id, kind]);
function toggleTrace(event: Event, id: string, kind: string) {
  const key = traceKey(id, kind);
  if ((event.currentTarget as HTMLDetailsElement).open) expanded.value.add(key);
  else expanded.value.delete(key);
}
const trace = ref<string[]>();
const owner = computed(() => devices.value.find(device => device.deviceId === trace.value?.[0]));
const filtered = computed(() => {
  const term = filter.value.trim().toLowerCase();
  if (!term) return props.report.rows;
  const columns = devices.value.length ? 6 : 1;
  return props.report.rows.filter(row => row.slice(0, columns).some(text => text.toLowerCase().includes(term)));
});
const visible = computed(() => filtered.value.slice((page.value - 1) * 20, page.value * 20));
const parts = computed(() => Math.max(1, Math.ceil(filtered.value.length / PART_SIZE)));
let epoch = 0;
function reset() {
  epoch++;
  expanded.value.clear();
  trace.value = undefined;
  stale.value = feedback.value = filter.value = "";
  page.value = part.value = 1;
  pending.value = false;
}
watch(filter, () => { page.value = part.value = 1; feedback.value = ""; });
watch([page, filter], () => { trace.value = undefined; });
watch(() => props.disabled, disabled => {
  if (disabled && pending.value) {
    epoch++;
    pending.value = false;
    feedback.value = "验收上下文已变化，未导出。";
  }
}, { flush: "sync" });
watch([() => props.report, () => access.generation], reset, { flush: "sync" });
onBeforeUnmount(reset);
onDeactivated(reset);

async function exportReport(action: "print" | "xlsx" | "list") {
  if (pending.value || props.disabled || props.invalid || !props.current()) return;
  const report = props.report;
  const rows = filtered.value;
  const volume = part.value;
  const label = !filter.value.trim() ? "全部" : devices.value.length ? "按设备、点位或结论筛选（筛选词不外传）" : "按明细首列筛选（筛选词不外传）";
  const turn = ++epoch;
  const owns = () => turn === epoch && !props.disabled && !props.invalid && report === props.report && props.current()
    && rows === filtered.value && (action !== "xlsx" || volume === part.value);
  pending.value = true;
  feedback.value = "正在核对权限、项目和证据版本…";
  try {
    await verifyActor(report.actor, owns);
    if (!owns()) return;
    const warning = await props.validate(owns);
    if (!owns()) return;
    // 项目报告已在最后一轮状态夹读前复核主体，避免夹读后再等待另一轮网络请求。
    if (!isDelivery(report)) await verifyActor(report.actor, owns);
    if (!owns()) return;
    stale.value = warning || props.invalid || "";
    if (stale.value) {
      feedback.value = "原快照仅供回查，请重新冻结后导出。";
      return;
    }
    if (action === "xlsx" && (!Number.isInteger(volume) || volume < 1 || volume > parts.value)) throw new Error();
    if (action === "print" && rows.length > 2000) throw new Error();
    output(report, rows, label, "仅限所列配置、代次和采样时刻", action, volume);
    feedback.value = action === "print" ? "已请求打印，请确认打印结果。" : "已请求下载，请核对文件和范围。";
  } catch {
    if (owns()) feedback.value = "未完成导出，请核对权限、当前版本、工作簿大小和输出环境。";
  } finally {
    if (turn === epoch) {
      if (!owns()) feedback.value = "验收上下文已变化，未导出。";
      pending.value = false;
    }
  }
}
</script>

<style scoped src="./acceptance.css"></style>
