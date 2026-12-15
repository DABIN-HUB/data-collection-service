<template>
  <details class="history-buffer">
    <summary>{{ selection ? "补写与缺口核对 · 已加载点位" : "历史缓冲与缺口核对 · 全局" }}
      <span v-if="loading"> · 读取中</span>
      <span v-else-if="error" class="risk"> · 读取失败</span>
      <span v-else-if="disabled"> · 历史存储未启用</span>
      <span v-else-if="data"> · {{ time(data.sampledAt) }}
        <span v-if="!data.enabled"> · 缓冲关闭</span>
        <span v-if="needsReview" class="risk"> · 全局有待核对项</span>
      </span>
    </summary>
    <div class="actions">
      <button v-if="!allowed" type="button" :disabled="access.loading || !app.initialized || !!app.sessionChanges" @click="access.refresh()">核对查看权限</button>
      <button v-else type="button" :disabled="loading" @click="load">{{ loading ? "读取中…" : data ? "刷新证据" : "读取补写证据" }}</button>
      <span v-if="data">{{ tier[data.tier] }}</span>
    </div>
    <p v-if="error" role="alert" class="risk">{{ error }}</p>
    <p v-else-if="!allowed && !access.loading" class="risk">{{ access.snapshot ? "当前账号无查看权限。" : "请先核对查看权限。" }}</p>
    <p v-else-if="disabled">历史存储未启用，无法获取补写数据。</p>
    <template v-if="data">
      <p v-if="!data.enabled" class="risk">历史缓冲已关闭。写入失败不补偿，既有积压未读取。</p>
      <template v-else-if="!selection">
        <p :class="{ risk: data.disk.state !== 'READY' && data.tier !== 'NORMAL' }">{{ diskHint[data.disk.state] }}</p>
        <p v-if="data.disk.unknownSince" class="risk">
          上次未正常排空，需核对 {{ time(data.disk.unknownSince) }} 至 {{ time(data.disk.unknownUntil) }} 的覆盖范围。
        </p>
        <p v-if="data.redis.pending == null" class="risk">Redis 队列未核实，请检查连接与权限，不能按空队列处理。</p>
        <p v-if="data.isolated || data.evidence.some(item => item.reason === 'TARGET')" class="risk">
          核对隔离记录、原目标和旧版待写消息后再恢复。不要清空队列或改写检查点。
        </p>
        <div class="channels">
          <section v-for="channel in channels" :key="channel.name">
            <h4>{{ channel.name }}</h4>
            <strong>{{ number(channel.queue.pending) }} 行待补</strong>
            <dl>
              <div><dt>容量</dt><dd>{{ channel.capacity }}</dd></div>
              <div><dt>最早入队</dt><dd>{{ time(channel.queue.oldestAt) }}</dd></div>
              <div><dt>样本边界</dt><dd>{{ range(channel.queue.firstEvent, channel.queue.lastEvent) }}</dd></div>
              <div><dt>入 / 出 / 补写</dt><dd>{{ rate(channel.queue) }} 行/秒</dd></div>
              <div><dt>预计耗尽</dt><dd :class="{ risk: channel.eta === 0 }">{{ eta(channel.eta) }}</dd></div>
            </dl>
          </section>
        </div>
        <p>内存编码占用 {{ number(data.memoryCharacters) }} / {{ number(data.memoryCharacterLimit) }} 字符，行数或字符额度先到即拒绝。内存耗尽预测仅按行估计。</p>
        <p>Redis 处理中 {{ number(data.processing) }} 行（已含在待补中），隔离 {{ number(data.isolated) }} / {{ capacity(data.isolationCapacity) }}。队列采样 {{ time(data.redisSampledAt) }}。</p>
        <p v-if="data.disk.state !== 'DISABLED'">
          磁盘已用 {{ bytes(data.disk.usedBytes) }}，额度剩余 {{ bytes(data.disk.remainingBytes) }}；累计确认 {{ number(data.disk.confirmed) }} 行，已完成段 {{ number(data.disk.checkpoint) }}，当前段偏移 {{ number(data.disk.offset) }}。
        </p>
        <p>实时刷新队列占用 {{ data.liveUtilization == null || data.liveUtilization < 0 ? '未知' : `${number(data.liveUtilization * 100)}%` }}，为新采集暂停补写 {{ number(data.pressurePauses) }} 次。积压持续增长时请先恢复历史库，再核对补写速率。</p>
        <p>速率取本进程最近 60 秒，出队包含转存；仅正净流入可预测耗尽。样本边界取内存队首、Redis 两端或磁盘首段，不代表连续覆盖。</p>
      </template>
      <p v-if="data.untracedDiskRows" class="risk">全局磁盘确认中有 {{ number(data.untracedDiskRows) }} 行缺少对应回放事件，无法定位到点位。</p>
      <template v-if="selection">
        <p>已加载设备 {{ selection.deviceId }} · 主点位及成功对比点。只按原设备、点位标识和事件时间关联，不能证明属于同一设备实例。</p>
        <p v-if="!matches.length">没有匹配的留样范围，不能据此排除缺口。</p>
        <ul v-else class="scope-matches" tabindex="0" aria-label="匹配的补写与缺口范围">
          <li v-for="item in matches" :key="item.key" :class="{ risk: item.kind !== 'RECOVERED' }">
            <strong>{{ item.pointId }}</strong>
            <span>{{ kinds[item.kind] }} · {{ reasons[item.reason] ?? '原因待核实' }}</span>
            <span :title="`${item.firstEvent} – ${item.lastEvent}`">{{ range(item.firstEvent, item.lastEvent) }}</span>
            <b>{{ item.contained ? `窗内 ${number(item.rows)} 行次` : `跨窗 · 全范围 ${number(item.rows)} 行次` }}</b>
          </li>
        </ul>
        <p v-if="hasUnscoped" class="risk">部分全局记录没有保留点位或时间，未分配给当前曲线。</p>
        <p v-if="needsReview" class="risk">全局缓冲存在风险。请在系统诊断中核对队列、磁盘和隔离记录。</p>
        <p>跨窗范围不代表窗内一定有样本。这里的行次不抵扣缺口，也不改变曲线和导出统计。</p>
      </template>
      <template v-else>
        <h4>补写与缺口证据</h4>
        <p v-if="!data.evidence.length">尚无事件记录，不能据此判断没有缺口。</p>
        <ul v-else>
          <li v-for="item in data.evidence" :key="`${item.kind}-${item.reason}`" :class="{ risk: ['DROPPED', 'UNKNOWN'].includes(item.kind) }">
            <span>{{ kinds[item.kind] }} · {{ reasons[item.reason] ?? "原因待核实" }}</span>
            <b>{{ number(item.rows) }} {{ item.firstEvent == null ? "次" : "行次" }}</b>
            <span>事件时间 {{ range(item.firstEvent, item.lastEvent) }} · 最近观测 {{ time(item.lastSeen) }}</span>
          </li>
        </ul>
      </template>
      <p>严格档包含已恢复的检查点证据，其他计数通常仅限本进程。重试可能重复计数。已丢指补偿未接收，写库结果需按原设备、点位和时间核对。内存未转存部分重启后无法确认。</p>
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, watch } from "vue";
import { getHistoryBuffer, type HistoryQueue, type HistoryRecovery } from "@/api/history-buffer.api";
import { useAppStore } from "@/stores/app.store";
import { useAccessStore } from "@/stores/access.store";
import { diagnosticTime as time } from "../utils/diagnostic-time";

