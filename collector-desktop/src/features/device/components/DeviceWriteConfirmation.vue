<template>
  <el-dialog v-if="pending" :model-value="true" :title="pending.title" width="min(480px, 92vw)" append-to-body :close-on-click-modal="false" @update:model-value="cancel">
    <p class="device-confirmation-content">{{ pending.message }}</p>
    <template #footer>
      <el-button @click="cancel">取消</el-button>
      <el-button type="primary" @click="finish(true)">{{ pending.action }}</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { onBeforeUnmount, shallowRef } from "vue";

const pending = shallowRef<{
  title: string;
  message: string;
  action: string;
  resolve: (confirmed: boolean) => void;
} | null>(null);

function confirm(message: string, title: string, action: string): Promise<boolean> {
  if (pending.value) return Promise.resolve(false);
  return new Promise(resolve => { pending.value = { title, message, action, resolve }; });
}

function finish(confirmed: boolean) {
  const request = pending.value;
  pending.value = null;
  request?.resolve(confirmed);
}

// 只撤销当前工作台的确认，不关闭其他页面的弹窗。
function cancel() {
  finish(false);
}

onBeforeUnmount(cancel);
defineExpose({ confirm, cancel });
</script>

<style scoped>
.device-confirmation-content {
  margin: 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.7;
  color: var(--console-text-primary);
}
</style>
