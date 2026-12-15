<template>
  <section v-if="!isCurrent || isCurrent()" class="impact" aria-label="配置影响明细">
    <div class="counts">
      <strong>新增 {{ impact.added }}</strong><strong>修改 {{ impact.modified }}</strong>
      <strong :class="{ risk: impact.removed }">删除 {{ impact.removed }}</strong>
    </div>
    <div>关联告警 {{ impact.alarmLinks }} 点 · 关联上报 {{ impact.reportLinks }} 点</div>
    <p v-if="impact.reportLinks" class="note">包括属性映射和允许上报事件的点位，同一点仅计一次，不代表云端已启用或收到数据。</p>
    <p v-if="risks.length" class="risk">{{ risks.join(' · ') }}</p>
    <p v-if="impact.physicalChanges" class="risk">
      {{ impact.physicalChanges }} 个点位物理含义改变。建议返回并创建独立新点；若保留身份，历史应分段，实际生效时间待核实。
    </p>
    <p v-if="impact.identityConflicts.length" class="risk">点位身份冲突：{{ impact.identityConflicts.slice(0, 5).join('、') }}（共 {{ impact.identityConflicts.length }} 个）</p>
    <div v-if="impact.fields.length" class="changes" tabindex="0" aria-label="差异列表">
      <div v-for="(field, index) in rows" :key="index" class="change">
        <span :class="{ risk: field.physical || field.operation === 'REMOVE' }">{{ operation[field.operation] }}{{ field.physical ? ' · 语义' : '' }}</span>
        <div>
          <b v-if="field.pointId">{{ field.pointId }} · </b>{{ field.path }}
          <div v-if="field.before != null || field.after != null" class="values">{{ field.before ?? '未设置' }} → {{ field.after ?? '未设置' }}</div>
        </div>
      </div>
    </div>
    <el-pagination v-if="impact.fields.length > size" v-model:current-page="page" small layout="prev, pager, next"
      :pager-count="5" :total="impact.fields.length" :page-size="size" />
    <p v-if="impact.truncated" class="risk">仅列出前 {{ impact.fields.length }} 项字段差异，统计包含全部点位。</p>
    <p class="note">敏感值与扩展内容不展示。保存不代表运行配置已切换。</p>
  </section>
  <p v-else role="alert">目标、授权或草稿已变化，此次确认失效。</p>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ElPagination } from "element-plus";
import type { ConfigImpact } from "@/api/config-version.api";

const props = defineProps<{ impact: ConfigImpact; isCurrent?: () => boolean }>();
const size = 8;
const page = ref(1);
const operation = { ADD: "新增", REMOVE: "移除", MODIFY: "修改" };
const rows = computed(() => props.impact.fields.slice((page.value - 1) * size, page.value * size));
watch(() => props.impact, () => { page.value = 1; });
const risks = computed(() => {
  const d = props.impact;
  return [d.connectionRebuild && "可能重建连接", d.cycleChanged && "周期变化", d.cloudChanged && "云端目标变化",
    d.replaceAll && "整表替换", d.reordered && "点位排序变化", d.maskedValue && "存在未还原掩码",
    d.interruption === "POSSIBLE" && "采集可能中断", d.interruption === "UNKNOWN" && "采集中断影响待核实"].filter(Boolean);
});
</script>

<style scoped>
.impact {
  display: grid;
  gap: 8px;
  min-width: 0;
  font-size: var(--app-font-size-body);
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.impact p { margin: 0; }
.counts {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-variant-numeric: tabular-nums;
}
.risk { color: var(--app-color-warning-text); }
.changes {
  max-height: min(32vh, 320px);
  overflow: auto;
}
.change {
  display: grid;
  grid-template-columns: 6em minmax(0, 1fr);
  gap: 8px;
  border-top: 1px solid var(--app-color-border-soft);
  padding: 6px 0;
}
.values {
  color: var(--app-color-info-text);
  white-space: pre-wrap;
}
.note { color: var(--app-color-text-muted); }
</style>
