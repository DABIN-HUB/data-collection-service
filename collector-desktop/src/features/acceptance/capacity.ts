import { readAcceptanceHost } from "@/api/acceptance.api";
import { getAcquisitionDiagnostics, type AcquisitionDetail, type AcquisitionDevice } from "@/api/acquisition-diagnostics.api";
import { getCollectionPressure } from "@/api/collection-pressure.api";
import { getPipelineBackpressure, getRuntimeStatus } from "@/api/monitor.api";
import { projectCatalog, type Directory } from "@/api/project-catalog.api";
import type { PerformanceStatsSnapshot } from "@/types/monitor";
import { type CapacityObservation, metricKeys, show } from "./capacity-trend";
import { candidate, count, iso, safeText, validId, type Report } from "./evidence";

export const tiers = [
  { name: "基础", devices: 10, points: 1000, hours: 24 },
  { name: "小型", devices: 50, points: 5000, hours: 72 },
  { name: "中型", devices: 100, points: 10000, hours: 168 },
  { name: "大型", devices: 500, points: 50000, hours: 168 },
  { name: "容量探索", devices: null, points: 100000, hours: null }
];
export interface Plan {
  tier: typeof tiers[number];
  intervalMinutes: number;
  actor: string;
  line: number;
  heapLimit: number;
  hardware: string;
  scenario: string;
  source: string;
  project: string;
}

export function capacityScope(directory: Directory, project: string) {
  const groups = new Map(directory.groups.map(group => [group.groupId, group]));
  const root = groups.get(project);
  if (groups.size !== directory.groups.length || typeof directory.revision !== "string" || !/^\d+$/.test(directory.revision)
    || (project && (!root || root.parentId))) throw new Error();
  const ids = new Set<string>();
  const seen = new Set<string>();
  for (const member of directory.members) {
    if (!validId(member.deviceId) || seen.has(member.deviceId)) throw new Error();
    seen.add(member.deviceId);
    let id = member.groupId;
    let depth = 0;
    while (id) {
      const item = groups.get(id);
      if (!item || ++depth > 4) throw new Error();
      if (!item.parentId) break;
      id = item.parentId;
    }
    if (!project || project === id) ids.add(member.deviceId);
  }
  if (!ids.size) throw new Error();
  return { ids, name: root ? safeText(root.name) || "项目名已隐藏" : "全部本地目录", revision: directory.revision };
}

const MAX_SKEW_MS = 15_000;
function aligned(time: unknown, reference: number): time is number {
  return count(time) && time > 0 && time <= 8640000000000000 && Math.abs(time - reference) <= MAX_SKEW_MS;
}

function measured(value: unknown) {
  return count(value) ? value : undefined;
}

