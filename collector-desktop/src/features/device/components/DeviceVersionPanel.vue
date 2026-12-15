<template>
  <section class="versions" aria-label="设备配置版本">
    <header class="bar">
      <h3>配置版本</h3>
      <span v-if="history">{{ history.baseRevision ? `当前修订 ${history.baseRevision}` : '已删除' }} · {{ history.versions.length }} 条记录</span>
      <el-button v-if="readable" :loading="loading" :disabled="writing" @click="load">重新读取</el-button>
      <el-button v-else :disabled="!target || access.loading" @click="refresh">核对权限</el-button>
    </header>
    <p v-if="!target">请先核实当前设备。</p>
    <p v-else-if="!readable">{{ notice }}</p>
    <p v-if="message" class="notice" role="status">{{ message }}</p>
    <p v-if="error" class="risk" role="alert">{{ error }}</p>
    <template v-if="history && readable">
      <p v-if="diagnosis" role="status" :class="located == null ? 'risk' : 'notice'">
        {{ located == null ? '调查时的配置已变化，或修订不在当前实例可查范围内。以下仅为重新读取的记录。'
          : diagnosis.event ? `故障时间线关联修订 ${located}` : `调查时读取的修订 ${located}，不代表事件发生时的配置` }}
      </p>
      <p v-if="!history.versions.length">此设备暂无可核实的历史修订。旧版本不补造记录。</p>
      <div v-else class="body">
        <div>
          <div class="items" aria-label="选择历史修订">
            <button v-for="row in rows" :key="row.revision" type="button" :aria-pressed="selected === row.revision"
              :disabled="writing" @click="select(row.revision)">
              <span class="bar"><strong>修订 {{ row.revision }}{{ row.revision === located ? ' · 时间线定位' : '' }}</strong>{{ operations[row.operation] }}</span>
              <span>{{ new Date(row.createdMs).toLocaleString('zh-CN', { hour12: false }) }}</span>
              <span>{{ row.actor }} · {{ row.source }}</span>
            <span>{{ row.changeSummary || '该修订没有可核实的变更摘要' }}</span>
            </button>
          </div>
          <el-pagination v-if="history.versions.length > size" v-model:current-page="page" small :disabled="writing"
            :page-size="size" layout="prev, pager, next" :pager-count="5" :total="history.versions.length" />
          <p>仅显示同一实例最近 50 条。删除记录保存的是删除前快照。</p>
        </div>
        <div class="detail">
          <p v-if="!selected">选择修订，查看设备、连接及点位差异。</p>
          <template v-else>
            <div class="bar">
              <label>比较起点
                <select v-model="from" :disabled="writing" @change="compare">
                  <option :value="undefined">{{ history.baseRevision ? '当前配置' : '已删除（空）' }}</option>
                  <option v-for="row in history.versions" :key="row.revision" :value="row.revision">修订 {{ row.revision }}</option>
                </select>
              </label>
              <strong>→ 修订 {{ selected }}</strong>
            </div>
            <p v-if="comparing" role="status">正在核对差异…</p>
            <ConfigImpactDetails v-else-if="impact" :impact="impact" />
            <template v-if="impact && history.baseRevision && selected < history.baseRevision && from === undefined">
              <p v-if="!canRestore">回退需配置恢复权限，且不能有未处理的编辑草稿或在途操作。</p>
              <el-button v-else-if="!preview" :disabled="reviewRequired" :loading="previewing" @click="prepare">预览回退</el-button>
              <div v-else class="restore">
                <p class="risk">将用修订 {{ selected }} 的完整配置及受控凭据替换修订 {{ history.baseRevision }}，保存为新修订。不会主动启动设备。</p>
                <p v-if="preview.blockedReason" class="risk">{{ preview.blockedReason }}</p>
                <template v-else>
                  <label v-if="preview.impact.physicalChanges"><input v-model="keepIdentity" type="checkbox" :disabled="writing"> 保留原点位身份，历史按语义分段</label>
                  <label><input v-model="accepted" type="checkbox" :disabled="writing"> 已核对目标、凭据及上述风险，确认回退</label>
                  <el-button type="danger" :disabled="!accepted || (preview.impact.physicalChanges > 0 && !keepIdentity)" :loading="writing" @click="restore">恢复为新修订</el-button>
                </template>
                <el-button :disabled="writing" @click="cancelPreview">取消</el-button>
              </div>
            </template>
          </template>
        </div>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onScopeDispose, ref, shallowRef, watch } from "vue";
import { ApiRequestError } from "@/api/http";
import { commitConfigChange, getConfigVersionDiff, getDeviceVersions, previewConfigChange,
  type ConfigChange, type ConfigImpact, type ConfigPreview, type VersionHistory } from "@/api/config-version.api";
