<template>
  <section class="point-editor point-workbench" @keydown.ctrl.s.prevent="savePoints" @keydown.alt.n.prevent="addRow()">
    <div class="point-toolbar">
      <div class="point-toolbar-left" :inert="rowsLocked">
        <el-button type="primary" :disabled="rowsLocked" title="Alt+N" @click="addRow()">新增点位</el-button>
        <el-button :disabled="rowsLocked || !selectedPoint" @click="copyRow">复制当前点</el-button>
        <el-button :disabled="rowsLocked" @click="!rowsLocked && (generateDialogVisible = true)">批量生成</el-button>
        <el-button :disabled="rowsLocked || selectedIds.length === 0" @click="batchDialogVisible = true">批量编辑</el-button>
        <el-button type="danger" plain :disabled="rowsLocked || selectedIds.length === 0" @click="!rowsLocked && pointStore.removeSelected(deviceId)">删除</el-button>
      </div>
      <div class="point-toolbar-right">
        <el-button :aria-pressed="advancedMode" :disabled="dialogOpen || !!draft?.raw.size" @click="toggleEditorMode">
          {{ advancedMode ? '返回普通模式' : '高级设置' }}
        </el-button>
        <el-input v-model="keyword" placeholder="搜索点位名称/编码/地址" clearable :prefix-icon="Search" />
        <PointExchange :device-id="deviceId" :protocol="protocolCode" :schema="activeProtocol" :points="points"
          :editor-session="session" :config-version="draft?.base?.configVersion"
          :revision="draft?.base?.persistedRevision" :draft-key="draftKey" :disabled="rowsLocked || batchDialogVisible || generateDialogVisible"
          :replace="replaceRows" :replace-all="draft?.replaceAll" @busy="importing = $event" />
        <el-button :disabled="!ownsEditor()" :loading="realtimeLoading" @click="loadRealtime">刷新实时值</el-button>
        <el-button :loading="pointLoading" :disabled="pointSaving || !ownsEditor() || confirming" @click="reload">{{ protectedDraft ? '回读对比' : '刷新配置' }}</el-button>
        <el-button type="primary" :loading="pointSaving" :disabled="locked || dialogOpen" @click="savePoints">保存</el-button>
      </div>
    </div>

    <div v-if="!writable" role="alert">{{ notice }} <el-button :disabled="access.loading" @click="refresh">重新核对权限</el-button></div>
    <el-alert v-else-if="draft?.review" :title="`${draft.review} 草稿已保留，不可重提。`" type="warning" :closable="false" />
    <el-alert v-else-if="draft?.notice" :title="draft.notice" type="success" :closable="false" />
    <el-alert v-if="pointError" :title="pointError" type="warning" :closable="false" />
    <div v-if="draft?.base && !pointLoading && !pointSaving && !draft.review && (!activeProtocol || activeProtocol.protocol !== protocolCode || draft.base.device.protocolType !== protocolCode)" role="alert">设备协议与当前字段定义未核实，请重新读取连接及点位配置。</div>
    <div v-if="draft?.issue" role="alert">{{ draft.issue.message }} <el-button @click="locateIssue">定位错误</el-button></div>
    <div v-if="draft?.comparison" class="point-comparison" role="status">
      草稿修订 {{ draft.base?.persistedRevision }} · 回读修订 {{ draft.comparison.bundle.persistedRevision }} ·
      {{ draft.comparison.differences.length ? '点位差异或提示：' : '已提交的点位字段一致，回读不证明上次提交结果。' }}
      <ul v-if="draft.comparison.differences.length"><li v-for="(item, index) in draft.comparison.differences" :key="index">{{ item }}</li></ul>
      <el-button :disabled="pointSaving || pointLoading || confirming" @click="adoptReadback">放弃草稿并加载回读配置</el-button>
    </div>
    <el-alert v-if="realtimeError" :title="realtimeError" type="info" :closable="false" />

    <p class="point-workbench-note" role="status">
      {{ pointSaving ? '正在校验、保存或回读，请等待核对结束。' : draft?.dirty ? '有未保存的点位修改。' : '点位和连接配置请分别保存。' }}
      <span v-if="draft?.raw.size">有 {{ draft.raw.size }} 个点位的 JSON 尚未应用。请应用或放弃原文后再修改扩展或调整点表。</span>
      <el-button v-if="pendingJson" :disabled="locked" @click="discardRaw">放弃当前行 JSON 修改</el-button>
    </p>

    <details v-if="draft?.base" class="point-tools">
      <summary>协议能力与只读调试 · {{ activeProtocol?.title || protocolCode }}</summary>
      <ProtocolCapabilityPanel :protocol="protocolCode" />
      <p v-if="!debugSource" role="status">请核对连接草稿及点位修订。未能匹配时不会改用原连接试读。</p>
      <p v-else-if="connectionDirty" role="status">试读使用尚未保存的连接草稿。保存点位不会保存连接参数。</p>
      <DeviceDebugPanel v-if="debugSource" :device="debugSource.device" :schema="activeProtocol" :connection="debugSource.connection"
        :target-device-id="deviceId" :draft-id="debugKey" :points="points" :disabled="rowsLocked || dialogOpen" :current="debugSource.current"
        @add="debugAdd" @locate="debugLocate" />
    </details>
    <div v-if="draft" class="point-workbench-grid" :inert="pointLoading || pointSaving || confirming">
      <details ref="matrix" class="point-table-disclosure" open>
        <summary>点位矩阵<span>{{ points.length }} 个配置点位 · 展开选择或逐行编辑</span></summary>
      <section class="point-table-panel">
        <div class="point-table-meta">
          <span>匹配 {{ filteredPoints.length }} / {{ points.length }} · 已选 {{ selectedIds.length }}</span>
          <el-button v-if="revealId" link @click="revealId = ''">恢复筛选</el-button>
          <span>协议：{{ activeProtocol?.title || protocolCode || '-' }}</span>
          <span>动态字段：{{ pointFields.length }}</span>
        </div>
        <el-table
          v-loading="pointLoading"
          :data="pageRows"
          height="560"
          row-key="pointId"
          border
          :current-row-key="selectedPoint?.pointId"
          highlight-current-row
          @row-click="selectPoint"
        >
          <el-table-column width="48">
            <template #header><input type="checkbox" aria-label="全选当前页" :checked="pageChecked" :disabled="rowsLocked" @change="checkRows(pageRows, $event)" /></template>
            <template #default="{ row }"><input type="checkbox" :aria-label="`选择 ${row.pointCode}`" :disabled="rowsLocked" :checked="checked.has(row.pointId)" @click.stop @change="checkRows([row], $event)" /></template>
          </el-table-column>
          <el-table-column type="index" :index="(page - 1) * pageSize + 1" label="序号" width="58" />
          <el-table-column label="点位名称" min-width="150">
            <template #default="{ row }"><el-input :disabled="locked" :model-value="row.pointName" @update:model-value="editCell(row, 'pointName', $event)" /></template>
          </el-table-column>
          <el-table-column label="点位编码" min-width="150">
            <template #default="{ row }"><el-input :disabled="locked" :model-value="row.pointCode" @update:model-value="editCell(row, 'pointCode', $event)" /></template>
          </el-table-column>
          <el-table-column label="地址" min-width="130">
            <template #default="{ row }"><el-input :disabled="locked" :model-value="row.address" @update:model-value="editCell(row, 'address', $event)" /></template>
          </el-table-column>
          <el-table-column label="数据类型" width="126">
            <template #default="{ row }">
              <el-select :disabled="locked" :model-value="row.dataType" @update:model-value="editCell(row, 'dataType', $event)" filterable>
                <el-option v-for="item in dataTypes" :key="item" :label="item" :value="item" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="读写" width="88">
            <template #default="{ row }">
              <el-select :disabled="locked" :model-value="row.readWrite" @update:model-value="editCell(row, 'readWrite', $event)">
                <el-option label="R" value="R" />
                <el-option v-if="activeProtocol?.writable" label="W" value="W" />
                <el-option v-if="activeProtocol?.writable" label="RW" value="RW" />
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
        <el-pagination v-model:current-page="page" :page-size="pageSize" :total="filteredPoints.length" layout="total, prev, pager, next" />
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

          <el-tabs :key="selectedPoint.pointId" v-model="detailTab" class="point-detail-tabs" tab-position="left">
            <el-tab-pane label="基础" name="basic">
              <div class="point-detail-form-grid">
                <label>点位名称<el-input :disabled="locked" :model-value="selectedPoint.pointName" @update:model-value="editCell(selectedPoint, 'pointName', $event)" /></label>
                <label>点位编码<el-input :disabled="locked" :model-value="selectedPoint.pointCode" @update:model-value="editCell(selectedPoint, 'pointCode', $event)" /></label>
                <label>别名<el-input :disabled="locked" :model-value="selectedPoint.pointAlias" @update:model-value="editCell(selectedPoint, 'pointAlias', $event)" /></label>
                <label class="long-field">地址<el-input :disabled="locked" :model-value="selectedPoint.address" @update:model-value="editCell(selectedPoint, 'address', $event)" /></label>
                <label>分组<el-input :disabled="locked" :model-value="selectedPoint.groupId" @update:model-value="editCell(selectedPoint, 'groupId', $event)" /></label>
                <label>单位<el-input :disabled="locked" :model-value="selectedPoint.unit" @update:model-value="editCell(selectedPoint, 'unit', $event)" /></label>
                <label>数据类型<el-select :disabled="locked" :model-value="selectedPoint.dataType" @update:model-value="editCell(selectedPoint, 'dataType', $event)" filterable><el-option v-for="item in dataTypes" :key="item" :label="item" :value="item" /></el-select></label>
                <label>读写<el-select :disabled="locked" :model-value="selectedPoint.readWrite" @update:model-value="editCell(selectedPoint, 'readWrite', $event)"><el-option label="只读 R" value="R" /><el-option label="只写 W" value="W" /><el-option label="读写 RW" value="RW" /></el-select></label>
                <label class="wide-field">备注<el-input :disabled="locked" :model-value="selectedPoint.remark" @update:model-value="editCell(selectedPoint, 'remark', $event)" type="textarea" :rows="2" /></label>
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
                <label>采集模式<el-select :disabled="locked" :model-value="selectedPoint.collectionMode" @update:model-value="editCell(selectedPoint, 'collectionMode', $event)"><el-option label="轮询" value="POLLING" /><el-option label="订阅" value="SUBSCRIPTION" /><el-option label="事件" value="EVENT" /><el-option label="手动" value="MANUAL" /></el-select></label>
                <label>缩放系数<el-input-number :disabled="locked" :model-value="selectedPoint.scalingFactor" @update:model-value="editCell(selectedPoint, 'scalingFactor', $event)" :step="0.1" /></label>
                <label>偏移量<el-input-number :disabled="locked" :model-value="selectedPoint.offset" @update:model-value="editCell(selectedPoint, 'offset', $event)" :step="0.1" /></label>
                <label>死区<el-input-number :disabled="locked" :model-value="selectedPoint.deadband" @update:model-value="editCell(selectedPoint, 'deadband', $event)" :step="0.01" /></label>
                <label>最小值<el-input-number :disabled="locked" :model-value="selectedPoint.minValue" @update:model-value="editCell(selectedPoint, 'minValue', $event)" /></label>
                <label>最大值<el-input-number :disabled="locked" :model-value="selectedPoint.maxValue" @update:model-value="editCell(selectedPoint, 'maxValue', $event)" /></label>
                <label>精度<el-input-number :disabled="locked" :model-value="selectedPoint.precision" @update:model-value="editCell(selectedPoint, 'precision', $event)" :min="0" /></label>
                <label>优先级<el-input-number :disabled="locked" :model-value="selectedPoint.priority" @update:model-value="editCell(selectedPoint, 'priority', $event)" :min="0" /></label>
                <label>缓存<el-switch :disabled="locked" :model-value="selectedPoint.cacheEnabled" @update:model-value="editCell(selectedPoint, 'cacheEnabled', $event)" :active-value="1" :inactive-value="0" /></label>
                <label>缓存时长ms<el-input-number :disabled="locked" :model-value="selectedPoint.cacheDuration" @update:model-value="editCell(selectedPoint, 'cacheDuration', $event)" :min="0" /></label>
              </div>
            </el-tab-pane>

            <el-tab-pane v-if="advancedMode" label="上报参数" name="report">
              <div class="point-detail-form-grid">
                <label>启用上报<el-switch :disabled="locked || pendingJson" :model-value="additionalConfigModel.reportEnabled" @update:model-value="editReport('reportEnabled', $event)" /></label>
                <label>reportField<el-input :disabled="locked || pendingJson" :model-value="additionalConfigModel.reportField" @update:model-value="editReport('reportField', $event)" /></label>
                <label>变化阈值<el-input-number :disabled="locked || pendingJson" :model-value="additionalConfigModel.changeThreshold" :step="0.01" @update:model-value="editReport('changeThreshold', $event)" /></label>
                <label>最小间隔ms<el-input-number :disabled="locked || pendingJson" :model-value="additionalConfigModel.changeMinIntervalMs" :min="0" @update:model-value="editReport('changeMinIntervalMs', $event)" /></label>
                <label>事件上报<el-switch :disabled="locked || pendingJson" :model-value="additionalConfigModel.eventEnabled" @update:model-value="editReport('eventEnabled', $event)" /></label>
                <label>事件间隔ms<el-input-number :disabled="locked || pendingJson" :model-value="additionalConfigModel.eventMinIntervalMs" :min="0" @update:model-value="editReport('eventMinIntervalMs', $event)" /></label>
                <label>Redis Stream<el-switch :disabled="locked || pendingJson" :model-value="additionalConfigModel.streamEnabled" @update:model-value="editReport('streamEnabled', $event)" /></label>
                <label>历史存储<el-switch :disabled="locked || pendingJson" :model-value="additionalConfigModel.historyEnabled" @update:model-value="editReport('historyEnabled', $event)" /></label>
              </div>
            </el-tab-pane>

            <el-tab-pane v-if="advancedMode" label="协议扩展" name="protocol">
              <el-alert v-if="pointFields.length === 0" title="当前协议没有 pointFields 动态字段" type="info" :closable="false" />
              <div v-else class="protocol-form-grid">
                <el-form-item v-for="field in pointFields" :key="field.name" :label="field.label || field.name" :required="field.required" class="point-protocol-field" :class="{ 'is-number': field.type === 'number' || field.type === 'integer', 'is-select': Boolean(field.options?.length), 'is-long': field.type === 'object' || field.type === 'textarea' || /address|url|topic|path|node|identifier|connectionstring/i.test(field.name) }" :data-field="field.name" :style="{ '--option-width': `${Math.max(160, Math.min(560, Math.max(...(field.options || []).map(option => Array.from(option).reduce((width, char) => width + ((char.codePointAt(0) || 0) > 255 ? 13 : 7.5), 0))) + 48))}px` }">
                  <el-switch v-if="field.type === 'boolean'" :disabled="locked || pendingJson" :model-value="pointExtraModel[field.name]" @update:model-value="editExtra(field, $event)" />
                  <el-select v-else-if="field.options?.length" :disabled="locked || pendingJson" :model-value="pointExtraModel[field.name]" clearable filterable @update:model-value="editExtra(field, $event)">
                    <el-option v-for="option in field.options" :key="option" :label="option" :value="option" />
                  </el-select>
                  <el-input-number v-else-if="field.type === 'number' || field.type === 'integer'" :disabled="locked || pendingJson" :model-value="pointExtraModel[field.name]" controls-position="right" @update:model-value="editExtra(field, $event)" />
                  <el-input v-else :disabled="locked || pendingJson" :model-value="pointExtraModel[field.name]" @update:model-value="editExtra(field, $event)" />
                  <small v-if="displayProtocolFieldDescription(field.description)" class="field-description">{{ displayProtocolFieldDescription(field.description) }}</small>
                </el-form-item>
              </div>
            </el-tab-pane>

            <el-tab-pane v-if="advancedMode" label="告警" name="alarm">
              <div class="point-detail-form-grid">
                <label>启用告警<el-switch :disabled="locked" :model-value="selectedPoint.alarmEnabled" @update:model-value="editCell(selectedPoint, 'alarmEnabled', $event)" :active-value="1" :inactive-value="0" /></label>
              </div>
              <div class="json-panel-actions">
                <span>告警规则 JSON</span>
                <el-button :disabled="locked" @click="applyCurrent(true)">格式化</el-button>
                <el-button type="primary" plain :disabled="locked" @click="applyCurrent(false)">应用</el-button>
              </div>
              <textarea ref="alarmInput" :value="rawText?.alarmRule" :disabled="locked" aria-label="告警规则 JSON" :aria-invalid="draft.issue?.field === 'alarmRule'" @input="editRaw('alarmRule', $event)" class="point-json-textarea" spellcheck="false"></textarea>
              <AlarmRulePreview :rules="rawText?.alarmRule" :enabled="!!selectedPoint.alarmEnabled" />
            </el-tab-pane>

            <el-tab-pane v-if="advancedMode" label="JSON" name="json">
              <div class="json-panel-actions">
                <span>协议扩展 JSON</span>
                <el-button :disabled="locked" @click="applyCurrent(true)">格式化</el-button>
                <el-button type="primary" plain :disabled="locked" @click="applyCurrent(false)">应用</el-button>
              </div>
              <textarea ref="jsonInput" :value="rawText?.additionalConfig" :disabled="locked" aria-label="协议扩展 JSON" :aria-invalid="draft.issue?.field === 'additionalConfig'" @input="editRaw('additionalConfig', $event)" class="point-json-textarea" spellcheck="false"></textarea>
            </el-tab-pane>
          </el-tabs>
        </template>
        <el-empty v-else description="请选择一个点位查看详情" />
      </aside>
    </div>

    <PointBatchEditDialog v-if="!rowsLocked && batchDialogVisible" v-model="batchDialogVisible" :schema="activeProtocol" :selected-count="selectedIds.length" @apply="!rowsLocked && pointStore.applyBatch(deviceId, $event)" />
    <PointGenerateDialog v-if="!rowsLocked && generateDialogVisible" v-model="generateDialogVisible" :device-id="deviceId" :draft-key="draftKey"
      :protocol="protocolCode" :schema="activeProtocol" :connection="draft?.base?.connection" :existing="points" @generate="appendRows" />
   </section>
 </template>

