<template>
  <el-dialog :model-value="modelValue" title="批量生成点位" width="min(560px, calc(100vw - 32px))" class="point-generate-dialog" @update:model-value="$emit('update:modelValue', $event)">
    <p class="batch-form-note">{{ protocol || '未选择协议' }} · {{ deviceId || '设备身份未确定' }} · 按协议检查地址及重叠，追加只修改当前草稿。</p>
    <p v-if="schema?.pointAddressHints?.length" class="batch-form-note">{{ schema.pointAddressHints.join('；') }}</p>
    <el-form label-position="top" class="batch-form">
      <el-form-item label="生成数量" class="batch-field-short"><el-input-number v-model="form.count" :min="1" :max="1000" /></el-form-item>
      <el-form-item label="起始地址" class="batch-field-long"><el-input v-model="form.baseAddress" /></el-form-item>
      <el-form-item label="地址步长" class="batch-field-short">
        <el-checkbox v-model="automatic">协议建议</el-checkbox>
        <el-input-number v-if="!automatic" v-model="form.addressStep" :min="1" :precision="0" />
      </el-form-item>
      <el-form-item label="编码前缀" class="batch-field-medium"><el-input v-model="form.pointCodePrefix" /></el-form-item>
      <el-form-item label="名称前缀" class="batch-field-medium"><el-input v-model="form.pointNamePrefix" /></el-form-item>
      <el-form-item label="数据类型" class="batch-field-select">
        <el-select v-model="form.dataType" filterable :allow-create="!schema?.dataTypes?.length">
          <el-option v-for="type in schema?.dataTypes" :key="type" :label="type" :value="type" />
        </el-select>
      </el-form-item>
      <el-form-item label="读写类型" class="batch-field-select">
        <el-select v-model="form.readWrite">
          <el-option label="R" value="R" />
          <el-option v-if="schema?.writable" label="W" value="W" />
          <el-option v-if="schema?.writable" label="RW" value="RW" />
        </el-select>
      </el-form-item>
    </el-form>
    <p v-if="error" role="alert" class="conflict">{{ error }}</p>
    <section v-if="preview" class="preview" aria-live="polite">
      <strong>{{ preview.addresses.length }} 个新点位 · 建议步长 {{ preview.recommendedStep }}</strong>
      <p>首行 {{ code(0) }} → {{ preview.addresses[0] }}</p>
      <p>末行 {{ code(form.count - 1) }} → {{ preview.addresses[form.count - 1] }}</p>
      <div v-if="preview.conflicts.length" class="conflict" role="alert">
        存在 {{ preview.conflicts.length }} 处冲突，不能追加。
        <p v-for="(issue, index) in preview.conflicts.slice(0, 20)" :key="index">{{ issue }}</p>
      </div>
    </section>
    <template #footer>
      <el-button @click="$emit('update:modelValue', false)">取消</el-button>
      <el-button :loading="loading" :disabled="!ready" @click="plan">预览地址</el-button>
      <el-button type="primary" :disabled="!ready || loading || !preview || !!preview.conflicts.length" @click="apply">追加到草稿</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from "vue";
import { planPointAddresses, type AddressPlanResult } from "@/api/protocol.api";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";
import type { ProtocolSchema } from "@/types/protocol";
import type { DataPoint } from "@/types/point";

import type { BuildIncrementalPointsOptions } from "../utils/point-editor-utils";

const props = defineProps<{
  modelValue: boolean;
  deviceId: string;
  protocol: string;
  schema?: ProtocolSchema | null;
  existing: DataPoint[];
  connection?: Record<string, unknown> | null;
  draftKey: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  generate: [options: BuildIncrementalPointsOptions];
}>();

const form = reactive<BuildIncrementalPointsOptions>({
  count: 6,
  baseAddress: "",
  addressStep: 1,
  pointCodePrefix: "point",
  pointNamePrefix: "点位",
  dataType: "",
  readWrite: "R"
});

const access = useAccessStore();
const app = useAppStore();
const automatic = ref(true);
const loading = ref(false);
const preview = ref<AddressPlanResult>();
const error = ref("");
const ready = computed(() => props.modelValue && !!props.deviceId && !!props.protocol && access.can("CONFIG_MANAGE")
  && props.schema?.protocol === props.protocol && !!form.baseAddress.trim() && !!form.dataType && !!form.pointCodePrefix.trim() && !!form.pointNamePrefix.trim()
  && (!props.schema?.dataTypes?.length || props.schema.dataTypes.includes(form.dataType))
  && (form.readWrite === "R" || props.schema?.writable === true)
  && Number.isSafeInteger(form.count) && form.count > 0 && form.count <= 1000
  && (automatic.value || (Number.isSafeInteger(form.addressStep) && form.addressStep > 0)));
let generation = 0;
function invalidate() {
  ++generation;
  loading.value = false;
  preview.value = undefined;
  error.value = "";
}
watch(() => [props.modelValue, props.draftKey, props.protocol, props.deviceId, props.existing, props.schema,
  app.serverUrl, app.sessionEpoch, access.generation, props.connection, automatic.value, form], invalidate, { deep: true, flush: "sync" });
