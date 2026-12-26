import type { CapacitySnapshot, Plan } from "./capacity";

/** 仅留起点、最近全量快照及固定上限的标量序列，不按检查次数累积设备明细。 */
export const TREND_LIMIT = 192;
export type Metric = keyof CapacitySnapshot["metrics"];
export type CaptureKind = "起点" | "手动" | "自动" | "终点";
type TrendPoint = Pick<CapacitySnapshot, "at" | "metrics" | "pressure" | "channels" | "systemAt" | "pipelineAt" | "pressureAt" | "performanceAt"> & {
  index: number;
  kind: CaptureKind;
  hostAt: number;
  uptimeMs: number;
};

const counters = new Set<Metric>(["调度结算点次", "批读调用", "缓存阶段完成任务", "批读异常", "GC 次数", "GC 累计 ms",
  "阶段拒绝", "阶段失败", "阶段未补偿", "入口丢弃", "重连成功", "重连失败"]);
const deviceCounters = {
  "调度结算点次": "settled", "批读调用": "batches", "缓存阶段完成任务": "cacheTasks", "批读异常": "errors",
  "驱动读请求": "driverReads", "有效样本提交": "validSamples"
} as const;
type DeviceCounter = keyof typeof deviceCounters;
type AcquisitionCounter = "驱动读请求" | "有效样本提交";

function ratePerSecond(delta: number | undefined, elapsedMs: number) {
  if (delta == null || !Number.isSafeInteger(elapsedMs) || elapsedMs <= 0) return "不可比";
  const rate = delta * 1000 / elapsedMs;
  return rate > 0 && rate < 0.001 ? "小于 0.001" : show(rate);
}

export function show(value?: number | null) {
  return typeof value === "number" && Number.isFinite(value) && value >= 0 ? String(Number(value.toFixed(3))) : "未知";
}

export function metricKeys(frame: CapacitySnapshot) {
  return Object.keys(frame.metrics) as Metric[];
}

/** 全窗统计在抽稀前更新；任何一台设备回退都不能被其他设备的增长抵消。 */
export class CapacityObservation {
  readonly plan: Plan;
  readonly start: CapacitySnapshot;
  latest: CapacitySnapshot;
  points: TrendPoint[] = [];
  count = 0;
  stride = 1;
  maxGapMs = 0;
  low = 0;
  unknown = 0;
  targetHits = 0;
  belowSince?: number;
  lastRecoveryMs?: number;
  readonly ranges = new Map<Metric, { min: number; max: number; count: number }>();
  private readonly incomparable = new Set<Metric>();
  private readonly invalidDevices = new Map<DeviceCounter, Set<number>>();

  constructor(plan: Plan, start: CapacitySnapshot) {
    this.plan = plan;
    this.start = start;
    this.latest = start;
    this.record(start, "起点");
  }

  get elapsedMs() {
    return this.latest.host.uptimeMs - this.start.host.uptimeMs;
  }

  get stopReason() {
    if (this.latest.danger) return "流水线报告背压危险，请核查主机。";
    if (this.latest.heap == null) return "未取得可核实的当前堆使用率，无法判断保护线。";
    if (this.latest.heap >= this.plan.heapLimit) return "堆使用率达到冻结的中止线，请核查主机。";
    return "";
  }