<script setup lang="ts">
import { computed, inject, nextTick, onBeforeUnmount, ref, watch } from "vue";
import { matchedRouteKey, onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { pointJsonText, type PointJsonField } from "../utils/point-json-draft";
import { usePointAccess } from "../utils/use-point-access";
import { Search } from "@element-plus/icons-vue";
import { ElMessage, ElMessageBox } from "element-plus";

import { getDeviceRealtimeData } from "@/api/data.api";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";
import { normalizeRealtimeRows } from "@/features/realtime/utils/realtime-utils";
import { displayProtocolFieldDescription } from "@/components/protocol/protocol-form-utils";
import PointBatchEditDialog from "./PointBatchEditDialog.vue";
import PointGenerateDialog from "./PointGenerateDialog.vue";
import PointExchange from "./PointExchange.vue";
import AlarmRulePreview from "@/features/alarm/components/AlarmRulePreview.vue";
import DeviceDebugPanel from "@/features/device/components/DeviceDebugPanel.vue";
import ProtocolCapabilityPanel from "@/features/protocol/components/ProtocolCapabilityPanel.vue";
import {
  applyPointExtraModel,
  browsedPoint, defaultCollectionMode,
  buildPointExtraModel,
  copyPointDraft, matchesPoint,
  buildPointLocationTarget,
  buildPointRuntimeLookup,
  getPointExtraValue,
  resolvePointRuntime,
  type BuildIncrementalPointsOptions,
  type PointLocationTarget
} from "../utils/point-editor-utils";
import {
  buildPointRealtimeRequestContext,
  isSamePointRealtimeRequestContext
} from "../utils/point-realtime-lifecycle";
import { usePointStore } from "@/stores/point.store";
import type { RealtimePointRow } from "@/types/monitor";
import type { DebugAddition, WorkbenchDebugDraft } from "@/api/device-debug.api";
import type { DataPoint } from "@/types/point";
import type { ProtocolFieldConfig, ProtocolSchema } from "@/types/protocol";

const props = defineProps<{
  deviceId: string;
  isCurrent: (id: string) => boolean;
  protocol?: ProtocolSchema | null;
  protocolCode?: string;
  blocked?: boolean;
  debugDraft: WorkbenchDebugDraft | null;
  connectionDirty: boolean;
}>();

const emit = defineEmits<{
  "open-history": [target: PointLocationTarget];
  "open-realtime": [target: PointLocationTarget];
}>();

const pointStore = usePointStore();
const keyword = ref("");
const batchDialogVisible = ref(false);
const generateDialogVisible = ref(false);
const matrix = ref<HTMLDetailsElement>();
const page = ref(1);
const pageSize = 50;
const revealId = ref("");
const selectedPointId = ref("");
const detailTab = ref("basic");
const advancedMode = ref(false);
function toggleEditorMode() {
  if (dialogOpen.value || draft.value?.raw.size) return;
  if (advancedMode.value) detailTab.value = "basic";
  advancedMode.value = !advancedMode.value;
}
const realtimeRows = ref<RealtimePointRow[]>([]);
const realtimeLoading = ref(false);
const realtimeError = ref("");
const session = ref(0);
const confirming = ref(false);
const alarmInput = ref<HTMLTextAreaElement>();
const jsonInput = ref<HTMLTextAreaElement>();
const { access, writable, notice, refresh } = usePointAccess(() => props.isCurrent(props.deviceId));
const draft = computed(() => ownsEditor() ? pointStore.drafts.get(props.deviceId) : undefined);
const protectedDraft = computed(() => pointStore.protectedDraft(props.deviceId));
const importing = ref(false);
const draftKey = computed(() => `wb-${session.value}-${draft.value?.generation ?? 0}-${draft.value?.version ?? 0}`);

const realtimeRequestOwner = createLatestRequestOwner(isSamePointRealtimeRequestContext);

const points = computed(() => draft.value?.points ?? []);
const selectedIds = computed(() => pointStore.getSelectedIds(props.deviceId));
const pointLoading = computed(() => pointStore.isLoading(props.deviceId));
const pointSaving = computed(() => pointStore.isSaving(props.deviceId));
const pointError = computed(() => draft.value?.error);
const activeProtocol = computed(() => props.protocol || null);
const protocolCode = computed(() => props.protocolCode || activeProtocol.value?.protocol || "");
const debugSource = computed(() => {
  const source = props.debugDraft;
  const base = draft.value?.base;
  return source && base && source.device.normalizedId === props.deviceId && source.device.protocolType === protocolCode.value
    && base.persistedRevision === source.persistedRevision && base.configVersion === source.configVersion && source.current() ? source : null;
});
const debugKey = computed(() => `${draftKey.value}:${debugSource.value?.draftId ?? ""}`);
const pointFields = computed(() => (activeProtocol.value?.pointFields ?? []).map(field => ({ ...field, name: field.name.replace(/^additionalConfig\./, "") })));
const tablePointFields = computed(() => pointFields.value.slice(0, 3));
const dataTypes = computed(() => activeProtocol.value?.dataTypes?.length
  ? activeProtocol.value.dataTypes
  : ["BOOL", "INT", "UINT", "DINT", "FLOAT", "DOUBLE", "STRING"]);
const runtimeLookup = computed(() => buildPointRuntimeLookup(realtimeRows.value));
const filteredPoints = computed(() => points.value.filter(point => matchesPoint(point, keyword.value) || point.pointId === revealId.value));
const pageRows = computed(() => filteredPoints.value.slice((page.value - 1) * pageSize, page.value * pageSize));
const checked = computed(() => new Set(selectedIds.value));
const pageChecked = computed(() => pageRows.value.length > 0 && pageRows.value.every(row => checked.value.has(row.pointId ?? "")));
const selectedPoint = computed(() => points.value.find((point) => point.pointId === selectedPointId.value) || points.value[0] || null);
const deviceId = computed(() => props.deviceId);

const locked = computed(() => !ownsEditor() || props.blocked || confirming.value || !pointStore.editable(deviceId.value)
  || !activeProtocol.value || activeProtocol.value.protocol !== protocolCode.value
  || draft.value?.base?.device.protocolType !== protocolCode.value);
const rowsLocked = computed(() => locked.value || !!draft.value?.raw.size);
const dialogOpen = computed(() => batchDialogVisible.value || generateDialogVisible.value || importing.value);
const pendingJson = computed(() => !!draft.value?.raw.has(selectedPoint.value?.pointId ?? ""));
const rawText = computed(() => {
  const row = selectedPoint.value;
  if (row) return draft.value?.raw.get(row.pointId ?? "") ?? pointJsonText(row);
});
const additionalConfigModel = computed(() => selectedPoint.value?.additionalConfig ?? {});
const pointExtraModel = computed(() => buildPointExtraModel(pointFields.value, selectedPoint.value ?? {}));
let editorActive = true;
function ownsEditor(id = props.deviceId) {
  return editorActive && writable.value && id === props.deviceId && props.isCurrent(id) && pointStore.current(id, session.value);
}
function checkRows(rows: DataPoint[], event: Event) {
  if (rowsLocked.value || !(event.target instanceof HTMLInputElement)) return;
  const ids = new Set(checked.value);
  for (const row of rows) {
    if (!row.pointId) continue;
    if (event.target.checked) ids.add(row.pointId);
    else ids.delete(row.pointId);
  }
  pointStore.setSelectedIds(props.deviceId, [...ids]);
}
function reveal(row?: DataPoint) {
  if (!row?.pointId) return;
  selectedPointId.value = row.pointId;
  revealId.value = matchesPoint(row, keyword.value) ? "" : row.pointId;
  page.value = Math.floor(Math.max(0, filteredPoints.value.indexOf(row)) / pageSize) + 1;
  if (matrix.value) matrix.value.open = true;
}
function selectPoint(row: DataPoint) {
  if (confirming.value || pointLoading.value || pointSaving.value || !points.value.includes(row) || row === selectedPoint.value) return;
  if (draft.value?.raw.size && !applyCurrent(false)) return;
  selectedPointId.value = row.pointId ?? "";
}
function editCell(row: DataPoint | null, field: keyof DataPoint, value: unknown) {
  if (!locked.value && row?.pointId && points.value.includes(row)) pointStore.updateCell(deviceId.value, row.pointId, field, value);
}
function editReport(name: string, value: unknown) {
  if (locked.value || pendingJson.value) return;
  editCell(selectedPoint.value, "additionalConfig", { ...additionalConfigModel.value, [name]: value });
}
function editExtra(field: ProtocolFieldConfig, value: unknown) {
  const row = selectedPoint.value;
  if (locked.value || pendingJson.value || !row) return;
  const candidate = applyPointExtraModel(row, [field], { [field.name]: value });
  editCell(row, "additionalConfig", candidate.additionalConfig);
}
function editRaw(field: PointJsonField, event: Event) {
  if (locked.value || !selectedPoint.value || !(event.target instanceof HTMLTextAreaElement)) return;
  pointStore.editJson(deviceId.value, selectedPoint.value, field, event.target.value);
}
function applyCurrent(formatOnly: boolean) {
  if (locked.value || !selectedPoint.value) return false;
  if (pointStore.applyJson(deviceId.value, pointFields.value, selectedPoint.value, formatOnly)) return true;
  void locateIssue();
  return false;
}
async function locateIssue() {
  const issue = draft.value?.issue;
  if (!issue || !points.value[issue.index]) return;
  reveal(points.value[issue.index]);
  advancedMode.value = true;
  detailTab.value = issue.field === "alarmRule" ? "alarm" : "json";
  await nextTick();
  if (draft.value?.issue !== issue) return;
  const control = issue.field === "alarmRule" ? alarmInput.value : jsonInput.value;
  control?.focus();
  control?.scrollIntoView({ block: "center" });
}

function addRow(address = "") {
  if (!rowsLocked.value && !dialogOpen.value && pointStore.addEmptyPoint(deviceId.value, address)) reveal(points.value.at(-1));
}
function copyRow() {
  const row = selectedPoint.value;
  if (rowsLocked.value || !row || dialogOpen.value) return;
  const index = points.value.indexOf(row) + 1;
  const next = [...points.value];
  next.splice(index, 0, copyPointDraft(row, next));
  if (replaceRows(next)) reveal(points.value[index]);
}
function appendRows(options: BuildIncrementalPointsOptions) {
  if (rowsLocked.value || !generateDialogVisible.value || !options.plannedAddresses) return;
  const first = points.value.length;
  try {
    if (pointStore.appendGeneratedPoints(deviceId.value, options)) reveal(points.value[first]);
  } catch { ElMessage.warning("地址或点位身份冲突，草稿未改变。请重新规划。"); }
}
function debugLocate(target: { deviceId: string; draftId: string; pointId: string }) {
  if (debugSource.value && !rowsLocked.value && ownsEditor(target.deviceId) && target.draftId === debugKey.value) reveal(points.value.find(row => row.pointId === target.pointId));
}
function debugAdd(target: DebugAddition) {
  const source = debugSource.value;
  if (!source?.current() || !ownsEditor(target.deviceId) || rowsLocked.value || dialogOpen.value
    || target.draftId !== debugKey.value || source.device.protocolType !== "OPC_UA") return;
  const row = { ...browsedPoint(target, points.value), collectionMode: defaultCollectionMode(source.device.protocolType) };
  if (replaceRows([...points.value, row])) reveal(points.value.at(-1));
}

async function loadRealtime() {
  if (!ownsEditor()) return;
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

async function savePoints() {
  if (locked.value || dialogOpen.value) return;
  const owner = session.value;
  const schema = activeProtocol.value;
  const auth = access.generation;
  const current = (id: string) => session.value === owner && ownsEditor(id) && auth === access.generation
    && !props.blocked && activeProtocol.value === schema;
  await pointStore.save(deviceId.value, current, pointFields.value);
  if (current(deviceId.value) && draft.value?.issue) await locateIssue();
}
function replaceRows(rows: DataPoint[], replaceAll = !!draft.value?.replaceAll): boolean {
  if (rowsLocked.value || !ownsEditor()) return false;
  try {
    if (!pointStore.replacePoints(deviceId.value, rows, replaceAll)) return false;
    reveal(selectedPoint.value ?? undefined);
    return true;
  } catch {
    ElMessage.warning("点位身份重复、缺失或归属不符。原草稿已保留。");
    return false;
  }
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

function reload() {
  if (ownsEditor() && !confirming.value && !pointSaving.value) void pointStore.load(deviceId.value, true, ownsEditor);
}
async function confirmDiscard(message: string) {
  if (confirming.value || pointSaving.value || pointLoading.value || !draft.value) return false;
  const { session: owner, generation, version } = draft.value;
  confirming.value = true;
  try {
    await ElMessageBox.confirm(message, "确认放弃修改", { type: "warning", confirmButtonText: "确认放弃", cancelButtonText: "返回编辑" });
    return draft.value?.session === owner && draft.value.generation === generation && draft.value.version === version;
  } catch { return false; }
  finally { confirming.value = false; }
}
async function discardRaw() {
  const id = selectedPoint.value?.pointId;
  const target = deviceId.value;
  const owner = session.value;
  if (id && !locked.value && await confirmDiscard("放弃当前行两个 JSON 编辑框的未应用原文？")
    && ownsEditor(target) && session.value === owner && !locked.value) {
    pointStore.discardJson(target, id);
  }
}
async function adoptReadback() {
  const snapshot = draft.value?.comparison;
  if (!snapshot || !await confirmDiscard("放弃点位草稿及 JSON 原文，加载本次回读的完整配置？此操作不会重新提交。")) return;
  if (!draft.value || snapshot !== draft.value.comparison) return;
  pointStore.adopt(deviceId.value, session.value, snapshot.version, draft.value.generation);
}
async function mayLeave() {
  if (confirming.value) return false;
  if (pointSaving.value) { ElMessage.warning("请等待点位保存和回读结束。"); return false; }
  if (!protectedDraft.value || !draft.value) return true;
  const { session: owner, version, generation } = draft.value;
  confirming.value = true;
  try {
    await ElMessageBox.confirm(`设备 ${deviceId.value} 有未保存或待核对的点位修改。草稿只保留在当前登录会话，重新打开点位编辑可继续。`,
      "保留点位草稿并离开？", { type: "warning", confirmButtonText: "保留并离开", cancelButtonText: "返回编辑" });
    return draft.value?.session === owner && draft.value.version === version && draft.value.generation === generation;
  } catch { return false; }
  finally { confirming.value = false; }
}
defineExpose({ mayLeave });
if (inject(matchedRouteKey, null)) {
  onBeforeRouteLeave(mayLeave);
  onBeforeRouteUpdate((to, from) => to.query.deviceId === from.query.deviceId || mayLeave());
}

function formatTime(value: unknown): string {
  if (typeof value === "number") {
    return new Date(value).toLocaleString();
  }
  return value ? String(value) : "-";
}

watch(pointSaving, writing => {
  // 新用户会话遇到上一会话尚未释放的同设备锁时，只在无草稿、无基线时补读。
  if (!writing && ownsEditor() && !protectedDraft.value && !draft.value?.base && !pointLoading.value) {
    void pointStore.load(deviceId.value, false, ownsEditor);
  }
});
watch([keyword, deviceId], () => { page.value = 1; revealId.value = ""; }, { flush: "sync" });
watch(() => filteredPoints.value.length, count => { page.value = Math.min(page.value, Math.max(1, Math.ceil(count / pageSize))); });
watch(rowsLocked, value => {
  if (!value) return;
  batchDialogVisible.value = generateDialogVisible.value = false;
}, { flush: "sync" });
watch([deviceId, writable, protocolCode], ([id, allowed], _, cleanup) => {
  realtimeRequestOwner.invalidate();
  realtimeRows.value = [];
  realtimeLoading.value = false;
  realtimeError.value = keyword.value = selectedPointId.value = "";
  advancedMode.value = false;
  detailTab.value = "basic";
  if (!allowed || !id) return;
  const owner = pointStore.open(id);
  session.value = owner;
  cleanup(() => {
    pointStore.close(id, owner);
    session.value = 0;
    importing.value = batchDialogVisible.value = generateDialogVisible.value = false;
  });
  if (!ownsEditor(id)) return;
  void pointStore.load(id, false, ownsEditor);
  if (draft.value?.issue) void locateIssue();
  else if (draft.value?.raw.size) {
    selectedPointId.value = [...draft.value.raw.keys()][0];
    advancedMode.value = true;
    detailTab.value = "json";
  }
  void loadRealtime();
}, { immediate: true, flush: "sync" });
onBeforeUnmount(() => {
  editorActive = false;
  pointStore.close(deviceId.value, session.value);
  realtimeRequestOwner.invalidate();
  realtimeLoading.value = false;
});
</script>

<style scoped>
.point-tools {
  flex: none;
  max-height: 50vh;
  overflow: auto;
  color: var(--console-text-primary);
}
.point-tools summary { padding: 8px 0; cursor: pointer; }
.point-comparison {
  flex-shrink: 0;
  overflow-wrap: anywhere;
}

.point-comparison ul {
  max-height: 160px;
  overflow: auto;
}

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
