<template>
  <button type="button" @click="open">操作审计</button>
  <el-drawer v-model="visible" title="操作审计" size="min(1050px, 96vw)" append-to-body @close="clear">
    <div class="audit">
      <p>仅显示管理操作与配置修订。应用受理不代表设备动作完成，配置已提交不代表采集已生效。</p>
      <p v-if="access.loading" role="status">正在核实权限…</p>
      <div v-else-if="!allowed">
        <p>{{ access.error || '需要 AUDIT_VIEW 权限，请联系管理员。' }}</p>
        <button type="button" @click="open">重新核对权限</button>
      </div>
      <template v-else>
        <form class="filters" @submit.prevent="submit">
          <label>操作者<input v-model.trim="draft.actor" maxlength="160" placeholder="精确主体标识" /></label>
          <label>本地设备<input v-model.trim="draft.deviceId" maxlength="256" placeholder="设备 ID" /></label>
          <label>动作<input v-model.trim="draft.action" maxlength="128" placeholder="如 DEVICE.UPDATE" /></label>
          <label>来源<select v-model="draft.source">
            <option value="">全部来源</option><option value="OPS_TOKEN">运维人员</option><option value="SERVICE">服务</option>
            <option value="INTERNAL">内部</option><option value="IP">受限网络</option><option value="UNKNOWN">未认证</option>
          </select></label>
          <label>结果<select v-model="draft.result">
            <option value="">全部结果</option>
            <option v-for="(text, key) in auditResults" :key="key" :value="key">{{ text }}</option>
          </select></label>
          <label>开始（本地时间）<input v-model="draft.start" type="datetime-local" step="1" /></label>
          <label>结束（本地时间）<input v-model="draft.end" type="datetime-local" step="1" /></label>
          <button type="submit">查询</button>
        </form>
        <p v-if="busy" role="status">正在读取…</p>
        <p v-if="error" class="warning" role="alert">{{ error }}</p>
        <template v-if="page">
          <p v-if="page.missingEvents" class="warning">本进程有 {{ page.missingEvents }} 个事件未确认写入，记录可能不完整。</p>
          <p>最多保留 {{ page.retention }} 条。{{ page.earlierRemoved ? '较早事件已被清理。' : '' }}当前页 {{ page.events.length }} 条。{{ changed ? '筛选已更改，下方仍为上次查询。' : '' }}</p>
          <div class="results">
            <table v-if="page.events.length">
              <thead><tr><th>本地时间</th><th>主体 / 来源</th><th>设备</th><th>动作 / 修订</th><th>结果</th><th>操作编号</th></tr></thead>
              <tbody><tr v-for="event in page.events" :key="event.sequence">
                <td>{{ new Date(event.occurredMs).toLocaleString('zh-CN') }}</td>
                <td>{{ event.actor }}<br />{{ event.source }}</td>
                <td>{{ event.deviceId || '—' }}</td>
                <td>{{ event.action }}<br />{{ event.revision ?? '—' }}</td>
                <td>{{ auditResults[event.result] || '未知' }}</td>
                <td><code>{{ event.requestId }}</code></td>
              </tr></tbody>
            </table>
            <p v-else>当前保留范围内没有匹配记录。</p>
          </div>
          <footer>
            <button type="button" :disabled="!page.before || busy || changed" @click="older">更早记录</button>
            <button type="button" :disabled="busy || changed || !page.events.length" @click="download">导出本页脱敏记录</button>
          </footer>
        </template>
      </template>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from "vue";
import { auditResults, readAudit, type AuditFilters, type AuditPage } from "@/api/audit.api";
import { useAccessStore } from "@/stores/access.store";

const access = useAccessStore();
const allowed = computed(() => access.can("AUDIT_VIEW"));
const visible = ref(false);
const busy = ref(false);
const page = ref<AuditPage>();
const submitted = ref<AuditFilters>();
const error = ref("");
const empty = () => ({ actor: "", deviceId: "", action: "", source: "", result: "" as keyof typeof auditResults | "", start: "", end: "" });
const draft = reactive(empty());
const current = computed<AuditFilters>(() => ({
  actor: draft.actor || undefined, deviceId: draft.deviceId || undefined, action: draft.action || undefined,
  source: draft.source || undefined, result: draft.result || undefined,
  fromMs: draft.start ? new Date(draft.start).getTime() : undefined, toMs: draft.end ? new Date(draft.end).getTime() : undefined
}));
const changed = computed(() => JSON.stringify(current.value) !== JSON.stringify(submitted.value));
let generation = 0;

function clear() {
  ++generation;
  page.value = undefined;
  submitted.value = undefined;
  busy.value = false;
  error.value = "";
  Object.assign(draft, empty());
}

async function open() {
  visible.value = true;
  if (access.loading) return;
  const pending = access.refresh();
  const owner = generation;
  if (await pending && owner === generation && visible.value && allowed.value) submit();
}

function submit() {
  const filters = current.value;
  if ((filters.fromMs !== undefined && !Number.isFinite(filters.fromMs))
    || (filters.toMs !== undefined && !Number.isFinite(filters.toMs))
    || (filters.fromMs !== undefined && filters.toMs !== undefined && filters.fromMs > filters.toMs)) {
    ++generation;
    busy.value = false;
    error.value = "请核对起止时间。";
    return;
  }
  void load(filters);
}

function older() {
  if (!changed.value && submitted.value && page.value?.before) void load(submitted.value, page.value.before);
}

async function load(filters: AuditFilters, before?: number) {
  if (!visible.value || !allowed.value) return;
  const ticket = ++generation;
  busy.value = true;
  error.value = "";
  try {
    const result = await readAudit(filters, before);
    if (ticket !== generation || !visible.value || !allowed.value) return;
    page.value = result;
    submitted.value = filters;
  } catch {
    if (ticket === generation) error.value = `审计暂不可用，无法判断是否发生过操作。${page.value ? '保留上次查询结果。' : ''}`;
  } finally {
    if (ticket === generation) busy.value = false;
  }
}

function download() {
  if (!page.value || !allowed.value || !visible.value || changed.value || busy.value) return;
  const events = page.value.events.map(({ requestId, actor, source, deviceId, action, result, occurredMs, revision }) =>
    ({ requestId, actor, source, deviceId, action, result, occurredMs, revision }));
  const report = { scope: "当前审计页", earlierRemoved: page.value.earlierRemoved, missingEvents: page.value.missingEvents, events };
  const url = URL.createObjectURL(new Blob([JSON.stringify(report, null, 2)], { type: "application/json" }));
  try {
    const a = document.createElement("a");
    a.href = url;
    a.download = `audit-${Date.now()}.json`;
    a.click();
  } finally { window.setTimeout(() => URL.revokeObjectURL(url), 1000); }
}

watch(() => access.generation, clear, { flush: "sync" });
onBeforeUnmount(clear);
</script>

<style scoped>
.audit { line-height: 1.6; }
.filters {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 185px), 1fr));
  gap: 12px;
  align-items: end;
}
.filters label { display: grid; gap: 4px; }
.filters input,
.filters select { min-width: 0; width: 100%; }
.results { overflow: auto; max-height: 55vh; }
table { border-collapse: collapse; width: 100%; min-width: 720px; table-layout: fixed; }
th,
td { text-align: left; padding: 8px; border-bottom: 1px solid var(--app-color-border); overflow-wrap: anywhere; }
.warning { color: var(--app-color-danger); }
footer { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
</style>
