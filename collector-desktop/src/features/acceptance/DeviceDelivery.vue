<template>
  <section class="acceptance" aria-label="项目交付报告">
    <strong>项目验收与交付</strong>
    <p>本面板最多保留 {{ maxReports }} 份报告，离开或授权变化即清除。仅取本轮核对，不补录历史确认。</p>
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
        <el-button :disabled="pending || busy || !result || archive.length >= maxReports" @click="freeze">确认范围并冻结预览</el-button>
      </div>
    </template>
    <p v-if="pending" role="status">正在核对授权、范围和版本，请稍候…</p>
    <p v-if="error" role="alert" class="warning">{{ error }}</p>
    <div v-if="archive.length" class="line">
      <el-select :model-value="index" :disabled="pending || busy" aria-label="回查冻结报告" @change="review">
        <el-option v-for="(item, i) in archive" :key="i" :value="i"
          :label="`第 ${i + 1} 份 · ${item.scope.mode} ${item.scope.members.length} 台 · ${localTime(item.report.generatedAt)}${item.invalid ? ' · 仅回查' : ''}`" />
      </el-select>
      <el-button :disabled="pending || busy" @click="review(index)">复核适用性</el-button>
      <span v-if="archive.length >= maxReports">已达保留上限，不再覆盖旧报告。</span>
    </div>
    <ReportPreview v-if="frozen && active()" :key="index" :report="frozen.report" :disabled="pending || busy || !!frozen.invalid"
      :invalid="frozen.invalid" :current="active" :validate="validate" />
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from "vue";
import { useAccessStore } from "@/stores/access.store";
import { verifyActor } from "./evidence";
import { localTime } from "./field-check";
import type { ReportInput } from "./device-report";
import { freezeDelivery, verifyDelivery, type FrozenDelivery } from "./project-report";
import { matchesMember, MAX_DEVICES, MAX_POINTS, readReportScope, reportText, scenes, type ReportMode, type ReportScope } from "./report-scope";
import ReportPreview from "./ReportPreview.vue";

const props = defineProps<ReportInput>();
const access = useAccessStore();
const pending = ref(false);
const error = ref("");
const selected = ref("");
const hardware = ref("");
const source = ref(scenes[0]);
const mode = ref<ReportMode>("单机");
const scope = shallowRef<ReportScope>();
const options = computed(() => props.snapshot?.rows.filter(row => row.state !== "不适用").map(row => ({ label: row.pointId, value: row.pointId })) ?? []);
const maxReports = 5;
type Entry = FrozenDelivery & { invalid: string };
const archive = shallowRef<Entry[]>([]);
const index = ref(0);
const frozen = computed(() => archive.value[index.value]);
const expired = "当前配置、目录、候选或运行代次已变化或无法核实，原报告不再适用，仅供回查。";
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
  archive.value = [];
  index.value = 0;
  mode.value = "单机";
}
function invalidate(matches: (entry: Entry) => boolean) {
  archive.value = archive.value.map(entry => !entry.invalid && matches(entry) ? { ...entry, invalid: expired } : entry);
}
watch(mode, resetScope, { flush: "sync" });
watch(() => access.generation, clear, { flush: "sync" });
watch(() => props.snapshot?.binding, binding => {
  resetScope();
  invalidate(item => item.bindings.get(item.scope.anchor) !== binding);
}, { flush: "sync" });
watch(() => props.busy, busy => {
  if (busy) { epoch++; pending.value = false; }
}, { flush: "sync" });
onBeforeUnmount(clear);
onDeactivated(clear);
const active = () => !!frozen.value && access.actorId === frozen.value.report.actor && props.current(frozen.value.scope.anchor);

async function run(id: string, action: (owns: () => boolean) => Promise<void>) {
  if (pending.value || props.busy || !props.current(id)) return;
  const turn = ++epoch;
  const actor = access.actorId;
  const owns = () => turn === epoch && !props.busy && access.actorId === actor && props.current(id);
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
    scope.value = undefined;
    await verifyActor(access.actorId, owns);
    const next = await readReportScope(snapshot.deviceId, requested);
    if (!owns()) return;
    invalidate(item => item.scope.revision !== next.revision);
    if (!matchesMember(next, snapshot)) throw new Error();
    if (next.members.length > MAX_DEVICES) { error.value = `范围内共 ${next.members.length} 台，超过单份上限。`; return; }
    scope.value = next;
  });
}

async function check(entry: Entry, owns: () => boolean) {
  try {
    await verifyDelivery(entry.scope, entry.bindings, entry.build, owns);
  } catch {
    if (owns()) invalidate(item => item === entry);
    return expired;
  }
  return entry.invalid;
}

function review(position: number) {
  const entry = archive.value[position];
  if (!entry) return;
  void run(entry.scope.anchor, async owns => {
    await verifyActor(entry.report.actor, owns);
    await check(entry, owns);
    await verifyActor(entry.report.actor, owns);
    if (owns()) index.value = position;
  });
}

async function validate(owns: () => boolean) {
  const entry = frozen.value;
  if (!entry || !owns() || entry.invalid) throw new Error();
  return check(entry, owns);
}

function freeze() {
  const snapshot = props.snapshot;
  const requested = scope.value;
  const actor = access.actorId;
  if (!snapshot || !props.result || !requested || archive.value.length >= maxReports) return;
  const site = reportText(hardware.value);
  if (!site) { error.value = "请填写不含敏感信息的硬件说明。"; return; }
  const scene = source.value;
  const point = selected.value || "";
  const input = { ...props, snapshot, result: props.result, checks: new Map(props.checks),
    requirements: { ...props.requirements, critical: new Set(props.requirements.critical) } };
  void run(snapshot.deviceId, async owns => {
    const next = await freezeDelivery(input, requested, actor, site, scene, point, owns).catch(cause => {
      if (owns()) invalidate(item => item.scope.mode === requested.mode);
      throw cause;
    });
    if (!owns()) return;
    invalidate(item => item.build !== next.build || item.scope.revision !== requested.revision
      || requested.members.some(({ deviceId }) => item.bindings.has(deviceId) && item.bindings.get(deviceId) !== next.bindings.get(deviceId)));
    archive.value = [...archive.value, { ...next, invalid: next.build ? "" : "候选版本未核实，仅供回查，不可交付。" }];
    index.value = archive.value.length - 1;
  });
}
</script>

<style scoped src="./acceptance.css"></style>
