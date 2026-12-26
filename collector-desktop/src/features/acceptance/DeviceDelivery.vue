<template>
  <section class="acceptance" aria-label="项目交付报告">
    <strong>项目验收与交付</strong>
    <p>当前授权会话最多保留 {{ MAX_REPORTS }} 份报告。返回原设备后须重新核对才能回查；授权变化或刷新页面会清除。仅取本轮核对，不补录历史确认。</p>
    <div v-if="snapshot" class="line">
      <el-radio-group v-model="mode" :disabled="pending || busy" aria-label="报告范围">
        <el-radio-button value="单机">仅当前设备</el-radio-button>
        <el-radio-button value="项目">所属项目（含下级分组）</el-radio-button>
      </el-radio-group>
      <el-button :disabled="pending || busy" @click="loadScope">核对范围</el-button>
      <span>每份最多 {{ MAX_DEVICES }} 台、{{ MAX_POINTS }} 点，超限不截取。</span>
    </div>
    <template v-if="scope && snapshot">
      <p>{{ scope.project }} · 目录修订 {{ scope.revision }} · {{ mode }} {{ scope.members.length }} 台：{{ scope.members.map(item => item.deviceId).join('、') }}</p>
      <p>按各设备服务时间补查最近一小时内的云结果和单点历史。其他设备只读旁查，按点位标识升序取首个应采点；不沿用当前设备的确认和稳定窗。</p>
      <div class="line">
        <el-select v-model="source" aria-label="采样场景" :disabled="pending">
          <el-option v-for="item in scenes" :key="item" :value="item" :label="item" />
        </el-select>
        <el-input v-model="hardware" maxlength="100" :disabled="pending" aria-label="范围内硬件说明" placeholder="型号、固件及环境，不填地址或凭据" />
        <el-select-v2 v-model="selected" clearable filterable :options="options" aria-label="当前设备历史抽查点" placeholder="当前设备历史抽查点（可选）" :disabled="pending" />
        <el-button :disabled="pending || busy || !result || full" @click="freeze">确认范围并冻结预览</el-button>
      </div>
    </template>
    <p v-if="pending" role="status">正在核对授权、范围和版本，请稍候…</p>
    <p v-if="error" role="alert" class="warning">{{ error }}</p>
    <div v-if="archive.length" class="line">
      <el-select :model-value="index" :disabled="pending || busy" aria-label="选择并复核原报告" placeholder="选择并复核原报告" @change="review">
        <el-option v-for="(item, i) in archive" :key="i" :value="i"
          :label="`第 ${i + 1} 份 · ${localTime(item.report.generatedAt)}`" />
      </el-select>
      <el-button :disabled="pending || busy || !selectedEntry" @click="review(index)">复核适用性</el-button>
      <el-button :disabled="pending || busy || !selectedEntry" @click="discard">移除报告</el-button>
    </div>
    <p v-if="full">会话留存已满，不覆盖旧报告。请返回报告的原设备，选择要移除的报告。</p>
    <ReportPreview v-if="frozen && active()" :key="index" :report="frozen.report" :disabled="pending || busy || !!frozen.invalid"
      :invalid="frozen.invalid" :current="active" :validate="validate" />
  </section>
</template>

