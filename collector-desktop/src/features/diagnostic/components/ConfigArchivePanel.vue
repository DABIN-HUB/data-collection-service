<template>
  <details class="archives" @toggle="toggle">
    <summary>配置备份与隔离恢复</summary>
    <p>物理备份含敏感配置，仅保存在服务端受限目录。配置导出不能代替备份；不包含 Redis、历史库和云消息。</p>
    <button type="button" :disabled="busy || access.loading" @click="refresh">重新预检</button>
    <p v-if="busy || access.loading" role="status">正在核对，请勿重复操作…</p>
    <p v-else-if="!allowed">需要 CONFIG_RESTORE 权限，请向管理员申请并重新预检。</p>
    <p v-if="message" role="status">{{ message }}</p>
    <section v-if="view && allowed" aria-label="配置备份预检">
      <strong>结构 V{{ view.schema }} · 配置修订 {{ view.revision }}</strong>
      <p>可用 {{ size(view.freeBytes) }}，本次需 {{ size(view.requiredBytes) }}（含预留）。可用备份位 {{ view.availableSlots }}。</p>
      <p v-if="view.incomplete" class="warning">{{ view.incomplete }} 份条目异常或归属不明，请由管理员检查，系统不会自动清理。</p>
      <label><input v-model="pause" type="checkbox" :disabled="busy || !canCreate" />确认短时暂停配置写入</label>
      <button type="button" :disabled="busy || !pause || !canCreate" @click="create">创建一致性备份</button>
      <p v-if="!canCreate" class="warning">可用空间或备份位不足，或库超过 512 MiB 在线备份上限。</p>
      <p v-if="!view.backups.length">尚无可检查的备份。</p>
      <template v-else>
        <label>备份时间与修订
          <select v-model="chosen" :disabled="busy" @change="clearSelection">
            <option value="">请选择备份</option>
            <option v-for="entry in view.backups" :key="entry.id" :value="entry.id">
              {{ new Date(entry.createdAt).toLocaleString('zh-CN') }} · {{ entry.revision }} · {{ size(entry.bytes) }}
            </option>
          </select>
        </label>
        <button type="button" :disabled="!chosen || busy" @click="inspect">检查归属、摘要与完整性</button>
      </template>
      <div v-if="inspection">
        <p>备份 {{ inspection.backup.id }} · 结构 V{{ inspection.backup.schema }} · SHA-256</p>
        <code>{{ inspection.backup.sha256 }}</code>
        <p>备份修订 {{ inspection.backup.revision }}，当前修订 {{ inspection.currentRevision }}。</p>
        <p v-if="!inspection.sameRevision" class="warning">修订不同，替换会丢失变更。只能在独立目录检查旧数据。</p>
        <p v-if="!inspection.compatible || !inspection.sufficientSpace" class="warning">版本不兼容或剩余空间不足，已阻止演练。</p>
        <p v-else-if="inspection.isolatedCopy">隔离副本 {{ inspection.isolatedCopy }} 已只读重开并通过完整性检查。未替换现役库，未启动设备。</p>
        <template v-else>
          <label><input v-model="confirm" type="checkbox" :disabled="busy" />仅恢复到隔离目录，不替换现役库</label>
          <button type="button" :disabled="busy || !confirm" @click="rehearse">恢复演练并复核</button>
        </template>
      </div>
    </section>
  </details>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { configArchives, type ArchiveInspection, type ArchiveOverview } from "@/api/config-archives.api";
import { useAccessStore } from "@/stores/access.store";

const access = useAccessStore();
const allowed = computed(() => access.can("CONFIG_RESTORE"));
const busy = ref(false);
const view = ref<ArchiveOverview>();
const inspection = ref<ArchiveInspection>();
const chosen = ref("");
const pause = ref(false);
const confirm = ref(false);
const message = ref("");
const canCreate = computed(() => !!view.value && view.value.availableSlots > 0 && view.value.freeBytes >= view.value.requiredBytes);
const size = (bytes: number) => `${(bytes / 1048576).toFixed(1)} MiB`;
let ticket = 0;
let opened = false;

function clearSelection() {
  inspection.value = undefined;
  confirm.value = false;
  message.value = "";
}

function clear() {
  ticket++;
  busy.value = false;
  pause.value = false;
  chosen.value = "";
  view.value = undefined;
  clearSelection();
}

async function run<T>(task: () => Promise<T>, apply: (result: T) => void) {
  if (!allowed.value || busy.value || !opened) return;
  const owner = ++ticket;
  busy.value = true;
  pause.value = false;
  confirm.value = false;
  message.value = "";
  try {
    const result = await task();
    if (ticket === owner && allowed.value) apply(result);
  } catch {
    if (ticket !== owner) return;
    clear();
    message.value = "结果未确认，请重新预检并核对清单、修订和空间。不要重复创建。";
  } finally {
    if (ticket === owner) busy.value = false;
  }
}

async function refresh() {
  if (busy.value || access.loading) return;
  clear();
  const pending = access.refresh();
  const owner = ticket;
  if (await pending && owner === ticket && opened) await run(configArchives.list, (data) => { view.value = data; });
}

function toggle(event: Event) {
  opened = (event.currentTarget as HTMLDetailsElement).open;
  if (opened) void refresh();
  else clear();
}

function create() {
  const revision = view.value?.revision;
  if (!pause.value || !canCreate.value || !revision) return;
  clearSelection();
  void run(() => configArchives.create(revision), (entry) => {
    view.value = undefined;
    message.value = `已创建备份 ${entry.id}，请重新预检后选择并校验。`;
  });
}

function inspect() {
  const id = chosen.value;
  clearSelection();
  void run(() => configArchives.inspect(id), (data) => {
    if (data.backup.id === id && chosen.value === id) inspection.value = data;
  });
}

function rehearse() {
  const current = inspection.value;
  if (!current || !confirm.value || current.backup.id !== chosen.value || !current.compatible || !current.sufficientSpace) return;
  void run(() => configArchives.rehearse(current), (data) => {
    if (data.isolatedCopy !== current.backup.id || data.backup.sha256 !== current.backup.sha256) throw new Error("副本不符");
    inspection.value = data;
  });
}

watch(() => access.generation, clear, { flush: "sync" });
onBeforeUnmount(() => { opened = false; clear(); });
</script>

<style scoped>
.archives {
  padding-block: 12px;
  border-top: 1px solid var(--app-color-border);
  font-size: 13px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.archives summary {
  cursor: pointer;
  font-weight: 600;
}

.archives label,
.archives select,
.archives button {
  display: block;
  max-width: 100%;
  margin-block: 8px;
}

.archives .warning {
  color: var(--app-color-danger);
}
</style>
