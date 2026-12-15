<template>
  <div class="point-picker" :class="{ 'is-compare': compare }">
    <span>{{ compare ? '已选对比' : '主点位' }}</span>
    <el-button :disabled="!options.size" :title="compare ? '选择对比点位' : label(main)" @click="open">
      <span class="picker-label">{{ compare ? '选择对比点位' : label(main) || '选择主点位' }}</span>
    </el-button>
    <template v-if="compare">
      <el-tag v-for="key in selected" :key="key" closable @close="remove(key)">{{ label(key) }}</el-tag>
      <span v-if="!selected.length">未选择</span>
    </template>
    <el-dialog v-model="visible" :title="compare ? '选择对比点位' : '选择主点位'" append-to-body destroy-on-close
      width="min(620px, 94vw)" top="8vh" @opened="search?.focus()">
      <div class="picker-content">
        <span>{{ deviceId }} · 主点位：{{ label(main) || '未选择' }}</span>
        <el-input ref="search" v-model="keyword" clearable aria-label="按名称、编码或地址检索" placeholder="按名称、编码或地址检索" />
        <div v-if="compare && selected.length" class="picker-selected" aria-label="已选对比点位">
          <el-button v-for="key in selected" :key="key" text :aria-label="`移除 ${label(key)}`" @click="remove(key)">{{ label(key) }} ×</el-button>
        </div>
        <span role="status">匹配 {{ matches.length }} 个点位<span v-if="compare"> · 已选 {{ selected.length }} 个</span></span>
        <div class="picker-results" role="group" :aria-label="compare ? '对比点位' : '主点位'">
          <label v-for="[key, point] in matches" :key="key" class="picker-option">
            <input v-if="compare" type="checkbox" :disabled="key === main" :checked="selectedSet.has(key)" @change="toggle(key)" />
            <input v-else type="radio" name="history-main-point" :checked="key === main" @change="emit('select', key)" />
            <span>{{ label(key) }}<small>地址：{{ point.address || '—' }} · 标识：{{ key }} · {{ point.unit || '单位未知' }}</small></span>
            <b v-if="key === main">主点位</b>
            <b v-else-if="selectedSet.has(key)">已选对比</b>
          </label>
          <p v-if="!matches.length">没有匹配的点位，请更换关键词。</p>
        </div>
      </div>
      <template #footer><el-button type="primary" @click="visible = false">完成</el-button></template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import type { DataPoint } from "@/types/point";

const props = defineProps<{
  deviceId: string;
  options: ReadonlyMap<string, DataPoint>;
  main: string;
  selected: string[];
  compare?: boolean;
}>();
const emit = defineEmits<{ select: [key: string]; change: [keys: string[]] }>();
const visible = ref(false);
const keyword = ref("");
const search = ref<{ focus: () => void }>();
const selectedSet = computed(() => new Set(props.selected));
const matches = computed(() => {
  const term = keyword.value.trim().toLowerCase();
  return Array.from(props.options).filter(([key, point]) => !term || [point.pointName, point.pointCode, point.address, key]
    .some(value => String(value ?? "").toLowerCase().includes(term)));
});

function label(key: string) {
  const point = props.options.get(key);
  return [...new Set([point?.pointName, point?.pointCode, key].filter(Boolean))].join(" · ");
}

function open() {
  keyword.value = "";
  visible.value = true;
}

function remove(key: string) {
  emit("change", props.selected.filter(item => item !== key));
}

function toggle(key: string) {
  if (key === props.main || !props.options.has(key)) return;
  if (selectedSet.value.has(key)) remove(key);
  else emit("change", [...props.selected, key]);
}
</script>

<style scoped>
.point-picker,
.picker-content {
  display: grid;
  min-width: 0;
  gap: 6px;
  color: var(--app-color-text-muted);
  font-size: var(--app-font-size-secondary);
  overflow-wrap: anywhere;
}

.point-picker .el-button {
  min-width: 0;
  max-width: 100%;
  height: var(--app-control-height);
  justify-content: flex-start;
}

.point-picker :deep(.el-button > span),
.picker-label {
  overflow: hidden;
  text-overflow: ellipsis;
}

.point-picker.is-compare,
.picker-selected {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.point-picker.is-compare {
  padding: 10px 18px;
  border-top: 1px solid var(--app-color-border-soft);
  background: var(--app-color-panel-soft);
}

.point-picker .el-tag,
.picker-selected .el-button {
  max-width: 100%;
  height: auto;
  min-height: 30px;
  margin: 0;
  white-space: normal;
  overflow-wrap: anywhere;
}

.picker-content {
  gap: 12px;
  max-height: 62vh;
  overflow: auto;
  grid-template-rows: auto auto;
}

.picker-selected {
  max-height: 12vh;
  overflow: auto;
}

.picker-results {
  min-height: 80px;
  overflow: auto;
  overscroll-behavior: contain;
}

.picker-option {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  padding: 10px 8px;
  border-bottom: 1px solid var(--app-color-border-soft);
  color: var(--app-color-text-primary);
  cursor: pointer;
}

.picker-option:hover,
.picker-option:focus-within {
  background: var(--app-control-bg-hover);
}

.picker-option input {
  width: 16px;
  height: 16px;
  margin: 0;
  accent-color: var(--app-color-primary);
}

.picker-option input:focus-visible {
  outline: 2px solid var(--app-control-border-focus);
  outline-offset: 2px;
}

.picker-option small {
  display: block;
  margin-top: 4px;
  color: var(--app-color-text-muted);
  font-size: inherit;
}

.picker-option b {
  color: var(--app-color-info-text);
  font-weight: 500;
}
</style>
