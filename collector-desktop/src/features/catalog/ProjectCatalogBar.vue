<template>
  <div class="catalog-bar" aria-label="项目与模板">
    <template v-if="groups.allowed">
      <select v-model="groups.filter" aria-label="按项目分组筛选" :disabled="!groups.directory">
        <option value="">全部分组与来源</option>
        <option v-if="groups.directory" :value="UNGROUPED">未分组 · {{ groups.directory.ungrouped }}</option>
        <option v-for="g in groups.paths" :key="g.groupId" :value="g.groupId">{{ g.path }} · {{ g.count }}</option>
      </select>
      <span v-if="groups.error" role="alert">{{ groups.error }}</span>
      <span v-else-if="!groups.verified">{{ groups.loading ? '正在读取分组…' : '本地清单未核实，禁止批量选择' }}</span>
      <span v-else>本地 {{ groups.local.size }} 台 · 含下级分组</span>
      <el-button v-if="groups.error" @click="groups.reload">重读分组</el-button>
      <el-button :disabled="disabled || !groups.directory" @click="open('groups')">管理分组</el-button>
      <el-button :disabled="disabled" @click="open('templates')">模板库</el-button>
      <el-button :disabled="disabled || !localId" @click="open('copy')">复制选中设备</el-button>
      <el-dialog v-if="panel" :model-value="true" :title="titles[panel]" :before-close="beforeClose"
        width="min(1080px, 94vw)" top="5vh" append-to-body :close-on-click-modal="false"
        :close-on-press-escape="!busy" :show-close="!busy" @closed="reset">
        <div class="catalog-body">
          <ProjectGroupPanel v-if="panel === 'groups'" :selected-id="source" @busy="busy = $event" @dirty="dirty = $event" />
          <TemplateInstancePanel v-else-if="panel === 'copy'" :source-id="source" @busy="busy = $event" @dirty="dirty = $event" />
          <TemplateLibraryPanel v-else :selected-id="source" @busy="busy = $event" @dirty="dirty = $event" />
        </div>
      </el-dialog>
    </template>
    <template v-else>
      <span>{{ access.loading ? '核对权限中…' : access.error || '未获得配置管理权限，分组与模板不可用。' }}</span>
      <el-button v-if="!access.loading" @click="access.refresh">核对权限</el-button>
    </template>
    <slot />
  </div>
</template>

<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { matchedRouteKey, onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { ElMessageBox } from "element-plus";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import { UNGROUPED, useProjectGroups } from "@/stores/project-groups.store";
import ProjectGroupPanel from "./ProjectGroupPanel.vue";
import TemplateLibraryPanel from "./TemplateLibraryPanel.vue";
import TemplateInstancePanel from "./TemplateInstancePanel.vue";

const props = defineProps<{ selectedId: string; disabled: boolean }>();
const emit = defineEmits<{ open: [] }>();
const app = useAppStore();
const access = useAccessStore();
const groups = useProjectGroups();
const devices = useDeviceStore();
const titles = { groups: "项目与设备分组", templates: "模板库", copy: "复制设备与批量创建" };
const panel = ref<keyof typeof titles | "">("");
const localId = computed(() => groups.verified && groups.local.has(props.selectedId) ? props.selectedId : "");
const source = ref("");
const busy = ref(false);
const dirty = ref(false);
let asking = false;
function open(kind: keyof typeof titles) {
  if (!groups.allowed || props.disabled || panel.value || (kind === "copy" && !localId.value)) return;
  emit("open");
  source.value = localId.value;
  panel.value = kind;
}
function reset() {
  panel.value = "";
  source.value = "";
  dirty.value = busy.value = false;
}
async function mayLeave() {
  if (busy.value || asking) return false;
  if (!dirty.value) return true;
  const generation = access.generation;
  asking = true;
  const discard = await ElMessageBox.confirm("将丢弃未保存的草稿和本次核对记录，已提交的操作不会撤销。", "确认离开？", {
    confirmButtonText: "放弃并离开", cancelButtonText: "继续核对", type: "warning"
  }).then(() => true, () => false);
  asking = false;
  return discard && !busy.value && access.generation === generation;
}
async function beforeClose(done: () => void) { if (await mayLeave()) done(); }
if (inject(matchedRouteKey, null)) {
  onBeforeRouteLeave(mayLeave);
  onBeforeRouteUpdate(async (to, from) => {
    if (!panel.value || to.fullPath === from.fullPath) return true;
    if (!await mayLeave()) return false;
    reset();
    return true;
  });
}
function preventLoss(event: BeforeUnloadEvent) {
  if (!busy.value && !dirty.value) return;
  event.preventDefault();
  event.returnValue = "";
}
function recheck() { void access.recheck(); }
watch(() => access.generation, reset, { flush: "sync" });
watch([() => groups.allowed, () => devices.catalogState, () => devices.refreshGeneration, panel], () => {
  if (groups.allowed && devices.catalogState === "ready" && !panel.value) void groups.reload();
}, { immediate: true });
watch([() => app.initialized, () => app.sessionEpoch, () => app.sessionChanges], () => {
  if (!app.initialized || app.sessionChanges || access.loading) return;
  if (!access.snapshot) void access.refresh();
  else recheck();
}, { immediate: true });
onMounted(() => {
  window.addEventListener("focus", recheck);
  window.addEventListener("beforeunload", preventLoss);
});
onBeforeUnmount(() => {
  window.removeEventListener("focus", recheck);
  window.removeEventListener("beforeunload", preventLoss);
});
</script>

<style scoped>
.catalog-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  color: var(--console-text-muted);
}

.catalog-bar select {
  min-height: 36px;
  max-width: min(420px, 100%);
  padding: 0 10px;
  color: var(--console-text-primary);
  background: var(--console-input-bg);
  border: 1px solid var(--console-border-soft);
  border-radius: 6px;
}

.catalog-body {
  max-height: 74vh;
  overflow: auto;
  color: var(--console-text-primary);
}
</style>
