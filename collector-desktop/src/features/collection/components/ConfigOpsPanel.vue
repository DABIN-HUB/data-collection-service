<template>
  <section class="exact-surface config-ops-panel">
    <details class="config-operation-group">
      <summary><strong>配置导出</strong></summary>
      <section class="surface-card">
        <div class="surface-card-head">
          <h3>配置导出</h3>
          <div class="inline-actions">
            <button type="button" :disabled="!transferAllowed || exporting || importing" @click="runExport('preview')">导出配置</button>
            <button type="button" :disabled="!transferAllowed || !exportText || importing || exporting" @click="runExport('savePreview')">下载 JSON</button>
          </div>
        </div>
        <p class="config-operation-note">仅导出设备、连接与点表。已知凭据字段会脱敏，仍含地址和标识；请核对自定义内容，不可替代一致备份。</p>
        <pre class="json-view config-export-view" tabindex="0" aria-label="脱敏配置包，可滚动查看">{{ exportText || '点击“导出配置”后查看当前配置包。' }}</pre>
      </section>
    </details>

    <details class="config-operation-group config-advanced-group">
      <summary><strong>高级操作</strong><span>配置导入与同步会变更设备配置</span></summary>
      <div class="surface-grid two">
      <section class="surface-card">
        <div class="surface-card-head">
          <h3>配置导入</h3>
          <label class="inline-check"><input v-model="reloadAfterImport" type="checkbox" /> 导入后刷新设备</label>
        </div>
        <textarea v-model="importText" class="config-import-textarea" aria-label="配置导入 JSON 草稿" aria-describedby="config-import-help config-validation-status" spellcheck="false" placeholder='粘贴 { "bundles": [...] }、bundle 数组或单个 bundle JSON'></textarea>
        <p id="config-import-help" class="config-operation-note">仅校验 JSON 格式和包数量，不验证设备配置或连接。</p>
        <div class="inline-actions">
          <button type="button" @click="validateImportJson">校验 JSON 格式</button>
          <button type="button" class="wide config-risk-action" :disabled="!transferAllowed || importing || exporting" @click="runImport">提交导入</button>
        </div>
        <p id="config-validation-status" class="config-validation-status" :data-state="jsonValidationState" role="status">{{ jsonValidationText }}</p>
        <p v-if="importAttemptAt" class="config-operation-note">{{ importAttemptText }}</p>
        <pre class="json-view compact-result-view" tabindex="0" aria-label="导入尝试结果，失败仅显示安全说明">{{ importResultText }}</pre>
      </section>

      <section class="surface-card wide-field">
        <div class="surface-card-head">
          <h3>配置同步</h3>
          <div class="inline-actions">
            <button type="button" class="config-risk-action" :disabled="syncing" @click="runFullSync">全量同步</button>
            <button type="button" :disabled="syncing" @click="loadSyncStatus">刷新状态</button>
          </div>
        </div>
        <p class="config-sync-warning">全量同步影响全部配置与设备。局部同步也可能广播，请先确认下方实际范围；触发同步不代表设备已运行。</p>
        <div class="form-grid config-sync-form">
          <label>同步类型
            <select v-model="syncType">
              <option v-for="item in CONFIG_SYNC_TYPES" :key="item.type" :value="item.type">{{ item.label }}（{{ item.type }}）</option>
            </select>
          </label>
          <label>目标设备
            <select v-model="syncDeviceId" :disabled="!selectedSyncType?.requireDevice">
              <option value="">{{ selectedSyncType?.requireDevice ? '使用当前选中设备' : '全部设备' }}</option>
              <option v-if="selectedSyncType.requireDevice" :value="broadcast">明确广播到全部设备</option>
              <option v-for="device in devices" :key="deviceIdOf(device)" :value="deviceIdOf(device)">{{ device.deviceName || deviceIdOf(device) }}</option>
            </select>
          </label>
        </div>
        <p class="config-sync-warning" role="status">{{ syncScopeText }}</p>
        <button type="button" class="wide config-risk-action" :disabled="syncing || !syncScope.valid" @click="runPartialSync">触发局部同步</button>
        <OperationSourceStatus compact :state="syncStatusSourceState" source="配置同步状态" :last-attempt-at="syncStatusLastAttemptAt" :last-success-at="syncStatusLastSuccessAt" :detail="syncStatusReadFailed ? '同步状态读取失败，保留已有状态，请刷新重试。' : '同步状态与操作结果分开。'" />
        <div class="exact-config-grid config-sync-status-grid">
          <div v-for="item in syncStatusItems" :key="item.label" class="exact-config-item"><span>{{ item.label }}</span><strong>{{ item.value }}</strong></div>
        </div>
        <pre class="json-view compact-result-view" tabindex="0" aria-label="完整同步操作结果，可滚动查看">{{ syncResultText }}</pre>
      </section>
      </div>
    </details>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";

