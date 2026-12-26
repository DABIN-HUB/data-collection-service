<template>
  <section class="acceptance" aria-label="容量与稳定性观测">
    <strong>容量观测 · 资源趋势与起止对照</strong>
    <p>仅读取诊断快照，不发起压测或启停设备。本轮数据只在当前面板保留，离开前请结束观察并导出。</p>
    <div v-if="!writable" class="line">
      <span>{{ notice }}</span><el-button :loading="access.loading" @click="refresh">核对权限</el-button>
    </div>
    <template v-else>
      <div class="line">
        <el-button :disabled="locked" @click="loadProjects">读取项目</el-button>
        <el-select v-model="project" aria-label="项目范围" :disabled="locked">
          <el-option label="全部本地目录" value="" />
          <el-option v-for="item in projects" :key="item.groupId" :value="item.groupId" :label="item.name" />
        </el-select>
        <el-select v-model="tierIndex" aria-label="容量档位" :disabled="locked">
          <el-option v-for="(tier, index) in tiers" :key="tier.name" :value="index" :label="tier.name" />
        </el-select>
        <span>目标 {{ tier.devices ?? '按环境' }} 台 · {{ tier.points }} 点 · {{ tier.hours ? `${tier.hours} 小时` : '独立专项' }}</span>
      </div>
      <div class="line">
        <el-select v-model="source" aria-label="观测环境" :disabled="locked">
          <el-option v-for="item in ['未核实', '仿真', '实机（人工声明）']" :key="item" :value="item" :label="item" />
        </el-select>
        <el-input v-model="hardware" :disabled="locked" maxlength="100" aria-label="硬件与驱动" placeholder="品牌、型号、固件、驱动和硬件规格" />
        <el-input v-model="scenario" :disabled="locked" maxlength="180" aria-label="场景" placeholder="点位类型、周期、合批、延迟、变化比例、存储、上报与保障档" />
      </div>
      <div class="line">
        <label>质量下限 % <el-input-number v-model="line" :disabled="locked" :min="1" :max="100" /></label>
        <label>堆中止线 % <el-input-number v-model="heapLimit" :disabled="locked" :min="1" :max="100" /></label>
        <el-select v-model="intervalMinutes" :disabled="locked" aria-label="检查点间隔">
          <el-option v-for="minutes in intervals" :key="minutes" :value="minutes" :label="minutes ? `每 ${minutes} 分钟检查` : '仅手动检查'" />
        </el-select>
      </div>
      <p>最多保留 {{ TREND_LIMIT }} 个趋势点，超限按序号抽稀，保留起点、最近点和全窗统计。自动检查从上次读取完成后计时，收起面板仍继续，后台或休眠可能延迟。</p>
      <p>仅在读取快照时检查中止线，不代替主机保护。若发现非授权写入、串值、意外启动、数据丢失或资源风险，立即中止并按现场流程处置。</p>
      <div class="line">
        <el-button v-if="!active" type="primary" :disabled="pending" @click="capture('起点')">{{ report ? '新建观察并替换报告' : '记录起点' }}</el-button>
        <template v-else>
          <el-button :disabled="pending" @click="capture('手动')">记录检查点</el-button>
          <el-button type="primary" :disabled="pending" @click="capture('终点')">记录终点并对比</el-button>
          <el-select v-model="abortReason" aria-label="中止原因">
            <el-option v-for="reason in reasons" :key="reason" :value="reason" :label="reason" />
          </el-select>
          <el-button type="danger" plain @click="abort">中止观察</el-button>
        </template>
      </div>
      <p v-if="pending" role="status">正在读取已授权范围的资源与采集快照…</p>
      <p v-if="error" class="warning" role="alert">{{ error }}</p>
      <template v-if="run">
        <div class="summary">
          <strong>{{ active ? '观察中' : '已冻结' }} · {{ run.start.scope }} · {{ run.plan.tier.name }}</strong>
          <span>起点 {{ localTime(run.start.at) }} · 最近 {{ localTime(run.latest.at) }} · 间隔 {{ run.elapsedMs }} ms</span>
          <span>有诊断 {{ run.latest.devices.length }} / {{ run.latest.members }} 台 · 已观测有效 {{ run.latest.metrics['有效点'] ?? '未知' }} / {{ run.latest.metrics['应采点'] ?? '未知' }} 点</span>
          <span>堆 {{ show(run.latest.heap) }}% · 背压 {{ run.latest.pressure }} · 低于质量线 {{ run.low }} 次 · 质量未知 {{ run.unknown }} 次</span>
        </div>
        <p>驱动读请求 / 秒：{{ run.acquisitionSummary('驱动读请求') }}；有效样本提交 / 秒：{{ run.acquisitionSummary('有效样本提交') }}。</p>
        <p>驱动读不等于网络帧，有效提交含轮询和推送。总速率仅在全范围可比时显示。调度结算点次 / 秒：{{ run.settledRate() }}（仅轮询回执）。</p>
        <div class="line">
          <strong>观测趋势</strong>
          <el-select v-model="metric" aria-label="趋势指标">
            <el-option v-for="key in metricKeys(run.start)" :key="key" :value="key" :label="key" />
          </el-select>
          <span>全窗最小 {{ show(run.ranges.get(metric)?.min) }} · 最大 {{ show(run.ranges.get(metric)?.max) }}</span>
          <span>保留 {{ run.points.length }} / {{ run.count }} 次 · 最大检查间隔 {{ run.count > 1 ? `${run.maxGapMs} ms` : '待第二次读取' }}</span>
        </div>
        <svg v-if="dots.length" class="trend" role="img" :aria-label="`${metric} 随进程运行时长变化，明细见下表`">
          <line v-for="y in ['8%', '50%', '92%']" :key="y" x1="0" x2="100%" :y1="y" :y2="y" />
          <circle v-for="dot in dots" :key="dot.index" :cx="dot.x" :cy="dot.y" r="3.5"><title>{{ dot.label }}</title></circle>
        </svg>
        <p v-else>保留的快照中没有此指标的可用读数。</p>
        <p>从左到右按进程运行时长排列，未知值不绘制，不插值。主机、队列、背压和重连为全局指标，不按项目分摊。</p>
        <div class="scroll" role="region" aria-label="保留的趋势点，最近在前" tabindex="0">
          <table>
            <thead><tr><th>序号</th><th>采集诊断时间</th><th>距起点 ms</th><th>方式</th><th>{{ metric }}</th><th>质量线</th><th>背压</th></tr></thead>
            <tbody>
              <tr v-for="point in newest" :key="point.index">
                <td>{{ point.index + 1 }}</td><td>{{ localTime(point.at) }}</td><td>{{ point.uptimeMs - run.start.host.uptimeMs }}</td>
                <td>{{ point.kind }}</td><td>{{ show(point.metrics[metric]) }}</td>
                <td>{{ qualityLabel(point.metrics['有效率 %'], run.plan.line) }}</td><td>{{ point.pressure }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="report">
        <details>
          <summary>查看并导出时间序列 · {{ report.series.rows.length }} 个快照</summary>
          <ReportPreview :report="report.series" :disabled="pending" :current="current" :validate="validate" />
        </details>
        <ReportPreview :report="report.comparison" :disabled="pending" :current="current" :validate="validate" />
      </template>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, ref, shallowRef, triggerRef, watch } from "vue";
