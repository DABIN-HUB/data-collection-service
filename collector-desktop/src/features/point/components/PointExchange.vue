<template>
  <el-button :disabled="!editable" @click="choose">导入点表</el-button>
  <el-button v-if="undo" :disabled="!editable" @click="reverse">撤销上次导入</el-button>
  <el-button :disabled="disabled || !points.length" @click="download('csv')">导出 CSV</el-button>
  <el-button :disabled="disabled || !points.length" @click="download('xlsx')">导出 Excel</el-button>
  <el-button @click="download('template')">点表模板</el-button>
  <span ref="pickerHost" hidden></span>
  <el-dialog :model-value="visible" title="导入点表 · 仅修改草稿" width="min(880px, 95vw)" append-to-body :close-on-click-modal="false" @update:model-value="dismiss">
    <section class="exchange">
      <strong>{{ deviceId }} · {{ protocol }} · 配置版本 {{ configVersion ?? '新建' }} · 持久修订 {{ revision ?? '未提供' }} · 草稿 {{ draftKey }} · 原有 {{ points.length }} 点</strong>
      <p>点表不是完整备份。空白和缺列保留原值，选填字段填入 [清空] 可明确删除；清空采集周期表示恢复设备默认周期。新增点不要填写点位 ID。仅交换列出的字段，不包含完整告警规则、连接凭据或云配置。</p>
      <p v-if="loading" role="status">正在本机解析文件…</p>
      <p v-if="failure" role="alert" class="warning">{{ failure }}</p>
      <template v-if="sheet">
        <div class="fields">
          <label>工作表<select v-model="sheetIndex" @change="remap"><option v-for="(item, i) in sheets" :key="i" :value="i">{{ item.name }}</option></select></label>
          <label>应用方式<select v-model="mode"><option v-for="(label, key) in importModes" :key="key" :value="key">{{ label }}</option></select></label>
          <label><input v-model="matchCodes" type="checkbox" />无 ID 时允许按唯一编码匹配</label>
        </div>
        <details :open="mapping.includes('')">
          <summary>核对列映射 · {{ headers.length }} 列</summary>
          <div class="fields">
            <label v-for="(title, i) in headers" :key="i">{{ i + 1 }}. {{ title || '空表头' }}
              <select v-model="mapping[i]">
                <option value="">请指定字段</option><option value="ignore">明确忽略此列</option>
                <option v-for="(field, label) in pointColumns" :key="field" :value="field">{{ label }}</option>
              </select>
            </label>
          </div>
        </details>
        <el-button @click="calculate">计算差异</el-button>
      </template>
      <template v-if="issues.length">
        <p class="warning">发现 {{ issues.length }} 个问题，未修改草稿。下方最多展示 50 项。</p>
        <el-button @click="download('issues')">下载错误清单</el-button>
        <ol><li v-for="(issue, i) in issues.slice(0, 50)" :key="i">{{ issue.line ? `第 ${issue.line} 行` : '目标点表' }}{{ issue.column ? `，第 ${issue.column} 列` : '' }}：{{ issue.reason }}</li></ol>
      </template>
      <template v-if="plan && !issues.length">
        <p aria-live="polite">{{ summary }}，应用后 {{ plan.rows.length }} 点。相同地址仅提示，不作为匹配依据。</p>
        <p v-if="ruleCount" class="warning">涉及 {{ ruleCount }} 个告警点位，请复核规则及云映射。</p>
        <div class="changes">
          <table>
            <thead><tr><th>文件行</th><th>编码</th><th>处理</th><th>改变的字段 / 提醒</th></tr></thead>
            <tbody><tr v-for="(row, index) in visibleChanges" :key="index">
              <td>{{ row.line ?? '—' }}</td><td>{{ row.code }}</td><td>{{ row.change }}</td>
              <td>{{ row.fields.map(field => labels.get(field) || field).join('、') || '—' }} {{ row.addressHint ? '地址相同' : '' }} {{ row.rule ? '涉及告警' : '' }}</td>
            </tr></tbody>
          </table>
        </div>
        <el-pagination v-model:current-page="page" :page-size="50" :total="plan.changes.length" layout="prev, pager, next" />
        <label v-if="mode === 'replace'" class="warning"><input v-model="confirmed" type="checkbox" />确认完整替换，未出现在文件中的点位将从草稿删除。</label>
      </template>
    </section>
    <template #footer>
      <el-button @click="choose">重新选择文件</el-button>
      <el-button @click="reset">取消</el-button>
      <el-button type="primary" :disabled="!canApply" @click="apply">应用到草稿</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { ElMessage } from "element-plus";
