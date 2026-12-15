<template>
  <div class="timeline">
    <div class="axis">
      <span>{{ timeLabel(range.startTs) }}</span><span>{{ timeLabel(range.endTs) }}</span>
    </div>
    <p>各图横轴相同，纵轴独立。拖动按事件时间重查，悬停或按左右键查看样本。红色虚线为主点告警，橙色为异常或疑似轮询断档，竖实线为已确认的语义分界。</p>
    <p v-if="series.some(s => s.tracks.length > maxTracks)">每点最多显示前 {{ maxTracks }} 组。可缩小时间窗或查看样本与导出。</p>
    <article v-for="item in plots" :key="item.key">
      <header>
        <strong :style="{ color: item.color }">{{ item.label }} · {{ item.track.unit || '单位未知' }}</strong>
        <template v-if="item.track.interval && item.track.summary">
          <span>生效段修订 {{ item.track.interval.revision }} · {{ timeLabel(item.track.interval.effectiveAt) }}</span>
          <span>最小 {{ readingText(item.track.summary.minimum) }} · 最大 {{ readingText(item.track.summary.maximum) }} · 平均 {{ formatNumeric(item.track.summary.average) }}</span>
          <span>有效 {{ item.track.summary.validCount }} · 无效 {{ item.track.summary.invalidCount }}</span>
        </template>
        <span v-else-if="item.track.located.length">语义未确认 · 只显示实测点，不连线、不统计</span>
        <span>图示 {{ item.track.dots.length }} 点</span>
      </header>
      <div class="plot" :data-track="item.key" tabindex="0" role="group" :aria-label="`${item.label} 时间轴`"
        @pointerdown="begin" @pointermove="move" @pointerup="finish" @pointercancel="cancel"
        @lostpointercapture="drag = null" @pointerleave="leave" @keydown.left.prevent="step(-1)" @keydown.right.prevent="step(1)" @keydown.esc="cancel">
        <svg viewBox="0 0 1000 150" preserveAspectRatio="none" aria-hidden="true">
          <path class="grid" d="M0 8H1000M0 75H1000M0 142H1000M250 0V150M500 0V150M750 0V150" />
          <path class="fault" :d="item.gaps" />
          <path class="line" :stroke="item.color" :d="item.line" />
          <path class="dots" :stroke="item.color" :d="item.dots" />
          <line v-for="boundary in item.boundaries" :key="`revision-${boundary.revision}`" :x1="boundary.x" :x2="boundary.x" y1="0" y2="150" class="boundary" />
          <line v-for="(alarm, i) in marks" :key="i" :x1="alarm.x" :x2="alarm.x" y1="0" y2="150" class="alarm" />
          <rect v-if="selection" :x="selection.x" :width="selection.width" height="150" class="selection" />
          <line v-if="cursor !== null" :x1="x(cursor)" :x2="x(cursor)" y1="0" y2="150" class="cross" />
          <line v-if="cursor !== null && hoverY !== null && hoverKey === item.key" :y1="hoverY" :y2="hoverY" x1="0" x2="1000" class="cross" />
        </svg>
        <span v-if="!item.track.dots.length" class="empty">没有有效数值</span>
        <template v-else>
          <span v-for="tick in item.ticks" :key="tick.y" class="tick" :style="{ top: `${tick.y / 1.5}%` }">{{ formatNumeric(tick.value) }}</span>
        </template>
      </div>
      <p class="readout">{{ cursor === null ? '按真实时间投影 · 未插值' : readout(item.track) }}</p>
      <p v-if="item.track.interval && item.track.uncertain">存在无法定位或窗外记录，仅标实测点。</p>
      <p v-else-if="item.track.interval && item.hasUncertainCadence">事件、非轮询或周期依据不足的样本仅标点，不据间距判断丢数。</p>
      <details v-if="item.track.gaps.length">
        <summary>异常与断档 {{ item.track.gaps.length }} 处 · 展示前 20 处，全部见导出</summary>
        <p v-for="(gap, i) in item.track.gaps.slice(0, 20)" :key="i">{{ gap.reason }} · {{ timeLabel(gap.startTs) }}<template v-if="gap.startTs !== gap.endTs"> 至 {{ timeLabel(gap.endTs) }}</template></p>
      </details>
    </article>
    <p v-if="marks.length && cursor !== null">{{ alarmReadout }}</p>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { AlarmRow } from "@/types/monitor";
import { historyAlarmTime, sampleVerdict, timeLabel, type HistorySample } from "../utils/history-data-utils";
import { position, type HistoryTrack, type Reading, type TimeWindow } from "../utils/history-buckets";
import { formatNumeric, type HistoryTrendSeriesSummary } from "../utils/history-trend-utils";