import type { LocalDeviceConfigResponse } from "@/types/config";
import { usePointAccess } from "@/features/point/utils/use-point-access";
import ConfigImpactDetails from "./ConfigImpactDetails.vue";

const props = defineProps<{
  deviceId: string;
  isCurrent: (id: string) => boolean;
  blocked?: boolean;
  diagnosis?: { base: string; event?: string };
}>();
const emit = defineEmits<{ busy: [active: boolean]; restored: [receipt: LocalDeviceConfigResponse]; reconcile: [deviceId: string] }>();
const target = computed(() => !!props.deviceId && props.isCurrent?.(props.deviceId) === true);
const { access, writable: readable, notice, refresh } = usePointAccess(() => target.value);
const canRestore = computed(() => readable.value && !props.blocked && access.can("CONFIG_RESTORE"));
const history = shallowRef<VersionHistory>();
// 定位仅控制展示页码；不选择回退目标、不代替用户触发预览。
const located = computed(() => {
  const anchor = props.diagnosis;
  const data = history.value;
  if (!anchor || !data || anchor.base !== String(data.baseRevision)) return undefined;
  return data.versions.find(row => String(row.revision) === (anchor.event ?? anchor.base))?.revision;
});
const impact = shallowRef<ConfigImpact>();
const preview = shallowRef<ConfigPreview>();
const selected = ref<number>();
const from = ref<number>();
const page = ref(1);
const size = 5;
const rows = computed(() => history.value?.versions.slice((page.value - 1) * size, page.value * size) ?? []);
const operations = { CREATE: "新建", UPDATE: "修改", DELETE: "删除" };
const loading = ref(false);
const comparing = ref(false);
const previewing = ref(false);
const writing = ref(false);
watch(writing, value => emit("busy", value), { flush: "sync" });
const accepted = ref(false);
const keepIdentity = ref(false);
const reviewRequired = ref(false);
const message = ref("");
const error = ref("");
let listTicket = 0;
let diffTicket = 0;
let previewTicket = 0;
let disposed = false;
let deadline: ReturnType<typeof setTimeout> | undefined;

function cancelPreview() {
  previewTicket++;
  clearTimeout(deadline);
  preview.value = undefined;
  accepted.value = keepIdentity.value = previewing.value = false;
}

function reset() {
  listTicket++;
  diffTicket++;
  cancelPreview();
  loading.value = comparing.value = false;
  history.value = impact.value = undefined;
  selected.value = from.value = undefined;
  page.value = 1;
  error.value = message.value = "";
}

async function load() {
  if (writing.value || disposed) return;
  reset();
  if (!readable.value) return;
  const ticket = listTicket;
  const id = props.deviceId;
  loading.value = true;
  try {
    const result = await getDeviceVersions(id);
    if (ticket !== listTicket || !readable.value || id !== props.deviceId) return;
    history.value = result;
    if (located.value != null) {
      const index = result.versions.findIndex(row => row.revision === located.value);
      if (index >= 0) page.value = Math.floor(index / size) + 1;
    }
    reviewRequired.value = false;
  } catch {
    if (ticket === listTicket) error.value = "无法读取本地配置版本，请核对设备来源和服务状态。";
  } finally {
    if (ticket === listTicket) loading.value = false;
  }
}

function select(revision: number) {
  if (writing.value) return;
  from.value = undefined;
  selected.value = revision;
  void compare();
}

function failed(reason: unknown, sent: boolean) {
  const status = reason instanceof ApiRequestError ? reason.httpStatus ?? reason.code : undefined;
  if (status === 409) {
    reviewRequired.value = true;
    error.value = "配置或确认已变化，未覆盖新修订。请保留草稿并重新读取。";
    emit("reconcile", props.deviceId);
  } else if (sent && status !== 400 && status !== 403) {
    reviewRequired.value = true;
    error.value = "回退结果不明，请先回读核对，不要重复提交。";
    emit("reconcile", props.deviceId);
  } else {
    error.value = "操作失败。请核对目标版本、协议字段和身份；若历史含掩码，请在编辑器重新录入。";
  }
}

async function compare() {
  cancelPreview();
  const ticket = ++diffTicket;
  const base = history.value;
  const revision = selected.value;
  impact.value = undefined;
  if (!base || !revision || !readable.value || writing.value) return;
  if (!reviewRequired.value) error.value = "";
  comparing.value = true;
  try {
    const result = await getConfigVersionDiff(base.deviceId, base.baseRevision, revision, from.value);
    if (ticket === diffTicket && readable.value) impact.value = result;
  } catch (reason) {
    if (ticket === diffTicket) failed(reason, false);
  } finally {
    if (ticket === diffTicket) comparing.value = false;
  }
}

