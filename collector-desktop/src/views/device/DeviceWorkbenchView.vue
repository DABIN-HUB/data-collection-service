<template>
  <DeviceOperationShell v-if="!appStore.sessionChanges" :key="appStore.sessionEpoch" class="precision-config-view" active-tab="config" v-slot="{ device, isCurrent }">
    <section v-if="device && isCurrent(device.normalizedId)" class="workbench-quality" aria-label="当前设备采集质量">
      <div class="quality-line">
        <ProjectGroupPath :device="device" />
        <strong>{{ summary?.phase }} · {{ summary?.health }}</strong>
        <span>{{ summary?.transport }}</span>
        <span>有效 / 应采 {{ summary?.valid }}</span>
        <span v-if="summary?.counts">{{ summary.counts }}</span>
        <span>本代首采 {{ summary?.first }}</span>
        <span>最近有效 {{ summary?.last }}</span>
      </div>
      <div class="quality-line">
        <span v-if="summary?.advice" role="status">{{ summary.advice }}</span>
        <label>点位质量
          <select v-model="quality" aria-label="筛选实时点位质量">
            <option v-for="(label, type) in qualityOptions" :key="type" :value="type">{{ label }}</option>
          </select>
        </label>
        <button type="button" @click="isCurrent(device.normalizedId) && openRealtime(device.normalizedId)">查看实时点位</button>
        <button v-if="returnLabel" type="button" @click="router.back()">{{ returnLabel }}</button>
      </div>
      <AcquisitionDiagnosticsPanel :key="`${device.normalizedId}:${device.runtime?.runtimeStartedAt}:${device.runtime?.generation}`" :device-id="device.normalizedId" />
    </section>
    <DeviceConfigPanel
      :device="device" :is-current="isCurrent" :operation="operation"
      :diagnosis="device && device.normalizedId === route.query.deviceId ? diagnosis : undefined"
      @start="startSelectedDevice"
      @stop="stopSelectedDevice"
      @open-history="isCurrent($event.deviceId) && openWorkbenchPoint('/history', $event)"
      @open-realtime="isCurrent($event.deviceId) && openWorkbenchPoint('/realtime', $event)"
    />
  </DeviceOperationShell>
</template>

<script setup lang="ts">
import { ElMessage } from "element-plus";
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import AcquisitionDiagnosticsPanel from "@/features/collection/components/AcquisitionDiagnosticsPanel.vue";
import ProjectGroupPath from "@/features/catalog/ProjectGroupPath.vue";
import type { DeviceOperationResponse } from "@/types/device";
import { useAccessStore } from "@/stores/access.store";
import { deviceQuality, qualityFilter, qualityOptions } from "@/features/realtime/utils/acquisition-quality";

import DeviceConfigPanel from "@/components/device/DeviceConfigPanel.vue";
import DeviceOperationShell from "@/features/device/components/DeviceOperationShell.vue";
import { runtimeOperationMessage } from "@/features/diagnostic/utils/device-runtime-utils";
import { historyUnavailableReason, pointLocation, type PointTarget } from "@/router/point-navigation";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const router = useRouter();
const route = useRoute();
const access = useAccessStore();
const operation = shallowRef<DeviceOperationResponse>();
let intent = 0;
function invalidateOperation() {
  intent++;
  operation.value = undefined;
}
watch([() => route.query.deviceId, () => appStore.sessionEpoch, () => access.generation], invalidateOperation, { flush: "sync" });
onBeforeUnmount(invalidateOperation);
const quality = ref(qualityFilter(router.options.history.state.workbenchQuality ?? route.query.quality));
const summary = computed(() => {
  const current = deviceStore.devices.find(device => device.normalizedId === route.query.deviceId);
  return current && deviceQuality(current);
});
const diagnosis = computed(() => {
  const { diagBase, diagRevision } = route.query;
  if (diagBase === undefined && diagRevision === undefined) return undefined;
  const revision = (value: unknown) => typeof value === "string" && /^[1-9]\d{0,18}$/.test(value) ? value : "";
  return { base: revision(diagBase), event: diagRevision === undefined ? undefined : revision(diagRevision) };
});
const origin = router.options.history.state.qualityFrom;
const returnLabel = router.options.history.state.fromDiagnostic === true ? "返回故障时间线"
  : origin === "device" ? "返回清单" : origin === "dashboard" ? "返回概览" : origin === "realtime" ? "返回实时数据" : "";
watch([() => route.query.deviceId, () => route.query.quality], () => { quality.value = qualityFilter(route.query.quality); });

async function openRealtime(deviceId: string) {
  const epoch = appStore.sessionEpoch;
  const filter = quality.value;
  try {
    const cancelled = await router.replace({ path: route.path, query: route.query, hash: route.hash, force: true,
      state: { workbenchQuality: filter } });
    if (cancelled || route.path !== "/device/workbench" || route.query.deviceId !== deviceId || appStore.sessionChanges
      || epoch !== appStore.sessionEpoch || quality.value !== filter) return;
    // 必须走正规路由，让点位编辑器的离开确认先完成；不刷新配置或自行清理草稿。
    await router.push({ path: "/realtime", query: { deviceId, quality: filter }, state: { qualityFrom: "workbench" } });
  } catch {
    ElMessage.error("无法打开实时数据，请核对设备后重试。");
  }
}

async function startSelectedDevice(deviceId: string) {
  invalidateOperation();
  const ticket = intent;
  const result = await deviceStore.startSmart(deviceId);
  if (ticket !== intent || route.query.deviceId !== deviceId) return;
  if (result.ok && result.result?.deviceId === deviceId) operation.value = result.result;
  if (!result.ok) {
    ElMessage.error(`设备 ${deviceId}：${result.error}`);
    return;
  }
  if (result.refreshError) ElMessage.warning(`设备 ${deviceId} 操作已受理，运行状态暂不可用：${result.refreshError}`);
  else ElMessage.success(`设备 ${deviceId}：${runtimeOperationMessage(result.runtime, "START")}`);
}

async function stopSelectedDevice(deviceId: string) {
  invalidateOperation();
  const ticket = intent;
  const result = await deviceStore.stop(deviceId);
  if (ticket !== intent || route.query.deviceId !== deviceId) return;
  if (result.ok && result.result?.deviceId === deviceId) operation.value = result.result;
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
  void router.push({ ...location, state: { qualityFrom: "workbench" } }).catch(() => ElMessage.error("打开点位页面失败，请重试。"));
}
</script>

<style scoped>
.workbench-quality {
  min-width: 0;
  padding-block: 8px;
  color: var(--app-color-text-secondary);
}
.quality-line {
  display: flex;
  gap: 8px 16px;
  align-items: center;
  flex-wrap: wrap;
  padding: 4px 16px;
}
.quality-line strong { color: var(--app-color-text-primary); }
.quality-line span[role="status"] { color: var(--app-color-warning-text); }
.quality-line select {
  padding: 6px;
  color: inherit;
  background: var(--app-control-bg);
  border: 1px solid var(--app-color-border);
}
</style>
