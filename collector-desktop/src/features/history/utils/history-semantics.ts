import type { AppliedRevision, PointSemantics } from "@/api/config-version.api";
import { timestampOf, type HistorySample } from "./history-data-utils";
import type { TimeWindow } from "./history-buckets";

export interface SemanticInterval extends TimeWindow {
  deviceId: string;
  pointId: string;
  incarnation: string;
  applied: AppliedRevision[];
  revision: number;
  effectiveAt: number;
  unit: string;
}

const fieldLabels = new Map(Object.entries({
  physicalFingerprint: "物理参数指纹",
  topic: "MQTT 订阅主题", jsonPath: "JSON 取值路径", payloadEncoding: "载荷编码", charset: "字符集",
  pointCode: "主题引用的点位编码",
  firstKnown: "首次可查配置", pointAdded: "新增点位", pointRemoved: "移除点位", protocolType: "协议",
  address: "地址", dataType: "数据类型", unit: "单位", scalingFactor: "比例", offset: "偏移", unitId: "单元标识",
  commonAddress: "公共地址", precision: "精度", driverDataType: "驱动类型", byteOrder: "字节序", wordOrder: "字序",
  dptId: "数据点类型标识", bitIndex: "位索引", bitOffset: "位偏移", registerType: "寄存器类型", functionCode: "功能码",
  slaveId: "从站标识", encoding: "编码", transform: "转换", expression: "表达式"
}));

export function semanticFieldLabel(field: string): string {
  const name = field.replace(/^additionalConfig\./u, "");
  return fieldLabels.get(name) ?? `变更字段 ${field}`;
}

function identity(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value === value.trim();
}