import type { DataPoint } from "@/types/point";
import type { ProtocolSchema } from "@/types/protocol";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";
import { fingerprint } from "@/features/device/utils/useLocalDeviceDraft";
import { downloadPointBlob, downloadPointCsv, pointSheetRows, validatePointImportFile } from "../utils/point-excel-utils";
import { initialMapping, pointColumns, readCsvSheet, readImportCells, type Mapping, type ImportIssue, type PointSheet } from "../utils/point-import-cells";
import { importModes, planPointImport, type ImportMode, type ImportPlan } from "../utils/point-import-plan";
import { readPointWorkbook, writePointWorkbook } from "../utils/point-xlsx";

const props = defineProps<{
  deviceId: string;
  protocol: string;
  schema?: ProtocolSchema | null;
  revision?: number | string | null;
  configVersion?: number | string | null;
  editorSession: number;
  intervalBounds?: { minCollectionInterval: number; maxCollectionInterval: number };
  draftKey: string;
  points: DataPoint[];
  disabled: boolean;
  replace: (points: DataPoint[], replaceAll: boolean) => boolean;
  replaceAll?: boolean;
}>();
const emit = defineEmits<{ busy: [value: boolean] }>();
const app = useAppStore();
const access = useAccessStore();
const editable = computed(() => !props.disabled && !!props.deviceId && !!props.protocol && access.can("CONFIG_MANAGE"));
const pickerHost = ref<HTMLElement>();
const sheets = shallowRef<PointSheet[]>([]);
const sheetIndex = ref(0);
const sheet = computed<PointSheet | undefined>(() => sheets.value[sheetIndex.value]);
const headers = computed(() => sheet.value?.rows.find(row => row.some(cell => cell?.trim())) ?? []);
const mapping = ref<Mapping[]>([]);
const mode = ref<ImportMode>("append");
const matchCodes = ref(false);
const confirmed = ref(false);
const visible = ref(false);
const loading = ref(false);
const failure = ref("");
const issues = shallowRef<ImportIssue[]>([]);
const plan = shallowRef<ImportPlan>();
const page = ref(1);
const visibleChanges = computed(() => plan.value?.changes.slice((page.value - 1) * 50, page.value * 50) ?? []);
const labels = new Map<string, string>(Object.entries(pointColumns).map(([label, field]) => [field, label]));
const ruleCount = computed(() => plan.value?.changes.filter(row => row.rule).length ?? 0);
const summary = computed(() => ["新增", "修改", "保留", "删除"].map(change => `${change} ${plan.value?.changes.filter(row => row.change === change).length ?? 0}`).join(" · "));
const undo = shallowRef<{ previous: DataPoint[]; owner: string; replaceAll: boolean }>();
const identity = computed(() => JSON.stringify([app.serverUrl, app.sessionEpoch, access.generation,
  props.editorSession, props.deviceId, props.protocol, props.configVersion, props.revision]));
const key = computed(() => JSON.stringify([identity.value, props.draftKey]));
const canApply = computed(() => editable.value && !loading.value && !!plan.value?.rows.length && !issues.value.length
  && (mode.value !== "replace" || confirmed.value));
let serial = 0;
let owner = "";
let alive = true;
const selecting = ref(0);
watch([selecting, visible], () => emit("busy", !!selecting.value || visible.value), { flush: "sync" });

