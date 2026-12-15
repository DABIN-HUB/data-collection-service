<template>
  <el-button v-if="allowed" :disabled="disabled || !scope.size" @click="open">恢复中心与批量操作</el-button>
  <span v-else-if="access.snapshot">未获批量采集权限</span>
  <el-drawer v-model="opened" title="采集恢复与批量操作" size="min(1080px, 100vw)" append-to-body
    :show-close="!running" :close-on-click-modal="!running" :close-on-press-escape="!running" @close="reset">
    <template v-if="allowed && opened">
      <div v-show="stage === 'select'">
        <div class="batch-actions">
          <el-radio-group v-model="action" aria-label="批量操作">
            <el-radio-button v-for="(name, key) in actionNames" :key="key" :value="key">{{ name }}</el-radio-button>
          </el-radio-group>
          <el-button :loading="loading" @click="load">重新读取</el-button>
        </div>
        <p>{{ explanations[action] }}</p>
        <el-alert v-if="error" :title="error" type="error" :closable="false" />
        <p v-else-if="loading" role="status">正在核对设备清单与权限…</p>
        <DeviceRecoveryPanel v-else :rows="rows" :action="action" :selected-id="initialId" @selection="selected = $event" />
      </div>
      <template v-if="stage !== 'select'">
        <h3>{{ actionNames[action] }} · {{ plan.length }} 台</h3>
        <p v-if="stage === 'confirm' && !canExecute" role="alert">清单或操作目标已变化，请返回重新读取，不会替换确认对象。</p>
        <p v-if="stage === 'confirm'">{{ explanations[action] }} 请核对下列全部设备、来源与配置修订。确认后逐台执行，不会扩大范围。</p>
        <template v-else>
          <p role="status">已处理 {{ completed }} / {{ report.length }} 台 · 需要核对 {{ problems.length }} 台。取消只影响尚未提交的设备。</p>
          <el-progress :percentage="report.length ? Math.floor(completed * 100 / report.length) : 0" />
          <div class="batch-actions">
            <el-checkbox v-model="issuesOnly">仅显示异常及未执行项</el-checkbox>
            <el-button :disabled="running" @click="copyReport">复制全批报告</el-button>
            <span role="status">{{ copyMessage }}</span>
          </div>
        </template>
        <el-table :data="displayed" row-key="target.deviceId" empty-text="没有需要核对的项目">
          <el-table-column label="设备 ID" prop="target.deviceId" min-width="165" />
          <el-table-column label="来源 / 修订" min-width="135">
            <template #default="{ row }">{{ row.target.source === "local" ? "本地" : "远端" }} · {{ row.target.revision }}</template>
          </el-table-column>
          <el-table-column prop="target.sequence" label="意图序号" width="100" />
          <el-table-column v-if="stage === 'confirm'" label="实例标识" prop="target.incarnation" min-width="230" />
          <el-table-column v-else label="逐台结果" min-width="250">
            <template #default="{ row }">
              <strong :class="{ problem: isProblem(row) }">{{ statusText(row) }}</strong> {{ row.message }}
            </template>
          </el-table-column>
        </el-table>
        <el-pagination v-model:current-page="page" :page-size="pageSize" :total="results.length" :pager-count="5" layout="prev, pager, next" />
      </template>
    </template>
    <template #footer>
      <div v-if="allowed" class="batch-actions footer">
        <template v-if="stage === 'select'">
          <el-button @click="opened = false">关闭</el-button>
          <el-button type="primary" :disabled="!selected.length || loading || disabled" @click="preview">核对已选 {{ selected.length }} 台</el-button>
        </template>
        <template v-else-if="stage === 'confirm'">
          <el-button @click="back">返回</el-button>
          <el-button :disabled="!canExecute" :type="action === 'STOP' ? 'danger' : 'primary'" @click="execute">确认{{ actionNames[action] }} {{ plan.length }} 台</el-button>
        </template>
        <el-button v-else-if="running" type="warning" :disabled="cancelled" @click="cancelled = true">
          {{ cancelled ? "等待当前设备返回" : "取消未执行部分" }}
        </el-button>
        <template v-else>
          <el-button :disabled="disabled || !scope.size" @click="load">重新读取清单</el-button>
          <el-button v-if="retryable.length" :disabled="disabled" @click="retry">核对并重试未执行的 {{ retryable.length }} 台</el-button>
          <el-button type="primary" @click="opened = false">关闭</el-button>
        </template>
      </div>
    </template>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from "vue";
