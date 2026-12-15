<template>
  <section class="catalog-content">
    <div class="actions">
      <strong>项目 / 区域 / 车间 / 产线</strong>
      <el-button :disabled="busy" @click="reset">放弃草稿并重读</el-button>
    </div>
    <p>仅管理本地设备。移动不改变设备配置、采集状态或访问权限。</p>
    <p v-if="message || groups.error" role="status">{{ message || groups.error }}</p>
    <fieldset v-if="groups.directory" :disabled="busy || blocked">
      <label>当前分组
        <select :value="current" :disabled="dirty" @change="select(($event.target as HTMLSelectElement).value)">
          <option value="">新增分组</option>
          <option v-for="g in groups.paths" :key="g.groupId" :value="g.groupId">{{ g.path }} · {{ g.count }} 台</option>
        </select>
      </label>
      <div class="fields">
        <label>上级分组
          <select v-model="parent">
            <option v-if="!existing || existing.depth === 0" value="">顶级项目</option>
            <option v-for="g in parents" :key="g.groupId" :value="g.groupId">{{ g.path }}</option>
          </select>
        </label>
        <label>{{ levels[depth] }}名称<input v-model.trim="name" maxlength="80" /></label>
        <label>排序（小值在前）<input v-model.number="order" type="number" min="0" max="2147483647" /></label>
      </div>
      <div class="actions">
        <el-button type="primary" :disabled="locked || !name || !Number.isInteger(order) || order < 0" @click="save">{{ current ? '保存分组变更' : '创建分组' }}</el-button>
        <el-button v-if="existing && existing.depth < 3" :disabled="locked || dirty" @click="select('', current)">新建下级</el-button>
        <span v-if="dirty">请先保存分组修改或放弃草稿。</span>
      </div>
      <h3>移动设备 · 已选 {{ selected.length }} 台</h3>
      <p v-if="!groups.verified">设备清单未核实，请刷新列表后操作。</p>
      <template v-else>
        <el-button v-if="selectedId && groups.local.has(selectedId)" :disabled="locked || selected.includes(selectedId)" @click="selected.push(selectedId)">加入清单选中设备 · {{ selectedId }}</el-button>
        <input v-model.trim="keyword" type="search" aria-label="过滤本地设备" placeholder="按设备名称、ID 或路径查找" />
        <label v-for="d in pageRows" :key="d.normalizedId" class="choice">
          <input v-model="selected" type="checkbox" :value="d.normalizedId" />
          {{ d.displayName }} · {{ d.normalizedId }} · {{ groups.label(d.normalizedId) }}
        </label>
        <el-pagination v-model:current-page="page" layout="prev, pager, next, total" :total="rows.length" :page-size="10" />
        <div class="actions">
          <select v-model="target" aria-label="移入分组">
            <option value="">未分组</option>
            <option v-for="g in groups.paths" :key="g.groupId" :value="g.groupId">{{ g.path }}</option>
          </select>
          <el-button :disabled="locked || dirty || !selected.length || selected.length > 500" @click="assign">移动所选设备</el-button>
        </div>
        <template v-if="existing">
          <h3>删除「{{ existing.path }}」</h3>
          <p v-if="hasChildren">请先移动或删除下级分组。</p>
          <template v-else>
            <div class="actions">
              <label>成员移至
                <select v-model="destination">
                  <option value="">未分组</option>
                  <option v-for="g in groups.paths.filter(item => item.groupId !== current)" :key="g.groupId" :value="g.groupId">{{ g.path }}</option>
                </select>
              </label>
              <el-button :disabled="locked || dirty" @click="preview">预览迁移</el-button>
            </div>
            <div v-if="plan">
              <p>将迁移 {{ plan.deviceIds.length }} 台设备，删除分组，不删除设备。</p>
              <p class="migration">{{ plan.deviceIds.join('、') }}</p>
              <el-button type="danger" :disabled="locked || dirty" @click="remove">确认迁移并删除</el-button>
            </div>
          </template>
        </template>
      </template>
    </fieldset>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { projectCatalog, type Migration, type Receipt } from "@/api/project-catalog.api";
import { ApiRequestError } from "@/api/http";
import { useLocalDeviceDraft } from "@/features/device/utils/useLocalDeviceDraft";
import { useAccessStore } from "@/stores/access.store";
import { useDeviceStore } from "@/stores/device.store";
import { levels, useProjectGroups } from "@/stores/project-groups.store";