import { projectCatalog, type Group } from "@/api/project-catalog.api";
import { usePointAccess } from "@/features/point/utils/use-point-access";
import { capacityReport, capacitySnapshot, tiers } from "./capacity";
import { CapacityObservation, TREND_LIMIT, metricKeys, show, type CaptureKind, type Metric } from "./capacity-trend";
import { safeText, verifyActor } from "./evidence";
import { localTime } from "./field-check";
import ReportPreview from "./ReportPreview.vue";

const { access, writable, notice, refresh } = usePointAccess(() => true);
const projects = shallowRef<Group[]>([]);
const project = ref("");
const tierIndex = ref(0);
const tier = computed(() => tiers[tierIndex.value]);
const line = ref(100);
const heapLimit = ref(85);
const intervals = [0, 1, 5, 15, 60];
const intervalMinutes = ref(0);
const source = ref("未核实");
const hardware = ref("");
const scenario = ref("");
const reasons = ["人工中止", "非授权写入", "跨设备串值", "意外启动", "数据丢失", "资源保护", "观测不可用"];
const abortReason = ref(reasons[0]);
const error = ref("");
const pending = ref(false);
const active = ref(false);
const locked = computed(() => active.value || pending.value);
const run = shallowRef<CapacityObservation>();
const report = shallowRef<ReturnType<typeof capacityReport>>();
const metric = ref<Metric>("堆使用率 %");
const newest = computed(() => run.value?.points.slice().reverse() ?? []);
const dots = computed(() => {
  const observation = run.value;
  const key = metric.value;
  const range = observation?.ranges.get(key);
  if (!observation || !range) return [];
  return observation.points.flatMap(point => {
    const value = point.metrics[key];
    if (value == null) return [];
    const x = (point.uptimeMs - observation.start.host.uptimeMs) / (observation.elapsedMs || 1);
    const y = range.max === range.min ? 0.5 : (value - range.min) / (range.max - range.min);
    return [{ index: point.index, x: `${1 + 98 * x}%`, y: `${92 - 84 * y}%`, label: `${localTime(point.at)} · ${key} ${show(value)}` }];
  });
});
function qualityLabel(value: number | undefined, threshold: number) {
  return value == null ? "未知" : value < threshold ? "低于下限" : "达到下限";
}

