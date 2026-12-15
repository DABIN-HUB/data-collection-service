<template>
  <section class="alarm-rule-preview" aria-label="告警规则预览">
    <strong>规则预览 · {{ enabled ? "按当前草稿" : "点位告警已关闭" }}</strong>
    <div v-if="!result.valid" role="alert">
      <p v-for="error in result.errors" :key="error">{{ error }}</p>
    </div>
    <p v-else-if="!result.rows.length">尚未配置规则</p>
    <ol v-else>
      <li v-for="(row, index) in result.rows" :key="index">
        <strong>{{ row.title }}{{ row.enabled ? "" : " · 已禁用" }}</strong>
        <span>触发：{{ row.trigger }}</span>
        <span>恢复：{{ row.recovery }}</span>
        <span>坏质量或间隔超过 {{ row.gap }} 秒重新计数，不自动恢复。</span>
      </li>
    </ol>
    <details>
      <summary>延迟、回差与连续性约束</summary>
      <p>触发延迟填 duration。以下参数均在规则的 additionalConfig 内：恢复延迟 recoveryDuration（默认 0 秒），回差 hysteresis（默认 0），连续次数 triggerCount、recoveryCount（默认 1），最大间隔 maxGapSeconds（默认 60 秒）。</p>
      <p>延迟与次数须同时满足；仅新有效样本推进状态。维护需要唯一规则标识，严重及错误告警不静默。</p>
    </details>
  </section>
</template>

<script setup lang="ts">
import { computed, watch } from "vue";
import { previewAlarmRules, type AlarmRulePreviewResult } from "@/features/alarm/utils/alarm-rule-preview";

const props = withDefaults(defineProps<{ rules?: string | readonly unknown[] | null; enabled?: boolean }>(), { enabled: true });
const emit = defineEmits<{ validation: [result: AlarmRulePreviewResult] }>();
const result = computed(() => previewAlarmRules(props.rules, props.enabled));
watch(result, value => emit("validation", value), { immediate: true });
</script>

<style scoped>
.alarm-rule-preview {
  display: grid;
  gap: 8px;
  color: var(--console-text-secondary);
  overflow-wrap: anywhere;
}
.alarm-rule-preview strong { color: var(--console-text-primary); }
.alarm-rule-preview p, .alarm-rule-preview ol { margin: 0; }
.alarm-rule-preview ol { padding-left: 20px; }
.alarm-rule-preview li { padding: 6px 0; }
.alarm-rule-preview span { display: block; }
.alarm-rule-preview [role="alert"] { color: var(--console-danger); }
.alarm-rule-preview summary { cursor: pointer; }
</style>
