<template>
  <section class="catalog-content">
    <div class="actions">
      <strong>模板修订 {{ library?.revision ?? '—' }}</strong>
      <el-button v-if="!instances" :disabled="busy" @click="discard">放弃草稿并重读</el-button>
      <el-button v-if="blocked" :disabled="busy" @click="retryReadback">仅回读模板，保留草稿</el-button>
      <el-button v-if="detail && !editing" :disabled="busy" @click="download">导出此版本</el-button>
    </div>
    <p>模板只保留协议、周期、点表建模字段和项目相对路径。仅数值寻址协议可复用纯数字地址；主题、其他地址、端点、站号和凭据需重新输入。导出不是备份，不能恢复设备身份、分组关系、扩展、云上报、告警或历史。请检查自定义名称与点位文本，不要填写秘密。</p>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="!groups.verified && !instances && !busy" role="alert">{{ groups.error || '设备清单未核实，不能提取或生成设备。' }}</p>
    <fieldset v-if="library && !instances" :disabled="busy || blocked">
      <div class="fields">
        <label>搜索协议 / 型号 / 名称<input v-model.trim="query" type="search" :disabled="editing" /></label>
        <label>版本<input v-model="version" type="search" inputmode="numeric" :disabled="editing" /></label>
      </div>
      <label>版本清单 · {{ filtered.length }} 项
        <select :value="selectedKey" :disabled="editing" @change="choose(($event.target as HTMLSelectElement).value)">
          <option value="">提取 / 导入为新模板</option>
          <option v-for="item in filtered" :key="key(item)" :value="key(item)">
            {{ item.name }} · {{ item.protocol }} · {{ item.model }} · v{{ item.version }} · {{ !item.latest ? '历史' : item.active ? '可用' : '停用' }} · {{ item.templateId.slice(0, 8) }}
          </option>
        </select>
      </label>
      <template v-if="!selectedKey && !editing">
        <h3>从现有配置提取</h3>
        <div class="fields">
          <label>类别<select v-model="kind" @change="sourceId = ''"><option value="DEVICE">设备</option><option value="POINTS">点表</option><option value="PROJECT">项目</option></select></label>
          <label>来源<select v-model="sourceId" :disabled="!groups.verified">
            <option value="">请选择</option>
            <template v-if="kind === 'PROJECT'">
              <option v-for="g in groups.paths" :key="g.groupId" :value="g.groupId">{{ g.path }} · {{ g.count }} 台</option>
            </template>
            <template v-else>
              <option v-for="device in Array.from(groups.local.values())" :key="device.normalizedId" :value="device.normalizedId">{{ device.displayName }} · {{ device.normalizedId }}</option>
            </template>
          </select></label>
          <label>模板名称<input v-model.trim="name" maxlength="80" /></label>
          <label>型号<input v-model.trim="model" maxlength="80" /></label>
        </div>
        <div class="actions">
          <el-button :disabled="locked || !name || !model || !sourceId || !groups.verified" @click="extract">提取为草稿</el-button>
          <label>或导入模板文件<input type="file" accept=".json,application/json" @change="importFile" /></label>
        </div>
      </template>
      <template v-if="detail || editing">
        <h3>{{ editing ? '编辑模板草稿' : '版本内容' }}</h3>
        <p v-if="incompatible" role="alert">{{ incompatible }}</p>
        <p>格式 1 · 最多 100 台、共 5000 点。编辑只发布新版本，不修改已创建设备。</p>
        <textarea v-model="documentText" :readonly="!editing || blocked" aria-label="模板 JSON" rows="12" maxlength="2000000" spellcheck="false" />
        <div class="actions commit">
          <template v-if="editing">
            <el-button :disabled="locked" @click="inspect">检查格式与兼容性</el-button>
            <el-button type="primary" :disabled="locked || checked !== documentText || !!incompatible || !documentText" @click="publish">
              {{ detail ? '确认发布新版本' : '确认创建模板' }}
            </el-button>
          </template>
          <template v-else-if="detail">
            <el-button v-if="detail.outline.latest" :disabled="locked" @click="editing = true">编辑新版本</el-button>
            <el-button :disabled="locked" @click="fork">另存为新模板草稿</el-button>
            <template v-if="detail.outline.latest && detail.outline.active">
              <el-button type="danger" plain :disabled="locked" @click="disable">停用此版本</el-button>
              <el-button type="primary" :disabled="locked || !!incompatible || !groups.verified" @click="instantiate">生成设备预览</el-button>
            </template>
          </template>
        </div>
      </template>
    </fieldset>
    <TemplateInstancePanel v-if="instances && detail" :key="key(detail.outline)" :detail="detail" @busy="setBusy" @dirty="instanceDirty = $event" @back="endPreview" />
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { ElMessageBox } from "element-plus";
import { projectCatalog, type Detail, type Library, type Outline, type Portable, type Receipt, type TemplateKind } from "@/api/project-catalog.api";
import { ApiRequestError } from "@/api/http";
import { useAccessStore } from "@/stores/access.store";
import { useProjectGroups } from "@/stores/project-groups.store";
import TemplateInstancePanel from "./TemplateInstancePanel.vue";
import { extractChecked, verifyCatalog } from "./template-checks";
import { portableDocument, TemplateInputError } from "./template-references";
import { reviewLocks } from "./template-target";

