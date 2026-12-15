<template>
  <section aria-label="设备范围与恢复建议">
    <p v-if="action === 'RECOVER'">只有上次会话的启动记录可核对、配置未变且当前已停止，才能勾选恢复。不会自动启动。首采就绪只说明已有有效样本，不代表整张点表通过验收。</p>
    <div class="scope-tools">
      <el-input v-model="keyword" clearable placeholder="按名称或设备 ID 筛选" aria-label="筛选设备" />
      <el-checkbox v-model="eligibleOnly">只看可{{ actionNames[action] }}的设备</el-checkbox>
      <el-button v-if="listed" :disabled="!listed.actions.includes(action) || selected.has(selectedId)" @click="listed && toggle(listed)">加入清单选中设备 · {{ selectedId }}</el-button>
      <el-button :disabled="!eligible.length" @click="selectAll">跨页选中 {{ eligible.length }} 台</el-button>
      <el-button :disabled="!selected.size" @click="clear">清空选择</el-button>
    </div>
    <p role="status">清单范围内可见 {{ rows.length }} 台，筛选结果 {{ filtered.length }} 台，已选 {{ selected.size }} 台（含筛选外 {{ hidden }} 台）。跨页全选将替换当前选择。</p>
    <el-table :data="visible" row-key="target.deviceId" empty-text="没有符合条件的设备">
      <el-table-column label="选择" width="68">
        <template #default="{ row }">
          <el-checkbox :model-value="selected.has(row.target.deviceId)" :disabled="!row.actions.includes(action)"
            :aria-label="`选择设备 ${row.target.deviceId}`" @change="toggle(row)" />
        </template>
      </el-table-column>
      <el-table-column label="设备 / 来源" min-width="170">
        <template #default="{ row }">
          <strong>{{ row.name || row.target.deviceId }}</strong>
          <div>{{ row.target.deviceId }} · {{ row.target.source === "local" ? "本地" : "远端" }}</div>
        </template>
      </el-table-column>
      <el-table-column label="上次意图 / 返回时状态" min-width="185">
        <template #default="{ row }">
          {{ row.intent === "START" ? "启动" : row.intent === "STOP" ? "停止" : row.target.sequence === "0" ? "无记录" : "未知" }}
          <span v-if="row.outcome"> · {{ label(row.outcome) }}</span>
          <div v-if="row.recordedMs">{{ new Date(row.recordedMs).toLocaleString("zh-CN", { hour12: false }) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="当前状态 / 修订变化" min-width="145">
        <template #default="{ row }">
          {{ label(row.phase) }}
          <div>{{ row.previousRevision ?? "—" }} → {{ row.target.revision }}</div>
        </template>
      </el-table-column>
      <el-table-column label="恢复建议" min-width="190">
        <template #default="{ row }">
          <span :class="{ candidate: row.actions.includes('RECOVER') }">{{ row.advice }}</span>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="pageSize" :total="filtered.length" layout="prev, pager, next" :pager-count="5" />
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { actionNames, type BatchAction, type RecoveryItem } from "@/api/device-batch.api";

const props = defineProps<{ rows: RecoveryItem[]; action: BatchAction; selectedId: string }>();
const emit = defineEmits<{ selection: [rows: RecoveryItem[]] }>();
const selected = ref(new Set<string>());
const keyword = ref("");
const eligibleOnly = ref(false);
const page = ref(1);
const pageSize = 12;
const listed = computed(() => props.rows.find(item => item.target.deviceId === props.selectedId));
const filtered = computed(() => {
  const term = keyword.value.trim().toLocaleLowerCase();
  return props.rows.filter(item => (!eligibleOnly.value || item.actions.includes(props.action))
    && `${item.target.deviceId} ${item.name || ""}`.toLocaleLowerCase().includes(term));
});
const visible = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize));
const eligible = computed(() => filtered.value.filter(item => item.actions.includes(props.action)));
const hidden = computed(() => selected.value.size - filtered.value.filter(item => selected.value.has(item.target.deviceId)).length);
const labels: Record<string, string> = {
  STOPPED: "已停止", STARTING: "启动中", CONNECTING: "连接中", WAITING_FIRST_SAMPLE: "等待首采",
  RECONNECTING: "重连中", ONLINE: "在线", DEGRADED: "运行降级", FAILED: "失败", READY: "首采已就绪",
  RUNNING: "运行中", PENDING: "回执待核对", UNKNOWN: "状态未知"
};
function label(value?: string) { return value && Object.prototype.hasOwnProperty.call(labels, value) ? labels[value] : "未知"; }
function publish() { emit("selection", props.rows.filter(item => selected.value.has(item.target.deviceId))); }
function clear() { selected.value.clear(); publish(); }
function selectAll() {
  selected.value = new Set(eligible.value.map(item => item.target.deviceId));
  publish();
}
function toggle(item: RecoveryItem) {
  if (!item.actions.includes(props.action)) return;
  const id = item.target.deviceId;
  if (selected.value.has(id)) selected.value.delete(id);
  else selected.value.add(id);
  publish();
}
watch([keyword, eligibleOnly], () => { page.value = 1; });
watch([() => props.action, () => props.rows], () => { page.value = 1; clear(); }, { flush: "sync" });
</script>

<style scoped>
.scope-tools {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
}
.scope-tools .el-input { flex: 1 1 220px; }
.scope-tools .el-button { margin: 0; }
.candidate {
  color: var(--el-color-primary);
  font-weight: 600;
}
.el-pagination { margin-top: 14px; }
</style>