import { getConfigSyncStatus, importConfigs, triggerFullConfigSync, triggerPartialConfigSync } from "@/api/config.api";
import OperationSourceStatus from "@/components/ui/OperationSourceStatus.vue";
import { CONFIG_SYNC_TYPES, normalizeSyncStatusItems } from "@/features/collection/utils/config-sync-utils";
import { buildConfigImportRequest, parseConfigImportText } from "@/features/config/utils/config-transfer-utils";
import { useConfigTransfer } from "@/features/config/utils/use-config-transfer";
import type { ApiResult } from "@/types/api";
import type { ConfigImportResult, ConfigSyncStatusResponse, DeviceIdResponse } from "@/types/config";
import type { DeviceInfo } from "@/types/device";

const props = defineProps<{
  devices: DeviceInfo[];
  selectedDeviceId: string;
}>();

const emit = defineEmits<{
  imported: [];
  synced: [];
}>();

const importText = ref("");
const importResult = ref<ConfigImportResult | Record<string, unknown> | null>(null);
const syncResult = ref<ApiResult<null> | DeviceIdResponse | Record<string, unknown> | null>(null);
const syncStatus = ref<ConfigSyncStatusResponse | null>(null);
const syncType = ref("device");
const broadcast = Symbol("确认广播");
const syncDeviceId = ref<string | typeof broadcast>("");
const reloadAfterImport = ref(true);
const importing = ref(false);
const syncing = ref(false);
const jsonValidationState = ref<"unchecked" | "valid" | "invalid">("unchecked");
const validatedBundleCount = ref(0);
const importAttemptAt = ref<number | null>(null);
const importSubmitted = ref(false);
const importOutcome = ref<"pending" | "returned" | "error">("pending");
const importDraftChanged = ref(false);
const importResultReadFailed = ref(false);
const syncStatusLastAttemptAt = ref<number | null>(null);
const syncStatusLastSuccessAt = ref<number | null>(null);
const syncStatusLoading = ref(false);
const syncStatusReadFailed = ref(false);
let syncStatusRequestGeneration = 0;

const selectedSyncType = computed(() => CONFIG_SYNC_TYPES.find((item) => item.type === syncType.value) || CONFIG_SYNC_TYPES[0]);
const importResultText = computed(() => JSON.stringify(importResultReadFailed.value
  ? { error: "导入未完成，请检查 JSON 格式、配置包和接口访问权限；不回显提交内容或错误片段。" }
  : importResult.value ?? { message: importAttemptAt.value && importOutcome.value === "pending" ? "等待本次导入尝试结束" : "未提交导入" }, null, 2));