const props = defineProps<{ selectedId: string }>();
const emit = defineEmits<{ busy: [value: boolean]; dirty: [value: boolean] }>();
const groups = useProjectGroups();
const access = useAccessStore();
const generation = access.generation;
const actor = access.actorId;
const session = access.snapshot;
const locks = reviewLocks(session).templates;
let pendingKey = "";
const library = shallowRef<Library>();
const detail = shallowRef<Detail>();
const busy = ref(false);
const blocked = ref(false);
let pendingReceipt: Receipt | undefined;
const locked = computed(() => blocked.value || busy.value || !groups.allowed || !library.value);
const message = ref("");
const query = ref("");
const version = ref("");
const name = ref("");
const model = ref("");
const kind = ref<TemplateKind>("DEVICE");
const sourceId = ref("");
const selectedKey = ref("");
const documentText = ref("");
const incompatible = ref("");
const checked = ref("");
const editing = ref(false);
const instances = ref(false);
const instanceDirty = ref(false);
watch(() => instanceDirty.value || editing.value || blocked.value || !!name.value || !!model.value,
  value => emit("dirty", value), { flush: "sync" });
const filtered = computed(() => (library.value?.versions ?? []).filter(item =>
  (!version.value || String(item.version) === version.value.trim())
  && `${item.name} ${item.protocol} ${item.model}`.toLowerCase().includes(query.value.toLowerCase())));
