import type { AlarmRow } from "@/types/monitor";
import type { PointSemantics } from "@/api/config-version.api";
import { associateSamples, conversionNote, semanticIntervals } from "./history-semantics";
import type { HistoryQueryContext } from "./history-request-lifecycle";
import { classifyHistoryRow, historyEventTime, type HistoryRow, type HistorySample } from "./history-data-utils";
import { position, summarizeTrack, type HistoryTrack, type TimeWindow } from "./history-buckets";
import type { HistoryCoverage } from "./history-coverage";

export interface HistoryTrendSeriesInput {
  key: string;
  label: string;
  unit?: string;
  rows: HistoryRow[];
  coverage?: HistoryCoverage;
  semantics?: PointSemantics | null;
  mode?: string;
}

export interface HistoryTrendSeriesSummary extends HistoryTrendSeriesInput {
  color: string;
  points: string;
  samples: HistorySample[];
  tracks: HistoryTrack[];
  counts: Record<HistorySample["state"], number>;
  latestText: string;
  minimumText: string;
  maximumText: string;
  sampleCount: number;
  isolatedCount: number;
  unitChanged: boolean;
}

export interface HistoryTrendExportInput {
  query?: HistoryQueryContext;
  scope?: "LOADED" | "BUCKETS" | "RANGE";
  lastSuccessAt?: number | null;
  stale?: boolean;
  deviceId: string;
  pointRef: string;
  pointLabel: string;
  series: HistoryTrendSeriesSummary[];
  relatedAlarms?: AlarmRow[];
  relatedAlarmsUnavailable?: boolean;
  failedComparePointRefs?: string[];
  partialWarning?: string;
}

export interface HistoryTrendSummaryInput extends HistoryTrendExportInput {
  timeRangeText?: string;
}

export interface HistoryTrendSummaryCard {
  label: string;
  value: string;
  detail: string;
}

const SERIES_COLORS = Array.from({ length: 6 }, (_, index) => `var(--app-chart-series-${index + 1})`);

export function buildHistoryTrendSeries(seriesInputs: HistoryTrendSeriesInput[], window?: TimeWindow): HistoryTrendSeriesSummary[] {
  // 无显式窗口的旧调用也必须共用同一投影，不能用各自的首末值拉伸。
  const times = window ? [] : seriesInputs.flatMap(item => item.rows.map(historyEventTime).filter((t): t is number => t !== null));
  const range = window ?? { startTs: times.length ? Math.min(...times) : 0, endTs: times.length ? Math.max(...times) : 0 };
  return seriesInputs.map((item, index) => {
    const counts = { valid: 0, invalid: 0, quality: 0, unknown: 0, failed: 0, untimed: 0, outside: 0 };
    const semantics = item.semantics?.pointId === item.key && (!item.coverage || item.coverage.deviceId === item.semantics.deviceId)
      ? item.semantics : null;
    const intervals = semanticIntervals(semantics, range);
    const samples = item.rows.map(row => classifyHistoryRow(row, { ...range, mode: item.mode, baseRevision: semantics?.baseRevision }));
    for (const sample of samples) counts[sample.state]++;
    samples.sort((a, b) => (a.time ?? Infinity) - (b.time ?? Infinity));
    associateSamples(samples, intervals);
    const order = new Map<HistorySample, number>();
    const groups = new Map<string, HistorySample[]>();
    samples.forEach((sample, i) => {
      order.set(sample, i);

      // 同单位的地址、比例变更和回退也必须分段；未核实组只有散点，无统计。
      const key = JSON.stringify([sample.interval?.revision, sample.unit]);
      const group = groups.get(key) ?? [];
      group.push(sample);
      groups.set(key, group);
    });
    if (!groups.size) groups.set("", []);
    const tracks = [...groups.values()].map(group => summarizeTrack(group, group[0]?.unit ?? "", order));
    const single = tracks.length === 1 ? tracks[0] : undefined;
    const latest = samples.filter(sample => sample.interval && sample.state === "valid").at(-1);
    const isolatedCount = samples.filter(s => !s.interval).length;
    if (counts.untimed || counts.outside) {
      // 无法在时间轴定位的失败记录也可能位于任意两点之间。
      for (const track of tracks) {
        track.uncertain = true;
        for (const dot of track.dots) dot.move = true;
      }
    }
    return {
      ...item, semantics, samples, tracks, counts, isolatedCount, unit: single?.unit,
      unitChanged: new Set(samples.map(s => s.unit).filter(Boolean)).size > 1,
      rows: samples.map(sample => sample.row),
      color: SERIES_COLORS[index % SERIES_COLORS.length],
      points: single?.summary && !single.dots.slice(1).some(d => d.move)
        ? single.dots.map(dot => `${position(dot.time, range)},${dot.value}`).join(" ") : "",
      latestText: latest ? `${latest.value} ${latest.unit}` : "-",
      minimumText: formatNumeric(single?.summary?.minimum?.value),
      maximumText: formatNumeric(single?.summary?.maximum?.value),
      sampleCount: samples.length
    };
  });
}

