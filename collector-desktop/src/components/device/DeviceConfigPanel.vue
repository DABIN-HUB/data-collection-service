<template>
  <section class="local-editor-pane device-config-workbench-pane">
    <template v-if="device">
      <div class="workbench-config-rail">
        <section class="local-section-card run-control-card" aria-label="设备运行状态">
          <div class="runtime-heading"><h3>运行状态</h3></div>
          <dl class="control-status-row">
            <div class="state-pill"><dt>生命周期</dt><dd :class="statusToneClass(runtimeView.lifecycle)"><i></i>{{ runtimeView.lifecycle }}</dd></div>
            <div class="state-pill"><dt>传输 / 协议</dt><dd>{{ runtimeView.transportProtocol }}</dd></div>
            <div class="state-pill"><dt>采集健康</dt><dd :class="statusToneClass(runtimeView.health)">{{ runtimeView.health }}</dd></div>
            <div class="state-pill"><dt>最近有效数据</dt><dd>{{ runtimeView.lastValid }}</dd></div>
          </dl>
          <div class="run-control-actions">
            <el-button :loading="statusLoading" @click="loadConnectionStatus">{{ statusLoading ? '检查中' : '刷新运行状态' }}</el-button>
            <el-button type="primary" :disabled="savingConnection || !ownsTarget(device.normalizedId)" @click="ownsTarget(device.normalizedId) && $emit('start', device.normalizedId)">启动采集</el-button>
            <el-button type="danger" plain :disabled="savingConnection || !ownsTarget(device.normalizedId)" @click="ownsTarget(device.normalizedId) && $emit('stop', device.normalizedId)">停止采集</el-button>
          </div>
          <div class="runtime-note" role="status">
            <span>{{ runtimeView.points }}</span>
            <span v-if="runtimeView.reason">最近消息：{{ runtimeView.reason }}</span>
          </div>
        </section>
        <el-alert v-if="deviceStore.runtimeErrors[device.normalizedId] || deviceStore.deviceErrors[device.normalizedId]" :title="deviceStore.runtimeErrors[device.normalizedId] || deviceStore.deviceErrors[device.normalizedId]" type="warning" :closable="false" />
        <details :key="`${device.normalizedId}:${protocolKey}`" class="protocol-schema-card local-section-card protocol-config-card protocol-config-collapse">
          <summary>
            <span>协议连接配置</span>
            <button v-if="protocolSchema" type="button" class="protocol-name-badge" title="查看协议说明与能力" @click.stop.prevent="protocolDetailsVisible = true">{{ protocolSchema.title || protocolSchema.protocol }}</button>
            <span class="protocol-summary-state">
              <span v-if="protocolSchema" class="protocol-field-count">{{ protocolFields.length }} 个连接字段</span>
              <small :class="protocolValidationTone">{{ protocolValidationText }}</small>
            </span>
          </summary>
          <el-alert v-if="protocolError" :title="protocolError" type="warning" :closable="false" />
          <WorkbenchProtocolForm
            v-if="protocolSchema"
            :key="`${device.normalizedId}:${protocolKey}`"
            v-model="protocolModel"
            :fields="protocolFields"
            :protocol="protocolSchema.protocol"
            :disabled="versionWriting || !writable || protocolLoading || savingConnection || protocolConflict"
            @validate="protocolErrors = $event"
          />
          <div v-if="protocolSchema && !protocolLoading" class="connection-preview">
            <DeviceDebugPanel v-if="debugDraft" connection-only :device="debugDraft.device" :schema="protocolSchema"
              :connection="debugDraft.connection" :target-device-id="device.normalizedId" :draft-id="debugDraft.draftId"
              :points="noDebugPoints" :current="debugDraft.current" />
            <p v-else role="status">{{ currentProtocolErrors.length ? '请先修正连接参数，再检查草稿。' : '请在配置操作结束后核对设备、协议与修订，再检查连接草稿。' }}</p>
          </div>
          <div class="schema-actions">
            <div class="schema-message"><span>{{ pointProtected ? '请先在点位编辑中保存或核对草稿，再更新连接配置。' : '保存更新协议连接配置；点位修改请在点位编辑中保存。' }}</span><span v-if="connectionMessage" role="status">{{ connectionMessage }}</span></div>
            <div class="schema-toolbar">
              <el-button :loading="protocolLoading" :disabled="versionWriting || savingConnection || pointStore.isSaving(device.normalizedId)" @click="loadProtocolConfig(true)">读取连接配置</el-button>
              <el-button @click="showDiff">查看配置差异</el-button>
              <el-button v-if="!writable" :loading="access.loading" :title="permissionNotice" @click="refreshPermission">核对配置权限</el-button>
              <el-button type="primary" :loading="savingConnection" :disabled="versionWriting || !writable || pointProtected || protocolConflict || !ownsTarget(device.normalizedId) || protocolLoading || !configBundle || !protocolSchema" @click="saveProtocolConfig">保存协议配置</el-button>
            </div>
          </div>
        </details>
      </div>

      <section class="local-section-card device-data-panel">
        <div class="device-data-topline">
          <nav class="device-inner-tabbar" aria-label="设备运行数据分区">
            <button
              v-for="tab in dataTabs"
              :key="tab.key"
              type="button"
              class="device-inner-tab"
              :disabled="versionWriting"
              :class="{ 'is-active': activeTab === tab.key }"
              :aria-current="activeTab === tab.key ? 'page' : undefined"
              @click="setActiveTab(tab.key)"
            >
              {{ tab.label }}
              <span v-if="tab.key === 'points' && !workbenchRowsLoading && !workbenchRowsError" class="tab-count">{{ pointRows.length }}</span>
            </button>
          </nav>
          <div class="schema-toolbar data-toolbar">
            <el-button :loading="workbenchRowsLoading" @click="loadWorkbenchRows">刷新数据</el-button>
            <el-button @click="togglePointEditor">{{ pointEditVisible ? '收起编辑' : '编辑点位' }}</el-button>
          </div>
        </div>

        <el-alert v-if="workbenchRowsError" :title="workbenchRowsError" type="warning" :closable="false" />

        <template v-if="activeTab === 'points'">
          <div class="point-content point-data-grid">
            <div class="point-data-table-column table-area">
              <div class="table-scroll">
                <el-table v-loading="workbenchRowsLoading" :data="pagedPointRows" :row-key="pointRowKey" :row-class-name="pointRowClassName" class="industrial-point-table" max-height="340" highlight-current-row empty-text="暂无点位运行数据，可刷新数据或打开点位编辑查看配置" @row-click="selectWorkbenchPoint">
                  <el-table-column prop="pointCode" label="点位编码" min-width="140" fixed="left" />
                  <el-table-column prop="pointName" label="点位名称" min-width="140" />
                  <el-table-column prop="address" label="地址" min-width="96" />
                  <el-table-column prop="dataType" label="数据类型" width="96" />
                  <el-table-column prop="readWrite" label="读写" width="68" />
                  <el-table-column label="当前值" min-width="130" show-overflow-tooltip><template #default="{ row }">{{ displayPointValue(row) }}</template></el-table-column>
                  <el-table-column label="质量" width="92"><template #default="{ row }"><span class="quality-dot" :class="qualityToneClass(row)"><i></i>{{ qualityText(row) }}</span></template></el-table-column>
                  <el-table-column label="时间戳" min-width="150" show-overflow-tooltip><template #default="{ row }">{{ formatPointTime(row) }}</template></el-table-column>
                  <el-table-column label="操作" width="78" fixed="right"><template #default="{ row }"><button type="button" class="table-link-button" @click.stop="handlePointAction(row)">{{ pointActionText(row) }}</button></template></el-table-column>
                </el-table>
              </div>
              <div class="industrial-pagination-row">
                <span :title="pointRowsSummary">{{ pointRowsMetaSummary }}</span>
                <el-pagination
                  v-model:current-page="currentPage"
                  v-model:page-size="pageSize"
                  :page-sizes="[10, 20, 40]"
                  :total="pointRows.length"
                  layout="sizes, prev, pager, next, jumper"
                  background
                  small
                />
              </div>
              <div class="point-data-meta-row">
                <span>当前设备：{{ device.normalizedId }}</span>
                <span v-if="selectedWorkbenchPoint" class="selected-point-label">已选择 {{ selectedWorkbenchPoint.pointName || selectedWorkbenchPoint.pointCode }}</span>
              </div>
              <div class="point-table-scroll-hint">窄窗口可横向滚动；点位编码和操作列固定，完整字段可在详情查看。</div>
            </div>
            <aside class="compact-point-detail">
              <div class="compact-detail-head">
                <div class="compact-detail-title">
                  <h3>点位详情</h3>
                  <p v-if="selectedWorkbenchPoint"><span>{{ selectedWorkbenchPoint.pointName || selectedWorkbenchPoint.pointCode || '未命名点位' }}</span><code>{{ selectedWorkbenchPoint.pointCode || selectedWorkbenchPoint.pointId || '-' }}</code></p>
                </div>
              </div>
              <template v-if="selectedWorkbenchPoint">
                <dl class="compact-detail-fields">
                  <div class="point-detail-metric"><dt>当前值</dt><dd class="point-detail-value"><span>{{ displayPointValue(selectedWorkbenchPoint) }}<small v-if="selectedWorkbenchPoint.unit">{{ selectedWorkbenchPoint.unit }}</small></span><span class="quality-dot" :class="qualityToneClass(selectedWorkbenchPoint)"><i></i>{{ qualityText(selectedWorkbenchPoint) }}</span></dd></div>
                  <div><dt>地址</dt><dd>{{ selectedWorkbenchPoint.address || '-' }}</dd></div>
                  <div><dt>数据类型</dt><dd>{{ selectedWorkbenchPoint.dataType || '-' }}</dd></div>
                  <div><dt>读写权限</dt><dd>{{ selectedWorkbenchPoint.readWrite || '-' }}</dd></div>
                  <div><dt>更新时间</dt><dd>{{ formatPointTime(selectedWorkbenchPoint) }}</dd></div>
                </dl>
              </template>
              <el-empty v-else description="点击表格行查看点位详情" />
              <div class="compact-detail-actions">
                <button type="button" @click="togglePointEditor">{{ pointEditVisible ? '收起' : '完整编辑' }}</button>
                <template v-if="selectedWorkbenchPoint">
                  <button type="button" @click="openPointRealtime(selectedWorkbenchPoint)">查看实时</button>
                  <button type="button" @click="$emit('open-history', { deviceId: device.normalizedId, pointRef: String(selectedWorkbenchPoint.pointId || selectedWorkbenchPoint.pointCode || selectedWorkbenchPoint.address || ''), pointName: selectedWorkbenchPoint.pointName, pointLabel: selectedWorkbenchPoint.pointCode || selectedWorkbenchPoint.pointName })">查看历史</button>
                </template>
              </div>
            </aside>
          </div>
          <PointEditor v-if="pointEditVisible" ref="pointEditor" :key="device.normalizedId" :blocked="savingConnection || protocolLoading || protocolConflict"
            :debug-draft="debugDraft" :connection-dirty="connectionDirty" class="embedded-point-editor" :is-current="ownsTarget"
            :device-id="device.normalizedId" :protocol="protocolSchema" :protocol-code="protocolKey"
            @open-history="$emit('open-history', $event)" @open-realtime="$emit('open-realtime', $event)" />
        </template>
        <RealtimeDataPanel
          v-else-if="activeTab === 'realtime'"
          :device-id="device.normalizedId"
          :auto-refresh="true"
          :refresh-interval-ms="5000"
        />
        <AlarmTablePanel v-else-if="activeTab === 'alarm'" :key="device.normalizedId"
          :device-id="device.normalizedId" :is-current="ownsTarget" />
        <DeviceAcceptancePanel v-else-if="activeTab === 'acceptance'" :key="device.normalizedId"
          :device-id="device.normalizedId" :is-current="ownsTarget" :operation="operation" />
        <DeviceVersionPanel v-else-if="activeTab === 'versions' && device.configSource === 'local'" :key="device.normalizedId"
          :device-id="device.normalizedId" :is-current="ownsTarget"
          :diagnosis="diagnosis"
          :blocked="savingConnection || protocolLoading || pointProtected || connectionDirty || protocolConflict"
          @busy="versionWriting = $event" @restored="requireVersionReadback(device.normalizedId)" @reconcile="requireVersionReadback" />
        <el-empty v-else-if="activeTab === 'versions'" description="只有本地配置可以查看和恢复版本。" />
        <LogPanel v-else :device-id="device.normalizedId" />
      </section>

      <el-dialog v-model="diffVisible" title="配置差异" width="720px" class="device-operation-dialog">
        <pre class="json-view">{{ diffText }}</pre>
      </el-dialog>
      <el-dialog v-model="protocolDetailsVisible" title="协议说明与能力" width="720px" class="device-operation-dialog">
        <template v-if="protocolSchema">
          <p class="protocol-description">{{ protocolSchema.description || '当前协议未提供额外说明。' }}</p>
          <div class="protocol-capability-strip">
            <el-tag :type="capabilityTag(protocolSchema.implementationState)" effect="light">实现：{{ protocolSchema.implementationState || '-' }}</el-tag>
            <el-tag :type="capabilityTag(protocolSchema.writeCapability)" effect="light">写入：{{ protocolSchema.writeCapability || '-' }}</el-tag>
            <el-tag :type="capabilityTag(protocolSchema.subscriptionCapability)" effect="light">订阅：{{ protocolSchema.subscriptionCapability || '-' }}</el-tag>
          </div>
          <dl class="protocol-field-descriptions">
            <template v-for="field in protocolFields" :key="field.name">
              <dt>{{ field.label || field.name }}</dt>
              <dd>{{ displayProtocolFieldDescription(field.description || '未提供额外字段说明。') }}<span v-if="field.requiredWhen">条件：{{ field.requiredWhen }}</span></dd>
            </template>
          </dl>
        </template>
      </el-dialog>
    </template>
    <div v-else class="empty-config">
      <el-empty description="请从左侧设备树或设备列表选择设备" />
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";

