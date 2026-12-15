import { sampleLabels, type HistorySample } from "./history-data-utils";

export interface TimeWindow { startTs: number; endTs: number }
export interface Reading { time: number; value: number }
export interface HistoryBucket extends TimeWindow {
  first?: Reading;
  last?: Reading;
  minimum?: Reading;
  maximum?: Reading;
  average?: number;
  validCount: number;
  invalidCount: number;
}
export interface HistoryGap extends TimeWindow { reason: string }

// 每个非空桶至多保留首末和两个极值的真实坐标。缩放后对新窗口重新分桶。
const BUCKETS = 128;
const POLL_GRACE = 1.5;

export function position(time: number, range: TimeWindow): number {
  return range.startTs === range.endTs ? 0.5 : (time - range.startTs) / (range.endTs - range.startTs);
}

function accumulate(target: HistoryBucket, sample: HistorySample) {
  if (sample.state !== "valid" || sample.value === undefined || sample.time === null) {
    target.invalidCount++;
    return;
  }
  const point = { time: sample.time, value: sample.value };
  target.first ??= point;
  target.last = point;
  if (!target.minimum || point.value < target.minimum.value) target.minimum = point;
  if (!target.maximum || point.value > target.maximum.value) target.maximum = point;
  const count = ++target.validCount;
  target.average = (target.average ?? 0) * ((count - 1) / count) + point.value / count;
}

function emptyBucket(startTs: number, endTs: number): HistoryBucket {
  return { startTs, endTs, validCount: 0, invalidCount: 0 };
}

/** 仅对同一生效段内的升序样本分桶；桶边界不能延伸到相邻语义段。 */
export function summarizeTrack(samples: HistorySample[], unit: string, order: Map<HistorySample, number>) {
  const interval = samples[0]?.interval;
  // 未核实的样本只共用显示坐标，不计算极值、均值、分桶或跨样本间距。
  if (!interval) return isolatedTrack(samples, unit);
  const window = interval;
  const summary = emptyBucket(window.startTs, window.endTs);
  const widthMs = Math.max(1, Math.ceil((window.endTs - window.startTs + 1) / BUCKETS));
  const groups = new Map<number, HistoryBucket>();
  const gaps: HistoryGap[] = [];
  const sequence = new Map<HistorySample, number>();
  const located: HistorySample[] = [];
  let previous: HistorySample | undefined;
  let segment = 0;
  let uncertain = false;
  for (const sample of samples) {
    if (previous && order.get(sample) !== order.get(previous)! + 1) {
      // 期间切换过单位，禁止跨量纲变化连线。
      previous = undefined;
      segment++;
    }
    accumulate(summary, sample);
    const time = sample.time;
    if (time === null || sample.state === "outside") {
      uncertain = true;
      continue;
    }
    located.push(sample);
    const start = window.startTs + Math.floor((time - window.startTs) / widthMs) * widthMs;
    const bucket = groups.get(start) ?? emptyBucket(start, Math.min(start + widthMs - 1, window.endTs));
    groups.set(start, bucket);
    accumulate(bucket, sample);
    if (sample.state !== "valid") {
      gaps.push({ startTs: time, endTs: time, reason: sampleLabels[sample.state] });
      segment++;
    }
    if (previous && previous.time !== null) {
      const cadence = previous.intervalMs && sample.intervalMs ? Math.max(previous.intervalMs, sample.intervalMs) : null;
      if (sample.mode !== "POLLING" || previous.mode !== "POLLING" || !cadence || time === previous.time) {
        // 事件无变化、周期未知均只标实测点，不能反推连续性或断档。
        segment++;
      } else if (time - previous.time > POLL_GRACE * cadence) {
        gaps.push({ startTs: previous.time, endTs: time, reason: `疑似轮询断档（参考周期 ${cadence} ms）` });
        segment++;
      }
    }
    sequence.set(sample, segment);
    previous = sample;
  }
  const buckets = [...groups.values()];
  const valid = located.filter(sample => sample.value !== undefined);
  // 同桶出现断点时，即使异常本身没有被抽为可视点，也不能跨段连线。
  const retained = new Set(buckets.flatMap(b => [b.first, b.minimum, b.maximum, b.last])
    .filter((p): p is Reading => !!p).map(p => `${p.time}:${p.value}`));
  const dots: { time: number; value: number; move: boolean }[] = [];
  let priorSegment: number | undefined;
  for (const sample of valid) {
    const { time, value } = sample;
    if (time === null || value === undefined) continue;
    if (valid.length > BUCKETS * 4 && !retained.delete(`${time}:${value}`)) continue;
    const group = sequence.get(sample);
    dots.push({ time, value, move: uncertain || priorSegment !== group });
    priorSegment = group;
  }
  return { unit, interval, summary, widthMs, buckets, gaps, dots, located, uncertain, isolationReasons: undefined };
}

function isolatedTrack(samples: HistorySample[], unit: string) {
  const located = samples.filter(s => s.time !== null && s.state !== "outside");
  const gaps = located.filter(s => s.state !== "valid").map(s => ({
    startTs: s.time!, endTs: s.time!, reason: sampleLabels[s.state]
  }));
  const valid = located.filter(s => s.value !== undefined);
  const count = Math.min(valid.length, BUCKETS * 4);
  const dots = Array.from({ length: count }, (_, i) => {
    const sample = valid[Math.round(i * (valid.length - 1) / Math.max(1, count - 1))];
    return { time: sample.time!, value: sample.value!, move: true };
  });
  // 无法定位的记录不会进入游标集合，但仍须保留其隔离原因供分桶导出核对。
  const isolationReasons = [...new Set(samples.map(s => s.isolation).filter(Boolean))];
  return { unit, interval: undefined, summary: undefined, widthMs: undefined, buckets: [] as HistoryBucket[],
    gaps, dots, located, uncertain: true, isolationReasons };
}

export type HistoryTrack = ReturnType<typeof summarizeTrack>;
