<template>
  <section class="field-check" aria-label="现场参考值核对">
    <strong>{{ sample.pointId }} · {{ sample.address || '地址未提供' }}</strong>
    <span v-if="sample.owner">设备 {{ sample.owner.deviceId }} · 修订 {{ sample.owner.revision }} · 配置版本 {{ sample.owner.version }} · 代次 {{ sample.owner.generation }}</span>
    <span>{{ sample.dataType }} · 字节序 {{ sample.byteOrder || '不可核验' }} · 比例 {{ sample.scale ?? '未提供' }} · 偏移 {{ sample.offset ?? '未提供' }} · 精度 {{ sample.precision ?? '未指定' }}</span>
    <span>转换前原值（非线缆报文） {{ sample.raw || '不可核验' }} → 工程值 {{ sample.engineering || '不可核验' }} {{ sample.unit }} · {{ localTime(sample.sampleAt) }}</span>
    <span>{{ preview ? '草稿试读，仅供预核；请在保存后用本代样本正式核对。' : '核对的是以上选定样本。输入仅用于本次验收，不替换采样。' }}</span>
    <div class="inputs">
      <label>现场参考值<el-input v-model="input.reference" maxlength="64" placeholder="实测数值" /></label>
      <label>现场单位<el-input v-model="input.unit" maxlength="32" placeholder="区分大小写" /></label>
      <label>{{ input.relative ? '相对容差（%）' : '绝对容差' }}<el-input v-model="input.tolerance" maxlength="64" placeholder="含边界" /></label>
      <el-checkbox v-model="input.relative">按参考值绝对值计算百分比</el-checkbox>
    </div>
    <div class="inputs">
      <strong role="status" :class="{ warning: result.passed === false }">{{ result.reason }}</strong>
      <el-button v-if="!preview" :disabled="disabled || result.passed == null || !actor" type="primary" @click="confirm">{{ actor }} 确认核对结论</el-button>
      <el-button @click="emit('close')">关闭核对</el-button>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, reactive } from "vue";
import { compareField, localTime, type FieldSample, type FieldInput, type FieldCheck } from "./field-check";

const props = defineProps<{ sample: FieldSample; preview?: boolean; actor?: string; disabled?: boolean }>();
const emit = defineEmits<{ confirm: [check: FieldCheck]; close: [] }>();
const input = reactive<FieldInput>({ reference: "", unit: "", tolerance: "", relative: false });
const result = computed(() => compareField(props.sample, input));
function confirm() {
  const { passed } = result.value;
  if (passed == null || props.preview || props.disabled || !props.actor || !props.sample.owner) return;
  emit("confirm", Object.freeze({ ...input, passed, actor: props.actor, confirmedAt: Date.now(), sample: props.sample }));
}
</script>

<style scoped>
.field-check {
  display: grid;
  gap: 8px;
  padding: 12px;
  background: var(--el-fill-color-light);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.inputs {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
}
.inputs label { flex: 1 1 140px; }
.inputs .el-checkbox {
  height: auto;
  white-space: normal;
}
.warning { color: var(--el-color-danger); }
</style>