const syncResultText = computed(() => JSON.stringify(syncResult.value ?? { message: "等待同步操作" }, null, 2));
const syncStatusItems = computed(() => normalizeSyncStatusItems(syncStatus.value));
const syncStatusSourceState = computed(() => syncStatusLoading.value ? "loading" : syncStatusReadFailed.value ? syncStatus.value ? "degraded" : "error" : syncStatusLastSuccessAt.value ? "ready" : "unknown");
const jsonValidationText = computed(() => jsonValidationState.value === "valid"
  ? `格式有效（校验未提交）：识别 ${validatedBundleCount.value} 个配置包；导入结果另列，不代表后端已接受。`
  : jsonValidationState.value === "invalid" ? "格式错误（校验未提交）：请提供有效 JSON 与至少一个配置包；不回显内容。" : importAttemptAt.value && !importDraftChanged.value ? "当前草稿未作独立格式校验；上次导入尝试与结果另列。" : "当前草稿未校验、未提交；格式校验不会发送请求。"
);
const importAttemptText = computed(() => {
  const time = importAttemptAt.value ? new Date(importAttemptAt.value).toLocaleString("zh-CN", { hour12: false }) : "";
  if (importOutcome.value === "pending") return `本次导入尝试 ${time}：处理中。${importResult.value ? "下方保留的是此前尝试结果，不是本次结果。" : "尚无本次结果。"}${importDraftChanged.value ? "草稿已变更，本次尝试不属于当前草稿。" : ""}`;
  const outcome = importOutcome.value === "returned" ? "请求已返回，导入明细见原始结果" : importSubmitted.value ? "请求未完成" : "未通过提交前核对，未发送导入请求";
  return `上次导入尝试 ${time}：${outcome}。${importDraftChanged.value ? "草稿已变更，以下结果不属于当前草稿。" : "以下结果仅属于该次尝试。"}`;
});
// 清单失效时不把原来的定向同步悄悄放大成广播。广播保留独立、显式的选项。
const syncScope = computed(() => {
  if (!selectedSyncType.value.requireDevice || syncDeviceId.value === broadcast) return { valid: true, target: undefined };
  const target = syncDeviceId.value || props.selectedDeviceId;
  return { valid: !!target && props.devices.filter(row => row.deviceId === target).length === 1, target };
});
const syncScopeText = computed(() => {
  const { valid, target } = syncScope.value;
  if (!valid) return "无法核实目标设备，请刷新后选择设备，或明确选择广播。";
  return `${selectedSyncType.value.label}同步范围：${target || "全部设备（广播）"}`;
});

watch(syncType, () => { syncDeviceId.value = ""; }, { flush: "sync" });
watch(importText, () => {
  jsonValidationState.value = "unchecked";
  validatedBundleCount.value = 0;
  if (importAttemptAt.value) importDraftChanged.value = true;
}, { flush: "sync" });

function validateImportJson() {
  try {
    const parsed = parseConfigImportText(importText.value);
    const payload = buildConfigImportRequest(parsed, reloadAfterImport.value);
    const bundles = Array.isArray(payload.bundles) ? payload.bundles : [];
    if (bundles.length === 0) throw new Error("配置包为空");
    validatedBundleCount.value = bundles.length;
    jsonValidationState.value = "valid";
  } catch {
    validatedBundleCount.value = 0;
    jsonValidationState.value = "invalid";
  }
}

onMounted(() => {
  loadSyncStatus().catch(() => undefined);
});

const { capture, allowed: transferAllowed, exporting, exportText, runExport } = useConfigTransfer(() => {
  importing.value = false;
  importText.value = "";
  importResult.value = null;
  importAttemptAt.value = null;
  importResultReadFailed.value = false;
  importSubmitted.value = false;
});

async function runImport() {
  const owner = capture();
  if (!owner.current() || exporting.value || importing.value) return;
  const draft = importText.value;
  const reload = reloadAfterImport.value;
  importing.value = true;
  importAttemptAt.value = Date.now();
  importSubmitted.value = false;
  importOutcome.value = "pending";
  importDraftChanged.value = false;
  try {
    const parsed = parseConfigImportText(importText.value);
    const payload = buildConfigImportRequest(parsed, reloadAfterImport.value);
    const bundles = Array.isArray(payload.bundles) ? payload.bundles : [];
    if (bundles.length === 0) {
      throw new Error("导入配置包 bundles 不能为空");
    }
    const accepted = await ElMessageBox.confirm(`即将提交 ${bundles.length} 个配置包，可能覆盖原有配置。请先核对标识和修订，点位脱敏凭据须重新填写。`,
      "确认配置导入", { type: "warning", confirmButtonText: "确认导入", cancelButtonText: "取消" }).then(() => true, () => false);
    if (!owner.current()) return;
    if (!accepted) { importAttemptAt.value = null; return; }
    await owner.verify();
    if (!owner.current()) return;
    if (importDraftChanged.value || draft !== importText.value || reload !== reloadAfterImport.value) throw new Error();
    importSubmitted.value = true;
    const result = await importConfigs(payload);
    if (!owner.current()) return;
    if (result?.total !== bundles.length || result.success !== bundles.length || !Array.isArray(result.failedDevices) || result.failedDevices.length) throw new Error();
    importResult.value = result;
    importResultReadFailed.value = false;
    importOutcome.value = "returned";
    ElMessage.success("配置导入请求已提交");
    emit("imported");
  } catch {
    if (!owner.current()) return;
    importResult.value = null;
    importResultReadFailed.value = true;
    importOutcome.value = "error";
    ElMessage.error(importSubmitted.value ? "未获完整回执，请先回读设备及修订，勿重复提交。" : "未提交，请检查配置包、权限或草稿变动。");
  } finally {
    if (owner.current()) importing.value = false;
  }
}

