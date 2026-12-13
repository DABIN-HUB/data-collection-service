<template>
  <DeviceOperationShell class="precision-config-view" active-tab="config" v-slot="{ device, isCurrent }">
    <DeviceConfigPanel
      :device="device" :is-current="isCurrent"
      @start="startSelectedDevice"
      @stop="stopSelectedDevice"
      @open-history="isCurrent($event.deviceId) && openWorkbenchPoint('/history', $event)"
      @open-realtime="isCurrent($event.deviceId) && openWorkbenchPoint('/realtime', $event)"
    />
  </DeviceOperationShell>
</template>

<script setup lang="ts">
import { ElMessage } from "element-plus";
import { useRouter } from "vue-router";

import DeviceConfigPanel from "@/components/device/DeviceConfigPanel.vue";
import DeviceOperationShell from "@/features/device/components/DeviceOperationShell.vue";
import { runtimeOperationMessage } from "@/features/diagnostic/utils/device-runtime-utils";
import { historyUnavailableReason, pointLocation, type PointTarget } from "@/router/point-navigation";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const router = useRouter();

async function startSelectedDevice(deviceId: string) {
  const result = await deviceStore.startSmart(deviceId);
  if (!result.ok) {
    ElMessage.error(`设备 ${deviceId}：${result.error}`);
    return;
  }
  if (result.refreshError) ElMessage.warning(`设备 ${deviceId} 操作已受理，运行状态暂不可用：${result.refreshError}`);
  else ElMessage.success(`设备 ${deviceId}：${runtimeOperationMessage(result.runtime, "START")}`);
}

async function stopSelectedDevice(deviceId: string) {
  const result = await deviceStore.stop(deviceId);
  if (!result.ok) {
    ElMessage.error(`设备 ${deviceId}：${result.error}`);
    return;
  }
  if (result.refreshError) ElMessage.warning(`设备 ${deviceId} 操作已受理，运行状态暂不可用：${result.refreshError}`);
  else ElMessage.success(`设备 ${deviceId}：${runtimeOperationMessage(result.runtime, "STOP")}`);
}

function openWorkbenchPoint(path: "/history" | "/realtime", target: PointTarget) {
  const location = pointLocation(path, target);
  if (!location) {
    ElMessage.warning("缺少设备或点位标识，无法定位。");
    return;
  }
  if (path === "/history" && appStore.capabilities?.history.available === false) {
    ElMessage.warning(historyUnavailableReason(appStore.capabilities.history, appStore.capabilitiesError));
    return;
  }
  void router.push(location).catch(() => ElMessage.error("打开点位页面失败，请重试。"));
}
</script>