import { classifyConfigCommitResponse, getDeviceConfigBundle, getDeviceDiff, validateDeviceConfigBundle } from "@/api/config.api";
import { ConfigPreviewError, saveWithConfigImpact } from "@/features/device/composables/useConfigSaveImpact";
import { ApiRequestError } from "@/api/http";
import { getDeviceRealtimeData } from "@/api/data.api";

import { getProtocol } from "@/api/protocol.api";
import { normalizeRealtimeRows } from "@/features/realtime/utils/realtime-utils";
import AlarmTablePanel from "@/components/alarm/AlarmTablePanel.vue";
import LogPanel from "@/components/log/LogPanel.vue";
import PointEditor from "@/features/point/components/PointEditor.vue";
import DeviceDebugPanel from "@/features/device/components/DeviceDebugPanel.vue";
import type { WorkbenchDebugDraft } from "@/api/device-debug.api";
import DeviceAcceptancePanel from "@/features/acceptance/DeviceAcceptancePanel.vue";
import DeviceVersionPanel from "@/features/device/components/DeviceVersionPanel.vue";
import { preparePointJson } from "@/features/point/utils/point-json-draft";
import { pointDifferences, verifyPointIdentities } from "@/features/point/utils/point-readback";
import { usePointAccess } from "@/features/point/utils/use-point-access";
import WorkbenchProtocolForm from "@/features/protocol/components/WorkbenchProtocolForm.vue";
import RealtimeDataPanel from "@/components/realtime/RealtimeDataPanel.vue";
import { usePointStore } from "@/stores/point.store";
import { useDeviceStore } from "@/stores/device.store";
import { normalizeDeviceStatusDetail, runtimePresentation, type DeviceStatusDetail } from "@/features/diagnostic/utils/device-runtime-utils";
import { buildConnectionPayload, displayProtocolFieldDescription, extractProtocolModel, validateProtocolModel, type ConnectionPayload, type ProtocolFormModel } from "@/components/protocol/protocol-form-utils";
import {
  DeviceOperationCancelled,
  buildDeviceProtocolRequestContext,
  buildDeviceRequestContext,
  isSameDeviceProtocolRequestContext,
  isSameDeviceRequestContext,
  shouldCommitDeviceProtocolSave
} from "@/features/device/utils/device-request-lifecycle";
import type { DeviceOperationResponse, DeviceViewModel } from "@/types/device";
import type { DeviceConfigBundleResponse } from "@/types/config";
import type { RealtimePointRow } from "@/types/monitor";
import type { ProtocolSchema } from "@/types/protocol";
import { createLatestRequestOwner } from "@/features/request/utils/latest-request-owner";