async function runFullSync() {
  syncing.value = true;
  try {
    syncResult.value = await triggerFullConfigSync();
    ElMessage.success("已触发全量配置同步");
    await loadSyncStatus();
    emit("synced");
  } catch (error) {
    syncResult.value = { error: error instanceof Error ? error.message : "全量同步失败" };
    ElMessage.error(error instanceof Error ? error.message : "全量同步失败");
  } finally {
    syncing.value = false;
  }
}

async function runPartialSync() {
  const { valid, target } = syncScope.value;
  if (syncing.value || !valid) return;
  const type = selectedSyncType.value;
  syncing.value = true;
  try {
    syncResult.value = await triggerPartialConfigSync(type.type, target);
    ElMessage.success(`已触发${type.label}同步：${target || "全部设备"}`);
    await loadSyncStatus();
    emit("synced");
  } catch (error) {
    syncResult.value = { error: error instanceof Error ? error.message : "局部同步失败" };
    ElMessage.error(error instanceof Error ? error.message : "局部同步失败");
  } finally {
    syncing.value = false;
  }
}

async function loadSyncStatus() {
  const requestGeneration = ++syncStatusRequestGeneration;
  syncStatusLastAttemptAt.value = Date.now();
  syncStatusLoading.value = true;
  syncStatusReadFailed.value = false;
  try {
    const nextStatus = await getConfigSyncStatus();
    if (requestGeneration !== syncStatusRequestGeneration) return;
    syncStatus.value = nextStatus;
    syncStatusLastSuccessAt.value = Date.now();
  } catch (error) {
    if (requestGeneration !== syncStatusRequestGeneration) return;
    syncStatusReadFailed.value = true;
    throw error;
  } finally {
    if (requestGeneration === syncStatusRequestGeneration) {
      syncStatusLoading.value = false;
    }
  }
}

function deviceIdOf(device: DeviceInfo): string {
  return String(device.deviceId || device.id || "");
}
</script>

<style scoped>
.config-ops-panel {
  display: block;
}

.config-operation-group {
  min-width: 0;
}

.config-operation-group + .config-operation-group {
  border-top: 1px solid var(--console-border-soft);
}

.config-operation-group > summary {
  min-height: 44px;
  padding: 12px 16px;
  color: var(--console-text-primary);
  cursor: pointer;
  overflow-wrap: anywhere;
}

.config-operation-group > summary strong {
  font-size: 14px;
  font-weight: 600;
}

.config-operation-group > summary span {
  display: block;
  margin: 4px 0 0 18px;
  color: var(--console-text-muted);
  font-size: 12px;
  line-height: 1.6;
}

.config-operation-group[open] > summary {
  border-bottom: 1px solid var(--console-border-soft);
}

.config-operation-note,
.config-validation-status,
.config-sync-warning {
  max-width: 80ch;
  margin: 12px 0;
  font-size: 13px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}

.config-operation-note {
  color: var(--console-text-muted);
}

.config-sync-warning {
  padding: 8px 12px;
  color: var(--app-color-warning);
  border-left: 2px solid var(--console-warning);
  background: var(--app-color-warning-soft);
}

.config-validation-status {
  color: var(--console-text-secondary);
}

.config-validation-status[data-state="valid"] {
  color: var(--app-color-primary);
}

.config-validation-status[data-state="invalid"] {
  color: var(--app-color-error);
}

.config-export-view {
  min-height: 240px;
}

.config-import-textarea {
  min-height: 180px;
  resize: vertical;
}

.config-sync-form {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

.config-sync-status-grid {
  display: grid;
  padding: 20px;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 18px;
}

@media (max-width: 1100px) {
  .config-sync-status-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .config-sync-form {
    grid-template-columns: 1fr;
  }
}
</style>