const props = defineProps<{ series: HistoryTrendSeriesSummary[]; range: TimeWindow; alarms: AlarmRow[]; disabled: boolean }>();
const emit = defineEmits<{ zoom: [range: TimeWindow] }>();
const maxTracks = 4;
const cursor = ref<number | null>(null);
const drag = ref<number | null>(null);
const hoverKey = ref<string>();
const hoverY = ref<number | null>(null);
const pixel = ref(1);
const span = computed(() => props.range.endTs - props.range.startTs);
const selection = computed(() => drag.value !== null && cursor.value !== null
  ? { x: Math.min(x(drag.value), x(cursor.value)), width: Math.abs(x(drag.value) - x(cursor.value)) } : null);
const marks = computed(() => props.alarms.flatMap(alarm => {
  const time = historyAlarmTime(alarm);
  return time !== null && time >= props.range.startTs && time <= props.range.endTs ? [{ time, x: x(time), alarm }] : [];
}));
const alarmReadout = computed(() => marks.value.filter(mark => Math.abs(mark.time - (cursor.value ?? 0)) <= pixel.value * 3)
  .map(({ time, alarm }) => `${timeLabel(time)} · ${alarm.level || '告警'} ${alarm.content || alarm.message || ''}`).join("；"));

function x(time: number) {
  return 1000 * position(time, props.range);
}

function readingText(reading?: Reading) {
  return reading ? `${formatNumeric(reading.value)}（${timeLabel(reading.time)}）` : "—";
}

const plots = computed(() => props.series.flatMap(series => series.tracks.slice(0, maxTracks).map(track => {
  // 散点的显示坐标不作为语义汇总、读数或导出统计。
  const values = track.dots.map(dot => dot.value);
  const min = values.length ? Math.min(...values) : 0;
  const max = values.length ? Math.max(...values) : 0;
  const scale = Number.isFinite(max - min) ? 1 : 2;
  const y = (value: number) => max === min ? 75 : 8 + 134 * ((max / scale - value / scale) / (max / scale - min / scale));
  const ticks = min === max ? [min] : [max, min];
  return {
    key: JSON.stringify([series.key, track.interval?.revision, track.unit]), label: series.label, color: series.color, track,
    boundaries: series.semantics?.boundaries.flatMap(b => b.status === "EFFECTIVE" && b.effectiveAt != null
      && b.effectiveAt >= props.range.startTs && b.effectiveAt <= props.range.endTs
      ? [{ revision: b.revision, x: x(b.effectiveAt) }] : []) ?? [],
    ticks: ticks.map(value => ({ value, y: y(value) })),
    hasUncertainCadence: track.located.some(s => s.mode !== "POLLING" || !s.intervalMs),
    gaps: track.gaps.map(g => {
      const left = Math.min(999, x(g.startTs));
      return `M${left} 0h${Math.max(1, x(g.endTs) - left)}v150H${left}Z`;
    }).join(""),
    line: track.dots.map(d => `${d.move ? 'M' : 'L'}${x(d.time)} ${y(d.value)}`).join(""),
    dots: track.dots.map(d => `M${x(d.time)} ${y(d.value)}h0.01`).join("")
  };
})));

function sampleText(sample: HistorySample) {
  const value = sample.value === undefined ? sampleVerdict(sample) : `${sample.value} ${sample.unit || "单位未知"}`;
  return `${value}${sample.isolation ? ` · ${sample.isolation}` : ""}`;
}

function readout(track: HistoryTrack) {
  const target = cursor.value!;
  const text = `游标 ${timeLabel(target)} · `;
  if (track.interval && (target < track.interval.startTs || target > track.interval.endTs)) return text + "不在本语义段";
  const nearest = track.located.reduce<(typeof track.located)[number] | undefined>((best, sample) =>
    !best || Math.abs(sample.time! - target) < Math.abs(best.time! - target) ? sample : best, undefined);
  const inGap = track.gaps.some(g => target > g.startTs && target < g.endTs);
  if (!nearest || inGap || Math.abs(nearest.time! - target) > pixel.value * 3) return text + (inGap ? "缺失（疑似轮询断档）" : "缺失");
  const delta = nearest.time! - target;
  // 不同事件可能指向同一采样时刻，不能只读第一条掩盖失败或冲突值。
  const simultaneous = track.located.filter(sample => sample.time === nearest.time);
  const value = simultaneous.length === 1 ? sampleText(nearest)
    : `同刻 ${simultaneous.length} 条，异常 ${simultaneous.filter(s => s.state !== "valid").length} 条，见样本详情`;
  const match = delta === 0 ? "" : "同刻缺失，附近样本 · ";
  const bucket = track.buckets.find(b => nearest.time! >= b.startTs && nearest.time! <= b.endTs);
  const aggregate = bucket && track.summary && track.dots.length < track.summary.validCount
    ? ` · 所在桶有效 ${bucket.validCount} / 无效 ${bucket.invalidCount} · 均值 ${formatNumeric(bucket.average)}`
      + ` · 最小 ${readingText(bucket.minimum)} · 最大 ${readingText(bucket.maximum)}` : "";
  const basis = simultaneous.length === 1 ? nearest.timeSource : "样本时间";
  return `${text}${match}${basis} ${timeLabel(nearest.time)} · 偏差 ${delta} ms · ${value}${aggregate}`;
}