  append(next: CapacitySnapshot, kind: Exclude<CaptureKind, "起点">) {
    const prev = this.latest;
    const gap = next.host.uptimeMs - prev.host.uptimeMs;
    if (next.binding !== this.start.binding || gap <= 0 || next.at <= prev.at || next.host.generatedAt <= prev.host.generatedAt) {
      return "范围、进程、版本、代次或时间边界变化，已排除本次快照。";
    }
    this.maxGapMs = Math.max(this.maxGapMs, gap);
    for (const key of counters) {
      const a = prev.metrics[key];
      const b = next.metrics[key];
      if (a == null || b == null || b < a) this.incomparable.add(key);
    }
    const scheduleAdvanced = prev.performanceAt != null && next.performanceAt != null && next.performanceAt > prev.performanceAt;
    for (const key of Object.keys(deviceCounters) as DeviceCounter[]) {
      const field = deviceCounters[key];
      const invalid = this.invalidDevices.get(key) ?? new Set<number>();
      prev.devices.forEach((device, i) => {
        const a = device[field];
        const b = next.devices[i][field];
        if (a == null || b == null || b < a || (key === "调度结算点次" && !scheduleAdvanced)) invalid.add(i);
      });
      if (invalid.size) {
        this.incomparable.add(key);
        this.invalidDevices.set(key, invalid);
      }
    }
    this.record(next, kind);
    return this.stopReason;
  }

  deviceDelta(key: DeviceCounter, index: number) {
    if (this.count < 2 || this.invalidDevices.get(key)?.has(index)) return undefined;
    const field = deviceCounters[key];
    const a = this.start.devices[index][field];
    const b = this.latest.devices[index][field];
    return a != null && b != null ? b - a : undefined;
  }

  difference(key: Metric) {
    if (this.count < 2 || this.incomparable.has(key)) return undefined;
    const a = this.start.metrics[key];
    const b = this.latest.metrics[key];
    return a != null && b != null ? b - a : undefined;
  }

  /** 使用调度快照自身的时间差，不用页面定时器或主机接口的间隔冒充。 */
  settledRate(deviceIndex?: number) {
    const delta = deviceIndex == null ? this.difference("调度结算点次") : this.deviceDelta("调度结算点次", deviceIndex);
    const a = this.start.performanceAt;
    const b = this.latest.performanceAt;
    return !a || !b ? "不可比" : ratePerSecond(delta, b - a);
  }

  /** 采集计数使用诊断源的时间戳；项目总量要求全范围可比。 */
  acquisitionRate(key: AcquisitionCounter, deviceIndex?: number) {
    const delta = deviceIndex == null ? this.difference(key) : this.deviceDelta(key, deviceIndex);
    return ratePerSecond(delta, this.latest.at - this.start.at);
  }

  acquisitionSummary(key: AcquisitionCounter) {
    const covered = this.start.devices.filter((_, index) => this.deviceDelta(key, index) != null).length;
    return `${this.acquisitionRate(key)} · 全窗可比 ${covered} / ${this.start.members} 台`;
  }

  private record(frame: CapacitySnapshot, kind: CaptureKind) {
    const { host, at, metrics, pressure, channels, systemAt, performanceAt, pressureAt, pipelineAt, percent } = frame;
    const { tier, line } = this.plan;
    this.latest = frame;
    if ((tier.devices == null || frame.devices.length >= tier.devices) && (metrics["有效点"] ?? -1) >= tier.points) this.targetHits++;
    if (percent == null) {
      this.unknown++;
      this.belowSince = undefined;
    } else if (percent < line) {
      this.low++;
      this.belowSince ??= host.uptimeMs;
    } else if (this.belowSince != null) {
      this.lastRecoveryMs = host.uptimeMs - this.belowSince;
      this.belowSince = undefined;
    }
    for (const key of metricKeys(frame)) {
      const value = metrics[key];
      if (value == null) continue;
      const range = this.ranges.get(key) ?? { min: value, max: value, count: 0 };
      range.min = Math.min(range.min, value);
      range.max = Math.max(range.max, value);
      range.count++;
      this.ranges.set(key, range);
    }
    // 按原始序号加倍抽稀，始终保留 0 号和最新点；不插值，不伪造等时间隔。
    if (this.points.length >= TREND_LIMIT) this.stride *= 2;
    this.points = this.points.filter(point => point.index % this.stride === 0);
    this.points.push({ index: this.count++, kind, at, hostAt: host.generatedAt, uptimeMs: host.uptimeMs,
      metrics, pressure, channels, systemAt, performanceAt, pressureAt, pipelineAt });
  }
}
