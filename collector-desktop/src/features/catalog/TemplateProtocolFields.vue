<template>
  <ProtocolDynamicForm v-if="ordinary.length" :fields="ordinary" :model-value="visibleValues" @update:model-value="merge" />
  <label v-for="field in secrets" :key="field.name">
    {{ field.label || field.name }}{{ field.type === 'object' ? '（JSON 对象）' : '' }}{{ field.required ? '（必填）' : '' }}
    <span v-if="field.requiredWhen">条件：{{ field.requiredWhen }}</span>
    <input type="password" autocomplete="new-password" :value="modelValue[field.name] ?? ''"
      @input="merge({ [field.name]: ($event.target as HTMLInputElement).value })" />
  </label>
</template>

<script setup lang="ts">
import { computed } from "vue";
import ProtocolDynamicForm from "@/components/protocol/ProtocolDynamicForm.vue";
import type { ProtocolFormModel } from "@/components/protocol/protocol-form-utils";
import type { ProtocolFieldConfig } from "@/types/protocol";
import { instanceField, secretField } from "./template-target";

const props = defineProps<{ fields: ProtocolFieldConfig[]; modelValue: ProtocolFormModel }>();
const emit = defineEmits<{ "update:modelValue": [model: ProtocolFormModel] }>();
const secrets = computed(() => props.fields.filter(secretField));
// 同时清除动态表单使用的默认提示，避免示例目标被当成已输入的配置。
const ordinary = computed(() => props.fields.filter(field => !secretField(field))
  .map(field => instanceField(field) ? { ...field, defaultValue: undefined } : field));
const visibleValues = computed(() => Object.fromEntries(ordinary.value.map(field => [field.name, props.modelValue[field.name]])));
function merge(change: ProtocolFormModel) {
  // 动态表单每次挂载都会发出初始值。翻页或切换设备不能让已核实的同一草稿失效。
  if (!Object.keys(change).some(key => !Object.is(props.modelValue[key], change[key]))) return;
  emit("update:modelValue", { ...props.modelValue, ...change });
}
</script>