const deviceStore = useDeviceStore();
let configSession = 0;
const props = defineProps<{
  device: DeviceViewModel | null;
  operation?: DeviceOperationResponse;
  diagnosis?: { base: string; event?: string };
  isCurrent?: (id: string) => boolean;
}>();

function ownsTarget(id: string) {
  // 只有工作台能同时核实路由和清单；仅持有旧配置包不能授权写入。
  return !!id && props.device?.normalizedId === id && props.isCurrent?.(id) === true;
}

const emit = defineEmits<{
  start: [deviceId: string];
  stop: [deviceId: string];
  "open-history": [{ deviceId: string; pointRef: string; pointName?: string; pointLabel?: string }];
  "open-realtime": [{ deviceId: string; pointRef: string; pointName?: string; pointLabel?: string }];
}>();

type DeviceDataTab = "points" | "realtime" | "alarm" | "log" | "versions" | "acceptance";

const activeTab = ref<DeviceDataTab>(props.diagnosis ? "versions" : "points");
const dataTabs: Array<{ key: DeviceDataTab; label: string }> = [
  { key: "points", label: "点位列表" },
  { key: "realtime", label: "实时数据" },
  { key: "alarm", label: "告警" },
  { key: "acceptance", label: "接入验收" },
  { key: "versions", label: "配置版本" },
  { key: "log", label: "日志" }
];
const protocolModel = ref<ProtocolFormModel>({});
const versionWriting = ref(false);
const modelBaseline = ref("{}");
const connectionDirty = computed(() => JSON.stringify(protocolModel.value) !== modelBaseline.value);
const protocolErrors = ref<string[]>([]);
const protocolSchema = ref<ProtocolSchema | null>(null);
const connectionConfig = ref<ConnectionPayload>({});
const protocolLoading = ref(false);
const savingConnection = computed(() => deviceStore.isDeviceOperating(props.device?.normalizedId || ""));
const protocolError = ref("");
const protocolConflict = ref(false);
const pendingProtocolRead = ref(false);
const connectionMessage = ref("");
const configBundle = ref<DeviceConfigBundleResponse | null>(null);
const diffVisible = ref(false);
const protocolDetailsVisible = ref(false);
const diffText = ref("{}");
const statusDetail = ref<DeviceStatusDetail | null>(null);
const statusLoading = ref(false);
const workbenchRows = ref<RealtimePointRow[]>([]);
const workbenchRowsLoading = ref(false);
const workbenchRowsError = ref("");
const currentPage = ref(1);
const pageSize = ref(10);
const pointEditVisible = ref(false);
const pointEditor = ref<InstanceType<typeof PointEditor>>();
const pointStore = usePointStore();
const { access, writable, notice: permissionNotice, refresh: refreshPermission } = usePointAccess(() => ownsTarget(props.device?.normalizedId ?? ""));
const pointProtected = computed(() => pointStore.protectedDraft(props.device?.normalizedId ?? ""));
function requireVersionReadback(id: string) {
  if (!ownsTarget(id)) return;
  protocolConfigOwner.invalidate();
  protocolLoading.value = false;
  protocolConflict.value = true;
  protocolError.value = "版本回退结果需要核对，请重新读取连接配置和点位。未自动启动采集。";
  connectionMessage.value = "";
  void loadWorkbenchRows();
}
async function togglePointEditor() {
  if (versionWriting.value) return;
  const editor = pointEditor.value;
  const id = props.device?.normalizedId;
  if (!id || !ownsTarget(id) || (editor && !await editor.mayLeave())) return;
  if (editor !== pointEditor.value || !ownsTarget(id)) return;
  pointEditVisible.value = !pointEditVisible.value;
  if (pointEditVisible.value) activeTab.value = "points";
}
const selectedWorkbenchPoint = ref<RealtimePointRow | null>(null);

const protocolConfigOwner = createLatestRequestOwner(isSameDeviceProtocolRequestContext);
const statusOwner = createLatestRequestOwner(isSameDeviceRequestContext);
const workbenchRowsOwner = createLatestRequestOwner(isSameDeviceRequestContext);
const diffOwner = createLatestRequestOwner(isSameDeviceRequestContext);

const protocolKey = computed(() => String(props.device?.protocolType || props.device?.connectionType || ""));
const protocolFields = computed(() => protocolSchema.value?.connectionFields || []);
const pointRows = computed(() => workbenchRows.value);
const pointRowsSummary = computed(() => {
  if (workbenchRowsLoading.value) return "点位数据读取中";
  if (workbenchRowsError.value) return "点位数据读取失败";
  return `共 ${pointRows.value.length} 条`;
});
const pointRowsMetaSummary = computed(() => {
  if (workbenchRowsLoading.value) return "点位数据读取中";
  if (workbenchRowsError.value) return "点位数据读取失败";
  return `共 ${pointRows.value.length} 个点位`;
});
const pagedPointRows = computed(() => {
  const start = (currentPage.value - 1) * pageSize.value;
  return pointRows.value.slice(start, start + pageSize.value);
});

const runtimeView = computed(() => {
  const id = props.device?.normalizedId || "";
  return runtimePresentation(deviceStore.runtimeMap[id] || props.device?.runtime || statusDetail.value || undefined,
    Boolean(deviceStore.runtimeErrors[id] || props.device?.runtimeStale));
});
const currentProtocolErrors = computed(() => validateProtocolModel(protocolFields.value, protocolModel.value));
const noDebugPoints = Object.freeze([]);
const connectionEpoch = ref(0);
// 即使编辑后又改回原值，先前核对过的端点及其在途回执也不再属于本次草稿。
// 表单按次替换模型；不随输入遍历完整点表，也不因运行状态轮询重建草稿。
watch([configBundle, protocolModel, protocolSchema], () => { connectionEpoch.value++; }, { flush: "sync" });
const debugTargetId = computed(() => {
  const id = props.device?.normalizedId;
  return id && ownsTarget(id) && !protocolConflict.value && !protocolLoading.value && !savingConnection.value
    && !versionWriting.value && !pointStore.isSaving(id) && !protocolError.value ? id : null;
});
const debugDraft = computed<WorkbenchDebugDraft | null>(() => {
  const id = debugTargetId.value;
  const protocol = protocolKey.value;
  const bundle = configBundle.value;
  if (!id || !protocol || !bundle?.connection || bundle.deviceId !== id
    || bundle.device?.deviceId !== id || bundle.device.protocolType !== protocol || protocolSchema.value?.protocol !== protocol
    || (bundle.connection.deviceId != null && bundle.connection.deviceId !== id)
    || [bundle.device.connectionType, bundle.connection.connectionType, bundle.connection.protocolType].some(code => code != null && code !== protocol)
    || !Number.isSafeInteger(bundle.configVersion) || bundle.configVersion < 0 || bundle.persistedRevision == null
    || !Number.isSafeInteger(bundle.persistedRevision) || bundle.persistedRevision < 0
    || !protocolFields.value.length || currentProtocolErrors.value.length) return null;
  const epoch = connectionEpoch.value;
  const session = configSession;
  const current = () => session === configSession && epoch === connectionEpoch.value
    && debugTargetId.value === id && protocolKey.value === protocol;
  try {
    const connection = buildConnectionPayload(protocolFields.value, protocolModel.value, {
      ...connectionConfig.value, deviceId: id, connectionType: protocol, protocolType: protocol
    });
    return { device: { normalizedId: id, protocolType: protocol }, draftId: `connection-${session}-${epoch}`,
      connection, configVersion: bundle.configVersion, persistedRevision: bundle.persistedRevision, current };
  } catch { return null; }
});
const protocolValidationText = computed(() => {
  if (protocolLoading.value) return "正在读取连接配置";
  if (protocolError.value) return "配置待处理，展开查看";
  if (!protocolSchema.value || !configBundle.value) return "连接配置尚未读取";
  if (!protocolFields.value.length) return "当前协议暂无连接字段";
  return currentProtocolErrors.value.length ? `${currentProtocolErrors.value.length} 个字段待完善` : "字段校验通过";
});
const protocolValidationTone = computed(() => protocolError.value || currentProtocolErrors.value.length ? "is-warning" : protocolSchema.value && configBundle.value && !protocolLoading.value && protocolFields.value.length ? "is-success" : "is-muted");