function discardPlan() {
  plan.value = undefined;
  issues.value = [];
  confirmed.value = false;
  failure.value = "";
  page.value = 1;
}
function reset() {
  pickerHost.value?.replaceChildren();
  ++serial;
  owner = "";
  selecting.value = 0;
  visible.value = false;
  loading.value = false;
  sheets.value = [];
  sheetIndex.value = 0;
  mode.value = "append";
  matchCodes.value = false;
  mapping.value = [];
  discardPlan();
}
function current(ticket: number) {
  return alive && editable.value && ticket === serial && owner === key.value;
}
function dismiss(open: boolean) {
  if (!open && visible.value) reset();
}
function choose() {
  if (!editable.value || !pickerHost.value || selecting.value) return;
  discardPlan();
  sheets.value = [];
  sheetIndex.value = 0;
  mode.value = "append";
  matchCodes.value = false;
  loading.value = false;
  owner = key.value;
  // 选择器本身也可能迟到。每次选择绑定独立节点与序号，旧节点的取消不能关闭新预览。
  const ticket = ++serial;
  selecting.value = ticket;
  const input = document.createElement("input");
  input.type = "file";
  input.accept = ".csv,.xlsx";
  const ownsPicker = () => current(ticket) && selecting.value === ticket && input.parentNode === pickerHost.value;
  input.addEventListener("cancel", () => { if (ownsPicker()) reset(); }, { once: true });
  input.addEventListener("change", () => {
    if (!ownsPicker()) return;
    const file = input.files?.[0];
    input.remove();
    void readFile(ticket, file);
  }, { once: true });
  pickerHost.value.replaceChildren(input);
  try { input.click(); }
  catch {
    if (!ownsPicker()) return;
    reset();
    ElMessage.error("无法打开文件选择器，请重试。");
  }
}
function remap() {
  discardPlan();
  mapping.value = initialMapping(headers.value);
  if (!headers.value.length) failure.value = "工作表为空，无法识别表头。";
}
async function readFile(ticket: number, file?: File) {
  if (!current(ticket)) return;
  if (!file) { reset(); return; }
  visible.value = true;
  selecting.value = 0;
  loading.value = true;
  try {
    let parsed: PointSheet[];
    if (/\.xlsx$/i.test(file.name)) parsed = (await readPointWorkbook(file)).sheets;
    else {
      validatePointImportFile(file);
      const buffer = await file.arrayBuffer();
      if (!current(ticket)) return;
      parsed = [readCsvSheet(new TextDecoder("utf-8", { fatal: true }).decode(buffer))];
    }
    if (!current(ticket)) return;
    if (!parsed.length) throw new Error("没有可读取的工作表");
    sheets.value = parsed;
    remap();
    if (!mapping.value.includes("") && headers.value.length) calculate();
  } catch (cause) {
    if (current(ticket)) failure.value = cause instanceof TypeError ? "无法解析文件编码，请使用 UTF-8 CSV 或标准 Excel 工作簿。"
      : cause instanceof Error ? cause.message : "点表读取失败";
  } finally {
    if (current(ticket)) loading.value = false;
  }
}
function calculate() {
  if (!current(serial) || !sheet.value) return;
  discardPlan();
  try {
    const parsed = readImportCells(sheet.value, mapping.value);
    issues.value = parsed.issues;
    if (issues.value.length) return;
    const result = planPointImport(props, parsed.records, mode.value, matchCodes.value);
    if (!current(serial)) return;
    issues.value = result.issues;
    if (!result.issues.length) plan.value = result;
  } catch (cause) { failure.value = cause instanceof Error ? cause.message : "差异计算失败"; }
}
function apply() {
  const proposed = plan.value;
  if (!canApply.value || !current(serial) || !proposed) return;
  const previous: DataPoint[] = JSON.parse(JSON.stringify(props.points));
  const expectedContent = fingerprint(proposed.rows);
  const target = identity.value;
  const replaceAll = !!props.replaceAll;
  if (!props.replace(proposed.rows.map(row => ({ ...row })), replaceAll || mode.value === "replace")) {
    failure.value = "草稿状态已更改，请重新选择文件。";
    plan.value = undefined;
    return;
  }
  reset();
  const expected = serial;
  void nextTick(() => {
    if (!alive || target !== identity.value || !editable.value || (serial !== expected && owner !== "")) return;
    if (fingerprint(props.points) !== expectedContent) return;
    undo.value = { previous, owner: key.value, replaceAll };
    ElMessage.success("已应用到草稿，尚未保存。继续编辑前可撤销本次导入。");
  });
}
function reverse() {
  const snapshot = undo.value;
  if (!editable.value || !snapshot || key.value !== snapshot.owner) return;
  if (props.replace(snapshot.previous, snapshot.replaceAll)) undo.value = undefined;
}
function download(type: "csv" | "xlsx" | "template" | "issues") {
  if ((type === "csv" || type === "xlsx") && (props.disabled || !props.points.length)) return;
  try {
    if (type === "csv") return downloadPointCsv(props.points, "设备点表.csv", props.deviceId);
    const title = type === "issues" ? "导入问题" : type === "template" ? "点表模板" : "设备点表";
    const rows = type === "issues" ? [["行", "列", "原因"], ...issues.value.slice(0, 2000).map(item => [String(item.line), String(item.column), item.reason])]
      : pointSheetRows(type === "template" ? [] : props.points, props.deviceId);
    downloadPointBlob(writePointWorkbook(title, rows), `${title}.xlsx`);
    if (type === "issues" && issues.value.length > 2000) ElMessage.warning("错误清单只包含前 2000 项");
  } catch (cause) { ElMessage.error(cause instanceof Error ? cause.message : "点表导出失败"); }
}
watch([mode, matchCodes, mapping], discardPlan, { deep: true, flush: "sync" });
watch([key, editable, () => props.points, () => props.schema, () => props.intervalBounds], () => {
  undo.value = undefined;
  reset();
}, { deep: true, flush: "sync" });
onBeforeUnmount(() => { alive = false; reset(); undo.value = undefined; });
</script>

<style scoped>
.exchange {
  max-height: 65vh;
  overflow: auto;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.fields {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(210px, 100%), 1fr));
  align-items: end;
  gap: 10px;
  margin-block: 12px;
}
.fields select {
  display: block;
  width: 100%;
  min-height: 32px;
  color: var(--app-color-text-primary);
  background: var(--el-bg-color);
}
.exchange details { margin-block: 12px; }
.exchange summary { cursor: pointer; }
.changes { max-height: 30vh; overflow: auto; }
.changes table { width: 100%; border-collapse: collapse; }
.changes th,
.changes td { padding: 6px; text-align: left; border-bottom: 1px solid var(--app-color-border); }
.warning { color: var(--app-color-danger); }
</style>