let epoch = 0;
let timer: number | undefined;
function stopTimer() {
  window.clearTimeout(timer);
  timer = undefined;
}
function schedule(turn: number) {
  const minutes = run.value?.plan.intervalMinutes;
  if (!active.value || !minutes) return;
  timer = window.setTimeout(() => {
    if (turn === epoch && active.value) void capture("自动");
  }, minutes * 60_000);
}
function clear() {
  epoch++;
  stopTimer();
  pending.value = active.value = false;
  projects.value = [];
  project.value = hardware.value = scenario.value = error.value = "";
  source.value = "未核实";
  run.value = undefined;
  report.value = undefined;
  intervalMinutes.value = 0;
  abortReason.value = reasons[0];
}
watch([() => access.generation, writable], clear, { flush: "sync" });
onBeforeUnmount(clear);
onDeactivated(clear);
const current = () => writable.value && access.actorId === run.value?.plan.actor;
async function validate(owns: () => boolean) {
  const frozen = run.value;
  if (!frozen || !owns()) throw new Error();
  const next = await capacitySnapshot(frozen.plan);
  if (!owns() || frozen !== run.value) throw new Error();
  return next.binding === frozen.start.binding ? "" : "当前项目、候选版本、进程或设备集合与冻结范围不同，原报告不再适用。";
}
async function loadProjects() {
  if (!writable.value || locked.value) return;
  const turn = ++epoch;
  pending.value = true;
  error.value = "";
  try {
    const directory = await projectCatalog.groups();
    if (turn !== epoch) return;
    projects.value = directory.groups.filter(item => !item.parentId);
    if (project.value && !projects.value.some(item => item.groupId === project.value)) error.value = "原项目已失效，请重新选择。";
  } catch {
    if (turn === epoch) error.value = "无法读取项目，请核对权限。";
  } finally {
    if (turn === epoch) pending.value = false;
  }
}
function close(reason: string) {
  if (!run.value) return;
  stopTimer();
  active.value = false;
  error.value = reason ? `异常中止：${reason}` : "";
  report.value = capacityReport(run.value, reason);
}
function abort() {
  if (!active.value || !current()) return;
  epoch++;
  pending.value = false;
  close(abortReason.value);
}
async function capture(mode: CaptureKind) {
  if (!writable.value || pending.value || (mode === "起点" ? active.value : !active.value)) return;
  const requested = mode === "起点" ? { actor: access.actorId, tier: tier.value, line: line.value, heapLimit: heapLimit.value,
    intervalMinutes: intervalMinutes.value, hardware: safeText(hardware.value), scenario: safeText(scenario.value),
    project: project.value, source: source.value } : run.value?.plan;
  if (!requested?.tier || !requested.hardware || !requested.scenario || !safeText(requested.actor) || !intervals.includes(requested.intervalMinutes)
    || ![requested.line, requested.heapLimit].every(n => Number.isFinite(n) && n > 0 && n <= 100)) {
    error.value = "请填写硬件、场景和有效阈值，不要包含地址或凭据。";
    return;
  }
  stopTimer();
  const turn = ++epoch;
  const owns = () => writable.value && turn === epoch && access.actorId === requested.actor;
  pending.value = true;
  error.value = "";
  try {
    await verifyActor(requested.actor, owns);
    if (!owns()) return;
    const next = await capacitySnapshot(requested);
    if (!owns()) return;
    if (mode === "起点") {
      if (!next.devices.length) { error.value = "范围内没有本代诊断设备，不能开始观察。"; return; }
      run.value = new CapacityObservation(requested, next);
      report.value = undefined;
      active.value = true;
      abortReason.value = reasons[0];
      if (run.value.stopReason) close(run.value.stopReason);
    } else if (run.value) {
      const reason = run.value.append(next, mode);
      triggerRef(run);
      if (reason || mode === "终点") close(reason);
    }
  } catch {
    if (!owns()) return;
    if (active.value) close("无法核实本次快照，未将失败读取计入趋势。请核对诊断开关和服务状态。");
    else error.value = "未记录本次快照。请核对授权、诊断开关、版本和服务状态。";
  } finally {
    if (turn === epoch) {
      pending.value = false;
      schedule(turn);
    }
  }
}
</script>

<style scoped src="./acceptance.css"></style>
<style scoped>
.trend {
  width: 100%;
  height: 128px;
  background: var(--el-fill-color-light);
  fill: var(--el-color-primary);
}
.trend line { stroke: var(--el-border-color); }
summary { cursor: pointer; }
</style>