async function loadProtocolConfig(explicit = false) {
  if (versionWriting.value || protocolLoading.value) return;
  if (connectionDirty.value) {
    if (!explicit) return;
    const id = props.device?.normalizedId;
    const session = configSession;
    const original = JSON.stringify(protocolModel.value);
    try {
      await ElMessageBox.confirm("读取将覆盖尚未保存的连接字段，不会修改点位草稿。", "放弃连接草稿？",
        { confirmButtonText: "放弃并读取", cancelButtonText: "保留草稿", type: "warning" });
    } catch { return; }
    if (!id || !ownsTarget(id) || configSession !== session || versionWriting.value || savingConnection.value
      || protocolLoading.value || original !== JSON.stringify(protocolModel.value)) return;
  }
  if (pointStore.isSaving(props.device?.normalizedId ?? "") || (protocolConflict.value && !explicit)) return;
  const requestContext = currentProtocolConfigContext();
  if (!requestContext.deviceId || !requestContext.protocolKey) {
    return;
  }
  // 返回同一设备时旧写入可能仍持锁。只延后新会话的首次读取，不碰已有草稿。
  if (deviceStore.isDeviceOperating(requestContext.deviceId)) {
    if (!configBundle.value && !protocolConflict.value) pendingProtocolRead.value = true;
    return;
  }
  pendingProtocolRead.value = false;
  const ticket = protocolConfigOwner.begin(requestContext);
  const epoch = deviceStore.deviceEpochs[requestContext.deviceId] || 0;
  ++configSession;
  protocolLoading.value = true;
  if (!protocolConflict.value) protocolError.value = "";
  connectionMessage.value = "";
  try {
    const [schema, bundle] = await Promise.all([
      getProtocol(requestContext.protocolKey),
      getDeviceConfigBundle(requestContext.deviceId)
    ]);
    if ((bundle.deviceId !== undefined && bundle.deviceId !== requestContext.deviceId)
      || bundle.device?.deviceId !== requestContext.deviceId
      || (bundle.connection?.deviceId !== undefined && bundle.connection.deviceId !== requestContext.deviceId)) {
      throw new Error("连接配置与当前设备不匹配");
    }
    const nextConnectionConfig = bundle.connection || {};
    const nextProtocolModel = extractProtocolModel(schema.connectionFields || [], nextConnectionConfig);
    if (!protocolConfigOwner.canCommit(ticket, currentProtocolConfigContext()) || epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0) || deviceStore.isDeviceOperating(requestContext.deviceId)) {
      return;
    }
    protocolSchema.value = schema;
    configBundle.value = bundle;
    protocolConflict.value = false;
    protocolError.value = "";
    connectionConfig.value = nextConnectionConfig;
    protocolModel.value = nextProtocolModel;
    modelBaseline.value = JSON.stringify(nextProtocolModel);
    connectionMessage.value = "连接配置已读取";
  } catch (error) {
    if (!protocolConfigOwner.canCommit(ticket, currentProtocolConfigContext()) || epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0) || deviceStore.isDeviceOperating(requestContext.deviceId)) {
      return;
    }
    protocolError.value = protocolConflict.value
      ? "草稿已保留；重新加载连接配置失败，请检查服务后再次显式重新加载"
      : error instanceof Error ? error.message : "协议连接配置加载失败";
  } finally {
    if (protocolConfigOwner.isLatest(ticket)) {
      protocolLoading.value = false;
      // 首次读取和启停交错时，旧代次结果无效；仅在目标仍有效时补读。
      if (!configBundle.value && epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0)) {
        pendingProtocolRead.value = true;
      }
    }
  }
}

async function loadConnectionStatus() {
  const requestContext = currentDeviceRequestContext();
  if (!requestContext.deviceId) {
    return;
  }
  const ticket = statusOwner.begin(requestContext);
  statusLoading.value = true;
  try {
    const error = await deviceStore.refreshRuntime(requestContext.deviceId);
    if (error) throw new Error(error);
    const runtime = deviceStore.runtimeMap[requestContext.deviceId];
    const nextStatusDetail = runtime ? normalizeDeviceStatusDetail(runtime, requestContext.deviceId) : null;
    if (!statusOwner.canCommit(ticket, currentDeviceRequestContext())) {
      return;
    }
    statusDetail.value = nextStatusDetail;
    connectionMessage.value = "";
  } catch (error) {
    if (!statusOwner.canCommit(ticket, currentDeviceRequestContext())) {
      return;
    }
    statusDetail.value = null;
    connectionMessage.value = error instanceof Error ? error.message : "连接状态检查失败";
  } finally {
    if (statusOwner.isLatest(ticket)) {
      statusLoading.value = false;
    }
  }
}

async function loadWorkbenchRows() {
  const requestContext = currentDeviceRequestContext();
  if (!requestContext.deviceId) {
    workbenchRowsOwner.invalidate();
    workbenchRows.value = [];
    return;
  }
  const ticket = workbenchRowsOwner.begin(requestContext);
  const epoch = deviceStore.deviceEpochs[requestContext.deviceId] || 0;
  workbenchRowsLoading.value = true;
  workbenchRowsError.value = "";
  try {
    const nextRows = normalizeRealtimeRows(await getDeviceRealtimeData(requestContext.deviceId), requestContext.deviceId);
    if (!workbenchRowsOwner.canCommit(ticket, currentDeviceRequestContext()) || epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0)) {
      return;
    }
    workbenchRows.value = nextRows;
    selectedWorkbenchPoint.value = resolveSelectedWorkbenchPoint(nextRows, selectedWorkbenchPoint.value);
    currentPage.value = 1;
  } catch (error) {
    if (!workbenchRowsOwner.canCommit(ticket, currentDeviceRequestContext()) || epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0)) {
      return;
    }
    workbenchRowsError.value = error instanceof Error ? error.message : "点位运行数据加载失败";
  } finally {
    if (workbenchRowsOwner.isLatest(ticket)) {
      workbenchRowsLoading.value = false;
    }
  }
}

