<template>
  <span v-if="device.configSource === 'local'" class="group-path">
    <template v-if="!passive">分组：</template>{{ groups.label(device.normalizedId) }}
    <button v-if="!passive && !access.loading && (!access.snapshot || groups.error)" type="button" @click.stop="retry">重新核对</button>
  </span>
</template>

<script setup lang="ts">
import { watch } from "vue";
import { useAccessStore } from "@/stores/access.store";
import { useDeviceStore } from "@/stores/device.store";
import { useAppStore } from "@/stores/app.store";
import { useProjectGroups } from "@/stores/project-groups.store";
import type { DeviceViewModel } from "@/types/device";

const props = defineProps<{ device: DeviceViewModel; passive?: boolean }>();
const access = useAccessStore();
const groups = useProjectGroups();
function retry() {
  if (!access.snapshot) void access.refresh();
  else if (groups.allowed) void groups.reload();
}
// 清单逐行只展示；独立工作台由单个路径组件负责读取，不创建每行请求。
if (!props.passive) {
  const devices = useDeviceStore();
  const app = useAppStore();
  watch([() => app.initialized, () => app.sessionChanges, () => props.device.configSource], () => {
    if (app.initialized && !app.sessionChanges && props.device.configSource === "local" && !access.loading && !access.snapshot) void access.refresh();
  }, { immediate: true });
  watch([() => groups.allowed, () => devices.catalogState, () => devices.refreshGeneration, () => props.device.configSource], () => {
    if (groups.allowed && devices.catalogState === "ready" && props.device.configSource === "local") void groups.reload();
  }, { immediate: true });
}
</script>

<style scoped>
.group-path {
  color: var(--console-text-muted);
  overflow-wrap: anywhere;
}
</style>