function change(): ConfigChange | undefined {
  const base = history.value;
  if (!base || !selected.value || !base.baseRevision || selected.value >= base.baseRevision || from.value !== undefined
    || !canRestore.value || reviewRequired.value || base.deviceId !== props.deviceId || writing.value || !impact.value) return;
  return { kind: "RESTORE", targetRevision: selected.value, baseRevision: base.baseRevision,
    baseVersion: base.configVersion, startAfterSave: false, replaceAll: false };
}

async function prepare() {
  const request = change();
  if (!request) return;
  cancelPreview();
  const ticket = previewTicket;
  error.value = "";
  previewing.value = true;
  try {
    const result = await previewConfigChange(props.deviceId, request);
    if (ticket !== previewTicket || !change()) return;
    preview.value = result;
    impact.value = result.impact;
    if (result.expiresAt) deadline = setTimeout(() => {
      if (ticket !== previewTicket) return;
      cancelPreview();
      error.value = "确认已过期，请重新预览。";
    }, Math.max(0, result.expiresAt - Date.now()));
  } catch (reason) {
    if (ticket === previewTicket) failed(reason, false);
  } finally {
    if (ticket === previewTicket) previewing.value = false;
  }
}

async function restore() {
  const request = change();
  const approved = preview.value;
  const id = props.deviceId;
  const ticket = listTicket;
  if (!request || !approved?.ticket || !approved.expiresAt || Date.now() >= approved.expiresAt
    || approved.targetRevision !== request.targetRevision || approved.baseRevision !== request.baseRevision
    || !accepted.value || (approved.impact.physicalChanges > 0 && !keepIdentity.value)) return;
  const keep = keepIdentity.value;
  cancelPreview();
  writing.value = true;
  error.value = "";
  try {
    const receipt = await commitConfigChange(id, request, approved, true, keep);
    if (ticket !== listTicket || !readable.value || id !== props.deviceId) return;
    reviewRequired.value = true;
    message.value = receipt.reloadRequired === true
      ? receipt.reconciled ? "配置已保存并完成对账，运行是否生效仍待核实。请重新读取。" : "配置已保存，但运行应用失败。请先核对恢复状态。"
      : `已保存为修订 ${receipt.persistedRevision}，运行生效待核实。请重新读取。`;
    history.value = undefined;
    impact.value = undefined;
    emit("restored", receipt);
  } catch (reason) {
    if (ticket === listTicket && readable.value && id === props.deviceId) failed(reason, true);
  } finally {
    if (!disposed) {
      writing.value = false;
      if (ticket !== listTicket && readable.value) error.value = "有在途回退已结束，请针对当前目标重新读取。";
    }
  }
}

watch([() => props.deviceId, () => props.diagnosis?.base, () => props.diagnosis?.event, readable, () => access.generation], () => {
  reset();
  if (readable.value && !writing.value) void load();
}, { immediate: true, flush: "sync" });
watch(canRestore, cancelPreview, { flush: "sync" });
onScopeDispose(() => { if (writing.value) emit("busy", false); disposed = true; reset(); });
</script>

<style scoped>
.versions {
  min-width: 0;
  font-size: var(--app-font-size-body);
  color: var(--app-color-text-primary);
  overflow-wrap: anywhere;
}
.bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.bar h3 {
  margin: 0;
  font-size: var(--app-font-size-section);
}
.body {
  display: grid;
  grid-template-columns: minmax(215px, 32%) minmax(0, 1fr);
  gap: 20px;
  margin-top: 12px;
}
.detail { min-width: 0; }
.detail select {
  margin-left: 6px;
  min-height: 34px;
  border: 1px solid var(--app-color-border);
  background: var(--app-color-panel);
  color: inherit;
}
.detail > .bar { margin-bottom: 12px; }
.items button {
  display: grid;
  gap: 4px;
  width: 100%;
  padding: 10px 12px;
  color: inherit;
  font: inherit;
  text-align: left;
  background: transparent;
  border: 0;
  border-bottom: 1px solid var(--app-color-border-soft);
  cursor: pointer;
}
.items button:hover { background: var(--app-color-panel-soft); }
.items button[aria-pressed="true"] {
  background: var(--app-color-info-soft);
  box-shadow: inset 3px 0 var(--app-color-primary);
}
.items button:focus-visible { outline: 2px solid var(--app-color-primary); }
.items button:disabled { cursor: wait; }
.items strong, .notice { color: var(--app-color-info-text); }
.risk { color: var(--app-color-warning-text); }
.restore label {
  display: block;
  margin: 10px 0;
  line-height: 1.6;
}

@media (max-width: 820px) {
  .body { grid-template-columns: minmax(0, 1fr); }
}
</style>