async function saveProtocolConfig() {
  if (versionWriting.value || !writable.value || pointProtected.value || protocolLoading.value || !protocolSchema.value) return;
  const auth = access.generation;
  const targetContext = currentProtocolConfigContext();
  if (!ownsTarget(targetContext.deviceId) || !targetContext.protocolKey || !props.device) {
    return;
  }
  if (protocolConflict.value) {
    protocolError.value = "草稿已保留；请显式重新加载连接配置并核对修改后再保存";
    return;
  }
  if (deviceStore.isDeviceOperating(targetContext.deviceId)) return;
  const session = configSession;
  const targetFields = [...protocolFields.value];
  const targetModel = { ...protocolModel.value };
  const submittedModel = JSON.stringify(targetModel);
  const targetConnectionConfig = cloneConnectionPayload(connectionConfig.value);
  const targetDeviceName = props.device.displayName || props.device.normalizedId || targetContext.deviceId;
  const errors = validateProtocolModel(targetFields, targetModel);
  protocolErrors.value = errors;
  if (errors.length > 0) {
    protocolError.value = "请先修正协议字段校验错误";
    return;
  }

  protocolError.value = "";
  let revisionConflict = false;
  let submitted = false;
  let cancelled = false;
  const readback: { bundle?: DeviceConfigBundleResponse } = {};
  const current = () => session === configSession && auth === access.generation && writable.value && ownsTarget(targetContext.deviceId)
    && submittedModel === JSON.stringify(protocolModel.value)
    && shouldCommitDeviceProtocolSave(targetContext, currentProtocolConfigContext());
  try {
    const payload = buildConnectionPayload(targetFields, targetModel, {
      ...targetConnectionConfig,
      deviceId: targetContext.deviceId,
      connectionType: targetContext.protocolKey,
      protocolType: targetContext.protocolKey
    });
    const currentBundle = configBundle.value;
    if (!currentBundle?.device || !currentBundle.connection || !Array.isArray(currentBundle.points)
      || currentBundle.deviceId !== targetContext.deviceId || !Number.isSafeInteger(currentBundle.persistedRevision)
      || Number(currentBundle.persistedRevision) < 0 || !Number.isSafeInteger(currentBundle.configVersion) || currentBundle.configVersion < 0) {
      throw new Error("完整设备配置或修订尚未加载");
    }
    // 连接保存同样提交完整点表，不能用空数组替代缺失数据或绕过点位 JSON 校验。
    verifyPointIdentities(currentBundle.points, targetContext.deviceId);
    const checked = preparePointJson(currentBundle.points, protocolSchema.value.pointFields ?? []);
    if (!checked.ok) throw new Error(checked.issue.message);
    const bundlePayload = {
      baseVersion: currentBundle.configVersion,
      ...(currentBundle.persistedRevision !== undefined ? { baseRevision: currentBundle.persistedRevision } : {}),
      device: { ...currentBundle.device, deviceId: targetContext.deviceId },
      connection: payload,
      points: currentBundle.points
    };
    const operation = await deviceStore.operate(async () => {
      try {
        const validation = await validateDeviceConfigBundle(targetContext.deviceId, bundlePayload);
        if (!current() || pointProtected.value) {
          throw new DeviceOperationCancelled("操作目标已变化，未提交连接配置");
        }
        if (validation.currentVersion !== bundlePayload.baseVersion || ("currentRevision" in validation && validation.currentRevision !== bundlePayload.baseRevision)) {
          revisionConflict = true;
          throw new Error("配置已变化，本次未提交，请重新读取连接配置并核对。");
        }
        if (validation.valid !== true) throw new Error(validation.errors?.join("；") || "设备配置校验失败");
        const result = await saveWithConfigImpact(targetContext.deviceId, bundlePayload,
          () => current() && !pointProtected.value, false, () => { submitted = true; });
        if (!result) {
          cancelled = true;
          throw new DeviceOperationCancelled("保存已取消，未提交连接配置");
        }
        if (!current()) throw new DeviceOperationCancelled("设备或权限已变化，原提交需重新核对");
        if (classifyConfigCommitResponse(result, targetContext.deviceId) !== "normal") return result;
        // 完整包包含点表，保留设备操作锁直至核对同一版本和每个点位。
        try {
          const data = await getDeviceConfigBundle(targetContext.deviceId);
          if (!current()) throw new DeviceOperationCancelled("配置回读上下文已变化");
          if (data.deviceId !== targetContext.deviceId || data.device?.deviceId !== targetContext.deviceId
            || !data.connection || (data.connection.deviceId != null && data.connection.deviceId !== targetContext.deviceId)
            || !Number.isSafeInteger(data.persistedRevision) || Number(data.persistedRevision) < Number(currentBundle.persistedRevision)
            || !Number.isSafeInteger(data.configVersion) || data.configVersion < 0 || result.configVersion !== data.configVersion
            || result.persistedRevision !== data.persistedRevision || result.previousVersion !== currentBundle.configVersion
            || result.pointCount !== bundlePayload.points.length || result.reconciled === false || result.deviceIds !== undefined
            || !Array.isArray(data.points) || pointDifferences(bundlePayload.points, data.points, targetContext.deviceId).length) {
            throw new Error("配置回读不一致");
          }
          readback.bundle = data;
          return result;
        } catch (error) {
          if (error instanceof DeviceOperationCancelled) throw error;
          revisionConflict = true;
          throw new Error("配置已保存，但回读失败或点位不一致。草稿已保留，请显式重新读取配置核对。", { cause: error });
        }
      } catch (error) {
        if (error instanceof DeviceOperationCancelled || revisionConflict) throw error;
        if (error instanceof ConfigPreviewError) {
          revisionConflict = error.conflict;
          throw error;
        }
        if (error instanceof ApiRequestError && (error.httpStatus === 409 || error.machineCode === "CONFIG_VERSION_CONFLICT")) {
          revisionConflict = true;
          throw new Error("设备持久配置已变化，草稿已保留；请显式重新加载连接配置并核对修改后再保存", { cause: error });
        }
        if (error instanceof ApiRequestError && error.machineCode === "CONFIG_COMMIT_UNCONFIRMED") {
          revisionConflict = true;
          throw new Error("数据库提交结果待核对，草稿已保留；请勿重复提交，显式重新加载连接配置后核对", { cause: error });
        }
        if (submitted && !(error instanceof ApiRequestError && [400, 422].includes(error.httpStatus ?? 0))) {
          revisionConflict = true;
          throw new Error("提交结果未确认，草稿已保留。请显式回读核对，勿重复提交。", { cause: error });
        }
        throw error;
      }
    }, targetContext.deviceId);
    if (auth !== access.generation || !writable.value) {
      if (submitted && session === configSession) {
        protocolConflict.value = true;
        protocolError.value = "权限已变化，提交结果待核对。请重新核对权限及配置。";
      }
      return;
    }
    if (cancelled) return;
    if (!operation.ok || !operation.result) throw new Error(operation.error || "协议连接配置保存失败");
    const result = operation.result;
    let outcome: ReturnType<typeof classifyConfigCommitResponse>;
    try { outcome = classifyConfigCommitResponse(result, targetContext.deviceId); }
    catch (invalid) { revisionConflict = true; throw invalid; }
    const requiresRecovery = outcome !== "normal";
    const recoveryMessage = outcome === "reconciled"
      ? "配置已提交，已完成权威对账；草稿已保留，请显式重新加载连接配置核对，勿重复提交"
      : "配置已提交，运行态待恢复；草稿已保留，请显式重新加载连接配置并检查服务恢复状态，勿重复提交";
    if (session === configSession && shouldCommitDeviceProtocolSave(targetContext, currentProtocolConfigContext())) {
      if (requiresRecovery) {
        protocolConflict.value = true;
        protocolError.value = recoveryMessage;
        protocolConfigOwner.invalidate();
        protocolLoading.value = false;
        ElMessage.warning(recoveryMessage);
        return;
      }
      const verified = readback.bundle;
      if (!verified?.connection) {
        revisionConflict = true;
        throw new Error("保存结果尚未核实，请重新读取配置");
      }
      connectionConfig.value = verified.connection;
      configBundle.value = verified;
      protocolModel.value = extractProtocolModel(targetFields, verified.connection);
      modelBaseline.value = JSON.stringify(protocolModel.value);
      connectionMessage.value = `完整设备配置已保存，配置版本 v${result.configVersion}`;
      ElMessage.success("协议连接配置已保存");
      return;
    }
    if (requiresRecovery) ElMessage.warning(`设备 ${targetDeviceName} ${recoveryMessage}`);
    else ElMessage.success(`设备 ${targetDeviceName} 协议连接配置已保存`);
  } catch (error) {
    const message = error instanceof ApiRequestError && (error.httpStatus === 409 || error.machineCode === "CONFIG_VERSION_CONFLICT")
      ? "设备持久配置已变化，草稿已保留；请显式重新加载连接配置并核对修改后再保存"
      : error instanceof Error ? error.message : "协议连接配置保存失败";
    if (session === configSession && shouldCommitDeviceProtocolSave(targetContext, currentProtocolConfigContext())) {
      if (revisionConflict) {
        protocolConflict.value = true;
        protocolConfigOwner.invalidate();
        protocolLoading.value = false;
      }
      protocolError.value = message;
      return;
    }
    ElMessage.error(`设备 ${targetDeviceName} 协议连接配置保存失败：${message}`);
  }
}

