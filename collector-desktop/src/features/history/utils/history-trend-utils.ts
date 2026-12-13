import type { AlarmRow } from "@/types/monitor";
import type { HistoryQueryContext } from "./history-request-lifecycle";
import { historyNumericValue, latestHistoryValueText, sortHistoryRowsAscending, type HistoryRow } from "./history-data-utils";

export interface HistoryTrendSeriesInput {
  key: string;
  label: string;
  unit?: string;
  rows: HistoryRow[];
}

export interface HistoryTrendSeriesSummary extends HistoryTrendSeriesInput {
  color: string;
  points: string;
  latestText: string;
  minimumText: string;
  maximumText: string;
  sampleCount: number;
}

export interface HistoryTrendExportInput {
  query?: HistoryQueryContext;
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

export function buildHistoryTrendSeries(seriesInputs: HistoryTrendSeriesInput[]): HistoryTrendSeriesSummary[] {
  const rows = seriesInputs.map((item) => {
    const orderedRows = sortHistoryRowsAscending(item.rows);
    return {
      ...item,
      rows: orderedRows,
      values: orderedRows.map(historyNumericValue).filter((value): value is number => value !== undefined)
    };
  });
  const allValues = rows.flatMap((item) => item.values);
  const globalMin = allValues.length ? allValues.reduce((min, n) => Math.min(min, n)) : 0;
  const globalMax = allValues.length ? allValues.reduce((max, n) => Math.max(max, n)) : 1;
  const span = globalMax - globalMin || 1;

  return rows.map((item, index) => {
    const points = item.values.length
      ? item.values.map((value, valueIndex) => {
        const x = item.values.length === 1 ? 0 : (valueIndex / (item.values.length - 1)) * 100;
        const y = 36 - ((value - globalMin) / span) * 32;
        return `${x.toFixed(2)},${y.toFixed(2)}`;
      }).join(" ")
      : "";
    const minimumValue = item.values.length ? Math.min(...item.values) : undefined;
    const maximumValue = item.values.length ? Math.max(...item.values) : undefined;
    return {
      key: item.key,
      label: item.label,
      unit: item.unit,
      rows: item.rows,
      color: SERIES_COLORS[index % SERIES_COLORS.length],
      points,
      latestText: latestHistoryValueText(item.rows),
      minimumText: formatNumeric(minimumValue),
      maximumText: formatNumeric(maximumValue),
      sampleCount: item.rows.length
    };
  });
}

export function buildHistoryTrendExportText(input: HistoryTrendExportInput): string {
  return JSON.stringify({
    query: input.query,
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
      rows: item.rows
    })),
    relatedAlarms: input.relatedAlarms || []
  }, null, 2);
}

export function buildHistoryTrendSummaryCards(input: HistoryTrendSummaryInput): HistoryTrendSummaryCard[] {
  const series = input.series || [];
  const allValues = series.flatMap((item) => item.rows.map(historyNumericValue).filter((value): value is number => value !== undefined));
  const mainSeries = series[0];
  const compareCount = Math.max(0, series.length - 1);
  const sampleCount = series.reduce((sum, item) => sum + item.sampleCount, 0);
  const relatedAlarmsUnavailable = Boolean(input.relatedAlarmsUnavailable);
  const alarmCount = input.relatedAlarms?.length || 0;
  const globalMin = allValues.length ? allValues.reduce((min, n) => Math.min(min, n)) : undefined;
  const globalMax = allValues.length ? allValues.reduce((max, n) => Math.max(max, n)) : undefined;
  const rangeText = globalMin === undefined || globalMax === undefined ? "-" : `${formatNumeric(globalMin)} ~ ${formatNumeric(globalMax)}`;
  const spreadText = globalMin === undefined || globalMax === undefined ? "-" : formatNumeric(globalMax - globalMin);

  return [
    {
      label: "主曲线最新值",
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
      detail: `波动 ${spreadText}`
    },
    {
      label: "时间范围",
      value: input.timeRangeText || "-",
      detail: input.pointLabel || input.pointRef
    }
  ];
}

function formatNumeric(value: number | undefined): string {
  if (value === undefined) {
    return "-";
  }
  return Number.isInteger(value) ? String(value) : String(Number(value.toFixed(4)));
}