function deviceEvidence(device: AcquisitionDevice, detail: AcquisitionDetail, performance?: PerformanceStatsSnapshot) {
  const { deviceId, generation, configVersion, stages, worstPoint } = device;
  const quality = detail.quality?.[deviceId];
  const now = quality?.generation === generation && quality.configVersion === configVersion ? quality.current : undefined;
  const valid = now && now.minutes === 0 && now.observations === 1 && now.fromAt === now.throughAt
    && aligned(now.throughAt, detail.acquisition.generatedAt) && now.throughAt >= device.evidence.openedAt
    && [now.expected, now.valid, now.failed, now.stale, now.unassessed].every(count)
    && now.valid + now.failed + now.unassessed <= now.expected && now.valid + now.stale <= now.expected ? now : undefined;
  const reads = stages.filter(item => item.stage === "READ");
  const cache = stages.filter(item => item.stage === "CACHE");
  const read = reads.length === 1 ? reads[0] : undefined;
  // 调度器按逐点核心回执和非空结果结算轮询点次。计数未按代次归零，也不含推送。
  const stats = performance?.deviceStats?.[deviceId];
  const settled = stats?.deviceId === deviceId && performance?.generatedAt != null
    && performance.generatedAt >= device.evidence.openedAt ? measured(stats.totalPoints) : undefined;
  const cadenceKnown = device.cadenceIncomplete === false && [device.periodicPoints, device.evaluatedPoints, device.latePoints].every(count)
    && device.periodicPoints >= device.evaluatedPoints && device.evaluatedPoints >= device.latePoints;
  return { deviceId, generation, configVersion, openedAt: device.evidence.openedAt, protocol: safeText(device.protocolType) || "未知",
    expected: valid?.expected, valid: valid?.valid, failed: valid?.failed, stale: valid?.stale, unassessed: valid?.unassessed,
    batches: measured(read?.requests), errors: measured(read?.failed), p50: read?.p50Ms, p95: read?.p95Ms,
    cacheTasks: cache.length === 1 ? measured(cache[0].completed) : undefined, settled,
    driverReads: measured(device.driverReadRequestCount), validSamples: measured(device.validSampleCount),
    periodic: cadenceKnown ? device.periodicPoints : undefined, evaluated: cadenceKnown ? device.evaluatedPoints : undefined,
    late: cadenceKnown ? device.latePoints : undefined,
    cadence: !cadenceKnown ? "观测不完整" : worstPoint ? `${safeText(worstPoint.pointId) || "标识已隐藏"} · 目标 ${show(worstPoint.effectiveMs)} · 起读 ${show(worstPoint.startP95Ms)} · 有效 ${show(worstPoint.validP95Ms)}` : "未评估" };
}

type DeviceEvidence = ReturnType<typeof deviceEvidence>;
function total(devices: DeviceEvidence[], key: keyof DeviceEvidence) {
  if (!devices.length) return undefined;
  let result = 0;
  for (const device of devices) {
    const value = device[key];
    if (!count(value) || !count(result + value)) return undefined;
    result += value;
  }
  return result;
}

// 停用时服务会返回占位零，异常时可能返回负数，均不得当成实测零。
function laneStatus(lane?: { enabled?: boolean; status?: string }) {
  if (lane?.enabled === false) return "未启用";
  return lane?.enabled === true ? pressureStatus(lane.status) : "未知";
}
function pressureStatus(status?: string) {
  switch (status) {
    case "HEALTHY": return "正常";
    case "WARNING": return "预警";
    case "DANGER": return "危险";
    case "DISABLED": return "未启用";
    default: return "未知";
  }
}
function laneCount(lane: { enabled?: boolean; status?: string } | undefined, value: unknown) {
  return lane?.enabled === true && ["HEALTHY", "WARNING", "DANGER"].includes(lane.status ?? "") ? measured(value) : undefined;
}