async function showDiff() {
  const requestContext = currentDeviceRequestContext();
  if (!requestContext.deviceId) {
    return;
  }
  const ticket = diffOwner.begin(requestContext);
  const epoch = deviceStore.deviceEpochs[requestContext.deviceId] || 0;
  protocolError.value = "";
  try {
    const diff = await getDeviceDiff(requestContext.deviceId);
    if (!diffOwner.canCommit(ticket, currentDeviceRequestContext()) || epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0)) {
      return;
    }
    diffText.value = JSON.stringify(diff, null, 2);
    diffVisible.value = true;
  } catch (error) {
    if (!diffOwner.canCommit(ticket, currentDeviceRequestContext()) || epoch !== (deviceStore.deviceEpochs[requestContext.deviceId] || 0)) {
      return;
    }
    protocolError.value = error instanceof Error ? error.message : "配置差异加载失败";
  }
}

function currentDeviceRequestContext() {
  return buildDeviceRequestContext(props.device?.normalizedId);
}

function currentProtocolConfigContext() {
  return buildDeviceProtocolRequestContext(props.device?.normalizedId, protocolKey.value);
}

function resetProtocolReadState() {
  ++configSession;
  pendingProtocolRead.value = false;
  configBundle.value = null;
  protocolModel.value = {};
  modelBaseline.value = "{}";
  protocolErrors.value = [];
  protocolSchema.value = null;
  connectionConfig.value = {};
  protocolError.value = "";
  protocolConflict.value = false;
  connectionMessage.value = "";
}

function cloneConnectionPayload(payload: ConnectionPayload): ConnectionPayload {
  return JSON.parse(JSON.stringify(payload || {})) as ConnectionPayload;
}

function resolveSelectedWorkbenchPoint(rows: RealtimePointRow[], current: RealtimePointRow | null): RealtimePointRow | null {
  if (!rows.length) {
    return null;
  }
  const currentKey = pointRowKey(current);
  return rows.find((row) => pointRowKey(row) === currentKey) || rows[0];
}

function pointRowKey(row: RealtimePointRow | null): string {
  return row ? String(row.pointId || row.pointCode || row.address || "") : "";
}

function capabilityTag(value?: string): "success" | "warning" | "danger" | "info" {
  if (value === "SUPPORTED") {
    return "success";
  }
  if (value === "EXPERIMENTAL" || value === "RUNTIME_DEPENDENT") {
    return "warning";
  }
  if (value === "UNSUPPORTED") {
    return "info";
  }
  return "info";
}

async function setActiveTab(tab: DeviceDataTab) {
  if (versionWriting.value) return;
  const editor = pointEditor.value;
  if (editor && tab !== "points" && (!await editor.mayLeave() || editor !== pointEditor.value)) return;
  activeTab.value = tab;
  if (tab === "points") {
    loadWorkbenchRows().catch(() => undefined);
  }
}

function statusToneClass(value?: string): string {
  const normalized = String(value || "").toUpperCase();
  if (["ONLINE", "RUNNING", "正常", "在线", "运行中", "在线健康", "健康"].includes(normalized)) {
    return "is-success";
  }
  if (["ERROR", "异常", "离线", "OFFLINE", "失败", "运行失败", "不健康"].includes(normalized)) {
    return normalized === "离线" || normalized === "OFFLINE" ? "is-muted" : "is-danger";
  }
  if (["CONNECTING", "重连中", "WARNING", "启动中", "连接中", "等待首采", "采集降级", "降级", "在线部分有效", "在线无有效数据"].includes(normalized)) {
    return "is-warning";
  }
  return "is-muted";
}

function displayPointValue(row: RealtimePointRow): string {
  const value = row.currentValue ?? row.value ?? row.processedValue ?? row.rawValue ?? "-";
  return typeof value === "object" && value !== null ? JSON.stringify(value) : String(value);
}

function qualityText(row: RealtimePointRow): string {
  const quality = String(row.qualityLevel ?? row.quality ?? "").toUpperCase();
  if (["GOOD", "OK", "SUCCESS", "A", "100"].includes(quality) || row.qualityAcceptable === true || row.processSuccess === true) {
    return "GOOD";
  }
  if (["BAD", "ERROR", "FAILED"].includes(quality) || row.processSuccess === false) {
    return "BAD";
  }
  if (["UNCERTAIN", "WARN", "WARNING", "B", "C"].includes(quality)) {
    return "WARN";
  }
  return "UNKNOWN";
}

function qualityToneClass(row: RealtimePointRow): string {
  const text = qualityText(row);
  if (text === "GOOD") {
    return "is-success";
  }
  if (text === "BAD") {
    return "is-danger";
  }
  if (text === "WARN") {
    return "is-warning";
  }
  return "is-muted";
}

function formatPointTime(row: RealtimePointRow): string {
  const metadata = row.metadata && typeof row.metadata === "object" ? row.metadata as Record<string, unknown> : {};
  const value = row.timestamp || row.collectTime || metadata.collectTime || metadata.timestamp || metadata.updatedAt;
  if (typeof value === "number") {
    return new Date(value).toLocaleString();
  }
  return value ? String(value) : "-";
}

function pointActionText(row: RealtimePointRow): string {
  return String(row.readWrite || "").includes("W") ? "写入" : "查看";
}

function handlePointAction(row: RealtimePointRow) {
  if (pointActionText(row) === "写入") {
    ElMessage.info("请切换到批量和协议命令执行写入操作");
    return;
  }
  openPointRealtime(row);
}

function openPointRealtime(row: RealtimePointRow) {
  if (!props.device) {
    return;
  }
  const pointRef = String(row.pointId || row.pointCode || row.address || "");
  if (!pointRef) {
    return;
  }
  emit("open-realtime", {
    deviceId: props.device.normalizedId,
    pointRef,
    pointName: row.pointName,
    pointLabel: row.pointCode || row.pointName
  });
}

function selectWorkbenchPoint(row: RealtimePointRow) {
  selectedWorkbenchPoint.value = row;
}

function pointRowClassName({ row }: { row: RealtimePointRow }): string {
  return selectedWorkbenchPoint.value && pointRowKey(row) === pointRowKey(selectedWorkbenchPoint.value) ? "is-selected-point" : "";
}

watch(() => props.diagnosis, target => {
  // 迟到的设备清单可以补定位，但不绕开点表草稿的离开保护。
  if (target && !pointProtected.value && !versionWriting.value) void setActiveTab("versions");
});
watch(activeTab, (tab) => {
  if (tab === "points") {
    loadProtocolConfig().catch(() => undefined);
  }
});

watch(() => props.device?.normalizedId, () => {
  ++configSession;
  workbenchRows.value = [];
  workbenchRowsError.value = "";
  statusOwner.invalidate();
  workbenchRowsOwner.invalidate();
  diffOwner.invalidate();
  statusLoading.value = false;
  workbenchRowsLoading.value = false;
  statusDetail.value = null;
  connectionMessage.value = "";
  diffVisible.value = false;
  diffText.value = "{}";
  currentPage.value = 1;
  selectedWorkbenchPoint.value = null;
  if (!props.device) {
    workbenchRows.value = [];
    workbenchRowsError.value = "";
    return;
  }
  loadConnectionStatus().catch(() => undefined);
  loadWorkbenchRows().catch(() => undefined);
}, { immediate: true });