<script setup lang="ts">
import { ElMessageBox } from "element-plus";
import { computed, onActivated, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from "vue";
import { useAccessStore } from "@/stores/access.store";
import { MAX_REPORTS, useDeliveryStore, type DeliveryEntry } from "@/stores/delivery.store";
import { verifyActor } from "./evidence";
import { localTime } from "./field-check";
import type { ReportInput } from "./device-report";
import { freezeDelivery, verifyDelivery, type DeliveryReport } from "./project-report";
import { matchesMember, MAX_DEVICES, MAX_POINTS, readReportScope, reportText, scenes, type ReportMode, type ReportScope } from "./report-scope";
import ReportPreview from "./ReportPreview.vue";

const props = defineProps<ReportInput & { deviceId: string }>();
const access = useAccessStore();
const delivery = useDeliveryStore();
const pending = ref(false);
const error = ref("");
const selected = ref("");
const hardware = ref("");
const source = ref(scenes[0]);
const mode = ref<ReportMode>("单机");
const scope = shallowRef<ReportScope>();
const options = computed(() => props.snapshot?.rows.filter(row => row.state !== "不适用").map(row => ({ label: row.pointId, value: row.pointId })) ?? []);
const selection = shallowRef<DeliveryReport>();
const reviewed = shallowRef<DeliveryReport>();
const full = computed(() => delivery.entries.length >= MAX_REPORTS);
const archive = computed(() => props.current(props.deviceId) ? delivery.entries.filter(entry =>
  entry.scope.anchor === props.deviceId && entry.report.actor === access.actorId) : []);
const selectedEntry = computed(() => archive.value.find(entry => entry.report === selection.value));
const index = computed(() => selectedEntry.value ? archive.value.indexOf(selectedEntry.value) : undefined);
const frozen = computed(() => selectedEntry.value?.report === reviewed.value ? selectedEntry.value : undefined);
const expired = "当前配置、目录、候选或运行代次已变化，原报告不再适用，仅供回查。";
let mounted = true;
let epoch = 0;
function resetScope() {
  epoch++;
  pending.value = false;
  scope.value = undefined;
  hardware.value = selected.value = error.value = "";
  source.value = scenes[0];
}
function clear() {
  resetScope();
  selection.value = reviewed.value = undefined;
  mode.value = "单机";
}
function leave() {
  mounted = false;
  clear();
}
watch(mode, resetScope, { flush: "sync" });
watch(() => access.generation, clear, { flush: "sync" });
watch([() => props.snapshot?.binding, () => props.snapshot?.candidateBuild], ([binding, build]) => {
  resetScope();
  reviewed.value = undefined;
  if (binding) delivery.invalidate(item => item.bindings.has(props.deviceId)
    && (item.bindings.get(props.deviceId) !== binding || (build !== undefined && item.build !== build)), expired);
}, { flush: "sync" });
watch(() => props.busy, busy => {
  if (busy) { epoch++; pending.value = false; }
}, { flush: "sync" });
onBeforeUnmount(leave);
onDeactivated(leave);
onActivated(() => { mounted = true; });
const active = () => mounted && !!frozen.value && props.current(props.deviceId);

async function run(id: string, action: (owns: () => boolean) => Promise<void>) {
  if (!mounted || pending.value || props.busy || !props.current(id)) return;
  const turn = ++epoch;
  const actor = access.actorId;
  const auth = access.generation;
  const owns = () => mounted && turn === epoch && !props.busy && access.generation === auth && access.actorId === actor && props.current(id);
  pending.value = true;
  error.value = "";
  try {
    await action(owns);
  } catch {
    if (owns()) {
      error.value = "核对受阻，请确认本地项目归属、权限、版本、标识及规模，重新检查设备和范围。未替换旧报告。";
      scope.value = undefined;
    }
  } finally {
    if (turn === epoch) pending.value = false;
  }
}

function loadScope() {
  const snapshot = props.snapshot;
  if (!snapshot) return;
  const requested = mode.value;
  void run(snapshot.deviceId, async owns => {
    // 新范围不能证明旧报告全体仍可读；先收起旧证据，保留会话条目供单独复核。
    reviewed.value = undefined;
    scope.value = undefined;
    await verifyActor(access.actorId, owns);
    const next = await readReportScope(snapshot.deviceId, requested);
    if (!owns()) return;
    delivery.invalidate(item => item.scope.revision !== next.revision, expired);
    if (!matchesMember(next, snapshot)) throw new Error();
    if (next.members.length > MAX_DEVICES) { error.value = `范围内共 ${next.members.length} 台，超过单份上限。`; return; }
    scope.value = next;
  });
}

async function check(entry: DeliveryEntry, owns: () => boolean) {
  const applicable = await verifyDelivery(entry, owns);
  if (owns() && !applicable) delivery.invalidate(item => item.report === entry.report, expired);
  return delivery.entries.find(item => item.report === entry.report)?.invalid ?? expired;
}

function review(position?: number) {
  const entry = position == null ? undefined : archive.value[position];
  if (!entry) return;
  void run(entry.scope.anchor, async owns => {
    selection.value = entry.report;
    reviewed.value = undefined;
    await check(entry, owns);
    if (owns()) reviewed.value = entry.report;
  });
}

function discard() {
  const candidate = selectedEntry.value;
  if (!candidate) return;
  void run(candidate.scope.anchor, async owns => {
    const confirmed = await ElMessageBox.confirm(`仅移除 ${localTime(candidate.report.generatedAt)} 冻结的会话报告，不影响设备或已下载文件。`,
      "移除冻结报告", { confirmButtonText: "移除", cancelButtonText: "取消", type: "warning" }).then(() => true, () => false);
    if (!confirmed || !owns()) return;
    const entry = archive.value.find(item => item.report === candidate.report);
    if (!entry) return;
    delivery.discard(entry);
    selection.value = reviewed.value = undefined;
  });
}

async function validate(owns: () => boolean) {
  const entry = frozen.value;
  if (!entry || !owns() || entry.invalid) throw new Error();
  try {
    return await check(entry, owns);
  } catch (cause) {
    if (owns()) {
      error.value = "无法重新核实报告的读取权限或证据，已关闭预览，未导出。";
      reviewed.value = undefined;
    }
    throw cause;
  }
}

function freeze() {
  const snapshot = props.snapshot;
  const requested = scope.value;
  const actor = access.actorId;
  if (!snapshot || !props.result || !requested || full.value) return;
  const site = reportText(hardware.value);
  if (!site) { error.value = "请填写不含敏感信息的硬件说明。"; return; }
  const scene = source.value;
  const point = selected.value || "";
  const input = { ...props, snapshot, result: props.result, checks: new Map(props.checks),
    requirements: { ...props.requirements, critical: new Set(props.requirements.critical) } };
  void run(snapshot.deviceId, async owns => {
    reviewed.value = undefined;
    const next = await freezeDelivery(input, requested, actor, site, scene, point, owns);
    if (!owns()) return;
    delivery.invalidate(item => item.build !== next.build || item.scope.revision !== requested.revision
      || requested.members.some(({ deviceId }) => item.bindings.has(deviceId) && item.bindings.get(deviceId) !== next.bindings.get(deviceId)), expired);
    if (!delivery.keep({ ...next, invalid: next.build ? "" : "网页入口版本未核实，仅供回查，不可交付。" })) {
      error.value = "会话留存已满或授权已变化，未保存本份报告。";
      return;
    }
    selection.value = reviewed.value = next.report;
  });
}
</script>

<style scoped src="./acceptance.css"></style>
