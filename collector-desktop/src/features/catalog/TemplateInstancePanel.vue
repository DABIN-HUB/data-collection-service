<template>
  <section class="catalog-content">
    <div class="actions">
      <strong v-if="detail">{{ detail.outline.name }} · v{{ detail.outline.version }}</strong>
      <strong v-else>复制来源：{{ sourceId }} · 重建本机引用，不发布模板</strong>
      <el-button v-if="detail" :disabled="busy" @click="emit('back')">返回模板库</el-button>
    </div>
    <p>每台独立填写名称、端点、凭据及差异。先预检全部待新增设备，再逐台确认保存。不自动分组、启动或启用告警，云上报默认关闭。</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="priorLocks.length" role="alert">此前提交仍待核对，不能重新占用其名称、身份及目标。请按设备 ID 核对：{{ priorLocks.join('、') }}</p>
    <div v-if="!rows.length" class="actions">
      <label>复制份数<input v-model.number="copies" type="number" min="1" max="100" :disabled="busy" /></label>
      <el-button :disabled="busy || !groups.verified" type="primary" @click="generate">生成预览 · 最多 100 台、5000 点</el-button>
    </div>
    <template v-if="current && preview">
      <label>逐台核对 · 共 {{ rows.length }} 台
        <select v-model.number="index" :disabled="busy || debugging" @change="page = 1">
          <option v-for="(row, i) in rows" :key="row.deviceId" :value="i">
            {{ i + 1 }} · {{ row.path }} {{ row.schema.protocol }} · {{ row.deviceName || '未命名' }} · {{ row.points.length }} 点 · {{ results[row.deviceId] || rejected[row.deviceId] || (checked ? '已预检' : '待预检') }}
          </option>
        </select>
      </label>
      <p>新设备 ID：{{ current.deviceId }} · {{ current.interval }} ms · {{ current.points.length }} 个只读点位 · 目录修订 {{ groups.directory?.revision ?? '未核实' }}</p>
      <p v-if="Object.keys(current.connectionLinks).length">已重映射连接引用：{{ current.connectionLinks }}</p>
      <p v-if="results[current.deviceId]" role="status">{{ results[current.deviceId] }}</p>
      <p v-if="rejected[current.deviceId]" role="alert">{{ rejected[current.deviceId] }}</p>
      <p v-if="observations[current.deviceId]" role="status">{{ observations[current.deviceId] }}</p>
      <p v-if="progress" role="status">{{ progress }}</p>
      <div v-if="!debugging" class="actions">
        <el-button :disabled="busy || !groups.verified || !pendingCount" @click="preflight">预检待新增设备（{{ pendingCount }}）</el-button>
        <el-button :disabled="busy" @click="refreshLists">重读清单，保留草稿</el-button>
        <el-button v-if="!results[current.deviceId]" :disabled="busy || !groups.verified" @click="renewCurrent">重建本台草稿身份</el-button>
        <span v-if="checked && pendingCount">预检通过，不预留目标。保存时再次核对当前设备。</span>
      </div>
      <p v-if="!groups.verified" role="alert">需要核实当前设备清单，暂不能保存。</p>
      <fieldset v-if="!results[current.deviceId]" v-show="!debugging" :key="current.deviceId" :disabled="busy" :inert="busy">
        <div class="fields">
          <label>新设备名称<input v-model.trim="current.deviceName" maxlength="128" /></label>
          <label>周期（毫秒）· 原值 {{ current.originalInterval }}<input v-model.number="current.interval" type="number" min="100" max="2147483647" /></label>
        </div>
        <TemplateProtocolFields v-if="current.schema.connectionFields" v-model="current.connection" :fields="current.schema.connectionFields" />
        <h3>云端目标 · 可选，须逐台重新录入</h3>
        <CloudTargetForm :id-prefix="current.deviceId" :cloud-target="current.cloudTarget" :topic-preview="cloudTopic" @update-field="updateCloud" />
        <h3>点位与协议差异</h3>
        <section v-for="(entry, offset) in visible" :key="entry.point.pointId" :id="`template-${entry.point.pointId}`" tabindex="-1">
          <p>第 {{ (page - 1) * pageSize + offset + 1 }} 点 · {{ entry.point.pointCode }} · {{ entry.point.dataType }} · {{ entry.point.pointId }}</p>
          <p v-if="Object.keys(entry.original.additionalConfig ?? {}).length">已重映射点位引用：{{ entry.original.additionalConfig }}</p>
          <p v-if="entry.point.pointName !== entry.original.pointName || entry.point.address !== entry.original.address || entry.reportField">
            原名称：{{ entry.original.pointName }} · 原地址：{{ entry.original.address || '需录入' }} · 默认上报字段：{{ entry.point.pointCode }}
          </p>
          <div class="fields">
            <label>点位名称<input v-model.trim="entry.point.pointName" /></label>
            <label>地址 / 主题映射<input v-model.trim="entry.point.address" /></label>
            <label>上报字段<input v-model.trim="entry.reportField" :placeholder="entry.point.pointCode" maxlength="128" /></label>
          </div>
          <TemplateProtocolFields v-if="current.schema.pointFields?.length" v-model="entry.extensions" :fields="current.schema.pointFields" />
        </section>
        <el-pagination v-model:current-page="page" layout="prev, pager, next, total" :page-size="pageSize" :total="current.points.length" />
        <div class="actions commit">
          <template v-if="preview.issues.length">
            <span role="alert">{{ preview.issues.length }} 项待核对 · {{ preview.issues[0].reason }}</span>
            <el-button v-if="preview.issues[0].pointIndex != null" @click="locate(preview.issues[0].pointIndex)">定位至第 {{ preview.issues[0].pointIndex + 1 }} 行</el-button>
          </template>
          <el-button v-if="access.can('DEVICE_DEBUG')" :disabled="busy || !preview.payload" @click="debugging = true">只读检查当前草稿</el-button>
          <el-button type="primary" :disabled="busy || !checked || !preview.payload || !groups.verified" @click="save">核对并保存当前设备</el-button>
        </div>
      </fieldset>
      <el-button v-else-if="uncertain[current.deviceId]" :disabled="busy" @click="readback">仅回读此设备</el-button>
      <template v-if="debugging && preview.payload && debugDevice">
        <el-button @click="debugging = false">结束只读检查，返回草稿</el-button>
        <DeviceDebugPanel fixed-points :key="current.deviceId" :device="debugDevice" :schema="current.schema" :connection="preview.payload.connection"
          :points="preview.payload.points" :target-device-id="current.deviceId" :draft-id="debugId"
          @locate="debugLocate" @add="useAddress" />
      </template>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { ElMessageBox } from "element-plus";