watch(() => [props.deviceId, props.protocol, access.generation], () => {
  form.baseAddress = "";
  form.dataType = "";
  form.readWrite = "R";
});
onBeforeUnmount(invalidate);

function code(index: number) {
  return `${form.pointCodePrefix}_${String(index + 1).padStart(3, "0")}`;
}

async function plan() {
  if (!ready.value || loading.value) return;
  invalidate();
  const ticket = generation;
  loading.value = true;
  try {
    // 仅投影地址解释所需字段；预览接口不接收连接对象、凭据或任意扩展。
    const ext = props.connection?.extJson;
    const sourceMode = props.connection?.addressMode ?? (ext && typeof ext === "object" ? (ext as Record<string, unknown>).addressMode : undefined);
    if (sourceMode != null && typeof sourceMode !== "string") throw new Error("请核对连接的地址模式后重试");
    const addressMode = sourceMode == null ? undefined : sourceMode.trim() || undefined;
    const existing = props.existing.map((row, index) => {
      const config = row.additionalConfig;
      const text = (key: string) => {
        const value = config?.[key];
        if (value == null || value === "") return undefined;
        if (typeof value !== "string") throw new Error("既有点位的地址解释字段不是文本，请先核对点位扩展。");
        return value;
      };
      const dimension = (key: string) => {
        if (!config || !Object.prototype.hasOwnProperty.call(config, key)) return undefined;
        const value = config[key];
        if (typeof value === "number" && Number.isSafeInteger(value)) return String(value);
        if (typeof value === "string" && value.trim()) return value;
        throw new Error(`已有第 ${index + 1} 行的长度参数 ${key} 无效，请先核对。`);
      };
      const dimensions = {
        stringLength: dimension("stringLength"), s7StringLength: dimension("s7StringLength"),
        arraySize: dimension("arraySize"), s7ArraySize: dimension("s7ArraySize"),
        topic: text("topic"), nodeId: text("nodeId"), id: text("id")
      };
      const address = row.address ?? "";
      const register = config?.registerType;
      return { address, dataType: row.dataType ?? "", pointCode: row.pointCode, dimensions,
        addressMode: text("addressMode"), selector: text("jsonPath"),
        registerType: typeof register === "number" && Number.isSafeInteger(register) ? String(register) : text("registerType"),
        driverDataType: ["driverDataType", "s7Type", "plc4xType", "plcType"].map(text).find(value => value?.trim()) };
    });
    const result = await planPointAddresses(props.protocol, {
      address: form.baseAddress, dataType: form.dataType, count: form.count, step: automatic.value ? undefined : form.addressStep,
      addressMode, pointCodes: Array.from({ length: form.count }, (_, index) => code(index)), existing
    });
    if (ticket === generation && ready.value) preview.value = result;
  } catch (cause) {
    if (ticket === generation) error.value = cause instanceof Error ? cause.message : "无法规划地址，请核对协议、地址格式和步长";
  } finally {
    if (ticket === generation) loading.value = false;
  }
}

function apply() {
  const result = preview.value;
  if (!ready.value || loading.value || !result || result.conflicts.length) return;
  invalidate();
  emit("generate", { ...form, addressStep: automatic.value ? result.recommendedStep : form.addressStep, plannedAddresses: [...result.addresses] });
  emit("update:modelValue", false);
}
</script>

<style scoped>
.preview {
  margin-top: 16px;
  border-top: 1px solid var(--app-color-border);
  padding-top: 12px;
  overflow-wrap: anywhere;
}

.conflict {
  color: var(--app-color-danger);
}

:global(.point-generate-dialog.el-dialog) {
  display: flex;
  max-height: min(720px, 90dvh);
  flex-direction: column;
  overflow: hidden;
}

:global(.point-generate-dialog .el-dialog__header),
:global(.point-generate-dialog .el-dialog__footer) {
  flex: none;
}

:global(.point-generate-dialog .el-dialog__body) {
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
}

.batch-form-note {
  margin: 0 0 16px;
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
  line-height: 1.7;
}
.batch-form {
  display: flex;
  min-width: 0;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 16px 20px;
}

.batch-form :deep(.el-form-item) {
  min-width: 0;
  max-width: 100%;
  margin-bottom: 0;
  flex: none;
}

.batch-form :deep(.el-select),
.batch-form :deep(.el-input),
.batch-form :deep(.el-input-number) {
  width: 100%;
}


.batch-form :deep(.batch-field-short) {
  width: 144px;
}

.batch-form :deep(.batch-field-select) {
  width: 180px;
}

.batch-form :deep(.batch-field-medium) {
  width: 240px;
}

.batch-form :deep(.batch-field-long) {
  width: 320px;
}

@media (max-width: 600px) {
  .batch-form {
    flex-direction: column;
  }
}
</style>