const props = defineProps<{
  selection?: { deviceId: string; points: readonly string[]; startTs: number; endTs: number };
}>();
const app = useAppStore();
const access = useAccessStore();
const loading = ref(false);
const disabled = ref(false);
const data = ref<HistoryRecovery | null>(null);
const allowed = computed(() => app.initialized && access.can("VIEW"));
const needsReview = computed(() => {
  const snapshot = data.value;
  if (!snapshot) return false;
  return snapshot.evidence.some(item => item.kind === "DROPPED" || item.kind === "UNKNOWN"
    || item.reason === "DISK_FULL" || item.reason === "REDIS_FULL") || !!snapshot.disk.unknownSince
    || !!snapshot.untracedDiskRows || (snapshot.enabled && (snapshot.redis.pending == null || snapshot.isolated !== 0
      || (snapshot.tier !== "NORMAL" && (snapshot.disk.state !== "READY" || !snapshot.disk.remainingBytes
        || snapshot.disk.confirmed == null || snapshot.untracedDiskRows == null))));
});
const error = ref("");
let generation = 0;
const tier = { NORMAL: "普通档", IMPORTANT: "重要档", STRICT: "严格档" };
const diskHint = {
  DISABLED: "磁盘暂存关闭，不读取旧文件。Redis 未确认的数据只能在当前进程内恢复。",
  READY: "磁盘暂存已启用。补写只进入历史库，不重新触发实时处理和告警。",
  FULL: "空间或段数不足，已转入 Redis 或内存。请核对可用空间与额度。",
  BLOCKED: "暂存读写受阻。请检查独占目录、服务权限和磁盘空间。",
  TARGET_MISMATCH: "暂存目标不一致，已保留旧段。请核对原历史库与目标版本。",
  CORRUPT: "暂存或检查点未通过核验。请保留现场，按备份和原始记录对账。"
};
const kinds = { DROPPED: "已丢", UNKNOWN: "无法确认", RECOVERED: "已补写", PRESSURE: "受压" };
const reasons: Record<string, string> = {
  QUEUE_FULL: "内存已满", ENCODING: "样本无效或超限", DISABLED: "补偿关闭", CLOSED: "停机后到达",
  REJECTED: "执行器拒绝", WRITE_FAILED: "历史写入失败", REDIS_FULL: "Redis 已满", DISK_FULL: "磁盘限额或余量不足",
  REDIS_UNAVAILABLE: "Redis 读取失败", REDIS_ADMISSION: "Redis 准入未确认", ISOLATED: "隔离或无法解析",
  TARGET: "目标不符或缺失", CHECKPOINT: "检查点未确认", CORRUPT: "暂存不可核实", UNCONFIRMED: "补写或确认失败",
  SHUTDOWN: "停机未排空", MEMORY_REPLAY: "内存", REDIS_REPLAY: "Redis", DISK_REPLAY: "磁盘"
};