defineProps<{ selectedId: string }>();
const emit = defineEmits<{ busy: [value: boolean]; dirty: [value: boolean] }>();
const groups = useProjectGroups();
const access = useAccessStore();
const devices = useDeviceStore();
const generation = access.generation;
const busy = ref(false);
const blocked = ref(false);
const locked = computed(() => busy.value || blocked.value || !groups.allowed || !groups.directory);
const message = ref("");
const current = ref("");
const parent = ref("");
const name = ref("");
const order = ref(0);
const { dirty, confirmBaseline } = useLocalDeviceDraft(() => [parent.value, name.value, order.value]);
const selected = ref<string[]>([]);
const target = ref("");
const plan = shallowRef<Migration>();
const destination = ref("");
const keyword = ref("");
const page = ref(1);
const existing = computed(() => groups.directory?.paths.get(current.value));
const depth = computed(() => (groups.directory?.paths.get(parent.value)?.depth ?? -1) + 1);
const parents = computed(() => groups.paths.filter(g => existing.value ? g.depth === existing.value.depth - 1 : g.depth < 3));
const hasChildren = computed(() => groups.paths.some(g => g.parentId === current.value));
const rows = computed(() => Array.from(groups.local.values()).filter(d =>
  `${d.displayName} ${d.normalizedId} ${groups.label(d.normalizedId)}`.toLowerCase().includes(keyword.value.toLowerCase())));
const pageRows = computed(() => rows.value.slice((page.value - 1) * 10, page.value * 10));
watch(keyword, () => { page.value = 1; });
watch(destination, () => { plan.value = undefined; }, { flush: "sync" });
watch(() => devices.refreshGeneration, () => { selected.value = []; plan.value = undefined; }, { flush: "sync" });
watch(busy, value => emit("busy", value), { flush: "sync" });
watch(() => dirty.value || blocked.value || !!selected.value.length || !!plan.value, value => emit("dirty", value), { flush: "sync" });
let active = true;
onBeforeUnmount(() => { active = false; });
function live() { return active && generation === access.generation && groups.allowed; }

function select(id: string, parentId = "") {
  const group = groups.directory?.paths.get(id);
  current.value = group?.groupId ?? "";
  parent.value = group?.parentId ?? parentId;
  name.value = group?.name ?? "";
  order.value = group?.sortOrder ?? 0;
  confirmBaseline();
  target.value = current.value;
  destination.value = "";
  selected.value = [];
  plan.value = undefined;
}
select(groups.filter);

async function reset() {
  if (busy.value || !live()) return;
  message.value = "";
  blocked.value = false;
  select("");
  await groups.reload();
}

async function write(action: (revision: string) => Promise<Receipt>, keep = current.value) {
  const view = groups.directory;
  if (!view || locked.value || !live()) return;
  message.value = "";
  busy.value = true;
  try {
    const receipt = await action(view.revision);
    if (!live()) return;
    const readback = await groups.reload();
    if (!live()) return;
    if (!readback || readback !== groups.directory || BigInt(readback.revision) < BigInt(receipt.revision)) {
      blocked.value = true;
      message.value = "已收到提交回执，目录回读未核实，请重新读取。";
      return;
    }
    select(keep || receipt.id);
    message.value = `分组已提交 · 修订 ${receipt.revision}`;
  } catch (error) {
    if (!live()) return;
    const status = error instanceof ApiRequestError ? error.httpStatus : 0;
    blocked.value = status !== 400;
    message.value = status === 400 ? "未保存，请检查同级重名、层级、排序、成员和迁移目标。"
      : status === 409 ? "清单已变化，草稿保留，请核对后重读。" : "结果未确认，请先重读核对，勿重复提交。";
  } finally {
    if (live()) busy.value = false;
  }
}
function save() {
  void write(revision => projectCatalog.save(revision, { groupId: current.value, parentId: parent.value, name: name.value, sortOrder: order.value }));
}
function assign() {
  if (dirty.value || !groups.verified || !selected.value.length || !selected.value.every(id => groups.local.has(id))) return;
  void write(revision => projectCatalog.assign(revision, target.value, [...selected.value]));
}
async function preview() {
  const view = groups.directory;
  if (!view || locked.value || !live() || !groups.verified || !current.value || hasChildren.value) return;
  const removal = { baseRevision: view.revision, groupId: current.value, targetId: destination.value };
  const epoch = devices.refreshGeneration;
  plan.value = undefined;
  busy.value = true;
  message.value = "";
  try {
    const response = await projectCatalog.preview(removal);
    if (!live() || epoch !== devices.refreshGeneration || view !== groups.directory || !groups.verified) return;
    const expected = [...view.members].filter(([, id]) => id === removal.groupId).map(([id]) => id);
    if (response.removal.groupId !== removal.groupId || response.removal.baseRevision !== removal.baseRevision
      || response.removal.targetId !== removal.targetId || JSON.stringify(response.deviceIds) !== JSON.stringify(expected)) throw new Error();
    plan.value = response;
  } catch {
    if (live()) message.value = "无法核对迁移清单，请重读后重新预览。";
  } finally {
    if (live()) busy.value = false;
  }
}
function remove() {
  const confirmed = plan.value;
  if (dirty.value || !confirmed || !groups.verified || confirmed.removal.baseRevision !== groups.directory?.revision
    || confirmed.removal.groupId !== current.value || confirmed.removal.targetId !== destination.value) return;
  void write(() => projectCatalog.remove(confirmed), "");
}
</script>

<style scoped src="./catalog-panel.css"></style>