function positive(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

/** 物理边界与实际应用记录必须相互印证，不能将保存或未列出的中间修订视为已应用。 */
export function checkedSemantics(data: PointSemantics): PointSemantics | null {
  if (!data || !identity(data.incarnation) || data.incarnation.startsWith("revision:")
    || !identity(data.deviceId) || !identity(data.pointId)
    || !positive(data.baseRevision) || !Array.isArray(data.boundaries) || data.boundaries.length > 50
    || !Array.isArray(data.applied) || data.applied.length > 50) return null;
  let revision = 0;
  let prior = 0;
  for (const b of data.boundaries) {
    if (!b || !positive(b.revision) || b.revision <= revision || b.revision > data.baseRevision
      || !positive(b.savedAt) || !timestampOf(b.savedAt) || b.savedAt < prior
      || !Array.isArray(b.fields) || !b.fields.length || b.fields.some(field => !identity(field))
      || [b.unit, b.previousUnit].some(unit => unit != null && typeof unit !== "string")) return null;
    if (b.status === "EFFECTIVE" ? !positive(b.effectiveAt) || !timestampOf(b.effectiveAt) || b.effectiveAt < b.savedAt
      : b.status !== "UNKNOWN" || b.effectiveAt != null) return null;
    revision = b.revision;
    prior = b.effectiveAt ?? b.savedAt;
  }
  const active = data.boundaries.filter(b => b.status === "EFFECTIVE");
  revision = 0;
  prior = 0;
  for (const a of data.applied) {
    if (!a || !positive(a.revision) || a.revision <= revision || a.revision > data.baseRevision
      || !positive(a.savedAt) || !positive(a.effectiveAt) || !timestampOf(a.effectiveAt)
      || a.effectiveAt <= prior || a.savedAt < prior || a.effectiveAt < a.savedAt || !identity(a.protocol)) return null;
    const index = active.findIndex(b => b.revision === a.boundaryRevision);
    const b = active[index];
    const next = active[index + 1];
    if (!b || b.fields.includes("pointRemoved") || b.revision > a.revision || b.effectiveAt! > a.effectiveAt
      || (b.unit ?? null) !== (a.unit ?? null) || (next && (a.revision >= next.revision || a.effectiveAt >= next.effectiveAt!))
      || data.boundaries.some(other => other.revision === a.revision && other !== b)) return null;
    revision = a.revision;
    prior = a.effectiveAt;
  }
  prior = 0;
  for (const b of active) {
    if (b.effectiveAt! <= prior) return null;
    prior = b.effectiveAt!;
    if (b.fields.includes("pointRemoved")) {
      if (b.unit != null || b.fields.length !== 1) return null;
      continue;
    }
    const first = data.applied.find(a => a.revision === b.revision);
    if (!first || first.boundaryRevision !== b.revision || first.effectiveAt !== b.effectiveAt || first.savedAt !== b.savedAt
      || data.applied.some(a => a.boundaryRevision === b.revision && a.protocol !== first.protocol)) return null;
  }
  return data;
}

/** 只由实际切换（包括移除）结束前段。改名共享物理段，但保留各自的修订起点。 */
export function semanticIntervals(data: PointSemantics | null, range: TimeWindow): SemanticInterval[] {
  if (!data || !checkedSemantics(data) || !data.incarnation || !data.applied) return [];
  const { deviceId, pointId, incarnation, applied } = data;
  const active = data.boundaries.filter(b => b.status === "EFFECTIVE");
  return active.flatMap((b, i) => {
    if (b.effectiveAt == null || b.fields.includes("pointRemoved")) return [];
    const next = active[i + 1];
    const startTs = Math.max(range.startTs, b.effectiveAt);
    const endTs = next ? Math.min(range.endTs, next.effectiveAt! - 1) : range.endTs;
    return startTs > endTs ? [] : [{ startTs, endTs, deviceId, pointId, incarnation,
      applied: applied.filter(a => a.boundaryRevision === b.revision),
      revision: b.revision, effectiveAt: b.effectiveAt, unit: b.unit?.trim() ?? "" }];
  });
}

/** 事件键既是绘图窗口也是续读窗口；原时刻冲突的旧记录仅保留在明细中。 */
function associateSample(sample: HistorySample, intervals: SemanticInterval[]) {
  const { time, eventTime, collectTime, unit, sourceRevision, sourceIncarnation } = sample;
  if (!positive(sourceRevision) || !identity(sourceIncarnation)) return { isolation: "缺少可信源实例或原始修订" };
  if (!positive(time) || !positive(eventTime) || !positive(collectTime)) return { isolation: "时间依据不足" };
  if (sample.state === "untimed" || (sample.sourceTime != null && sample.sourceTime !== eventTime)
    || collectTime !== eventTime) return { isolation: "原时间与事件窗口不一致或缺少可信采样时间" };
  const interval = intervals.find(segment => segment.incarnation === sourceIncarnation
    && segment.deviceId === sample.sourceDeviceId && segment.pointId === sample.sourcePointId
    && segment.applied.some(a => a.revision === sourceRevision));
  if (!interval) return { isolation: "源实例、点位或修订没有对应的生效证据" };
  const index = interval.applied.findIndex(a => a.revision === sourceRevision);
  const applied = interval.applied[index];
  const next = interval.applied[index + 1];
  const start = Math.max(interval.startTs, applied.effectiveAt);
  const end = next ? Math.min(interval.endTs, next.effectiveAt - 1) : interval.endTs;
  if (time < start || time > end || collectTime < start || collectTime > end || eventTime < Math.max(time, collectTime)) {
    return { isolation: "采样或采集时间与原始修订冲突" };
  }
  if (sample.sourceProtocol !== applied.protocol || (sample.physical.protocol != null
    && sample.physical.protocol !== applied.protocol)) return { isolation: "源协议与生效修订不符" };
  if (!unit || !interval.unit) return { isolation: "原单位或分界单位缺失" };
  if (unit !== interval.unit) return { isolation: "原单位与生效区间不符" };
  return { interval };
}

/** 原记录只能反证时间线，不能靠字段相似自行建立生效段。改名不属于物理冲突。 */
export function associateSamples(samples: HistorySample[], intervals: SemanticInterval[]) {
  const observations = new Map<SemanticInterval, Map<string, unknown>>();
  const conflicts = new Set<SemanticInterval>();
  for (const sample of samples) {
    delete sample.interval;
    delete sample.isolation;
    const association = associateSample(sample, intervals);
    Object.assign(sample, association);
    const interval = association.interval;
    if (!interval) continue;
    const seen = observations.get(interval) ?? new Map<string, unknown>();
    observations.set(interval, seen);
    for (const [field, value] of Object.entries(sample.physical)) {
      if (value == null || value === "") continue;
      if (seen.has(field) && seen.get(field) !== value) conflicts.add(interval);
      seen.set(field, value);
    }
  }
  for (const sample of samples) {
    if (sample.interval && conflicts.has(sample.interval)) {
      sample.isolation = `修订 ${sample.interval.revision} 段内原记录的地址、协议、单元标识或类型不一致`;
      delete sample.interval;
    }
  }
}

export const conversionNote = "保留历史原值和原单位，未换算、未按当前配置重算。仅在同点、同单位且时间一致的已生效语义段内连线和统计。"
  + "分界修订不等于逐样本源修订。迟到样本按源实例、修订和采样证据归段，不按写入时间改归。保存不等于生效；证据不足或冲突只展示，不统计。";