type Value = number | null | undefined;
const number = (n: Value) => n != null && Number.isFinite(n) ? n.toLocaleString("zh-CN", { maximumFractionDigits: 2 }) : "未知";

const range = (a: Value, b: Value) => b && a !== b ? `${time(a)} 至 ${time(b)}` : time(a);
const bytes = (n: Value) => n == null ? "未知" : `${number(n / 1024 / 1024)} MiB`;
const rate = (q: HistoryQueue) => [q.incoming, q.outgoing, q.recovered].map(number).join(" / ");
const capacity = (n: number) => n > 0 ? `${number(n)} 行` : "未设上限";
const eta = (n: Value) => n == null ? "无法估算" : n === 0 ? "已达上限" : `${number(n)} 秒`;
const channels = computed(() => {
  const current = data.value;
  if (!current) return [];
  const items = [
    { name: "进程内存", queue: current.memory, capacity: capacity(current.memory.capacity), eta: current.memory.exhaustionSeconds },
    { name: "Redis", queue: current.redis, capacity: capacity(current.redis.capacity), eta: current.redis.exhaustionSeconds }
  ];
  if (current.disk.state !== "DISABLED") items.push({
    name: "磁盘暂存", queue: current.disk.flow, capacity: bytes(current.disk.maxBytes), eta: current.disk.exhaustionSeconds
  });
  return items;
});

const hasUnscoped = computed(() => data.value?.evidence.some(item => (item.unscopedRows ?? item.rows) > 0));
const matches = computed(() => {
  const target = props.selection;
  if (!target || !data.value) return [];
  // 首末时间是整段汇总，裁切到窗口会把窗外行次错误计入窗内。
  return data.value.evidence.flatMap(item => (item.scopes ?? [])
    .filter(row => row.deviceId === target.deviceId && target.points.includes(row.pointId)
      && row.lastEvent >= target.startTs && row.firstEvent <= target.endTs)
    .map(row => ({ ...row, kind: item.kind, reason: item.reason, key: JSON.stringify([item.reason, row.pointId]),
      contained: row.firstEvent >= target.startTs && row.lastEvent <= target.endTs })));
});

function clear() {
  generation++;
  loading.value = false;
  error.value = "";
  data.value = null;
  disabled.value = false;
}

async function load() {
  if (!allowed.value || loading.value) return;
  clear();
  const ticket = generation;
  loading.value = true;
  try {
    const result = await getHistoryBuffer();
    if (ticket !== generation || !allowed.value) return;
    data.value = result;
    disabled.value = result === null;
  } catch {
    if (ticket === generation) error.value = "无法读取历史缓冲，请检查服务连接与查看权限。";
  } finally {
    if (ticket === generation) loading.value = false;
  }
}

watch(() => [props.selection, app.sessionEpoch, app.sessionChanges, app.serverUrl, app.hasCredential, access.generation, access.actorId, allowed.value, access.error], () => {
  clear();
  if (access.error) error.value = "当前授权无法确认，请核实权限后刷新。";
}, { flush: "sync" });
onDeactivated(clear);
onBeforeUnmount(clear);
</script>

<style scoped>
.history-buffer {
  min-width: 0;
  padding: 12px 0;
  border-top: 1px solid var(--app-color-border);
  color: var(--app-color-text-primary);
  overflow-wrap: anywhere;
  font-variant-numeric: tabular-nums;
}
summary {
  cursor: pointer;
  font-weight: 600;
}
.actions, li {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px 16px;
  padding: 10px 0;
}
.channels {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 260px), 1fr));
  gap: 16px;
}
section, li { border-top: 1px solid var(--app-color-border); }
.scope-matches {
  max-height: 18rem;
  overflow: auto;
}
h4 { margin: 12px 0 6px; }
strong { font-size: 1.2em; }
dl, ul {
  padding: 0;
  margin: 8px 0;
}
dl div {
  display: grid;
  grid-template-columns: auto 1fr;
  gap: 12px;
  padding: 3px 0;
}
dd {
  margin: 0;
  text-align: end;
}
dt, p, .actions span { color: var(--app-color-text-muted); }
.risk { color: var(--app-color-danger); }
</style>