watch(filtered, items => {
  if (!editing.value && !blocked.value && selectedKey.value && !items.some(item => key(item) === selectedKey.value)) clear();
});
let active = true;
onBeforeUnmount(() => { active = false; });
onMounted(async () => {
  await reload();
  if (live() && groups.verified && groups.local.has(props.selectedId)) sourceId.value = props.selectedId;
});
function live() { return active && generation === access.generation && actor === access.actorId && session === access.snapshot && groups.allowed; }
function setBusy(value: boolean) { busy.value = value; emit("busy", value); }
function key(item: Outline) { return `${item.templateId}:${item.version}`; }
function clear() {
  name.value = model.value = "";
  detail.value = undefined;
  selectedKey.value = "";
  editing.value = false;
  documentText.value = checked.value = incompatible.value = "";
  message.value = "";
}
async function read(action: () => Promise<void>) {
  if (!live() || busy.value) return;
  setBusy(true);
  message.value = "";
  try { await action(); }
  catch (error) {
    if (!live()) return;
    if (error instanceof TemplateInputError) { message.value = error.message; return; }
    const status = error instanceof ApiRequestError ? error.httpStatus : 0;
    message.value = status === 409 ? "清单已变更，请重新读取后再选择。"
      : status === 400 ? "无法载入：需格式 1、受支持的协议、完整且不重名的点表和白名单字段。"
        : "模板读取失败，请核对配置库、文件大小与当前权限。";
  } finally { if (live()) setBusy(false); }
}
async function discard() {
  if (!live() || busy.value || instances.value) return;
  if ((editing.value || blocked.value || name.value || model.value) && !await ElMessageBox.confirm(
    blocked.value ? "放弃草稿和核对记录不会撤销已发出的提交。请核对清单，勿重复创建。" : "确认放弃未发布内容并重读模板库？",
    "重读模板库", { confirmButtonText: "放弃并重读", cancelButtonText: "继续核对", type: "warning" }
  ).then(() => true, () => false)) return;
  if (!instances.value) await reload();
}
async function reload() {
  if (!live() || busy.value) return;
  pendingReceipt = undefined;
  clear();
  blocked.value = false;
  library.value = undefined;
  sourceId.value = "";
  await read(async () => {
    await groups.reload();
    if (!live()) return;
    const response = await projectCatalog.library();
    if (!live()) return;
    library.value = response;
  });
}
function fill(portable: Portable, edit: boolean) {
  checked.value = documentText.value = JSON.stringify(portableDocument(portable.document), null, 2);
  incompatible.value = portable.incompatible;
  editing.value = edit;
}
function choose(id: string) {
  if (locked.value || editing.value) return;
  clear();
  const row = filtered.value.find(item => key(item) === id);
  if (!row) return;
  void read(async () => {
    const result = await projectCatalog.detail(row);
    if (!live()) return;
    if (key(result.outline) !== id || !filtered.value.includes(row) || result.outline.active !== row.active
      || result.outline.latest !== row.latest || result.outline.name !== row.name || result.outline.model !== row.model
      || result.outline.protocol !== row.protocol) throw new Error();
    fill(result.portable, false);
    detail.value = result;
    selectedKey.value = id;
  });
}
function fork() {
  detail.value = undefined;
  selectedKey.value = "";
  editing.value = true;
}
function extract() {
  const view = groups.directory;
  if (!view || !groups.verified || locked.value || !sourceId.value) return;
  const input = { baseRevision: view.revision, sourceId: sourceId.value, kind: kind.value, name: name.value, model: model.value };
  void read(async () => {
    if (view.revision !== library.value?.revision) throw new TemplateInputError("模板库与分组目录修订不同，请重读后再提取。");
    const { portable } = await extractChecked(input, false, live);
    if (live() && groups.directory === view && groups.verified) fill(portable, true);
  });
}
function importFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file || locked.value) return;
  if (file.size > 6_000_000) { message.value = "模板文件不能超过 6 MB。"; return; }
  void read(async () => {
    const text = await file.text();
    if (!live()) return;
    portableDocument(text);
    const result = await projectCatalog.inspect(text);
    if (live()) fill(result, true);
  });
}
function inspect() {
  if (!editing.value || locked.value) return;
  checked.value = "";
  const text = documentText.value;
  void read(async () => {
    portableDocument(text);
    const result = await projectCatalog.inspect(text);
    if (live() && documentText.value === text) fill(result, true);
  });
}
function download() {
  if (!detail.value || editing.value || !live()) return;
  const url = URL.createObjectURL(new Blob([detail.value.portable.document], { type: "application/json" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = `template-${detail.value.outline.templateId}-v${detail.value.outline.version}.json`;
  link.click();
  URL.revokeObjectURL(url);
}
async function retryReadback() {
  if (!blocked.value || !live() || busy.value) return;
  setBusy(true);
  try { await reviewWrite(pendingReceipt); }
  catch { if (live()) message.value = "回读失败，原草稿仍保留，请勿重复提交。"; }
  finally { if (live()) setBusy(false); }
}
// 只比对预期版本，不拿任意同 ID 的旧版本冒充本次提交。新建回执丢失时不能按名称认领。
async function reviewWrite(receipt?: Receipt) {
  const previous = detail.value?.outline;
  const publishing = editing.value;
  const id = receipt?.id ?? previous?.templateId;
  const expected = (previous?.version ?? 0) + (publishing ? 1 : 0);
  const view = await projectCatalog.library();
  if (!live()) return;
  if (!id || (publishing && !previous && library.value?.versions.some(v => v.templateId === id))) {
    message.value = `已回读目录修订 ${view.revision}。未收到新模板身份，不能确认本次创建；请保留草稿并核对清单，勿重提。`;
    return;
  }
  const item = view.versions.find(v => v.templateId === id && v.version === expected);
  if (!item?.latest || item.active !== publishing || !library.value || BigInt(view.revision) <= BigInt(library.value.revision)
    || (receipt && BigInt(view.revision) < BigInt(receipt.revision))) {
    message.value = "回读未匹配预期版本或启停状态，请保留草稿，勿重复提交。";
    return;
  }
  const actual = await projectCatalog.detail(item);
  if (!live()) return;
  if (key(actual.outline) !== key(item) || actual.outline.name !== item.name || actual.outline.model !== item.model
    || actual.outline.protocol !== item.protocol || actual.outline.active !== publishing || !actual.outline.latest
    || (publishing && (actual.portable.incompatible || JSON.stringify(JSON.parse(actual.portable.document), null, 2) !== checked.value))
    || (!publishing && actual.portable.document !== detail.value?.portable.document)) {
    message.value = "回读版本与提交内容不同，请保留草稿并核对，勿重复提交。";
    return;
  }
  if (!receipt) {
    message.value = `已读到预期版本 v${expected}，仅证明当前状态，不能确认本次写入。`;
    return;
  }
  locks.delete(pendingKey);
  pendingKey = "";
  clear();
  pendingReceipt = undefined;
  query.value = version.value = "";
  library.value = view;
  blocked.value = false;
  message.value = `已提交模板 ${id} · v${expected} · 修订 ${receipt.revision}`;
  try { await groups.reload(); }
  catch { if (live()) message.value += "。分组清单刷新失败，请重读。"; }
}
async function write(operation: (revision: string) => Promise<Receipt>) {
  const current = library.value;
  if (!current || !live() || locked.value || instances.value) return;
  const entry = detail.value;
  const revision = current.revision;
  const text = documentText.value;
  const publishing = editing.value;
  const owns = () => live() && !instances.value && library.value === current && current.revision === revision
    && detail.value === entry && editing.value === publishing && !blocked.value && documentText.value === text
    && (!publishing || (text === checked.value && !incompatible.value));
  let submitted = false;
  setBusy(true);
  try {
    await verifyCatalog(actor, revision, owns);
    if (!owns()) return;
    const doc = portableDocument(text);
    pendingKey = entry ? key(entry.outline) : JSON.stringify([doc.kind, doc.name, doc.model]);
    if (locks.has(pendingKey)) throw new TemplateInputError("相同模板存在未核实提交。请核对目录和审计记录，勿重复发布或停用。");
    locks.add(pendingKey);
    submitted = true;
    const receipt = await operation(revision);
    if (!live()) return;
    pendingReceipt = receipt;
    blocked.value = true;
    try { await reviewWrite(receipt); }
    catch { if (live()) message.value = "已收到模板回执，但回读失败，请保留草稿，仅回读核对。"; }
  } catch (error) {
    if (!live()) return;
    if (!submitted) {
      message.value = error instanceof TemplateInputError ? error.message : "无法确认主体、目录或草稿，未提交。请重新核对。";
      return;
    }
    const status = error instanceof ApiRequestError ? error.httpStatus : 0;
    const unknown = error instanceof ApiRequestError && error.machineCode === "CONFIG_COMMIT_UNCONFIRMED";
    if (!unknown && (status === 400 || status === 409 || status === 422)) locks.delete(pendingKey);
    blocked.value = unknown || (status !== 400 && status !== 422);
    message.value = !unknown && status === 409 ? "目录已变化，保留当前内容，请复制草稿后重新读取核对。"
      : !blocked.value ? "内容不符合模板格式或协议约束。" : "结果未确认，只能回读目录核对，不要重复提交。";
    if (blocked.value && (unknown || status !== 409)) {
      try { await reviewWrite(); }
      catch { if (live()) message.value = "提交结果未知，回读失败；保留草稿，勿重复提交。"; }
    }
  } finally { if (live()) setBusy(false); }
}
function publish() {
  if (detail.value && !detail.value.outline.latest) return;
  if (!editing.value || !documentText.value || documentText.value !== checked.value || incompatible.value) return;
  void write(rev => projectCatalog.publish(rev, checked.value, detail.value?.outline));
}
async function disable() {
  const entry = detail.value;
  if (!entry?.outline.active || !entry.outline.latest || locked.value) return;
  const accepted = await ElMessageBox.confirm(`停用 ${entry.outline.name} v${entry.outline.version}？已创建设备不变。`, "停用模板", {
    confirmButtonText: "确认停用", cancelButtonText: "取消", type: "warning"
  }).then(() => true, () => false);
  if (accepted && live() && detail.value === entry && !editing.value) void write(rev => projectCatalog.disable(rev, entry.outline));
}
function instantiate() {
  if (locked.value || !groups.verified || !detail.value?.outline.latest || !detail.value.outline.active || incompatible.value) return;
  message.value = "";
  instances.value = true;
}
async function endPreview() {
  if (busy.value || !live()) return;
  if (instanceDirty.value && !await ElMessageBox.confirm("返回将丢弃未保存的设备草稿和本次回执，不会撤销已提交的设备。", "返回模板库？", {
    confirmButtonText: "放弃并返回", cancelButtonText: "继续核对", type: "warning"
  }).then(() => true, () => false)) return;
  if (!live() || busy.value) return;
  instanceDirty.value = instances.value = false;
  void reload();
}
</script>

<style scoped src="./catalog-panel.css"></style>
