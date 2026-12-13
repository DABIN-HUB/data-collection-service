<template>
  <el-dialog
    :model-value="true" :title="title" width="min(520px, 94vw)" append-to-body
    :close-on-click-modal="false" :close-on-press-escape="stage !== 'sending'" :show-close="stage !== 'sending'"
    @update:model-value="close"
  >
    <div class="delete-notice" role="status" :aria-busy="busy">
      <strong>{{ stage === 'confirm' ? '操作影响' : busy ? '请稍候' : '请勿重复提交' }}</strong>
      <p>{{ notice }}</p>
    </div>
    <dl class="delete-facts">
      <div><dt>设备名称</dt><dd>{{ snapshot?.name || row?.displayName || '待核实' }}</dd></div>
      <div><dt>本地 ID</dt><dd>{{ deviceId }}</dd></div>
      <div><dt>来源</dt><dd>{{ snapshot || localRow ? '本地临时设备' : '待核实' }}</dd></div>
      <div><dt>确认时修订</dt><dd>{{ snapshot?.revision ?? '待核实' }}</dd></div>
      <div><dt>确认时运行状态</dt><dd>{{ snapshot?.status || '待核实' }}</dd></div>
      <div><dt>当前运行状态</dt><dd>{{ currentStatus }}</dd></div>
    </dl>
    <template #footer>
      <div class="delete-actions">
        <el-button :disabled="stage === 'sending'" @click="close">{{ stage === 'confirm' || busy ? '取消' : '返回设备管理' }}</el-button>
        <el-button v-if="stage === 'confirm'" type="danger" :disabled="!canSubmit" @click="submit">{{ action }}</el-button>
        <template v-else-if="!busy">
          <el-button v-if="row" @click="openRuntime">查看运行状态</el-button>
          <el-button type="primary" @click="read(true)">{{ stage === 'unknown' || stage === 'committed' ? '回读本地配置' : '重新读取配置' }}</el-button>
        </template>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { ElMessage } from "element-plus";
import { useRouter } from "vue-router";

import { getLocalDevice } from "@/api/config.api";
import { resolveOperationTarget } from "@/features/device/utils/resolve-operation-target";
import { runtimePhaseLabel } from "@/features/diagnostic/utils/device-runtime-utils";
import { useDeviceStore } from "@/stores/device.store";

type Stage = "reading" | "confirm" | "sending" | "conflict" | "unknown" | "committed" | "blocked";
interface DeleteSnapshot {
  id: string;
  name: string;
  revision: number;
  status: string;
  epoch: number;
  runtimeStartedAt?: number;
  generation?: number;
}

const props = defineProps<{ deviceId: string }>();
const emit = defineEmits<{ close: []; deleted: [] }>();
const store = useDeviceStore();
const router = useRouter();
const stage = ref<Stage>("reading");
const snapshot = shallowRef<Readonly<DeleteSnapshot> | null>(null);
const notice = ref("");
const busy = computed(() => stage.value === "reading" || stage.value === "sending");
const row = computed(() => resolveOperationTarget(props.deviceId, store.catalogState, store.devices, store.unverifiedDeviceIds, store.remoteUnavailable).device);
const localRow = computed(() => row.value?.configSource === "local" && row.value.temporaryConfig === true);
const currentStatus = computed(() => {
  if (!row.value || row.value.runtimeStale || !row.value.runtime || stage.value === "sending") return "待核实";
  return runtimePhaseLabel(row.value.runtime);
});
const action = computed(() => row.value?.runtime?.running === false && row.value.runtime.phase === "STOPPED" && !row.value.runtimeStale
  ? "删除本地配置" : "停止采集并删除本地配置");
const title = computed(() => ({
  reading: "正在核对本地配置", confirm: `${action.value}？`, sending: "正在提交删除请求",
  conflict: "配置已变化，请重新核对", unknown: "暂时无法确认删除结果", committed: "删除已提交，请核对恢复状态", blocked: "暂不能删除本地配置"
})[stage.value]);
let active = true;
// 一旦收到不确定或异常已提交回执，本次对话框只允许回读，即使连续回读也不能恢复删除按钮。
let reviewOnly = false;
const canSubmit = computed(() => {
  const target = snapshot.value;
  return stage.value === "confirm" && !!target && target.id === props.deviceId && localRow.value
    && !store.isDeviceOperating(target.id) && (store.deviceEpochs[target.id] || 0) === target.epoch
    && target.runtimeStartedAt === row.value?.runtime?.runtimeStartedAt
    && target.generation === row.value?.runtime?.generation && target.status === currentStatus.value;
});

function block(message: string) {
  stage.value = "blocked";
  notice.value = message;
}

watch(canSubmit, allowed => {
  if (stage.value === "confirm" && !allowed) block("设备清单或运行状态已变化。请重新读取配置并确认。");
}, { flush: "sync" });