import {
  actionNames, executeBatchItem, readRecoveryItems, statusNames,
  type BatchAction, type BatchStatus, type BatchTarget, type RecoveryItem
} from "@/api/device-batch.api";
import { useAccessStore } from "@/stores/access.store";
import { useDeviceStore } from "@/stores/device.store";
import DeviceRecoveryPanel from "./DeviceRecoveryPanel.vue";

interface Entry { target: BatchTarget; status: BatchStatus; message: string }
const explanations: Record<BatchAction, string> = {
  RECOVER: "服务重启不会自动采集。仅恢复上次已运行、配置未变且本次尚未操作的设备。",
  START: "这是新的启动意图，将连接所选设备。请先核对配置变更和来源。",
  STOP: "将中断所选设备的采集，并撤销恢复意图。配置会保留。",
  REFRESH: "只刷新选中设备的配置，不发出启动命令。运行设备的配置变化可能触发受控重载。"
};
const props = defineProps<{ scope: ReadonlyMap<string, string>; selectedId: string; context: number; disabled: boolean }>();
const emit = defineEmits<{ open: []; completed: [] }>();
const access = useAccessStore();
const devices = useDeviceStore();
const initialId = ref("");
const catalog = ref(0);
const allowed = computed(() => access.can("VIEW") && access.can("DEVICE_CONTROL"));
const opened = ref(false);
const action = ref<BatchAction>("RECOVER");
const stage = ref<"select" | "confirm" | "report">("select");
const loading = ref(false);
const error = ref("");
const rows = shallowRef<RecoveryItem[]>([]);
const selected = shallowRef<RecoveryItem[]>([]);
const plan = shallowRef<Entry[]>([]);
const report = ref<Entry[]>([]);
const running = ref(false);
const cancelled = ref(false);
const issuesOnly = ref(false);
const copyMessage = ref("");
const page = ref(1);
const pageSize = 12;
let generation = 0;
const problems = computed(() => report.value.filter(isProblem));
const retryable = computed(() => report.value.filter(row => row.status === "NOT_EXECUTED" || row.status === "CANCELLED"));
const completed = computed(() => report.value.filter(row => row.status !== "QUEUED" && row.status !== "SENDING").length);
const results = computed(() => stage.value === "confirm" ? plan.value : issuesOnly.value ? problems.value : report.value);
const displayed = computed(() => results.value.slice((page.value - 1) * pageSize, page.value * pageSize));

function isProblem(row: Entry) { return ["NOT_EXECUTED", "REJECTED", "UNKNOWN", "FAILED", "CANCELLED", "ACCEPTED", "WAITING_FIRST_SAMPLE"].includes(row.status); }
function statusText(row: Entry) { return statusNames[row.status]; }
function current(token: number) { return token === generation && opened.value && allowed.value; }
function inScope(target: BatchTarget) {
  return !props.disabled && devices.catalogState === "ready" && !devices.isDeviceOperating(target.deviceId)
    && target.actorId === access.actorId && props.scope.get(target.deviceId) === target.source;
}
const canExecute = computed(() => allowed.value && !running.value && stage.value === "confirm" && !!plan.value.length
  && catalog.value === devices.refreshGeneration && plan.value.every(row => inScope(row.target)));
