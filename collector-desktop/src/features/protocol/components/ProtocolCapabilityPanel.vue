<template>
  <section class="capability-panel" aria-label="协议能力及验证边界" :aria-busy="loading">
    <p v-if="app.sessionChanges" role="status">正在切换服务或会话…</p>
    <p v-else-if="loading" role="status">正在读取协议能力…</p>
    <p v-else-if="error" class="capability-error" role="alert">
      {{ error }} <el-button link type="primary" @click="load">重新读取</el-button>
    </p>
    <template v-else-if="matrix && schema">
      <header>
        <strong>{{ schema.title || schema.protocol }}</strong>
        <code>{{ schema.protocol }}</code>
        <span>{{ matrix.connectionType }} · {{ matrix.collector }}</span>
      </header>
      <dl>
        <div v-for="entry in matrix.entries" :key="entry.key" class="capability-row">
          <dt>{{ entry.label }}</dt>
          <dd :data-state="entry.state">{{ labels[entry.state] || '未知' }}</dd>
          <dd>{{ entry.detail || '未提供说明' }}</dd>
        </div>
      </dl>
      <p v-if="matrix.batchPolicy">
        调度批次：默认 {{ matrix.batchPolicy.defaultBatchSize }} 点，上限 {{ matrix.batchPolicy.maxBatchSize }} 点，
        合并上限 {{ matrix.batchPolicy.maxMergedBatchSize }} 点。单次报文仍受驱动限制。
      </p>
      <details>
        <summary>查看类型与别名</summary>
        <p>平台类型：{{ schema.dataTypes?.join('、') || '未声明' }}</p>
        <p v-if="schema.driverDataTypes?.length">驱动类型：{{ schema.driverDataTypes.join('、') }}</p>
        <p>兼容别名：{{ schema.aliases?.join('、') || '无' }}</p>
      </details>
      <footer>
        <strong>{{ matrix.evidence.level === 'SOURCE_ONLY' ? '依据：驱动源码' : '验证依据：' + matrix.evidence.level }}</strong>
        <p>品牌：{{ matrix.evidence.brand || '未登记' }}，型号：{{ matrix.evidence.model || '未登记' }}，固件：{{ matrix.evidence.firmware || '未登记' }}</p>
        <p>{{ matrix.evidence.simulation }} · {{ matrix.evidence.hardware }}。协议能力不代表设备在线、读值有效或已获操作权限。</p>
      </footer>
    </template>
    <p v-else role="status">{{ protocol.trim() ? '当前后端未提供协议能力明细' : '请选择协议查看能力' }}</p>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";

import { getProtocol } from "@/api/protocol.api";
import { useAppStore } from "@/stores/app.store";
import { useProtocolStore } from "@/stores/protocol.store";
import type { ProtocolSchema } from "@/types/protocol";

const props = defineProps<{ protocol: string }>();
const app = useAppStore();
const protocols = useProtocolStore();
const labels = {
  SUPPORTED: "支持",
  RUNTIME_DEPENDENT: "依赖运行环境",
  EXPERIMENTAL: "实验性",
  UNSUPPORTED: "不支持"
};
const loading = ref(false);
const error = ref("");
const schema = ref<ProtocolSchema | null>(null);
const matrix = computed(() => schema.value?.capabilityMatrix);
let generation = 0;

function normalized(code: string): string {
  return code.trim().toUpperCase().replaceAll("-", "_");
}

function matches(item: ProtocolSchema, code: string): boolean {
  return normalized(item.protocol) === code || !!item.aliases?.some((alias) => normalized(alias) === code);
}

async function load() {
  const ticket = ++generation;
  const code = normalized(props.protocol);
  schema.value = null;
  error.value = "";
  loading.value = false;
  if (!code || app.sessionChanges) return;
  loading.value = true;
  try {
    // 含斜杠的历史别名不能作为单个路径段，由已有协议清单还原规范编码。
    const canonical = code.includes("/") ? protocols.protocols.find((item) => matches(item, code))?.protocol : code;
    if (!canonical) {
      error.value = "未找到该别名的规范编码，请刷新协议清单";
      return;
    }
    const detail = await getProtocol(canonical);
    if (ticket !== generation) return;
    if (!detail || !matches(detail, code) || (detail.capabilityMatrix
      && (!detail.capabilityMatrix.evidence || !Array.isArray(detail.capabilityMatrix.entries)
        || !detail.capabilityMatrix.entries.length))) {
      error.value = "协议能力响应与当前选择不符或明细不完整";
      return;
    }
    schema.value = detail;
  } catch {
    if (ticket === generation) error.value = "无法读取协议能力，请检查连接和访问权限";
  } finally {
    if (ticket === generation) loading.value = false;
  }
}

watch(() => [props.protocol, app.serverUrl, app.sessionEpoch, app.sessionChanges], load, {
  immediate: true,
  flush: "sync"
});
onBeforeUnmount(() => { generation += 1; });
</script>

<style scoped>
.capability-panel {
  min-width: 0;
  margin-top: 12px;
  color: var(--app-color-text-secondary);
  font-size: 14px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

header {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 12px;
}

strong, dt { color: var(--app-color-text-primary); }
code, summary { color: var(--app-color-info-text); }
summary { cursor: pointer; }
dl { margin: 12px 0; }
dd, p { margin: 0; }

.capability-row {
  display: grid;
  grid-template-columns: 7em 8em minmax(0, 1fr);
  gap: 4px 12px;
  padding: 8px 0;
  border-top: 1px solid var(--app-color-border-soft);
}

[data-state="SUPPORTED"] { color: var(--app-color-success-text); }
[data-state="EXPERIMENTAL"], [data-state="RUNTIME_DEPENDENT"] { color: var(--app-color-warning-text); }
[data-state="UNSUPPORTED"] { color: var(--app-color-text-muted); }
.capability-error { color: var(--app-color-danger-text); }
details, footer { margin-top: 12px; }

@media (width <= 720px) {
  .capability-row { grid-template-columns: 7em 1fr; }
  dd:last-child { grid-column: 1 / -1; }
}
</style>
