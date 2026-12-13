<template>
  <section class="local-receipt" aria-label="保存结果" tabindex="-1" role="status">
    <dl>
      <div><dt>本地设备</dt><dd><strong>{{ name }}</strong><span>{{ outcome.deviceId }}</span></dd></div>
      <div><dt>配置保存</dt><dd><strong class="confirmed">配置已保存{{ outcome.changed === false ? '（未变化）' : '' }}</strong><span>持久修订 {{ outcome.persistedRevision }} · 配置版本 {{ outcome.configVersion }}</span></dd></div>
      <div><dt>启动结果</dt><dd><strong :class="{ warning: ['FAILED', 'UNKNOWN'].includes(outcome.startStatus) }">{{ start.title }}</strong><span>{{ outcome.startError || start.note }}</span></dd></div>
      <div><dt>有效样本</dt><dd><strong v-if="outcome.firstSampleAt" class="confirmed">已收到首个有效样本 · {{ new Date(outcome.firstSampleAt).toLocaleString('zh-CN', { hour12: false }) }}</strong><span v-else>{{ start.sample }}</span></dd></div>
    </dl>
    <div class="receipt-actions">
      <button type="button" @click="emit('edit')">返回基础连接</button>
      <button v-if="outcome.startStatus === 'FAILED'" type="button" @click="emit('logs')">查阅本机日志</button>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed } from "vue";
import type { LocalSaveOutcome } from "../utils/local-save-outcome";

const props = defineProps<{ name: string; outcome: LocalSaveOutcome }>();
const emit = defineEmits<{ edit: []; logs: [] }>();
const statuses = {
  NOT_REQUESTED: { title: "未请求启动", note: "仅保存配置，不改变已有启停意图。", sample: "未核实当前采集状态" },
  ALREADY_RUNNING: { title: "设备已在运行", note: "未重复启动。", sample: "尚未核实新配置的有效样本" },
  ACCEPTED: { title: "启动已受理", note: "受理不等于采集就绪。", sample: "等待首个有效样本" },
  RESTART_PENDING: { title: "配置重启待完成", note: "沿用原启动意图，不需要再次启动。", sample: "等待新代次的有效样本" },
  STOP_SUPERSEDED: { title: "停止请求优先", note: "保存期间收到停止请求，设备保持停止。", sample: "本次未启动" },
  FAILED: { title: "启动失败", note: "请检查设备运行状态。", sample: "未启动，暂无本次有效样本" },
  UNKNOWN: { title: "启动结果未确认", note: "请查看运行状态，不要重复启动。", sample: "未核实当前采集状态" }
};
const start = computed(() => statuses[props.outcome.startStatus]);
</script>

<style scoped>
.local-receipt {
  max-width: 820px;
  margin: 16px auto;
  overflow-wrap: anywhere;
}

dl > div {
  display: grid;
  grid-template-columns: minmax(5em, 22%) minmax(0, 1fr);
  padding: 18px 0;
  border-bottom: 1px solid var(--console-border-soft);
}

dt, dd span { color: var(--console-text-muted); }
dd {
  display: grid;
  gap: 4px;
  margin: 0;
}

.confirmed { color: var(--console-success-text); }
.warning { color: var(--console-warning-text); }

.receipt-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
</style>
