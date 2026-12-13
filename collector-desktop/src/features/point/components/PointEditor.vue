<template>
  <section class="point-editor point-workbench">
    <div class="point-toolbar">
      <div class="point-toolbar-left">
        <el-button type="primary" @click="pointStore.addEmptyPoint(deviceId)">新增点位</el-button>
        <el-button @click="generateDialogVisible = true">批量生成</el-button>
        <el-button :disabled="selectedIds.length === 0" @click="batchDialogVisible = true">批量编辑</el-button>
        <el-button type="danger" plain :disabled="selectedIds.length === 0" @click="pointStore.removeSelected(deviceId)">删除</el-button>
      </div>
      <div class="point-toolbar-right">
        <input ref="fileInputRef" class="hidden-file-input" type="file" accept=".csv,text/csv" @change="handleImportFile" />
        <el-input v-model="keyword" placeholder="搜索点位名称/编码/地址" clearable :prefix-icon="Search" />
        <el-button @click="fileInputRef?.click()">导入 CSV</el-button>
        <el-button @click="exportCsv">导出 CSV</el-button>
        <el-button :loading="realtimeLoading" @click="loadRealtime">刷新实时值</el-button>
        <el-button :loading="pointLoading" :disabled="pointSaving" @click="pointStore.load(deviceId, true)">刷新配置</el-button>
        <el-button type="primary" :loading="pointSaving" :disabled="pointLoading || !isCurrent(deviceId)" @click="savePoints">保存</el-button>
      </div>
    </div>

    <el-alert v-if="pointError" :title="pointError" type="warning" :closable="false" />
    <el-alert v-if="realtimeError" :title="realtimeError" type="info" :closable="false" />

    <p class="point-workbench-note">表单、协议扩展和 JSON 编辑同一份点位配置；点位保存与设备连接配置保存相互独立。</p>

    <div class="point-workbench-grid">
      <details class="point-table-disclosure">
        <summary>点位矩阵<span>{{ points.length }} 个配置点位 · 展开选择或逐行编辑</span></summary>
      <section class="point-table-panel">
        <div class="point-table-meta">
          <span>点位数：{{ points.length }}</span>
          <span>协议：{{ activeProtocol?.title || protocolCode || '-' }}</span>
          <span>动态字段：{{ pointFields.length }}</span>
        </div>
        <el-table
          v-loading="pointLoading"
          :data="filteredPoints"
          height="560"
          row-key="pointId"
          border
          highlight-current-row
          @selection-change="handleSelectionChange"
          @row-click="selectPoint"
        >
          <el-table-column type="selection" width="44" />
          <el-table-column type="index" label="序号" width="58" />
          <el-table-column label="点位名称" min-width="150">
            <template #default="{ row }"><el-input v-model="row.pointName" /></template>
          </el-table-column>
          <el-table-column label="点位编码" min-width="150">
            <template #default="{ row }"><el-input v-model="row.pointCode" /></template>
          </el-table-column>
          <el-table-column label="地址" min-width="130">
            <template #default="{ row }"><el-input v-model="row.address" /></template>
          </el-table-column>
          <el-table-column label="数据类型" width="126">
            <template #default="{ row }">
              <el-select v-model="row.dataType" filterable>
                <el-option v-for="item in dataTypes" :key="item" :label="item" :value="item" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="读写" width="88">
            <template #default="{ row }">
              <el-select v-model="row.readWrite">
                <el-option label="R" value="R" />
                <el-option label="W" value="W" />
                <el-option label="RW" value="RW" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column v-for="field in tablePointFields" :key="field.name" :label="field.label || field.name" min-width="130">
            <template #default="{ row }">{{ displayExtraValue(row, field.name) }}</template>
          </el-table-column>
          <el-table-column label="当前值" min-width="120">
            <template #default="{ row }">{{ runtimeOf(row)?.currentValue ?? runtimeOf(row)?.value ?? '-' }}</template>
          </el-table-column>
          <el-table-column label="质量" width="100">
            <template #default="{ row }">
              <el-tag :type="qualityType(runtimeOf(row)?.quality)" effect="light">{{ qualityText(runtimeOf(row)?.quality) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="耗时ms" width="90">
            <template #default="{ row }">{{ runtimeOf(row)?.processCostMs ?? '-' }}</template>
          </el-table-column>
        </el-table>
      </section>
      </details>

      <aside class="point-detail-panel">
        <template v-if="selectedPoint">
          <div class="point-detail-head">
            <div>
              <h3>{{ selectedPoint.pointName || selectedPoint.pointCode || '未命名点位' }}</h3>
              <p>{{ selectedPoint.pointCode || '-' }} · {{ selectedPoint.address || '-' }}</p>
            </div>
            <div class="point-detail-head-actions">
              <el-tag :type="qualityType(runtimeOf(selectedPoint)?.quality)" effect="light">{{ qualityText(runtimeOf(selectedPoint)?.quality) }}</el-tag>
              <el-button size="small" @click="emitOpenRealtime">查看实时</el-button>
              <el-button size="small" @click="emitOpenHistory">查看历史</el-button>
            </div>
          </div>

          <div class="point-runtime-strip">
            <span>当前值：<strong>{{ runtimeOf(selectedPoint)?.currentValue ?? runtimeOf(selectedPoint)?.value ?? '-' }}</strong></span>
            <span>更新时间：{{ formatTime(runtimeOf(selectedPoint)?.timestamp || runtimeOf(selectedPoint)?.collectTime) }}</span>
          </div>

          <el-tabs v-model="detailTab" class="point-detail-tabs" tab-position="left">
            <el-tab-pane label="基础" name="basic">
              <div class="point-detail-form-grid">
                <label>点位名称<el-input v-model="selectedPoint.pointName" /></label>
                <label>点位编码<el-input v-model="selectedPoint.pointCode" /></label>
                <label>别名<el-input v-model="selectedPoint.pointAlias" /></label>
                <label class="long-field">地址<el-input v-model="selectedPoint.address" /></label>
                <label>分组<el-input v-model="selectedPoint.groupId" /></label>
                <label>单位<el-input v-model="selectedPoint.unit" /></label>
                <label>数据类型<el-select v-model="selectedPoint.dataType" filterable><el-option v-for="item in dataTypes" :key="item" :label="item" :value="item" /></el-select></label>
                <label>读写<el-select v-model="selectedPoint.readWrite"><el-option label="只读 R" value="R" /><el-option label="只写 W" value="W" /><el-option label="读写 RW" value="RW" /></el-select></label>
                <label class="wide-field">备注<el-input v-model="selectedPoint.remark" type="textarea" :rows="2" /></label>
              </div>
              <section class="point-build-reference" aria-label="只读构建字段">
                <h4>只读构建字段</h4>
                <dl>
                  <div><dt>点位 ID</dt><dd>{{ selectedPoint.pointId ?? '-' }}</dd></div>
                  <div><dt>设备 ID</dt><dd>{{ selectedPoint.deviceId ?? '-' }}</dd></div>
                  <div><dt>基础采集周期</dt><dd>{{ selectedPoint.baseCollectionInterval ?? '-' }}<span v-if="selectedPoint.baseCollectionInterval != null"> ms</span></dd></div>
                  <div><dt>当前采集周期</dt><dd>{{ selectedPoint.currentCollectionInterval ?? '-' }}<span v-if="selectedPoint.currentCollectionInterval != null"> ms</span></dd></div>
                </dl>
              </section>
            </el-tab-pane>

            <el-tab-pane label="数据处理" name="data">
              <div class="point-detail-form-grid">
                <label>采集模式<el-select v-model="selectedPoint.collectionMode"><el-option label="轮询" value="POLLING" /><el-option label="订阅" value="SUBSCRIPTION" /><el-option label="事件" value="EVENT" /><el-option label="手动" value="MANUAL" /></el-select></label>
                <label>缩放系数<el-input-number v-model="selectedPoint.scalingFactor" :step="0.1" /></label>
                <label>偏移量<el-input-number v-model="selectedPoint.offset" :step="0.1" /></label>
                <label>死区<el-input-number v-model="selectedPoint.deadband" :step="0.01" /></label>
                <label>最小值<el-input-number v-model="selectedPoint.minValue" /></label>
                <label>最大值<el-input-number v-model="selectedPoint.maxValue" /></label>
                <label>精度<el-input-number v-model="selectedPoint.precision" :min="0" /></label>
                <label>优先级<el-input-number v-model="selectedPoint.priority" :min="0" /></label>
                <label>缓存<el-switch v-model="selectedPoint.cacheEnabled" :active-value="1" :inactive-value="0" /></label>
                <label>缓存时长ms<el-input-number v-model="selectedPoint.cacheDuration" :min="0" /></label>
              </div>
            </el-tab-pane>

            <el-tab-pane label="上报参数" name="report">
              <div class="point-detail-form-grid">
                <label>启用上报<el-switch v-model="additionalConfigModel.reportEnabled" @change="applyAdditionalConfigModel" /></label>
                <label>reportField<el-input v-model="additionalConfigModel.reportField" @change="applyAdditionalConfigModel" /></label>
                <label>变化阈值<el-input-number v-model="additionalConfigModel.changeThreshold" :step="0.01" @change="applyAdditionalConfigModel" /></label>
                <label>最小间隔ms<el-input-number v-model="additionalConfigModel.changeMinIntervalMs" :min="0" @change="applyAdditionalConfigModel" /></label>
                <label>事件上报<el-switch v-model="additionalConfigModel.eventEnabled" @change="applyAdditionalConfigModel" /></label>
                <label>事件间隔ms<el-input-number v-model="additionalConfigModel.eventMinIntervalMs" :min="0" @change="applyAdditionalConfigModel" /></label>
                <label>Redis Stream<el-switch v-model="additionalConfigModel.streamEnabled" @change="applyAdditionalConfigModel" /></label>
                <label>历史存储<el-switch v-model="additionalConfigModel.historyEnabled" @change="applyAdditionalConfigModel" /></label>
              </div>
            </el-tab-pane>

            <el-tab-pane label="协议扩展" name="protocol">
              <el-alert v-if="pointFields.length === 0" title="当前协议没有 pointFields 动态字段" type="info" :closable="false" />
              <div v-else class="protocol-form-grid">
                <el-form-item v-for="field in pointFields" :key="field.name" :label="field.label || field.name" :required="field.required" class="point-protocol-field" :class="{ 'is-number': field.type === 'number' || field.type === 'integer', 'is-select': Boolean(field.options?.length), 'is-long': field.type === 'object' || field.type === 'textarea' || /address|url|topic|path|node|identifier|connectionstring/i.test(field.name) }" :data-field="field.name" :style="{ '--option-width': `${Math.max(160, Math.min(560, Math.max(...(field.options || []).map(option => Array.from(option).reduce((width, char) => width + ((char.codePointAt(0) || 0) > 255 ? 13 : 7.5), 0))) + 48))}px` }">
                  <el-switch v-if="field.type === 'boolean'" v-model="pointExtraModel[field.name]" @change="applyExtraModel" />
                  <el-select v-else-if="field.options?.length" v-model="pointExtraModel[field.name]" clearable filterable @change="applyExtraModel">
                    <el-option v-for="option in field.options" :key="option" :label="option" :value="option" />
                  </el-select>
                  <el-input-number v-else-if="field.type === 'number' || field.type === 'integer'" v-model="pointExtraModel[field.name]" controls-position="right" @change="applyExtraModel" />
                  <el-input v-else v-model="pointExtraModel[field.name]" @change="applyExtraModel" />
                  <small v-if="displayProtocolFieldDescription(field.description)" class="field-description">{{ displayProtocolFieldDescription(field.description) }}</small>
                </el-form-item>
              </div>
            </el-tab-pane>

            <el-tab-pane label="告警" name="alarm">
              <div class="point-detail-form-grid">
                <label>启用告警<el-switch v-model="selectedPoint.alarmEnabled" :active-value="1" :inactive-value="0" /></label>
              </div>
              <div class="json-panel-actions">
                <span>alarmRule JSON</span>
                <el-button @click="formatAlarmRuleJson">格式化</el-button>
                <el-button type="primary" plain @click="applyAlarmRuleJson">应用</el-button>
              </div>
              <textarea v-model="alarmRuleText" class="point-json-textarea" spellcheck="false"></textarea>
            </el-tab-pane>

            <el-tab-pane label="JSON" name="json">
              <div class="json-panel-actions">
                <span>additionalConfig JSON</span>
                <el-button @click="formatAdditionalConfigJson">格式化</el-button>
                <el-button type="primary" plain @click="applyAdditionalConfigJson">应用</el-button>
              </div>
              <textarea v-model="additionalConfigText" class="point-json-textarea" spellcheck="false"></textarea>
            </el-tab-pane>
          </el-tabs>
        </template>
        <el-empty v-else description="请选择一个点位查看详情" />
      </aside>
    </div>

    <PointBatchEditDialog v-model="batchDialogVisible" :selected-count="selectedIds.length" @apply="pointStore.applyBatch(deviceId, $event)" />
    <PointGenerateDialog v-model="generateDialogVisible" @generate="pointStore.appendGeneratedPoints(deviceId, $event)" />

    <el-dialog v-model="importPreviewVisible" title="点位导入预览" width="min(920px, calc(100vw - 32px))" class="point-import-preview-dialog">
      <div class="point-import-preview-head">
        <div>
          <strong>{{ importPreviewLabel || '导入文件' }}</strong>
          <p v-if="importPreview">{{ importPreview.summary }}</p>
        </div>
        <div class="point-import-preview-stats" v-if="importPreview">
          <el-tag effect="light">共 {{ importPreview.rows.length }} 条</el-tag>
          <el-tag v-if="importPreview.duplicatePointCodes.length" type="warning" effect="light">编码重复 {{ importPreview.duplicatePointCodes.length }}</el-tag>
          <el-tag v-if="importPreview.duplicateAddresses.length" type="warning" effect="light">地址重复 {{ importPreview.duplicateAddresses.length }}</el-tag>
        </div>
      </div>
      <el-alert v-if="importPreview && importPreview.warnings.length" :title="importPreview.warnings.join('；')" type="warning" :closable="false" />
      <div class="point-import-preview-table">
        <table>
          <thead>
            <tr><th>点位名称</th><th>点位编码</th><th>地址</th><th>数据类型</th><th>读写</th><th>单位</th><th>报警</th></tr>
          </thead>
          <tbody>
            <tr v-if="!importPreview || importPreview.rows.length === 0"><td colspan="7" class="exact-empty">未解析到可导入点位</td></tr>
            <tr v-for="row in importPreview?.rows || []" :key="`${row.pointId || row.pointCode || row.address}`">
              <td>{{ row.pointName || '-' }}</td>
              <td>{{ row.pointCode || '-' }}</td>
              <td>{{ row.address || '-' }}</td>
              <td>{{ row.dataType || '-' }}</td>
              <td>{{ row.readWrite || '-' }}</td>
              <td>{{ row.unit || '-' }}</td>
              <td>{{ row.alarmEnabled ? '启用' : '关闭' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <template #footer>
        <el-button @click="cancelImportPreview">取消</el-button>
        <el-button type="primary" :disabled="!importPreview || importPreview.rows.length === 0" @click="confirmImportPreview">确认导入</el-button>
      </template>
    </el-dialog>
   </section>
 </template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Search } from "@element-plus/icons-vue";
import { ElMessage } from "element-plus";

import { getDeviceRealtimeData } from "@/api/data.api";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { normalizeRealtimeRows } from "@/features/realtime/utils/realtime-utils";
import { displayProtocolFieldDescription } from "@/components/protocol/protocol-form-utils";
import PointBatchEditDialog from "./PointBatchEditDialog.vue";
import PointGenerateDialog from "./PointGenerateDialog.vue";
import { downloadPointCsv, parsePointCsv, validatePointImportFile } from "../utils/point-excel-utils";
import {
  applyPointExtraModel,
  buildPointExtraModel,
  buildPointImportPreview,
  buildPointLocationTarget,
  buildPointRuntimeLookup,
  formatJsonForTextarea,
  getPointExtraValue,
  parseJsonTextarea,
  resolvePointRuntime,
  type PointExtraModel,
  type PointImportPreview,
  type PointLocationTarget
} from "../utils/point-editor-utils";
import {
  buildPointRealtimeRequestContext,
  isSamePointRealtimeRequestContext
} from "../utils/point-realtime-lifecycle";
import { usePointStore } from "@/stores/point.store";
import type { RealtimePointRow } from "@/types/monitor";
import type { DataPoint } from "@/types/point";
import type { ProtocolSchema } from "@/types/protocol";

const props = defineProps<{
  deviceId: string;
  isCurrent: (id: string) => boolean;
  protocol?: ProtocolSchema | null;
  protocolCode?: string;
}>();

const emit = defineEmits<{
  "open-history": [target: PointLocationTarget];
  "open-realtime": [target: PointLocationTarget];
}>();

const pointStore = usePointStore();
const keyword = ref("");
const batchDialogVisible = ref(false);
const generateDialogVisible = ref(false);
const fileInputRef = ref<HTMLInputElement | null>(null);
const selectedPointId = ref("");
const detailTab = ref("basic");
const realtimeRows = ref<RealtimePointRow[]>([]);
const realtimeLoading = ref(false);
const realtimeError = ref("");
const pointExtraModel = ref<PointExtraModel>({});
const additionalConfigModel = ref<Record<string, unknown>>({});
const additionalConfigText = ref("{}");
const alarmRuleText = ref("{}");
const importPreviewVisible = ref(false);
const importPreview = ref<PointImportPreview | null>(null);
const importPreviewLabel = ref("");

const realtimeRequestOwner = createLatestRequestOwner(isSamePointRealtimeRequestContext);

const points = computed(() => pointStore.getPoints(props.deviceId));
const selectedIds = computed(() => pointStore.getSelectedIds(props.deviceId));
const pointLoading = computed(() => pointStore.isLoading(props.deviceId));
const pointSaving = computed(() => pointStore.isSaving(props.deviceId));
const pointError = computed(() => pointStore.errorFor(props.deviceId));
const activeProtocol = computed(() => props.protocol || null);
const protocolCode = computed(() => props.protocolCode || activeProtocol.value?.protocol || "");
const pointFields = computed(() => activeProtocol.value?.pointFields || []);
const tablePointFields = computed(() => pointFields.value.slice(0, 3));
const dataTypes = computed(() => activeProtocol.value?.dataTypes?.length
  ? activeProtocol.value.dataTypes
  : ["BOOL", "INT", "UINT", "DINT", "FLOAT", "DOUBLE", "STRING"]);
const runtimeLookup = computed(() => buildPointRuntimeLookup(realtimeRows.value));
const filteredPoints = computed(() => {
  const value = keyword.value.trim().toLowerCase();
  if (!value) {
    return points.value;
  }
  return points.value.filter((point) => [point.pointName, point.pointCode, point.address]
    .some((item) => String(item || "").toLowerCase().includes(value)));
});
const selectedPoint = computed(() => points.value.find((point) => point.pointId === selectedPointId.value) || points.value[0] || null);
const deviceId = computed(() => props.deviceId);

function handleSelectionChange(rows: DataPoint[]) {
  pointStore.setSelectedIds(props.deviceId, rows.map((row) => row.pointId || "").filter(Boolean));
}

function selectPoint(row: DataPoint) {
  selectedPointId.value = row.pointId || "";
  syncDetailModels();
}

function exportCsv() {
  downloadPointCsv(points.value, `${props.deviceId || 'device'}-points.csv`);
}

async function handleImportFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) {
    return;
  }
  try {
    validatePointImportFile(file);
    const content = await file.text();
    const preview = buildPointImportPreview(parsePointCsv(content), protocolCode.value);
    importPreview.value = preview;
    importPreviewLabel.value = file.name;
    importPreviewVisible.value = true;
  } catch (error) {
    ElMessage.warning(error instanceof Error ? error.message : "点位文件导入失败");
  } finally {
    input.value = "";
  }
}

async function loadRealtime() {
  const requestContext = currentPointRealtimeContext();
  if (!requestContext.deviceId) {
    realtimeRequestOwner.invalidate();
    realtimeRows.value = [];
    realtimeError.value = "";
    realtimeLoading.value = false;
    return;
  }
  const ticket = realtimeRequestOwner.begin(requestContext);
  realtimeLoading.value = true;
  realtimeError.value = "";
  try {
    const response = await getDeviceRealtimeData(requestContext.deviceId);
    const nextRows = normalizeRealtimeRows(response, requestContext.deviceId);
    if (!realtimeRequestOwner.canCommit(ticket, currentPointRealtimeContext())) {
      return;
    }
    realtimeRows.value = nextRows;
  } catch (error) {
    if (!realtimeRequestOwner.canCommit(ticket, currentPointRealtimeContext())) {
      return;
    }
    realtimeError.value = error instanceof Error ? error.message : "实时数据加载失败";
  } finally {
    if (realtimeRequestOwner.isLatest(ticket)) {
      realtimeLoading.value = false;
    }
  }
}

function currentPointRealtimeContext() {
  return buildPointRealtimeRequestContext(props.deviceId);
}

let editorActive = true;
async function savePoints() {
  if (!editorActive || pointLoading.value || !props.isCurrent(props.deviceId)) return;
  applyAdditionalConfigJson(false);
  applyAlarmRuleJson(false);
  await pointStore.save(props.deviceId, id => editorActive && props.isCurrent(id));
}

function confirmImportPreview() {
  if (!importPreview.value) {
    return;
  }
  pointStore.replacePoints(props.deviceId, importPreview.value.rows);
  selectedPointId.value = pointStore.getPoints(props.deviceId)[0]?.pointId || "";
  syncDetailModels();
  importPreviewVisible.value = false;
  importPreview.value = null;
  importPreviewLabel.value = "";
}

function cancelImportPreview() {
  importPreviewVisible.value = false;
  importPreview.value = null;
  importPreviewLabel.value = "";
}

function emitOpenHistory() {
  if (!selectedPoint.value) {
    return;
  }
  emit("open-history", buildPointLocationTarget(selectedPoint.value, props.deviceId));
}

function emitOpenRealtime() {
  if (!selectedPoint.value) {
    return;
  }
  emit("open-realtime", buildPointLocationTarget(selectedPoint.value, props.deviceId));
}

function runtimeOf(point: DataPoint): RealtimePointRow | undefined {
  return resolvePointRuntime(runtimeLookup.value, point);
}

function qualityType(value: unknown): "success" | "warning" | "danger" | "info" {
  const quality = String(value || "").toUpperCase();
  if (["GOOD", "OK", "SUCCESS", "100"].includes(quality)) {
    return "success";
  }
  if (["BAD", "ERROR", "FAILED"].includes(quality)) {
    return "danger";
  }
  if (["UNCERTAIN", "WARN", "WARNING"].includes(quality)) {
    return "warning";
  }
  return "info";
}

function qualityText(value: unknown): string {
  const quality = String(value || "UNKNOWN").toUpperCase();
  return {
    GOOD: "良好",
    OK: "良好",
    SUCCESS: "良好",
    BAD: "异常",
    ERROR: "异常",
    FAILED: "失败",
    UNCERTAIN: "不确定",
    WARN: "警告",
    WARNING: "警告",
    UNKNOWN: "未知"
  }[quality] || quality;
}

function displayExtraValue(point: DataPoint, fieldName: string): string {
  const value = fieldName === "collectionMode" ? point.collectionMode : getPointExtraValue(point, fieldName);
  return value === undefined || value === null || value === "" ? "-" : String(value);
}

function syncDetailModels() {
  const point = selectedPoint.value;
  if (!point) {
    pointExtraModel.value = {};
    additionalConfigModel.value = {};
    additionalConfigText.value = "{}";
    alarmRuleText.value = "{}";
    return;
  }
  pointExtraModel.value = buildPointExtraModel(pointFields.value, point);
  additionalConfigModel.value = { ...(point.additionalConfig || {}) };
  additionalConfigText.value = formatJsonForTextarea(point.additionalConfig || {});
  alarmRuleText.value = formatJsonForTextarea(parseAlarmRule(point.alarmRule));
}

function applyExtraModel() {
  const point = selectedPoint.value;
  if (!point) {
    return;
  }
  Object.assign(point, applyPointExtraModel(point, pointFields.value, pointExtraModel.value));
  additionalConfigModel.value = { ...(point.additionalConfig || {}) };
  additionalConfigText.value = formatJsonForTextarea(point.additionalConfig || {});
}

function applyAdditionalConfigModel() {
  const point = selectedPoint.value;
  if (!point) {
    return;
  }
  point.additionalConfig = { ...additionalConfigModel.value };
  additionalConfigText.value = formatJsonForTextarea(point.additionalConfig);
  pointExtraModel.value = buildPointExtraModel(pointFields.value, point);
}

function formatAdditionalConfigJson() {
  additionalConfigText.value = formatJsonForTextarea(parseJsonTextarea(additionalConfigText.value, {}));
}

function applyAdditionalConfigJson(showError = true) {
  const point = selectedPoint.value;
  if (!point) {
    return;
  }
  try {
    point.additionalConfig = parseJsonTextarea<Record<string, unknown>>(additionalConfigText.value, {});
    additionalConfigModel.value = { ...point.additionalConfig };
    pointExtraModel.value = buildPointExtraModel(pointFields.value, point);
    pointStore.clearError(props.deviceId);
  } catch (error) {
    if (showError) {
      pointStore.setError(props.deviceId, error instanceof Error ? `additionalConfig JSON 格式错误：${error.message}` : "additionalConfig JSON 格式错误");
    }
  }
}

function formatAlarmRuleJson() {
  alarmRuleText.value = formatJsonForTextarea(parseJsonTextarea(alarmRuleText.value, {}));
}

function applyAlarmRuleJson(showError = true) {
  const point = selectedPoint.value;
  if (!point) {
    return;
  }
  try {
    const parsed = parseJsonTextarea<Record<string, unknown>>(alarmRuleText.value, {});
    point.alarmRule = formatJsonForTextarea(parsed);
    pointStore.clearError(props.deviceId);
  } catch (error) {
    if (showError) {
      pointStore.setError(props.deviceId, error instanceof Error ? `alarmRule JSON 格式错误：${error.message}` : "alarmRule JSON 格式错误");
    }
  }
}

function parseAlarmRule(value: unknown): unknown {
  if (!value) {
    return {};
  }
  if (typeof value === "string") {
    try {
      return JSON.parse(value);
    } catch {
      return { raw: value };
    }
  }
  return value;
}

function formatTime(value: unknown): string {
  if (typeof value === "number") {
    return new Date(value).toLocaleString();
  }
  return value ? String(value) : "-";
}

onMounted(async () => {
  const id = props.deviceId;
  await pointStore.load(id);
  if (!editorActive || !props.isCurrent(id)) return;
  selectedPointId.value = points.value[0]?.pointId || "";
  syncDetailModels();
  void loadRealtime();
});
watch(() => props.deviceId, async (nextDeviceId) => {
  await pointStore.load(nextDeviceId);
  if (!editorActive || !props.isCurrent(nextDeviceId)) return;
  selectedPointId.value = pointStore.getPoints(nextDeviceId)[0]?.pointId || "";
  syncDetailModels();
  void loadRealtime();
});
watch(() => [selectedPoint.value?.pointId, pointFields.value.length], () => syncDetailModels());

onBeforeUnmount(() => {
  editorActive = false;
  realtimeRequestOwner.invalidate();
  realtimeLoading.value = false;
});
</script>

<style scoped>
.point-editor,
.point-workbench {
  display: flex;
  min-width: 0;
  min-height: 0;
  flex-direction: column;
  gap: 10px;
  color: var(--console-text-secondary);
}

.point-toolbar,
.point-workbench-note,
.point-workbench-grid {
  /* 嵌入宿主限制高度时保留内容自然尺寸，由宿主滚动，避免字段和章节被压缩裁切。 */
  flex-shrink: 0;
}

.point-toolbar {
  position: sticky;
  z-index: 3;
  display: flex;
  min-height: 42px;
  padding: 8px 0;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  border-bottom: 1px solid var(--console-border-soft);
  background: var(--console-bg);
}

.point-toolbar-left,
.point-toolbar-right,
.point-detail-head-actions,
.json-panel-actions,
.point-import-preview-stats {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.point-toolbar-right {
  flex: 1 1 520px;
  justify-content: flex-end;
  overflow: visible;
}

.point-toolbar-right :deep(.el-input) {
  flex: 0 1 clamp(180px, 18vw, 230px);
  width: clamp(180px, 18vw, 230px);
}

.point-workbench-grid {
  display: flex;
  min-width: 0;
  min-height: 0;
  flex-direction: column;
  gap: 16px;
}

.point-table-disclosure {
  min-width: 0;
  order: 1;
  border: 0;
  border-radius: 5px;
  background: var(--console-panel);
}

.point-table-disclosure > summary {
  display: flex;
  min-height: 44px;
  padding: 12px 14px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  cursor: pointer;
}

.point-table-disclosure > summary span {
  color: var(--console-text-muted);
  font-size: 11px;
}

.point-table-disclosure > summary:focus-visible {
  outline: 2px solid var(--console-primary);
  outline-offset: -3px;
}

.point-table-disclosure .point-table-panel {
  border: 0;
  border-top: 1px solid var(--console-border-soft);
  border-radius: 0;
}

.point-table-panel,
.point-detail-panel,
.point-runtime-strip {
  color: var(--console-text-secondary);
  border: 0;
  border-radius: var(--console-radius-panel);
  background: var(--console-panel);
}

.point-table-panel,
.point-detail-panel {
  min-width: 0;
  padding: 16px;
}

.point-table-meta,
.point-detail-head p,
.point-runtime-strip,
.point-detail-form-grid label,
.field-description {
  color: var(--console-text-muted);
}

.point-table-meta {
  display: flex;
  min-height: 24px;
  margin-bottom: 8px;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 12px;
}

.point-detail-panel {
  position: static;
  display: flex;
  order: 0;
  max-height: none;
  flex-direction: column;
  overflow: hidden;
}

.point-detail-head {
  display: flex;
  min-width: 0;
  margin-bottom: 8px;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  flex: none;
  flex-wrap: wrap;
}

.point-detail-head h3,
.point-runtime-strip strong,
.json-panel-actions span,
.point-import-preview-head strong {
  margin: 0;
  color: var(--console-text-primary);
}

.point-detail-head p,
.point-import-preview-head p {
  margin: 3px 0 0;
  font-size: 12px;
  overflow-wrap: anywhere;
}

.point-runtime-strip {
  display: flex;
  min-height: 34px;
  margin-bottom: 8px;
  padding: 7px 9px;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 12px;
  flex: none;
  background: var(--console-bg-soft);
  overflow-wrap: anywhere;
}

.point-detail-tabs {
  display: grid;
  min-width: 0;
  min-height: 0;
  grid-template-columns: 150px minmax(0, 1fr);
  border: 0;
  border-radius: 5px;
  overflow: hidden;
}

.point-detail-tabs :deep(.el-tabs__header) {
  margin: 0;
  padding: 12px 10px;
  border-right: 1px solid var(--console-border-soft);
  background: var(--console-bg-soft);
}

.point-detail-tabs :deep(.el-tabs__nav-wrap::after),
.point-detail-tabs :deep(.el-tabs__active-bar) {
  display: none;
}

.point-detail-tabs :deep(.el-tabs__item.is-left) {
  height: 40px;
  margin-bottom: 3px;
  padding: 0 11px;
  justify-content: flex-start;
  border-radius: 4px;
  font-size: 12px;
  text-align: left;
}

.point-detail-tabs :deep(.el-tabs__item.is-active) {
  color: var(--console-info-text);
  background: var(--app-color-info-soft);
  box-shadow: inset 3px 0 var(--console-primary);
}

.point-detail-tabs :deep(.el-tabs__item:focus-visible) {
  outline: 2px solid var(--console-primary);
  outline-offset: -2px;
}

.point-detail-tabs :deep(.el-tabs__content) {
  min-width: 0;
  min-height: 340px;
  max-height: min(680px, 64dvh);
  padding: 18px 20px;
  overflow: auto;
  overscroll-behavior: contain;
}

.point-build-reference {
  margin-top: 20px;
  padding-top: 14px;
  border-top: 1px solid var(--console-border-soft);
}

.point-build-reference h4 {
  margin: 0 0 12px;
  color: var(--console-text-secondary);
  font-size: 12px;
  font-weight: 500;
}

.point-build-reference dl {
  display: flex;
  margin: 0;
  gap: 12px 22px;
  flex-wrap: wrap;
}

.point-build-reference dl > div {
  min-width: 0;
  max-width: 100%;
}

.point-build-reference dt {
  color: var(--console-text-muted);
  font-size: 11px;
}

.point-build-reference dd {
  margin: 5px 0 0;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.point-editor .point-detail-tabs :deep(.el-tab-pane) {
  min-height: 0;
}

.point-detail-form-grid,
.protocol-form-grid {
  display: flex;
  min-width: 0;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 16px 20px;
}

.point-detail-form-grid label {
  display: flex;
  width: min(240px, 100%);
  min-width: 0;
  max-width: 100%;
  flex: none;
  flex-direction: column;
  gap: 6px;
  color: var(--console-text-secondary);
  font-size: var(--app-font-size-secondary);
}

.point-detail-form-grid label:has(.el-input-number),
.point-detail-form-grid label:has(.el-switch) {
  width: min(160px, 100%);
}

.point-detail-form-grid label:has(.el-select) {
  width: min(200px, 100%);
}

.point-detail-form-grid label.long-field {
  width: min(360px, 100%);
}

.point-detail-form-grid label.wide-field {
  width: 100%;
}

.point-detail-form-grid :deep(.el-input),
.point-detail-form-grid :deep(.el-select),
.point-detail-form-grid :deep(.el-input-number) {
  width: 100%;
  max-width: 100%;
  min-width: 0;
}

.protocol-form-grid :deep(.el-form-item) {
  --field-width: 240px;
  display: flex;
  width: min(var(--field-width), 100%);
  min-width: 0;
  max-width: 100%;
  margin: 0;
  flex: none;
  flex-direction: column;
  align-items: flex-start;
}

.protocol-form-grid :deep(.point-protocol-field.is-long) {
  --field-width: 560px;
}

.protocol-form-grid :deep(.point-protocol-field.is-number) {
  --field-width: 160px;
}

.protocol-form-grid :deep(.point-protocol-field.is-select) {
  --field-width: var(--option-width);
}

.protocol-form-grid :deep(.el-form-item__content) {
  display: flex;
  width: 100%;
  min-width: 0;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
  line-height: 1.7;
}

.protocol-form-grid :deep(.el-input),
.protocol-form-grid :deep(.el-select),
.protocol-form-grid :deep(.el-input-number) {
  width: 100%;
  min-width: 0;
  max-width: 100%;
}

.protocol-form-grid :deep(.el-form-item__label) {
  height: auto;
  padding: 0 0 6px;
  color: var(--console-text-secondary);
  font-size: var(--app-font-size-secondary);
  line-height: 1.5;
  white-space: normal;
  overflow-wrap: anywhere;
}

.json-panel-actions {
  justify-content: space-between;
  margin-bottom: 8px;
}

.point-json-textarea {
  box-sizing: border-box;
  width: 100%;
  max-width: 100%;
  min-height: 280px;
  padding: 10px;
  color: var(--console-code-text);
  border: 1px solid var(--console-border-soft);
  border-radius: var(--console-radius-lg);
  background: var(--console-code-bg);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
  resize: vertical;
}

.hidden-file-input {
  display: none;
}

:global(.point-import-preview-dialog.el-dialog),
:global(.point-import-preview-dialog .el-dialog__header),
:global(.point-import-preview-dialog .el-dialog__body),
:global(.point-import-preview-dialog .el-dialog__footer),
.point-import-preview-table {
  color: var(--console-text-secondary);
  border-color: var(--console-border-soft);
  background: var(--console-panel);
}

.point-import-preview-head {
  display: flex;
  margin-bottom: 10px;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.point-import-preview-table {
  max-height: 430px;
  overflow: auto;
  border: 0;
  border-radius: var(--console-radius-lg);
}

.point-import-preview-table table {
  width: 100%;
  min-width: 700px;
  border-collapse: collapse;
  font-size: 12px;
}

.point-import-preview-table th,
.point-import-preview-table td {
  padding: 8px 10px;
  border-bottom: 1px solid var(--console-border-soft);
  text-align: left;
}

.point-import-preview-table th {
  position: sticky;
  top: 0;
  color: var(--console-text-primary);
  background: var(--console-bg-soft);
}

.point-import-preview-table td {
  color: var(--console-text-muted);
}

@media (max-width: 1080px) {
  .point-toolbar {
    align-items: flex-start;
    flex-direction: column;
  }

  .point-toolbar-right {
    width: 100%;
    flex: auto;
    justify-content: flex-start;
  }
}

.point-workbench-note {
  margin: 0;
  color: var(--console-text-muted);
  font-size: 11px;
  line-height: 1.7;
}

:global(.point-import-preview-dialog.el-dialog) {
  display: flex;
  max-height: 90dvh;
  flex-direction: column;
  overflow: hidden;
}

:global(.point-import-preview-dialog .el-dialog__header),
:global(.point-import-preview-dialog .el-dialog__footer) {
  flex: none;
}

:global(.point-import-preview-dialog .el-dialog__body) {
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
}

@media (max-width: 600px) {
  .point-detail-tabs {
    display: flex;
    flex-direction: column;
  }

  .point-detail-tabs :deep(.el-tabs__content) {
    min-height: 260px;
    padding: 14px 12px;
    order: 0;
  }

  .point-detail-tabs :deep(.el-tabs__header) {
    max-width: 100%;
    padding: 6px;
    order: 1;
    border-top: 1px solid var(--console-border-soft);
    border-right: 0;
  }

  .point-detail-tabs :deep(.el-tabs__nav) {
    display: flex;
    flex-wrap: wrap;
  }

  .point-detail-tabs :deep(.el-tabs__item.is-left) {
    height: 34px;
    margin: 0;
    padding: 0 9px;
  }

  .point-table-panel,
  .point-detail-panel {
    padding: 12px;
  }

  .point-json-textarea {
    min-height: 220px;
  }

  .point-detail-form-grid,
  .protocol-form-grid {
    flex-direction: column;
  }

  .point-toolbar-right :deep(.el-input) {
    width: 100%;
    flex-basis: 100%;
  }

  .point-toolbar :deep(.el-button) {
    margin-left: 0;
  }

  .point-import-preview-head {
    flex-direction: column;
  }
}
</style>
