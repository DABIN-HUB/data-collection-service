<template>
  <details class="samples" @toggle="onToggle">
    <summary>样本详情 · 原时间与单位</summary>
    <template v-if="open && current">
      <label>当前曲线
        <select v-model="key">
          <option v-for="item in series" :key="item.key" :value="item.key">{{ item.label }}</option>
        </select>
      </label>
      <div v-if="current.rows.length" class="sample-scroll" tabindex="0" role="region" aria-label="曲线样本明细">
        <table>
          <thead><tr><th>时间</th><th>原始时间</th><th>值</th><th>单位</th></tr></thead>
          <tbody>
            <tr v-for="(row, index) in current.rows" :key="index">
              <td>{{ formatHistoryTime(row) }}</td>
              <td>{{ row.event_ts ?? row.eventTs ?? row.ts ?? row.timestamp ?? row.time ?? row.collectTime ?? row.createdAt ?? '—' }}</td>
              <td>{{ historyDisplayValue(row) }}</td><td>{{ row.unit || current.unit || '未知' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else>当前曲线暂无样本</p>
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { formatHistoryTime, historyDisplayValue } from "../utils/history-data-utils";
import type { HistoryTrendSeriesSummary } from "../utils/history-trend-utils";

const props = defineProps<{ series: HistoryTrendSeriesSummary[] }>();
const open = ref(false);
const key = ref(props.series[0]?.key);
const current = computed(() => props.series.find(item => item.key === key.value));

function onToggle(event: Event) {
  open.value = (event.currentTarget as HTMLDetailsElement).open;
}
</script>

<style scoped>
.samples {
  padding: 12px 16px;
  color: var(--app-color-text-secondary);
  font-size: var(--app-font-size-secondary);
}

summary { cursor: pointer; }

label {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 12px 0;
  white-space: nowrap;
}

select { min-width: 0; }

.sample-scroll {
  overflow: auto;
  max-height: 260px;
}

summary:focus-visible,
select:focus-visible,
.sample-scroll:focus-visible {
  outline: 2px solid var(--app-control-border-focus);
  outline-offset: -2px;
}

table {
  width: 100%;
  text-align: left;
  white-space: nowrap;
  border-collapse: collapse;
  font-variant-numeric: tabular-nums;
}

th,
td {
  padding: 8px 12px;
  border-bottom: 1px solid var(--app-color-border-soft);
}

th {
  position: sticky;
  top: 0;
  background: var(--app-color-bg-soft);
}
</style>
