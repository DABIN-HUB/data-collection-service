<template>
  <details v-if="rule" class="policy-preview">
    <summary>{{ row.area === 'LOG' ? '日志' : '本地缓存' }}策略影响预览</summary>
    <div class="inputs">
      <label v-if="rules.length > 1">对比项
        <select v-model="selected" @change="draft = ''">
          <option v-for="item in rules" :key="item.key" :value="item.key">{{ item.label }}</option>
        </select>
      </label>
      <label>假设{{ rule.label }}（{{ rule.unit }}）
        <input v-model="draft" type="text" inputmode="numeric" maxlength="10" autocomplete="off" placeholder="正整数" />
      </label>
    </div>
    <p>基于 {{ stamp(row.at) }} 读数，仅比较这一项，不保存、不执行清理。</p>
    <p role="status">{{ impact }}</p>
  </details>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import type { CapacityReading } from "@/api/diagnostic.api";
import { diagnosticTime as stamp } from "@/features/diagnostic/utils/diagnostic-time";

const props = defineProps<{ row: CapacityReading }>();
const selected = ref("entries");
const draft = ref("");
const rules = computed(() => {
  const { localPolicy, area, capacity } = props.row;
  if (!localPolicy) return [];
  const { logPeriods, writeSeconds, accessSeconds } = localPolicy;
  if (area === "LOG" && logPeriods != null) {
    return [{ key: "periods", label: "保留周期数", unit: "个", current: logPeriods }];
  }
  if (area !== "CACHE" || capacity == null || writeSeconds == null || accessSeconds == null) return [];
  return [
    { key: "entries", label: "条目上限", unit: "条", current: capacity },
    { key: "write", label: "写后过期时间", unit: "秒", current: writeSeconds },
    { key: "access", label: "访问后过期时间", unit: "秒", current: accessSeconds }
  ];
});
const rule = computed(() => rules.value.length === 1 ? rules.value[0] : rules.value.find(item => item.key === selected.value));

const impact = computed(() => {
  if (!rule.value) return "当前策略无法核实，不能预览。";
  const { key, current, unit } = rule.value;
  const unlimited = key === "periods" && current === 0;
  const baseline = unlimited ? "当前未设置周期上限" : `当前 ${current} ${unit}`;
  if (!draft.value) return `${baseline}，输入假设值查看影响。`;
  if (!/^[1-9][0-9]{0,9}$/.test(draft.value) || Number(draft.value) > 2147483647) return "预览值限 1 至 2147483647 的整数。";
  const target = Number(draft.value);
  if (target === current) return `${baseline}，该项不变。`;
  const shorter = unlimited || target < current;
  const change = unlimited ? "新增上限" : `${shorter ? "减少" : "增加"} ${Math.abs(target - current)} ${unit}`;
  const result = `${baseline} → ${target} ${unit}（${change}）。`;
  if (key === "periods") {
    return result + (shorter ? "较早归档可能提前过期，请先核对留存要求。" : "可能增加同卷占用，请先保障配置空间。")
      + "滚动周期不一定是天，单个活动文件不能推算归档量或释放空间。";
  }
  if (key === "entries") {
    const used = props.row.used;
    if (used == null) return result + "当前条目数未知，无法评估余量。";
    const margin = target - used;
    const space = margin < 0 ? `估算已超出假设上限 ${-margin} 条，可能触发淘汰。` : `按当前估算用量，余量 ${margin} 条。`;
    return result + space + "条目数不能换算为可释放内存。";
  }
  return result + (shorter ? "条目可能更早过期，回源次数可能增加。" : "条目可能保留更久，内存压力可能增加。")
    + "仍受另一过期条件和条目上限约束，无法确定受影响条数。";
});
</script>

<style scoped>
.policy-preview {
  margin-top: 8px;
  overflow-wrap: anywhere;
}

.policy-preview summary {
  color: var(--app-color-primary);
  cursor: pointer;
}

.inputs,
.inputs label {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
  min-width: 0;
}

.inputs {
  margin-block: 8px;
}

.inputs input,
.inputs select {
  max-width: 100%;
  width: 10em;
}
</style>