/** 只保留项目内有本代诊断的设备。主机与队列不作项目归因。 */
export async function capacitySnapshot(plan: Plan) {
  const [directory, detail, host, runtime, pipelineRead, build, pressure] = await Promise.all([
    projectCatalog.groups(), getAcquisitionDiagnostics(), readAcceptanceHost(), getRuntimeStatus().catch(() => null),
    getPipelineBackpressure().catch(() => null), candidate(), getCollectionPressure().catch(() => null)
  ]);
  const scope = capacityScope(directory, plan.project);
  const data = detail.acquisition;
  if (!data.enabled || !validId(data.runtimeId) || data.runtimeId !== host.runtimeId || !count(host.uptimeMs)
    || !count(host.startedAt) || !host.startedAt || !count(host.generatedAt) || host.generatedAt < host.startedAt
    || !aligned(data.generatedAt, host.generatedAt) || data.generatedAt < host.startedAt) throw new Error();
  const recent = (time?: number) => aligned(time, host.generatedAt) && time >= host.startedAt;
  const performance = recent(runtime?.performance?.generatedAt) ? runtime?.performance : undefined;
  const devices = data.devices.filter(device => scope.ids.has(device.deviceId)).map(device => deviceEvidence(device, detail, performance))
    .sort((a, b) => a.deviceId === b.deviceId ? 0 : a.deviceId < b.deviceId ? -1 : 1);
  if (new Set(devices.map(d => d.deviceId)).size !== devices.length || devices.some(d => !count(d.generation)
    || !count(d.configVersion) || !count(d.openedAt) || d.openedAt < host.startedAt || d.openedAt > data.generatedAt)) throw new Error();
  const fullCoverage = devices.length === scope.ids.size;
  const system = recent(runtime?.system?.generatedAt) ? runtime?.system : undefined;
  const pipeline = recent(pipelineRead?.generatedAt) ? pipelineRead : undefined;
  const lanes = recent(pressure?.generatedAt) ? pressure?.stages : undefined;
  const pools = Object.values(detail.executors ?? {});
  const expected = total(devices, "expected");
  const valid = total(devices, "valid");
  const percent = fullCoverage && expected && count(valid) ? 100 * valid / expected : undefined;
  const heap = count(system?.heapUsed) && count(system.heapMax) && system.heapMax > 0 && system.heapUsed <= system.heapMax
    ? 100 * system.heapUsed / system.heapMax : undefined;
  const cpu = system?.processCpuLoad;
  const { ingress, stream, history, cloud } = pipeline ?? {};
  const metrics = {
    "诊断设备数": devices.length, "应采点": expected, "有效点": valid, "有效率 %": percent,
    "失败点": total(devices, "failed"), "过期点": total(devices, "stale"), "待评估点": total(devices, "unassessed"),
    "轮询点": total(devices, "periodic"), "周期已评估点": total(devices, "evaluated"), "周期延迟点": total(devices, "late"),
    "调度结算点次": fullCoverage ? total(devices, "settled") : undefined, "批读调用": total(devices, "batches"),
    "驱动读请求": fullCoverage ? total(devices, "driverReads") : undefined,
    "有效样本提交": fullCoverage ? total(devices, "validSamples") : undefined,
    "缓存阶段完成任务": total(devices, "cacheTasks"), "批读异常": total(devices, "errors"),
    "进程 CPU %": typeof cpu === "number" && cpu >= 0 && cpu <= 100 ? cpu : undefined,
    "堆使用 B": measured(system?.heapUsed), "堆使用率 %": heap, "线程数": measured(system?.threadCount),
    "物理空闲内存 B": measured(system?.freePhysicalMemorySize), "工作盘可用 B": measured(host.usableBytes),
    "GC 次数": measured(host.gcCount), "GC 累计 ms": measured(host.gcTimeMs),
    "线程池排队总数": pools.length && pools.every(pool => count(pool.queueSize)) ? measured(pools.reduce((sum, p) => sum + p.queueSize!, 0)) : undefined,
    "阶段拒绝": measured(lanes?.reduce((sum, lane) => sum + lane.rejected, 0)),
    "阶段失败": measured(lanes?.reduce((sum, lane) => sum + lane.failed, 0)),
    "阶段未补偿": measured(lanes?.reduce((sum, lane) => sum + lane.uncompensated, 0)),
    "入口丢弃": laneCount(ingress, ingress?.droppedItems), "实时流积压": laneCount(stream, stream?.bufferSize),
    "历史本地积压": laneCount(history, history?.localPending), "历史 Redis 待写": laneCount(history, history?.redisPending),
    "云积压": laneCount(cloud, cloud?.pending), "重连成功": measured(performance?.reconnectSuccessCount),
    "重连失败": measured(performance?.reconnectFailureCount)
  };
  const binding = JSON.stringify([host.runtimeId, host.startedAt, build, plan.project, scope.revision,
    [...scope.ids].sort(), devices.map(d => [d.deviceId, d.protocol, d.generation, d.configVersion, d.openedAt])]);
  return { devices, build, binding, host, at: data.generatedAt, revision: scope.revision, scope: scope.name, members: scope.ids.size,
    metrics, heap, percent, pressure: pressureStatus(pipeline?.status), danger: pipelineRead?.status === "DANGER",
    channels: [ingress, stream, history, cloud].map(laneStatus).join(" / "), systemAt: system?.generatedAt,
    performanceAt: performance?.generatedAt, pipelineAt: pipeline?.generatedAt, pressureAt: lanes ? pressure?.generatedAt : undefined };
}
export type CapacitySnapshot = Awaited<ReturnType<typeof capacitySnapshot>>;