export function rangeReadComplete(input: HistoryTrendExportInput): boolean {
  const query = input.query;
  if (!query || input.stale || input.failedComparePointRefs?.length) return false;
  const keys = [query.pointRef, ...query.comparePointRefs];
  return input.deviceId === query.deviceId && input.pointRef === query.pointRef && !!query.startTs && !!query.endTs
    && input.series.length === keys.length && input.series.every((item, i) =>
      item.key === keys[i] && item.coverage?.hasMore === false && item.coverage.deviceId === query.deviceId
      && item.coverage.pointId === item.key && item.coverage.startTs === query.startTs
      && item.coverage.endTs === query.endTs && item.coverage.nextBeforeTs === null && item.coverage.nextBeforePosition === null
      && item.coverage.coverage === (item.sampleCount ? "EXHAUSTED" : "EMPTY"));
}

export function buildHistoryTrendExportText(input: HistoryTrendExportInput): string {
  const rangeRead = rangeReadComplete(input);
  const scope = input.scope || "LOADED";
  if (scope === "RANGE" && !rangeRead) throw new Error("未读完全部点位的窗口记录");
  return JSON.stringify({
    query: input.query,
    scope, rangeRead, lastSuccessAt: input.lastSuccessAt, stale: input.stale,
    timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
    scopeNote: "按事件毫秒闭区间读取持久记录，同点仅在事件时间、存储时刻和样本键均一致时优先保留新表记录，同刻不同键分别保留。跨页非原子快照，不证明采集连续。告警仅含主点已加载的至多 20 条。",
    conversionNote,
    rule: "按查询事件时间定位，来源和采集时间冲突、缺失或仅有接收时间时不计有效；仅统计语义可核实、窗内处理成功且质量 GOOD/100 的有限工程值。有效数为质量判定，隔离数与各判定可重叠。仅对有轮询依据和记录周期的相邻样本判断间距，超过较大周期 1.5 倍标为疑似断档，不推断丢数。告警以事件时间标记，不代表与样本同一修订。",
    deviceId: input.deviceId,
    pointRef: input.pointRef,
    pointLabel: input.pointLabel,
    generatedAt: new Date().toISOString(),
    relatedAlarmsUnavailable: Boolean(input.relatedAlarmsUnavailable),
    failedComparePointRefs: input.failedComparePointRefs || [],
    partialWarning: input.partialWarning || "",
    series: input.series.map((item) => ({
      key: item.key,
      label: item.label,
      unit: item.unit,
      sampleCount: item.sampleCount,
      latestText: item.latestText,
      minimumText: item.minimumText,
      maximumText: item.maximumText,
      coverage: item.coverage,
      counts: item.counts,
      semantics: item.semantics ?? null,
      isolatedCount: item.isolatedCount,
      unitChanged: item.unitChanged,
      tracks: item.tracks.map(({ unit, interval, widthMs, summary, buckets, gaps, uncertain, isolationReasons }) => ({
        unit, interval: interval ?? null, summary: summary ?? null, gaps, uncertain, widthMs,
        isolationReasons,
        buckets: scope === "BUCKETS" && interval ? buckets : undefined
      })),
      rows: scope === "BUCKETS" ? undefined : item.rows,
      samples: scope === "BUCKETS" ? undefined : item.samples.map(({ row: _row, interval, ...sample }) =>
        ({ ...sample, intervalRevision: interval?.revision ?? null }))
    })),
    relatedAlarms: input.relatedAlarms || []
  }, null, 2);
}

export function buildHistoryTrendSummaryCards(input: HistoryTrendSummaryInput): HistoryTrendSummaryCard[] {
  const series = input.series || [];
  const mainSeries = series[0];
  const summary = mainSeries?.tracks.length === 1 ? mainSeries.tracks[0].summary : undefined;
  const compareCount = Math.max(0, series.length - 1);
  const sampleCount = series.reduce((sum, item) => sum + item.sampleCount, 0);
  const relatedAlarmsUnavailable = Boolean(input.relatedAlarmsUnavailable);
  const alarmCount = input.relatedAlarms?.length || 0;
  const globalMin = summary?.minimum?.value;
  const globalMax = summary?.maximum?.value;
  const rangeText = globalMin === undefined || globalMax === undefined ? "-" : `${formatNumeric(globalMin)} ~ ${formatNumeric(globalMax)}`;
  const spreadText = globalMin === undefined || globalMax === undefined ? "-" : formatNumeric(globalMax - globalMin);

  return [
    {
      label: "主曲线最新有效值",
      value: mainSeries?.latestText || "-",
      detail: mainSeries?.label || input.pointLabel || input.pointRef
    },
    {
      label: "对比点位",
      value: String(compareCount),
      detail: `${series.length} 条曲线`
    },
    {
      label: "采样总数",
      value: String(sampleCount),
      detail: mainSeries ? `主曲线 ${mainSeries.sampleCount} 条` : "无主曲线数据"
    },
    {
      label: "相关告警",
      value: relatedAlarmsUnavailable ? "-" : String(alarmCount),
      detail: relatedAlarmsUnavailable ? "关联告警暂不可用" : alarmCount > 0 ? "可联动告警历史" : "暂无关联告警"
    },
    {
      label: "数值范围",
      value: rangeText,
      detail: summary ? `主点波动 ${spreadText} ${mainSeries.unit}` : "仅分段统计，不合并不同点位或未确认的语义"
    },
    {
      label: "时间范围",
      value: input.timeRangeText || "-",
      detail: input.pointLabel || input.pointRef
    }
  ];
}

export function formatNumeric(value: number | undefined): string {
  if (value === undefined || !Number.isFinite(value)) {
    return "-";
  }
  return Number.isInteger(value) ? String(value) : String(Number(value.toPrecision(8)));
}
