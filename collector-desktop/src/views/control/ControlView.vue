<template>
  <DeviceOperationShell v-if="!app.sessionChanges" :key="app.sessionEpoch" active-tab="control">
    <template #default="{ deviceId, isCurrent }">
      <section class="control-access" role="status" :aria-busy="access.loading">
        <div>
          <strong>{{ access.actorId || '当前会话' }} · {{ status }}</strong>
          <p v-if="access.error">{{ access.error }}</p>
          <p v-else-if="!writable && !access.loading">
            单点写入、批量写入和协议命令需要独立授权。请向管理员申请 DEVICE_WRITE，并说明目标设备与用途。采集启停权限不能代替写入权限。
          </p>
          <p v-else-if="writable">执行前仍须核验目标、运行状态和站点策略。重新核对权限会清除当前草稿及确认。</p>
        </div>
        <button type="button" :disabled="access.loading" @click="access.refresh()">重新核对权限</button>
      </section>
      <ControlPanel v-if="writable" :key="access.generation" :device-id="deviceId" :is-current="guardTarget(isCurrent)" />
    </template>
  </DeviceOperationShell>
  <p v-else role="status">会话切换中，已撤销旧确认。</p>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, watch } from "vue";

import ControlPanel from "@/features/control/components/ControlPanel.vue";
import DeviceOperationShell from "@/features/device/components/DeviceOperationShell.vue";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";

const app = useAppStore();
const access = useAccessStore();
const writable = computed(() => access.can("DEVICE_WRITE"));
const status = computed(() => {
  if (access.loading) return "正在核对权限";
  if (access.error) return "控制不可用";
  return writable.value ? "具有设备写入权限" : "只读";
});

// 卸载前的同一事件循环里也必须拒绝已经失效的确认，即使又切回同一账号。
function guardTarget(isCurrent: (id: string) => boolean) {
  const ticket = access.generation;
  return (id: string) => ticket === access.generation && writable.value && isCurrent(id);
}

watch([() => app.initialized, () => app.sessionEpoch, () => app.sessionChanges], () => {
  if (app.initialized && !app.sessionChanges) void access.refresh();
}, { immediate: true });

function recheckAccess() {
  void access.recheck();
}

onMounted(() => window.addEventListener("focus", recheckAccess));
onBeforeUnmount(() => window.removeEventListener("focus", recheckAccess));
</script>

<style scoped>
.control-access {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 12px 0;
  overflow-wrap: anywhere;
}

.control-access p {
  margin: 4px 0 0;
  color: var(--console-text-muted);
}
</style>
