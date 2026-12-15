<template>
  <details class="samples" @toggle="onToggle">
    <summary>样本详情 · 原时间与单位</summary>
    <template v-if="open && current">
      <label>当前曲线
        <select v-model="key" @change="page = 1">
          <option v-for="item in series" :key="item.key" :value="item.key">{{ item.label }}</option>
        </select>
      </label>
      <div v-if="current.rows.length" class="sample-scroll" tabindex="0" role="region" aria-label="曲线样本明细">
        <table>
          <thead><tr><th>事件时间</th><th>时间依据</th><th>来源 / 采集时间</th><th>值</th><th>原单位</th><th>判定</th><th>语义依据</th><th>原始记录</th></tr></thead>
          <tbody>
            <tr v-for="(sample, index) in visibleSamples" :key="`${current.key}-${page}-${index}`">
              <td>{{ timeLabel(sample.time) }}</td><td>{{ sample.timeSource }}</td>
              <td><div>来源 {{ timeLabel(sample.sourceTime ?? null) }}</div><div>采集 {{ timeLabel(sample.collectTime ?? null) }}</div></td>
              <td>{{ historyDisplayValue(sample.row) }}</td>
              <td>{{ sample.unit || '未知' }}</td><td>{{ sampleVerdict(sample) }}</td>
              <td>
                <div>源实例 {{ sample.sourceIncarnation || '未知' }} · 采样修订 {{ sample.sourceRevision ?? '未知' }}</div>
                <div>{{ sample.interval ? `生效段起始修订 ${sample.interval.revision}` : sample.isolation || '归属未确认' }}</div>
              </td>
              <td><details><summary>查看</summary><code>{{ JSON.stringify(sample.row) }}</code></details></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else>{{ current.coverage?.coverage === 'EMPTY' ? '查询成功，当前曲线暂无样本' : '未返回样本，覆盖证据不足' }}</p>
      <el-pagination v-if="current.samples.length > pageSize" v-model:current-page="page" :page-size="pageSize"
        :total="current.samples.length" :pager-count="5" layout="prev, pager, next" />
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { timeLabel, sampleVerdict, historyDisplayValue } from "../utils/history-data-utils";
import type { HistoryTrendSeriesSummary } from "../utils/history-trend-utils";

const props = defineProps<{ series: HistoryTrendSeriesSummary[] }>();
const open = ref(false);
const key = ref(props.series[0]?.key);
const current = computed(() => props.series.find(item => item.key === key.value) ?? props.series[0]);
const page = ref(1);
const pageSize = 100;
const visibleSamples = computed(() => current.value?.samples.slice((page.value - 1) * pageSize, page.value * pageSize));
watch(() => props.series, () => {
  key.value = current.value?.key;
  page.value = 1;
});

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