function move(event: PointerEvent) {
  if (!event.isPrimary) return;
  const element = event.currentTarget as HTMLElement;
  hoverKey.value = element.dataset.track;
  const rect = element.getBoundingClientRect();
  pixel.value = span.value / Math.max(1, rect.width);
  cursor.value = props.range.startTs + Math.round(Math.min(span.value, Math.max(0, (event.clientX - rect.left) * pixel.value)));
  hoverY.value = 150 * Math.min(1, Math.max(0, (event.clientY - rect.top) / rect.height));
}

function begin(event: PointerEvent) {
  if (!event.isPrimary || event.button !== 0 || props.disabled) return;
  move(event);
  (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
  drag.value = cursor.value;
}

function finish(event: PointerEvent) {
  if (!event.isPrimary || drag.value === null) return;
  move(event);
  const from = drag.value;
  const to = cursor.value!;
  drag.value = null;
  if (!props.disabled && Math.abs(to - from) >= Math.max(1, pixel.value * 5)) {
    emit("zoom", { startTs: Math.min(from, to), endTs: Math.max(from, to) });
  }
}

const timelineTimes = computed(() => {
  const samples = plots.value.flatMap(item => item.track.located.map(s => s.time!));
  return [...new Set([...samples, ...marks.value.map(mark => mark.time)])].sort((a, b) => a - b);
});

function step(direction: number) {
  if (drag.value !== null) return;
  const times = timelineTimes.value;
  for (let i = direction > 0 ? 0 : times.length - 1; i >= 0 && i < times.length; i += direction) {
    if (cursor.value === null || direction * (times[i] - cursor.value) > 0) {
      cursor.value = times[i];
      break;
    }
  }
  hoverY.value = null;
  pixel.value = 0;
}

function leave() {
  if (drag.value === null) cancel();
}

function cancel() {
  cursor.value = null;
  drag.value = null;
  hoverY.value = null;
}

watch(() => [props.series, props.disabled, props.range], cancel);
</script>

<style scoped>
.timeline {
  padding: 12px 16px;
  font-size: var(--app-font-size-secondary);
  color: var(--app-color-text-secondary);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.axis, header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 6px 18px;
}
article {
  margin-top: 16px;
  padding-top: 10px;
  border-top: 1px solid var(--app-color-border-soft);
}
.plot {
  position: relative;
  height: 150px;
  margin-top: 8px;
  background: var(--app-color-bg-soft);
  cursor: crosshair;
  touch-action: pan-y;
  user-select: none;
}
.plot:focus-visible { outline: 2px solid var(--app-control-border-focus); }
svg {
  width: 100%;
  height: 100%;
}
path, line { vector-effect: non-scaling-stroke; }
.grid, .line, .dots { fill: none; }
.grid { stroke: var(--app-color-border-soft); }
.line { stroke-width: 1.6; }
.dots {
  stroke-width: 4;
  stroke-linecap: round;
}
.fault {
  fill: var(--app-color-warning-text);
  opacity: 0.32;
}
.alarm {
  stroke: var(--app-color-danger-text);
  stroke-width: 2;
  stroke-dasharray: 5 3;
}
.boundary {
  stroke: currentcolor;
  stroke-width: 2;
}
.cross {
  stroke: currentcolor;
  stroke-dasharray: 3 2;
}
.selection {
  fill: var(--app-chart-series-1);
  opacity: 0.24;
}
.empty, .tick {
  position: absolute;
  left: 4px;
  top: 50%;
  transform: translateY(-50%);
  pointer-events: none;
}
.tick {
  font-size: var(--app-font-size-secondary);
  text-shadow: 0 0 3px var(--app-color-bg-soft);
}
p { margin: 6px 0; }
.readout { min-height: 1.5em; }
summary {
  cursor: pointer;
  color: var(--app-color-warning-text);
}
</style>
