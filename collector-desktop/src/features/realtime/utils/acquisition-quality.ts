import type { DeviceViewModel } from "@/types/device";
import { sameFirst } from "@/features/device/utils/start-evidence";
import { runtimePresentation } from "@/features/diagnostic/utils/device-runtime-utils";

export const qualityOptions = {
  ALL: "全部质量", GOOD: "质量正常", BAD: "异常 / 失败", FAILED: "点位失败", STALE: "旧值 / 过期",
  DISCONNECTED: "通信中断", WAITING: "等待首值", UNKNOWN: "未知 / 未评估", READ: "读取失败", PROCESS: "处理失败"
} as const;
export type QualityFilter = keyof typeof qualityOptions;

export const deviceFilters = Object.keys(qualityOptions) as QualityFilter[];
export const riskFilters = deviceFilters.filter(key => key !== "ALL" && key !== "GOOD");
export function qualityFilter(value: unknown): QualityFilter {
  return typeof value === "string" && Object.prototype.hasOwnProperty.call(qualityOptions, value) ? value as QualityFilter : "ALL";
}

export const deviceFilter = qualityFilter;

export function qualityTime(value?: number | null) {
  return value && value > 0 && Number.isFinite(new Date(value).getTime())
    ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "未知";
}

function count(value: number | null | undefined): value is number {
  return value != null && Number.isSafeInteger(value) && value >= 0;
}

/** 只消费当前运行投影；不可用、未启动、主动停止均不能靠配置状态或连接补成正常。 */
export function deviceQuality(device: DeviceViewModel, verified = true) {
  const r = verified && !device.runtimeStale && !device.runtimeError && device.runtime?.deviceId === device.normalizedId
    ? device.runtime : undefined;
  const presentation = runtimePresentation(r);
  const stopped = !!r && r.phase === "STOPPED" && r.desiredState !== "RUNNING";
  const idle = stopped && r.generation === 0;
  const active = !!r && !stopped && r.running === true;
  const disconnected = active && (r.connected === false || r.transport === "DISCONNECTED" || r.reconnecting === true);
  const expected = r?.participatingPointCount;
  const good = r?.goodPointCount;
  const failed = r?.failedPointCount;
  const stale = r?.stalePointCount;
  const waiting = r?.waitingPointCount;
  const complete = active && count(expected) && expected > 0 && count(good) && count(failed) && count(stale)
    && count(waiting) && good + failed + stale + waiting === expected;
  const failedPoints = !stopped && count(failed) && failed > 0;
  const read = r?.readFailedPointCount;
  const process = r?.processFailedPointCount;
  const split = count(read) && count(process) && count(failed) && read + process <= failed;
  // 失败原因与旧值可重叠，不能把旧值数直接加进分母。旧服务只给出互斥的过期数。
  const exclusiveOld = complete ? stale + (disconnected ? good : 0) : undefined;
  const retained = r?.oldValuePointCount;
  const traced = count(retained) && count(exclusiveOld) && count(failed)
    && retained >= exclusiveOld && retained <= exclusiveOld + failed;
  const oldCount = traced ? retained : exclusiveOld;
  const old = active && ((count(oldCount) && oldCount > 0) || (count(stale) && stale > 0)
    || (disconnected && (r.lastValidSampleAt ?? 0) > 0));
  const breakdown = split ? `读取失败 ${read} · 处理失败 ${process}`
    + (failed > read + process ? ` · 其他失败 ${failed - read - process}` : "")
    : failedPoints ? `失败 ${failed}（类型未核实）` : "失败 0";
  const waitingPoints = active && count(waiting) && waiting > 0;
  const fault = !stopped && (disconnected || failedPoints || old || r?.phase === "FAILED" || r?.phase === "DEGRADED"
    || r?.healthReason === "NO_FIRST_VALUE" || r?.deviceHealth === "DEGRADED" || r?.protocol === "ERROR");
  const healthy = complete && !fault && good === expected && r?.deviceHealth === "ONLINE_HEALTHY" && r.connected === true;
  const filters: QualityFilter[] = ["ALL"];
  if (healthy) filters.push("GOOD");
  if (fault) filters.push("BAD");
  if (failedPoints) filters.push("FAILED");
  if (failedPoints && split && read > 0) filters.push("READ");
  if (failedPoints && split && process > 0) filters.push("PROCESS");
  if (waitingPoints) filters.push("WAITING");
  if (old) filters.push("STALE");
  if (disconnected) filters.push("DISCONNECTED");
  if (!stopped && (!complete || waitingPoints || (failedPoints && (!split || !traced)) || (!healthy && !fault))) filters.push("UNKNOWN");
  const advice = !r ? "运行快照未核实，请刷新清单。"
    : stopped ? ""
      : r.phase === "FAILED" ? "运行失败，当前采集不可用，请在运行状态核对启动和连接阶段。"
        : disconnected ? "通信中断，旧值不参与有效统计；请检查连接和重连状态。"
          : r.healthReason === "NO_FIRST_VALUE" ? "首采超时，请核对点位地址和批读结果。"
            : failedPoints ? "请在实时数据按失败类型排查。"
              : old ? "旧值不参与有效统计，请核对采集周期与订阅状态。"
                : fault ? "采集受影响，请检查协议和运行阶段。" : "";
  const knownGeneration = !!r && count(r.generation) && r.generation > 0 && count(r.runtimeStartedAt) && r.runtimeStartedAt > 0;
  const first = active && knownGeneration && count(r.configVersion) && sameFirst(r, r.acquisitionEvidence)
    ? qualityTime(r.firstSampleAt) : active && r.firstSampleAt === 0 && knownGeneration ? "尚无有效样本" : "未知";
  return {
    filters, fault, healthy, stopped, disconnected, advice, first, breakdown, oldCount,
    phase: idle ? "尚未启动" : stopped && r.desiredState === "STOPPED" ? "主动停采" : presentation.lifecycle,
    transport: stopped ? "未运行" : presentation.transportProtocol,
    health: stopped ? "不参与统计" : disconnected ? "通信中断" : healthy ? "正常" : failedPoints ? "点位失败"
      : old ? "存在旧值" : fault ? "采集异常" : waitingPoints ? "等待首值" : !complete || r?.deviceHealth === "ONLINE_HEALTHY" ? "未评估" : presentation.health,
    valid: complete ? `${disconnected ? 0 : good} / ${expected}` : stopped ? "不参与统计" : "未评估",
    last: qualityTime(r?.lastValidSampleAt),
    counts: complete ? `${breakdown} · 过期 ${!traced && failedPoints ? "至少 " : ""}${oldCount} · 等待 ${waiting}` : ""
  };
}