/** 两份投影共享同一冻结窗口。中止仅比较已接纳的最后快照，不制造终点。 */
export function capacityReport(run: CapacityObservation, abort: string): { comparison: Report; series: Report } {
  const { plan, start, count: frames, points } = run;
  const { tier } = plan;
  const end = frames > 1 ? run.latest : undefined;
  const seconds = end ? run.elapsedMs / 1000 : undefined;
  const duration = !tier.hours ? "独立专项未定时长" : seconds == null ? "时长未知" : seconds < tier.hours * 3600 ? "时长不足" : "达到目标时长";
  const recovery = run.lastRecoveryMs == null ? "未取得连续可评估的低值与恢复检查点" : `最近一次 ${run.lastRecoveryMs} ms（首次低于下限至再次达线的检查点间隔）`;
  const keys = metricKeys(start);
  const facts: string[][] = [
    ["范围", `${start.scope} · 目录 ${start.revision} · ${start.members} 台，实际仅统计有诊断的本地设备`],
    ["档位目标", `${tier.name} · ${tier.devices ?? "按环境"} 台 / ${tier.points} 点 / ${tier.hours ? `${tier.hours} 小时` : "独立专项"}`],
    ["硬件声明", `${plan.source} · ${plan.hardware}`],
    ["主机实测", `${safeText(start.host.architecture) || "未知架构"} · 可用处理器 ${show(start.host.processors)} · 工作盘不一定是历史库所在卷`],
    ["场景声明", plan.scenario], ["冻结阈值", `有效率 ≥ ${plan.line}% · 堆使用率 ≥ ${plan.heapLimit}% 中止观察`],
    ["候选版本", start.build || "网页入口版本不可核验"], ["服务进程", safeText(start.host.runtimeId)],
    ["观察状态", abort ? `异常中止：${abort} 对照止于最后可比快照，不含未确认的中止时段。` : end ? "已记录终点" : "未取得可比终点"],
    ["起止时间", `${iso(start.at)} 至 ${iso(end?.at)} · 同进程运行时长差 ${show(seconds)} 秒 · ${duration}`],
    ["观测密度", `${plan.intervalMinutes ? `自动间隔 ${plan.intervalMinutes} 分钟，可手动追加` : "手动"} · 共 ${frames} 次 · 最大相邻间隔 ${end ? run.maxGapMs : "未知"} ms`],
    ["趋势留存", `保留 ${points.length} 次，抽去 ${frames - points.length} 次，按原序号每 ${run.stride} 次留一并保留最新；极值与计数含全部检查点。`],
    ["负载对照", `满足档位设备数和有效点数的快照 ${run.targetHits} / ${frames}（未满足或未知 ${frames - run.targetHits}）`],
    ["质量对照", `达到下限 ${frames - run.low - run.unknown} · 低于下限 ${run.low} · 未知 ${run.unknown}；仅对全范围有质量证据时判线，不是时段采样成功率。失败与过期可重叠。`],
    ["质量恢复", recovery + (run.belowSince != null ? "；当前仍低于下限" : "")],
    ["驱动读请求 / 秒", run.acquisitionSummary("驱动读请求")],
    ["有效样本提交 / 秒", run.acquisitionSummary("有效样本提交")],
    ["计数口径", `同进程、同代次配置及窗口，累计次数按采集诊断时间 ${iso(start.at)} 至 ${iso(end?.at)} 求差。驱动读只计显式调用，不是网络帧；有效提交含轮询和推送，不是去重点数或缓存任务。`],
    ["调度结算点次 / 秒", `${run.settledRate()} · 调度快照 ${iso(start.performanceAt)} 至 ${iso(end?.performanceAt)}`],
    ["调度口径", "运行概览 performance.deviceStats.totalPoints 按设备求差，除以调度快照时间差。只反映轮询回执结算，不含推送；计数未按代次归零，快照不携带代次。"],
    ["数据来源", "采集诊断：质量、周期、阶段、线程池；主机：运行时长、GC、工作盘；运行概览：CPU、内存、线程、调度；采集压力：阶段异常；流水线：积压、丢弃与背压。"],
    ["证据边界", "资源、队列、重连为整机或服务级。多接口非原子读取，距主机快照超过 15 秒的辅助读数不采用。抽样不能证明持续负载，不作容量或实机认证。"],
    ["背压状态", `${start.pressure} → ${end?.pressure ?? "未知"}`],
    ["入口 / 实时流 / 历史 / 云", `${start.channels} → ${end?.channels ?? "未知"}`],
    ["资源 / 背压采样", `${iso(start.systemAt)} / ${iso(start.pipelineAt)} → ${iso(end?.systemAt)} / ${iso(end?.pipelineAt)}`]
  ];
  const identity = { actor: plan.actor, generatedAt: Date.now() };
  const series = { ...identity, title: "容量观测时间序列", facts,
    headers: ["采集诊断时间", "序号", "方式", "进程时长 ms", "主机时间", "资源时间", "调度时间", "采集压力时间", "流水线时间", "背压", "入口 / 实时流 / 历史 / 云", ...keys],
    rows: points.map(p => [iso(p.at), String(p.index + 1), p.kind, String(p.uptimeMs), iso(p.hostAt), iso(p.systemAt), iso(p.performanceAt),
      iso(p.pressureAt), iso(p.pipelineAt), p.pressure, p.channels, ...keys.map(key => show(p.metrics[key]))]) };
  const summary = [...facts, ["指标对照", "起 → 止 · 止减起 · 全窗最小至最大 · 已知快照数。累计量缺测或回退不求差。"]];
  for (const key of keys) {
    const range = run.ranges.get(key);
    const difference = run.difference(key);
    summary.push([key, `${show(start.metrics[key])} → ${show(end?.metrics[key])} · 差 ${difference == null ? "不可比" : Number(difference.toFixed(3))} · ${show(range?.min)} 至 ${show(range?.max)} · ${range?.count ?? 0} / ${frames}`]);
  }
  const comparison = { ...identity, title: "容量观测对照报告", facts: summary,
    headers: ["设备", "协议", "代次 / 版本", "有效 / 应采（起）", "有效 / 应采（止）", "驱动读请求增量", "驱动读请求 / 秒", "有效样本提交增量", "有效样本提交 / 秒", "调度结算点次增量", "调度结算点次 / 秒", "批读调用增量", "缓存阶段完成任务增量", "批读异常增量", "批读耗时 P50 / P95 ms（起 → 止）", "最差点周期 P95 ms（起 → 止）"],
    rows: start.devices.map((a, i) => {
      const b = end?.devices[i];
      return [safeText(a.deviceId) || "标识已隐藏", a.protocol, `${a.generation} / ${a.configVersion}`, `${show(a.valid)} / ${show(a.expected)}`,
        `${show(b?.valid)} / ${show(b?.expected)}`, show(run.deviceDelta("驱动读请求", i)), run.acquisitionRate("驱动读请求", i),
        show(run.deviceDelta("有效样本提交", i)), run.acquisitionRate("有效样本提交", i),
        show(run.deviceDelta("调度结算点次", i)), run.settledRate(i), show(run.deviceDelta("批读调用", i)),
        show(run.deviceDelta("缓存阶段完成任务", i)), show(run.deviceDelta("批读异常", i)),
        `${show(a.p50)} / ${show(a.p95)} → ${show(b?.p50)} / ${show(b?.p95)}`, `${a.cadence} → ${b?.cadence ?? "未知"}`];
    }) };
  return { comparison, series };
}