watch([() => props.device?.normalizedId, protocolKey], () => {
  protocolDetailsVisible.value = false;
  protocolConfigOwner.invalidate();
  protocolLoading.value = false;
  resetProtocolReadState();
  if (props.device && protocolKey.value) {
    loadProtocolConfig().catch(() => undefined);
  }
}, { immediate: true });

watch(() => pendingProtocolRead.value && !savingConnection.value && ownsTarget(props.device?.normalizedId || ""), ready => {
  if (ready && !configBundle.value && !protocolConflict.value && !protocolLoading.value) {
    void loadProtocolConfig();
  }
});

onBeforeUnmount(() => {
  ++configSession;
  protocolConfigOwner.invalidate();
  statusOwner.invalidate();
  workbenchRowsOwner.invalidate();
  diffOwner.invalidate();
  protocolLoading.value = false;
  statusLoading.value = false;
  workbenchRowsLoading.value = false;
});
</script>

<style scoped>
.device-config-workbench-pane {
  display: flex;
  min-width: 0;
  min-height: 0;
  flex-shrink: 0;
  flex-direction: column;
  gap: 14px;
}

.workbench-config-rail {
  display: grid;
  min-width: 0;
  flex-shrink: 0;
  grid-template-columns: minmax(0, 1fr);
  gap: 14px;
  align-content: start;
}

.local-section-card {
  min-width: 0;
  color: var(--console-text-secondary);
  border: 0;
  border-radius: var(--console-radius-lg);
  background: var(--console-panel);
}

.run-control-card {
  display: grid;
  padding: 16px;
  grid-template-columns: minmax(0, 1fr) auto;
  grid-template-areas: "heading actions" "facts actions" "note note";
  align-items: start;
  gap: 10px 16px;
}

.runtime-heading {
  grid-area: heading;
}

.runtime-heading h3 {
  margin: 0;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-section);
  font-weight: 600;
}