async function read(refresh: boolean) {
  const id = props.deviceId;
  stage.value = "reading";
  notice.value = reviewOnly ? "正在回读本地配置和运行状态，不会再次提交删除。" : "正在读取这台设备的本地配置和运行状态。";
  try {
    if (refresh) await store.refresh();
    if (!active) return;
    if (reviewOnly && !localRow.value) {
      // 清单缺行不能证明先前提交成功。仅定向回读原本地身份，不向同 ID 的远端配置发起操作。
      if (row.value) {
        block("当前同 ID 设备不是原本地配置。请返回设备管理核对来源，不能据此认定原请求结果。");
        return;
      }
      const detail = await getLocalDevice(id);
      if (!active) return;
      block(detail?.deviceId === id && detail.configSource === "local" && detail.temporaryConfig === true
        ? "本地详情仍可读取，但清单无法核实这台设备。请核对是否为同 ID 新配置。"
        : "回读结果无法核实原设备身份。请检查配置来源和服务状态，不要重复删除。");
      return;
    }
    if (!localRow.value || store.isDeviceOperating(id)) {
      block("当前清单无法核实这台本地设备。请检查配置来源和服务状态；清单中未找到设备不代表删除成功。");
      return;
    }
    const epoch = store.deviceEpochs[id] || 0;
    const catalog = store.refreshGeneration;
    const [detail] = await Promise.all([getLocalDevice(id), store.refreshRuntime(id)]);
    if (!active) return;
    const device = detail?.bundle?.device;
    const revision = detail?.persistedRevision;
    if (!localRow.value || catalog !== store.refreshGeneration || epoch !== (store.deviceEpochs[id] || 0) || store.isDeviceOperating(id)
      || detail?.deviceId !== id || detail.configSource !== "local" || detail.temporaryConfig !== true || device?.deviceId !== id
      || device.configSource !== "local" || device.temporaryConfig !== true || detail.reloadRequired || detail.committed === "UNKNOWN"
      || revision == null || !Number.isSafeInteger(revision) || revision < 0) {
      block("无法核实设备身份、本地来源或持久修订。请重新读取，不能按设备 ID 直接删除。");
      return;
    }
    if (reviewOnly) {
      block(`当前存在同 ID 配置（修订 ${revision}），可能是重新创建的设备。请返回设备管理核对，不能据此推断原配置仍在。`);
      return;
    }
    snapshot.value = Object.freeze({ id, name: device.deviceName || device.deviceAlias || id, revision,
      runtimeStartedAt: row.value?.runtime?.runtimeStartedAt,
      status: currentStatus.value, epoch, generation: row.value?.runtime?.generation });
    notice.value = "如果设备正在采集，将先停止采集，再删除此修订的本地配置。停止失败则不删除。此操作不可撤销，不删除远端配置。";
    stage.value = "confirm";
  } catch {
    if (active) block("未能读取本地配置。请检查服务连接、设备来源和权限，不能据此判断设备是否已删除。");
  }
}

async function submit() {
  const target = snapshot.value;
  if (!active || !target || !canSubmit.value) return;
  stage.value = "sending";
  notice.value = "正在等待服务回执，请勿重复提交。";
  const result = await store.deleteLocal(target.id, target.revision);
  if (!active) return;
  switch (result.state) {
    case "deleted":
      ElMessage.success(`设备 ${target.id} 的本地配置已删除`);
      emit("deleted");
      emit("close");
      return;
    case "conflict":
      stage.value = "conflict";
      notice.value = "本次删除未完成。确认时的修订已失效，设备可能已停采。请核对最新配置和运行状态后重新确认。";
      break;
    case "committed":
      reviewOnly = true;
      stage.value = "committed";
      notice.value = result.reconciled ? "持久配置已提交并完成对账，请回读配置并核对运行状态。" : "持久配置已提交，运行状态待恢复。请检查服务恢复情况，不要再次删除。";
      break;
    case "rejected":
      block(result.message || "服务未接受删除请求，请核实配置和运行状态。");
      break;
    case "unknown":
      reviewOnly = true;
      stage.value = "unknown";
      notice.value = "未收到可核实的回执。请回读本地配置并核对运行状态，避免重复删除或误启动。";
  }
  // 只回读清单和运行态，不重放删除或自动启动。
  if (active) await store.refresh();
}

function openRuntime() {
  if (row.value) void router.push({ path: "/diagnostic", query: { deviceId: props.deviceId } });
}
function close() {
  if (stage.value === "sending") return;
  active = false;
  emit("close");
}

onMounted(() => { void read(false); });
onBeforeUnmount(() => { active = false; });
</script>

<style scoped>
.delete-notice {
  padding: 12px 16px;
  background: var(--console-bg-soft);
  border-inline-start: 3px solid var(--console-warning);
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.delete-notice strong { color: var(--console-warning-text); }
.delete-notice p { margin: 4px 0 0; }
.delete-facts { margin: 16px 0 0; }

.delete-facts div {
  display: grid;
  grid-template-columns: minmax(7em, 35%) minmax(0, 1fr);
  gap: 12px;
  padding: 6px 0;
  color: var(--console-text-secondary);
}

.delete-facts dd {
  margin: 0;
  overflow-wrap: anywhere;
  color: var(--console-text-primary);
  font-variant-numeric: tabular-nums;
}

.delete-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  flex-wrap: wrap;
}

.delete-actions .el-button { margin: 0; }
</style>