function reset() {
  generation++;
  cancelled.value = true;
  running.value = false;
  loading.value = false;
  selected.value = [];
  rows.value = [];
  plan.value = [];
  report.value = [];
  copyMessage.value = "";
  error.value = "";
  stage.value = "select";
  page.value = 1;
  issuesOnly.value = false;
}
function invalidate() { opened.value = false; reset(); }
function open() {
  if (opened.value || !allowed.value || props.disabled || !props.scope.size) return;
  emit("open");
  initialId.value = props.selectedId;
  action.value = "RECOVER";
  opened.value = true;
  void load();
}
async function load() {
  if (running.value || !opened.value || !allowed.value || props.disabled || !props.scope.size) return;
  reset();
  const token = generation;
  const scope = props.scope;
  catalog.value = devices.refreshGeneration;
  loading.value = true;
  try {
    const items = await readRecoveryItems(access.actorId, () => current(token));
    if (!current(token)) return;
    if (catalog.value !== devices.refreshGeneration || scope !== props.scope) throw new Error();
    rows.value = items.filter(row => inScope(row.target));
  } catch {
    if (current(token)) error.value = "清单读取不完整，无法进行批量操作。请检查服务与权限后重新读取。";
  } finally {
    if (current(token)) loading.value = false;
  }
}
function preview() {
  if (!current(generation) || stage.value !== "select" || !selected.value.length || loading.value) return;
  if (catalog.value !== devices.refreshGeneration || !selected.value.every(row => row.actions.includes(action.value) && inScope(row.target))) {
    error.value = "清单或设备状态已变化，请重新读取后选择。";
    selected.value = [];
    return;
  }
  report.value = selected.value.map(row => ({ target: Object.freeze({ ...row.target }), status: "QUEUED", message: "" }));
  plan.value = [...report.value];
  stage.value = "confirm";
}
function back() {
  if (running.value) return;
  page.value = 1;
  if (plan.value.some(row => row.status !== "QUEUED")) stage.value = "report";
  else { stage.value = "select"; report.value = []; }
  plan.value = [...report.value];
}
function retry() {
  if (running.value || props.disabled || stage.value !== "report" || !retryable.value.length) return;
  // 回读后只允许重新确认原先未发出的目标；不替换修订、实例或意图序号，仍由服务端逐台复核。
  catalog.value = devices.refreshGeneration;
  plan.value = [...retryable.value];
  stage.value = "confirm";
  page.value = 1;
}
async function execute() {
  if (!canExecute.value || !current(generation)) return;
  const token = ++generation;
  const command = action.value;
  const pending = [...plan.value];
  running.value = true;
  cancelled.value = false;
  issuesOnly.value = false;
  copyMessage.value = "";
  page.value = 1;
  stage.value = "report";
  plan.value = [...report.value];
  for (const item of pending) { item.status = "QUEUED"; item.message = ""; }
  for (const [index, item] of pending.entries()) {
    if (index && !cancelled.value && (command === "START" || command === "RECOVER")) {
      await new Promise<void>(resolve => window.setTimeout(resolve, 400));
    }
    if (!current(token)) return;
    if (cancelled.value) { item.status = "CANCELLED"; item.message = "未发出请求"; continue; }
    if (catalog.value !== devices.refreshGeneration || !inScope(item.target)) {
      item.status = "REJECTED";
      item.message = "清单、身份或操作范围变化，未发出请求，请重新核对";
      continue;
    }
    item.status = "SENDING";
    const receipt = await executeBatchItem(command, item.target);
    if (!current(token)) return;
    item.status = receipt.status;
    item.message = receipt.message;
  }
  if (current(token)) {
    running.value = false;
    emit("completed");
  }
}
async function copyReport() {
  const token = generation;
  const text = report.value.map(row => [row.target.deviceId, actionNames[action.value], row.target.revision,
    row.target.sequence, statusText(row), row.message].join("\t")).join("\n");
  try {
    await navigator.clipboard.writeText(`设备 ID\t操作\t配置修订\t原意图序号\t结果\t说明\n${text}`);
    if (current(token)) copyMessage.value = "报告已复制";
  } catch {
    if (current(token)) copyMessage.value = "剪贴板不可用，请手动复制结果。";
  }
}
watch(issuesOnly, () => { page.value = 1; });
watch([() => access.generation, () => access.actorId, allowed, () => props.context], invalidate, { flush: "sync" });
onDeactivated(invalidate);
onBeforeUnmount(invalidate);
</script>

<style scoped>
.batch-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
  margin-block: 14px;
}
.batch-actions .el-button { margin: 0; }
.footer {
  justify-content: flex-end;
  margin-block: 0;
}
.problem { color: var(--el-color-danger); }
.el-pagination { margin-top: 14px; }

@media (width <= 640px) {
  .batch-actions :deep(.el-radio-group) {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 6px;
  }
}
</style>