.state-pill dt {
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.control-status-row {
  display: grid;
  grid-area: facts;
  min-width: 0;
  margin: 0;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px 16px;
}

.state-pill {
  display: grid;
  min-width: 0;
  gap: 4px;
  align-content: start;
  padding-right: 12px;
}

.state-pill:not(:last-child) {
  border-right: 1px solid var(--console-border-soft);
}

.state-pill dd {
  display: flex;
  min-width: 0;
  margin: 0;
  align-items: center;
  gap: 6px;
  font-size: var(--app-font-size-body);
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.state-pill i,
.quality-dot i {
  width: 6px;
  height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: currentColor;
}

.runtime-note {
  display: flex;
  min-width: 0;
  grid-area: note;
  margin: 0;
  gap: 6px 20px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.5;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}

.run-control-actions,
.schema-toolbar {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.run-control-actions {
  grid-area: actions;
  align-self: center;
  justify-content: flex-end;
}

.run-control-actions :deep(.el-button + .el-button),
.schema-toolbar :deep(.el-button + .el-button) {
  margin-left: 0;
}

.protocol-config-collapse {
  min-height: 0;
  padding: 0;
  overflow: hidden;
  border-radius: var(--console-radius-panel);
}

.protocol-config-collapse > summary {
  display: flex;
  min-height: 54px;
  padding: 9px 16px;
  align-items: center;
  gap: 8px 12px;
  flex-wrap: wrap;
  cursor: pointer;
  list-style: none;
}

.protocol-config-collapse > summary::-webkit-details-marker {
  display: none;
}

.protocol-config-collapse > summary::after {
  color: var(--console-text-muted);
  content: "展开查看 / 编辑 ▾";
  font-size: var(--app-font-size-secondary);
}

.protocol-config-collapse[open] > summary {
  border-bottom: 1px solid var(--console-border-soft);
  background: var(--console-bg-soft);
}

.protocol-config-collapse[open] > summary::after {
  content: "收起 ▴";
}

.protocol-config-collapse > summary > span:first-child {
  color: var(--console-text-primary);
  font-size: var(--app-font-size-section);
  font-weight: 600;
}

.protocol-config-collapse > summary > span:first-child::before {
  margin-right: 8px;
  color: var(--console-text-muted);
  content: "▸";
  font-size: var(--app-font-size-secondary);
}

.protocol-config-collapse[open] > summary > span:first-child::before {
  content: "▾";
}

.protocol-summary-state {
  display: flex;
  min-width: 0;
  margin-left: auto;
  gap: 8px 12px;
  align-items: center;
  flex-wrap: wrap;
}

.protocol-config-collapse > summary small {
  font-size: var(--app-font-size-secondary);
}

.protocol-config-collapse[open] > .el-alert {
  margin: 14px 18px;
}

.connection-preview {
  min-width: 0;
  margin-inline: 18px;
  border-top: 1px solid var(--el-border-color-lighter);
}

.device-config-workbench-pane .protocol-config-collapse button.protocol-name-badge {
  min-width: 0;
  min-height: 30px;
  max-width: 100%;
  padding: 2px 0;
  color: var(--console-info-text);
  border: 0;
  background: transparent;
  font-size: var(--app-font-size-secondary);
  font-weight: 400;
  overflow-wrap: anywhere;
}

.device-config-workbench-pane .protocol-config-collapse button.protocol-name-badge:hover {
  color: var(--console-primary);
  background: transparent;
  text-decoration: underline;
}

.protocol-field-count {
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.protocol-capability-strip {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.protocol-description {
  margin: 0 0 12px;
  color: var(--console-text-secondary);
  font-size: 12px;
  line-height: 1.7;
  white-space: pre-line;
  overflow-wrap: anywhere;
}

.protocol-field-descriptions {
  max-height: 50vh;
  margin: 16px 0 0;
  overflow: auto;
  font-size: 12px;
  line-height: 1.7;
}

.protocol-field-descriptions dt {
  margin-top: 12px;
  color: var(--console-text-secondary);
  overflow-wrap: anywhere;
}

.protocol-field-descriptions dd {
  margin: 3px 0 0;
  color: var(--console-text-muted);
  white-space: pre-line;
  overflow-wrap: anywhere;
}

.protocol-field-descriptions dd span {
  display: block;
}

.schema-actions {
  display: flex;
  padding: 12px 16px;
  align-items: center;
  justify-content: space-between;
  gap: 18px;
  border-top: 1px solid var(--console-border-soft);
  background: var(--console-bg-soft);
  flex-wrap: wrap;
}

.schema-message {
  display: grid;
  gap: 5px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.6;
}

.device-config-workbench-pane .protocol-config-collapse .schema-toolbar :deep(.el-button) {
  padding: 5px 12px;
  font-size: var(--app-font-size-body);
}

.device-config-workbench-pane .protocol-config-collapse .schema-toolbar :deep(.el-button:not(.el-button--primary, :disabled)) {
  background: transparent;
}

.device-data-panel {
  display: flex;
  min-width: 0;
  min-height: 0;
  padding: 0 16px 14px;
  flex-shrink: 0;
  flex-direction: column;
  overflow: hidden;
}

.device-data-topline {
  display: flex;
  min-width: 0;
  min-height: 50px;
  padding: 10px 0 0;
  align-items: center;
  justify-content: space-between;
  gap: 8px 16px;
  border-bottom: 1px solid var(--console-border-soft);
  flex-wrap: wrap;
}

.device-inner-tabbar {
  display: flex;
  min-width: 0;
  max-width: 100%;
  min-height: 40px;
  align-items: center;
  gap: 8px;
  overflow-x: auto;
}

.device-config-workbench-pane button.device-inner-tab {
  position: relative;
  min-height: 40px;
  padding: 0 12px;
  flex-shrink: 0;
  color: var(--console-text-muted);
  border: 0;
  border-radius: 0;
  background: transparent;
  font-size: var(--app-font-size-body);
  white-space: nowrap;
}

.device-config-workbench-pane button.device-inner-tab:hover:not(:disabled),
.device-config-workbench-pane button.device-inner-tab.is-active {
  color: var(--console-info-text);
  background: transparent;
}

.device-config-workbench-pane button.device-inner-tab.is-active {
  font-weight: 600;
}

.device-inner-tab.is-active::after {
  position: absolute;
  right: 0;
  bottom: 0;
  left: 0;
  height: 2px;
  background: var(--console-primary);
  content: "";
}

.tab-count {
  margin-left: 3px;
  color: var(--console-info-text);
  font-size: var(--app-font-size-secondary);
}

.point-data-meta-row {
  display: flex;
  padding: 4px 0;
  align-items: center;
  gap: 4px 12px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.5;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}

.selected-point-label {
  margin-left: auto;
  color: var(--console-info-text);
}

.point-data-grid {
  display: grid;
  min-width: 0;
  min-height: 0;
  padding-top: 12px;
  grid-template-columns: minmax(0, 1fr) 248px;
  gap: 16px;
  align-items: stretch;
}

.point-data-table-column {
  display: flex;
  min-width: 0;
  min-height: 0;
  flex-direction: column;
  overflow: hidden;
}

.table-scroll {
  min-width: 0;
  min-height: 0;
  overflow: auto;
}

.industrial-point-table {
  font-size: var(--app-font-size-body);
  font-variant-numeric: tabular-nums;
}

.industrial-point-table :deep(.el-table__cell) {
  padding: 8px 0;
}

.industrial-point-table :deep(.cell) {
  overflow-wrap: anywhere;
}

.industrial-point-table :deep(.el-table__row) {
  cursor: pointer;
}

.industrial-point-table :deep(.el-table__row.is-selected-point) {
  --el-table-tr-bg-color: var(--app-color-info-soft);
}

.industrial-point-table :deep(.el-table__row.is-selected-point > .el-table__cell) {
  background: var(--app-color-info-soft);
}

.industrial-point-table :deep(.is-selected-point td:first-child) {
  box-shadow: inset 3px 0 var(--console-primary);
}

.quality-dot {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--app-font-size-secondary);
  white-space: nowrap;
}

.device-config-workbench-pane button.table-link-button,
.device-config-workbench-pane .compact-detail-actions button {
  min-height: 24px;
  padding: 0;
  color: var(--console-info-text);
  border: 0;
  border-radius: var(--console-radius-sm);
  background: transparent;
  font-size: var(--app-font-size-body);
}

.device-config-workbench-pane button.table-link-button:hover:not(:disabled),
.device-config-workbench-pane .compact-detail-actions button:hover:not(:disabled) {
  color: var(--console-primary-hover);
  background: transparent;
  text-decoration: underline;
}

.industrial-pagination-row {
  display: flex;
  min-height: 44px;
  padding: 10px 0 0;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  flex-wrap: wrap;
}

.compact-point-detail {
  display: flex;
  min-width: 0;
  min-height: 0;
  padding: 0 0 0 16px;
  flex-direction: column;
  gap: 12px;
  color: var(--console-text-secondary);
  border-left: 1px solid var(--console-border-soft);
}

.compact-detail-head h3 {
  margin: 0;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-section);
  font-weight: 600;
}

.compact-detail-title {
  min-width: 0;
}

.compact-detail-title p {
  display: flex;
  margin: 4px 0 0;
  justify-content: space-between;
  align-items: baseline;
  gap: 4px 8px;
  color: var(--console-text-secondary);
  font-size: var(--app-font-size-body);
  line-height: 1.5;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}

.compact-detail-title code {
  color: var(--console-text-muted);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: var(--app-font-size-secondary);
}

.compact-detail-fields {
  display: grid;
  margin: 0;
  grid-template-columns: minmax(0, 1fr);
  font-size: var(--app-font-size-body);
  line-height: 1.5;
}

.compact-detail-fields > div {
  display: grid;
  min-width: 0;
  padding: 7px 0;
  grid-template-columns: auto minmax(0, 1fr);
  align-items: baseline;
  gap: 8px;
  border-bottom: 1px solid var(--console-border-soft);
}

.compact-detail-fields dt {
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.compact-detail-fields dd {
  min-width: 0;
  margin: 0;
  color: var(--console-text-secondary);
  text-align: right;
  overflow-wrap: anywhere;
}

.compact-detail-fields > .point-detail-metric {
  padding: 0 0 4px;
  grid-template-columns: minmax(0, 1fr);
  gap: 3px;
  border-bottom: 0;
}

.compact-detail-fields .point-detail-value {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 6px 8px;
  flex-wrap: wrap;
  color: var(--console-text-primary);
  font-size: var(--app-font-size-metric);
  font-variant-numeric: tabular-nums;
  font-weight: 600;
  line-height: 1.35;
  text-align: left;
}

.point-detail-value > span {
  min-width: 0;
}

.point-detail-value .quality-dot {
  padding: 3px 7px;
  border: 1px solid color-mix(in srgb, currentColor 42%, transparent);
  border-radius: var(--console-radius-sm);
  background: color-mix(in srgb, currentColor 10%, transparent);
  font-weight: 500;
}

.point-detail-value small {
  margin-left: 4px;
  font-size: var(--app-font-size-section);
}

.compact-detail-actions {
  display: flex;
  align-items: center;
  gap: 8px 12px;
  flex-wrap: wrap;
}

.industrial-pagination-row :deep(.el-pagination) {
  max-width: 100%;
  overflow-x: auto;
}

.point-table-scroll-hint {
  padding: 4px 0;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.5;
}

:global(.el-dialog.device-operation-dialog) {
  max-width: calc(100vw - 32px);
}

.embedded-point-editor {
  max-height: 420px;
  margin-top: 14px;
  padding-top: 14px;
  overflow: auto;
  border-top: 1px solid var(--console-border-soft);
}

.device-config-workbench-pane button:focus-visible,
.protocol-config-collapse > summary:focus-visible {
  outline: 2px solid var(--console-input-border-focus);
  outline-offset: 3px;
}

.device-config-workbench-pane button.device-inner-tab:focus-visible,
.protocol-config-collapse > summary:focus-visible {
  outline-offset: -3px;
}

@media (max-width: 1380px) {
  .point-data-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .compact-point-detail {
    padding: 14px 0 0;
    border-top: 1px solid var(--console-border-soft);
    border-left: 0;
  }

  .compact-detail-fields {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    column-gap: 20px;
  }

  .compact-detail-fields > .point-detail-metric {
    grid-column: 1 / -1;
  }
}

@media (max-width: 1240px) {
  .run-control-card {
    grid-template-columns: minmax(0, 1fr);
    grid-template-areas: "heading" "facts" "actions" "note";
  }

  .run-control-actions {
    justify-content: flex-start;
  }
}

@media (max-width: 720px), (min-width: 901px) and (max-width: 980px) {
  .control-status-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .state-pill:nth-child(2n) {
    border-right: 0;
  }

  .device-data-topline {
    padding-bottom: 10px;
  }

  .protocol-summary-state {
    margin-left: 0;
  }

  .selected-point-label {
    margin-left: 0;
  }
}

@media (max-width: 480px) {
  .control-status-row,
  .compact-detail-fields {
    grid-template-columns: minmax(0, 1fr);
  }

  .state-pill:not(:last-child) {
    border-right: 0;
    border-bottom: 1px solid var(--console-border-soft);
    padding-bottom: 8px;
  }

  .run-control-card,
  .protocol-config-collapse > summary {
    padding-inline: 12px;
  }

  .device-data-panel {
    padding-inline: 12px;
  }
}
</style>