import type { DebugAddition } from "@/api/device-debug.api";
import { projectCatalog, type Detail } from "@/api/project-catalog.api";
import { ApiRequestError } from "@/api/http";
import { ConfigPreviewError, saveWithConfigImpact } from "@/features/device/composables/useConfigSaveImpact";
import CloudTargetForm from "@/features/device/components/LocalDeviceCloudTargetForm.vue";
import DeviceDebugPanel from "@/features/device/components/DeviceDebugPanel.vue";
import type { CloudTargetConfig, LocalDevicePayload } from "@/features/device/utils/local-device-utils";
import TemplateProtocolFields from "./TemplateProtocolFields.vue";
import { localSaveFailure, resolveLocalSave, type LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import { batchConflict, reservation, reviewLocks, templateTarget } from "./template-target";
import { checkInstance, compareInstance, extractChecked, reviewSnapshot, verifyCatalog } from "./template-checks";
import { portableDocument, TemplateInputError } from "./template-references";
import { useAccessStore } from "@/stores/access.store";
import { useDeviceStore } from "@/stores/device.store";
import { useProtocolStore } from "@/stores/protocol.store";
import { useProjectGroups } from "@/stores/project-groups.store";
import { activeTemplate, createTemplateInstances, previewTemplateInstance, renewIdentity, type TemplateInstance } from "./template-session";

const props = defineProps<{ detail?: Detail; sourceId?: string }>();
const emit = defineEmits<{ busy: [value: boolean]; dirty: [value: boolean]; back: [] }>();
const access = useAccessStore();
const devices = useDeviceStore();
const protocols = useProtocolStore();
const groups = useProjectGroups();
const generation = access.generation;
const actor = access.actorId;
const session = access.snapshot;
const locks = reviewLocks(session).instances;
const priorLocks = [...locks.keys()];
const completed = new Map<string, ReturnType<typeof reservation>>();
const source = props.sourceId;
const version = props.detail;
let protocolGeneration = protocols.refreshGeneration;
let copiedDocument = "";
let copiedRevision: number | undefined;
const rows = ref<TemplateInstance[]>([]);
const copies = ref(1);
const busy = ref(false);
const error = ref("");
const results = ref<Record<string, string>>({});
const observations = ref<Record<string, string>>({});
const rejected = ref<Record<string, string>>({});
const progress = ref("");
const debugging = ref(false);
const debugSession = ref(0);
const debugId = computed(() => `template-${debugSession.value}-${current.value?.deviceId}`);
watch(debugging, opened => { if (opened) debugSession.value++; }, { flush: "sync" });
const uncertain = ref<Record<string, boolean>>({});
const index = ref(0);
const page = ref(1);
const pageSize = 5;
const current = computed(() => rows.value[index.value]);
const visible = computed(() => current.value?.points.slice((page.value - 1) * pageSize, page.value * pageSize) ?? []);
// 每行单独缓存预览。切换行不改变草稿，任何一台内容变化均使整批预检失效。
const previews = computed(() => rows.value.map(row => computed(() => previewTemplateInstance(row))));
const preview = computed(() => previews.value[index.value]?.value);
const validated = shallowRef<{ batch: Map<string, LocalDevicePayload>; owns: () => boolean; revision: string }>();
const pendingCount = computed(() => rows.value.filter(row => !results.value[row.deviceId]).length);
const checked = computed(() => !!validated.value?.owns() && groups.directory?.revision === validated.value.revision
  && rows.value.every((row, i) => !!results.value[row.deviceId]
    || (validated.value?.batch.has(row.deviceId) && validated.value.batch.get(row.deviceId) === previews.value[i].value.payload)));
const debugDevice = computed(() => current.value && ({ normalizedId: current.value.deviceId, protocolType: current.value.schema.protocol }));
const cloudTopic = computed(() => {
  const cloud = current.value?.cloudTarget;
  return cloud?.enabled && cloud.productKey && cloud.deviceName
    ? `/sys/${cloud.productKey}/${cloud.deviceName}/thing/property/post` : "未启用云上报或云身份不完整";
});
watch(busy, value => emit("busy", value), { flush: "sync" });
watch(() => rows.value.length > 0 || copies.value !== 1, value => emit("dirty", value), { flush: "sync" });
let active = true;
onBeforeUnmount(() => { active = false; validated.value = undefined; pendingReview.clear(); rows.value = []; });
function live() {
  return active && generation === access.generation && session === access.snapshot && actor === access.actorId
    && groups.allowed && source === props.sourceId && version === props.detail;
}
function updateCloud(key: keyof CloudTargetConfig, value: unknown) {
  const row = current.value;
  if (!row || busy.value || debugging.value || results.value[row.deviceId]) return;
  if (key === "enabled" && value === false) {
    row.cloudTarget = { enabled: false, topologyEnabled: false, deviceType: "SUB_DEVICE" };
  } else if (key === "topologyEnabled" || key === "enabled") row.cloudTarget[key] = value === true;
  else if (typeof value === "string") row.cloudTarget[key] = value;
}
function debugLocate(event: { deviceId: string; draftId: string; pointId: string }) {
  const row = current.value;
  if (!debugging.value || !live() || event.deviceId !== row?.deviceId || event.draftId !== debugId.value) return;
  const position = row.points.findIndex(entry => entry.point.pointId === event.pointId);
  if (position >= 0) { debugging.value = false; locate(position); }
}
async function useAddress(event: DebugAddition) {
  const row = current.value;
  if (!row || !debugging.value || !live() || event.deviceId !== row.deviceId || event.draftId !== debugId.value) return;
  const position = row.points.findIndex(entry => entry.point.pointId === event.pointId);
  const entry = row.points[position];
  if (!entry || entry.point.dataType !== event.dataType || row.schema.protocol !== "OPC_UA" || !access.can("DEVICE_DEBUG")) return;
  const original = preview.value.payload;
  const accepted = await ElMessageBox.confirm(`仅更新第 ${position + 1} 行 ${event.pointId} 的地址为 ${event.address}，保留模板身份和类型。`,
    "核对模板地址", { confirmButtonText: "更新草稿地址", cancelButtonText: "取消" }).then(() => true, () => false);
  if (!accepted || !debugging.value || !live() || !access.can("DEVICE_DEBUG") || row !== current.value
    || !original || preview.value.payload !== original || event.draftId !== debugId.value || entry !== row.points[position]) return;
  entry.point.address = event.address;
  if ("additionalConfig.nodeId" in entry.extensions) entry.extensions["additionalConfig.nodeId"] = event.address;
  debugging.value = false;
  locate(position);
}
function locate(row?: number) {
  if (row == null) return;
  page.value = 1 + Math.floor(row / pageSize);
  const point = current.value?.points[row]?.point;
  void nextTick(() => {
    if (live() && point && current.value?.points[row]?.point === point) document.getElementById(`template-${point.pointId}`)?.focus();
  });
}
// 复制复用服务端脱敏提取。临时文档不入模板库，不能把原始设备配置包交给生成器。
async function readSource(owns: () => boolean) {
  const view = groups.directory;
  if (!view || !source || source !== props.sourceId || !groups.verified || !groups.local.has(source)) throw new Error();
  const result = await extractChecked({ baseRevision: view.revision, sourceId: source, kind: "DEVICE",
    name: "设备复制草稿", model: "仅本次复制" }, true, owns);
  if (!owns() || !result.source || result.portable.incompatible) throw new Error();
  return { document: result.portable.document, source: result.source };
}
async function generate() {
  if (!live() || busy.value || rows.value.length || !groups.verified) return;
  error.value = "";
  const count = copies.value;
  protocolGeneration = protocols.refreshGeneration;
  const owns = checkContext();
  busy.value = true;
  try {
    if (!owns() || !!version === !!source) throw new Error();
    if (version && !activeTemplate(version, await projectCatalog.detail(version.outline))) {
      throw new TemplateInputError("模板已停用、已更新或协议不兼容，请返回模板库重读。");
    }
    const copy = version ? undefined : await readSource(owns);
    if (!owns() || count !== copies.value) throw new Error();
    copiedDocument = copy?.document ?? "";
    copiedRevision = copy?.source.revision;
    rows.value = createTemplateInstances(portableDocument(version?.portable.document ?? copiedDocument), protocols.protocols, count, copy?.source);
  } catch (cause) {
    if (live()) error.value = cause instanceof TemplateInputError ? cause.message : "无法核实来源、点位身份或协议字段，不能安全重映射。请重读清单并核对来源。";
  }
  finally { if (live()) busy.value = false; }
}
async function renewCurrent() {
  const row = current.value;
  const position = index.value;
  const owns = checkContext();
  if (!row || busy.value || debugging.value || results.value[row.deviceId] || locks.has(row.deviceId) || !owns()) return;
  busy.value = true;
  try {
    const ok = await ElMessageBox.confirm(`放弃第 ${position + 1} 台的原草稿标识，重建设备、点位标识和内部引用。保留填写内容，整批需重新预检。不会写入设备。`,
      "重建草稿身份", { type: "warning", confirmButtonText: "重建身份", cancelButtonText: "取消" }).then(() => true, () => false);
    if (!ok || !owns() || position !== index.value || row !== current.value || results.value[row.deviceId] || locks.has(row.deviceId)) return;
    const next = renewIdentity(row, rows.value);
    validated.value = undefined;
    delete rejected.value[row.deviceId];
    rows.value[position] = next;
    error.value = "";
    progress.value = "已重建本台草稿身份，请核对目标、点位和映射后重新预检。";
  } catch {
    if (live()) error.value = "无法安全重建引用或身份，已保留原草稿。";
  } finally { if (live()) busy.value = false; }
}
async function refreshLists() {
  if (!live() || busy.value) return;
  validated.value = undefined;
  busy.value = true;
  error.value = "";
  try {
    const refresh = devices.refresh();
    const epoch = devices.refreshGeneration;
    const [, view] = await Promise.all([refresh, groups.reload()]);
    if (live() && (!view || view !== groups.directory || devices.refreshGeneration !== epoch || !groups.verified || devices.error)) {
      error.value = "设备、运行状态或分组未完整刷新，请核对清单；本次回执不变。";
    }
  } catch { if (live()) error.value = "清单刷新失败，本次回执不变。"; }
  finally { if (live()) busy.value = false; }
}
async function sourceMatches(owns: () => boolean) {
  if (version) return activeTemplate(version, await projectCatalog.detail(version.outline));
  const copy = await readSource(owns);
  return copiedDocument === copy.document && copiedRevision === copy.source.revision;
}
function checkContext() {
  const catalog = devices.refreshGeneration;
  const directory = groups.directory;
  const revision = directory?.revision;
  return () => live() && groups.verified && groups.directory === directory && directory?.revision === revision && devices.refreshGeneration === catalog
    && !protocols.error && !protocols.loading && protocols.refreshGeneration === protocolGeneration;
}
function showIssue(i: number, message: string, point?: number) {
  index.value = i;
  locate(point ?? 0);
  error.value = `第 ${i + 1} 台：${message}`;
}
async function preflight() {
  const view = groups.directory;
  if (!live() || busy.value || debugging.value || !view || !groups.verified || !pendingCount.value) return;
  validated.value = undefined;
  error.value = "";
  const owns = checkContext();
  const batch = new Map<string, LocalDevicePayload>();
  const positions: number[] = [];
  for (const [i, row] of rows.value.entries()) {
    const id = row.deviceId;
    if (results.value[id]) continue;
    const item = previews.value[i].value;
    if (!item.payload) return showIssue(i, item.issues[0].reason, item.issues[0].pointIndex);
    if (id === source || devices.devices.some(d => d.normalizedId === id || d.displayName.trim().toLowerCase() === row.deviceName.trim().toLowerCase())) {
      return showIssue(i, "设备名称或身份与清单冲突");
    }
    batch.set(id, item.payload);
    positions.push(i);
  }
  const conflict = batchConflict([...batch.values()], [...locks.values(), ...completed.values()]);
  if (conflict) {
    const previous = conflict.previous < 0 ? "已提交或待核对设备" : `第 ${positions[conflict.previous] + 1} 台`;
    return showIssue(positions[conflict.index], `与${previous}的${conflict.reason}重复`);
  }
  busy.value = true;
  let i = positions[0];
  try {
    if (!owns()) throw new Error();
    await verifyCatalog(actor, view.revision, owns);
    if (!owns() || !await sourceMatches(owns) || !owns()) throw new Error();
    for (i of positions) {
      const payload = batch.get(rows.value[i].deviceId);
      if (!payload || !owns() || previews.value[i].value.payload !== payload) throw new Error();
      progress.value = `正在预检第 ${i + 1} 台，共 ${rows.value.length} 台。尚未提交。`;
      const reason = await checkInstance(payload, view.revision, owns);
      if (!owns()) throw new Error();
      if (reason) return showIssue(i, reason);
    }
    validated.value = { batch, owns, revision: view.revision };
    if (checked.value) rejected.value = {};
    else error.value = "草稿已变化，请重新预检。";
  } catch (cause) {
    if (live()) showIssue(i, cause instanceof TemplateInputError ? cause.message : cause instanceof ApiRequestError && cause.httpStatus === 409
      ? "修订或身份冲突，先重读清单核对。未保存。" : "无法核实来源、协议、连接或点表，预检未通过，未保存。");
  } finally {
    if (live()) { progress.value = ""; busy.value = false; }
  }
}

// 已发送的草稿与回执分开保存；读取失败、读到别的配置或读到相同配置都不能解除写锁。
const pendingReview = new Map<string, { snapshot: ReturnType<typeof reviewSnapshot>; receipt?: LocalSaveOutcome }>();
async function observe(id: string) {
  const pending = pendingReview.get(id);
  if (!pending) return;
  try {
    const { message, matches } = await compareInstance(id, pending.snapshot, pending.receipt);
    if (!live()) return;
    observations.value[id] = message;
    if (pending.receipt && matches) {
      results.value[id] = `已保存并回读，修订 ${pending.receipt.persistedRevision}，未请求启动。`;
      const keys = locks.get(id);
      if (keys) completed.set(id, keys);
      locks.delete(id);
      pendingReview.delete(id);
      delete uncertain.value[id];
    }
  } catch {
    if (live()) observations.value[id] = "无法核实本地来源、修订或配置归属；不能据此判定未提交，勿重试。";
  }
}
async function readback() {
  const id = current.value?.deviceId;
  if (!id || !pendingReview.has(id) || !uncertain.value[id] || busy.value || !live()) return;
  busy.value = true;
  try { await observe(id); }
  finally { if (live()) busy.value = false; }
}
async function save() {
  const row = current.value;
  const payload = preview.value?.payload;
  const directory = groups.directory;
  if (!live() || !row || !payload || busy.value || debugging.value || !directory || !groups.verified
    || !checked.value || results.value[row.deviceId]) return;
  const id = row.deviceId;
  const owns = checkContext();
  const eligible = () => owns() && checked.value && current.value === row && !results.value[id] && !locks.has(id)
    && !debugging.value && preview.value?.payload === payload;
  busy.value = true;
  error.value = "";
  let submitted = false;
  try {
    if (!eligible()) throw new Error();
    await verifyCatalog(actor, directory.revision, eligible);
    if (!eligible() || !await sourceMatches(eligible) || !eligible()) throw new Error();
    if (await projectCatalog.checkTarget(directory.revision, templateTarget(payload.device, payload.connection))) {
      if (live()) { validated.value = undefined; error.value = "目标或名称已被占用，未保存。"; }
      return;
    }
    if (!eligible()) throw new Error();
    const target = { deviceId: id, startRequested: false, submittedAt: Date.now() };
    const response = await saveWithConfigImpact(id, payload, eligible, false, () => {
      if (!eligible() || batchConflict([payload], [...locks.values(), ...completed.values()])) {
        throw new TemplateInputError("本次确认已失效，或目标已有未决提交。请重新预检。");
      }
      locks.set(id, reservation(payload));
      pendingReview.set(id, { snapshot: reviewSnapshot(payload) });
      submitted = true;
    }, directory.revision);
    if (!live() || (!submitted && !response)) return;
    if (!response) throw new Error();
    const outcome = resolveLocalSave(response, target);
    if (typeof outcome === "string") {
      results.value[id] = outcome === "reconciled" ? "已提交并对账，请核对配置。"
        : outcome === "recovery" ? "已提交，等待恢复，禁止重复创建。" : "提交结果未知，禁止重试。";
      uncertain.value[id] = true;
    } else if (response.pointCount !== payload.points.length || !outcome.persistedRevision || outcome.changed !== true
      || outcome.startStatus !== "NOT_REQUESTED" || response.committed !== undefined) {
      results.value[id] = "新增回执不完整或与预览不符，禁止重试。";
      uncertain.value[id] = true;
    } else {
      results.value[id] = `已收到保存回执，修订 ${outcome.persistedRevision}，待回读核对。`;
      const pending = pendingReview.get(id);
      if (pending) pending.receipt = outcome;
      uncertain.value[id] = true;
    }
  } catch (cause) {
    if (!live()) return;
    validated.value = undefined;
    if (!submitted) error.value = cause instanceof ConfigPreviewError || cause instanceof TemplateInputError
      ? cause.message : "来源、目录或目标未核实，未保存。请重读清单并预检。";
    else if (localSaveFailure(cause) === "rejected" || localSaveFailure(cause) === "conflict") {
      pendingReview.delete(id);
      locks.delete(id);
      rejected.value[id] = localSaveFailure(cause) === "conflict" ? "目录修订、身份或目标冲突。请重读清单并核对后重新预检。"
        : "保存被拒绝，请核对权限、连接参数和点位后重新预检。";
    } else {
      results.value[id] = "提交结果未知，请回读，禁止重复创建。";
      uncertain.value[id] = true;
    }
  } finally {
    if (live() && uncertain.value[id]) {
      validated.value = undefined;
      row.connection = {};
      for (const entry of row.points) entry.extensions = {};
      await observe(id);
    }
    if (live()) busy.value = false;
  }
  if (live() && results.value[id]) await refreshLists();
}
</script>

<style scoped src="./catalog-panel.css"></style>
