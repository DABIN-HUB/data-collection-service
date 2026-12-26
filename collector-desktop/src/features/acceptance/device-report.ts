import { reconcileCloudResults } from "@/api/cloud.api";
import { getCollectionPressure } from "@/api/collection-pressure.api";
import { getSystemCapabilities } from "@/api/system.api";
import { getPointSemantics } from "@/api/config-version.api";
import { coverageLabel, readHistorySlice } from "@/features/history/utils/history-coverage";
import { classifyHistoryRow, sampleLabels } from "@/features/history/utils/history-data-utils";
import { associateSamples, semanticIntervals } from "@/features/history/utils/history-semantics";
import type { LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import type { DeviceOperationResponse } from "@/types/device";
import { count, iso } from "./evidence";
import { assess, type Observation, type Requirements, type PointResult } from "./device-observation";
import { compareField, scalar, type FieldCheck } from "./field-check";
import { reportId, reportText } from "./report-scope";

export interface ReportInput {
  snapshot?: Observation;
  result?: ReturnType<typeof assess>;
  requirements: Requirements;
  checks: ReadonlyMap<string, FieldCheck>;
  receipt?: Readonly<LocalSaveOutcome>;
  operation?: DeviceOperationResponse;
  elapsed: number;
  rounds: number;
  recovery?: number;
  current: (id: string) => boolean;
  busy: boolean;
}

/** 只保留本轮返回的事件定位信息，不复制原始遥测、报文、云端身份及错误正文。 */
interface Trace {
  history: string[];
  cloud: string[];
}

/** 复核原读取路径所需的最小参数，不进入报告投影。 */
export interface SupplementReads {
  startTs: number;
  endTs: number;
  historyPoint?: string;
  semantics: boolean;
  cloud: boolean;
  pressure: boolean;
}

async function history(snapshot: Observation, point: PointResult, startTs: number, endTs: number, current: () => boolean, trace: Trace, reads: SupplementReads) {
  const { deviceId, revision } = snapshot;
  const pointRef = point.pointId;
  const { rows, coverage } = await readHistorySlice({ deviceId, pointRef, comparePointRefs: [], startTs, endTs, limit: 500 }, pointRef);
  reads.historyPoint = pointRef;
  const label = `${coverageLabel(coverage)} · ${rows.length} 行 · 入库事件 ${iso(coverage.firstTs)} 至 ${iso(coverage.lastTs)}`;
  const samples = rows.map(row => classifyHistoryRow(row, { startTs, endTs, baseRevision: revision }));
  trace.history = samples.map(s => `事件 ${iso(s.eventTime)} · 样本 ${iso(s.time)} · 来源修订 ${s.sourceRevision ?? "未知"} · ${sampleLabels[s.state]} · 周期 ${s.intervalMs ?? "未知"} ms`);
  if (!current() || !rows.length || coverage.coverage !== "EXHAUSTED") return `${label}；不能判定完整窗口缺口`;
  const semantics = await getPointSemantics(deviceId, pointRef).catch(() => null);
  reads.semantics = semantics != null;
  const intervals = semanticIntervals(semantics, { startTs, endTs });
  associateSamples(samples, intervals);
  const segment = intervals[0];
  const applied = segment?.applied.find(item => item.revision === revision);
  if (semantics?.baseRevision !== revision || intervals.length !== 1 || !applied || applied.effectiveAt > startTs
    || segment.startTs !== startTs || segment.endTs !== endTs || segment.unit !== point.unit.trim()
    || samples.some(s => s.interval !== segment || s.sourceRevision !== revision)) return `${label}；生效修订或语义不一致，缺口未评估`;
  const valid = samples.filter(s => s.state === "valid").sort((a, b) => a.time! - b.time!);
  const detail = `${label} · 修订 ${revision} · 有效数值样本 ${valid.length} 行`;
  if (!valid.length || point.event || samples.some(s => s.mode !== "POLLING" || !s.intervalMs)) {
    return `${detail}；有效样本或历史轮询周期不足，缺口未评估`;
  }
  const times = [startTs, ...valid.map(item => item.time!), endTs];
  const gaps = times.slice(1).map((time, i) => time - times[i]);
  const largest = Math.max(...gaps);
  const at = gaps.indexOf(largest);
  const period = valid[0].intervalMs!;
  return `${detail} · 最大间隔 ${largest} ms（${iso(times[at])} 至 ${iso(times[at + 1])}，含窗边界） · `
    + (samples.every(s => s.intervalMs === period) && count(period * 3)
      ? `超过历史周期三倍（${period * 3} ms）的疑似缺口 ${gaps.filter(g => g > period * 3).length} 处，不证明无漏采` : "历史周期不固定，缺口未评估");
}

async function cloud(deviceId: string, startTs: number, endTs: number, trace: Trace, reads: SupplementReads) {
  const page = await reconcileCloudResults({ deviceId, startTs, endTs });
  if (page.readStatus === "DISABLED") return "未启用";
  if (page.readStatus !== "SUCCESS") return "受阻：结果状态或归属未确认";
  reads.cloud = true;
  const number = (value: unknown) => count(value) ? String(value) : "未知";
  const status = (key: string) => page.complete ? page.items.filter(item => item.archived === key).length : "未知";
  const outcome = (key: unknown) => key === "ACK_CONFIRMED" ? "业务确认" : key === "FAILED" ? "失败" : key === "PUBLISHED" ? "仅发布" : "未核实";
  trace.cloud = page.items.map(item => {
    const id = item.devices.length === 1 ? reportText(item.messageId) : "";
    return `消息 ${id || "标识已隐藏"} · 终态 ${outcome(item.terminal)} · 落库 ${outcome(item.archived)} · 完成 ${iso(item.completedAt)} · 差异 ${item.differences.length} 项`;
  });
  return `${iso(page.observedAt)} · 不含截止时刻 · 返回 ${page.items.length} 条（存档仅发布 ${status("PUBLISHED")}，业务确认 ${status("ACK_CONFIRMED")}，失败 ${status("FAILED")}）`
    + ` · 本页差异 ${page.items.filter(item => item.differences.length).length} · 全局待补 ${number(page.pendingCount)} · 全局缺口 ${number(page.missingCount)}`
    + (page.truncated ? " · 已截断，总数未知" : page.complete ? " · 对账完整" : " · 完整性未确认，总数未知")
    + (page.items.length ? "" : " · 无结果，不证明上报成功");
}

async function pressure(snapshot: Observation) {
  const status = await getCollectionPressure();
  const matches = status.devices.filter(item => item.dispatch.deviceId === snapshot.deviceId
    && item.dispatch.generation === snapshot.runtime.generation);
  if (matches.length !== 1 || status.generatedAt < snapshot.at) return "未匹配当前运行代次";
  const { timeouts, reconnect } = matches[0].dispatch;
  return `${iso(status.generatedAt)} · 调度超时 ${timeouts} · 重连尝试 ${iso(reconnect?.attemptedAt)} · 连接 ${iso(reconnect?.connectedAt)} · 最近重连调用 ${reconnect?.attemptedAt && count(reconnect.lastDurationMs) ? `${reconnect.lastDurationMs} ms` : "未评估"}（非首采恢复）`;
}

/** 历史抽查与云结果共用服务端时间界限；不得把首批或单点结果外推至全项目。 */
export async function supplements(snapshot: Observation, point: PointResult | undefined, current: () => boolean) {
  const trace: Trace = { history: [], cloud: [] };
  const end = snapshot.at;
  const start = Math.max(end - 3600000, snapshot.diagnostics?.evidence.openedAt ?? 0);
  const reads: SupplementReads = { startTs: start, endTs: end, semantics: false, cloud: false, pressure: false };
  const capabilities = await getSystemCapabilities().catch(() => null);
  if (!current()) throw new Error();
  const [historyResult, cloudResult, pressureResult] = await Promise.all([
    !point || start >= end ? "未执行" : capabilities?.history?.available === true
      ? history(snapshot, point, start, end, current, trace, reads).catch(() => "受阻：无法核实历史覆盖范围")
      : capabilities?.history?.available === false ? "历史不可用" : "历史能力未知",
    start >= end ? "未执行" : capabilities?.cloud?.monitoringAvailable === true
      ? cloud(snapshot.deviceId, start, end, trace, reads).catch(() => "受阻：上报结果读取失败")
      : capabilities?.cloud?.monitoringAvailable === false ? "云监控不可用" : "云监控能力未知",
    pressure(snapshot).then(value => { reads.pressure = true; return value; }).catch(() => "受阻：调度与重连记录不可用")
  ]);
  const facts = [["补充证据窗口", `${iso(start)} 至 ${iso(end)}，按设备与时间查阅，不能证明历史代次`],
    ["历史抽查", `${point ? reportId(point.pointId) : "未选点"} · ${historyResult}`], ["云结果对账", cloudResult], ["调度与重连", pressureResult]];
  return { facts, trace, reads: Object.freeze(reads) };
}

/** 复核云对账独立读取权限，沿用原设备的冻结时间窗。 */
export async function verifyCloudRead(deviceId: string, reads: Readonly<SupplementReads>) {
  if (!reads.cloud) return;
  const page = await reconcileCloudResults({ deviceId, startTs: reads.startTs, endTs: reads.endTs });
  if (page.readStatus !== "SUCCESS") throw new Error();
}

/** 使用原设备、原点位和原时间窗复核补充证据的读取路径，但不更新冻结结果。 */
export async function verifySupplementReads(deviceId: string, reads: Readonly<SupplementReads>) {
  const { startTs, endTs, historyPoint, semantics, pressure: hasPressure } = reads;
  await Promise.all([
    historyPoint && readHistorySlice({ deviceId, pointRef: historyPoint, comparePointRefs: [], startTs, endTs, limit: 1 }, historyPoint),
    historyPoint && semantics && getPointSemantics(deviceId, historyPoint),
    verifyCloudRead(deviceId, reads),
    hasPressure && getCollectionPressure()
  ]);
}

export const pointHeaders = ["本地设备", "点位", "状态", "依据", "要求", "人工结论", "持久修订", "配置版本", "运行代次", "诊断时间",
  "类型", "精度", "字节序", "比例", "偏移", "单位", "周期参考 ms", "原值", "工程值", "质量", "采样时间", "核对原值", "核对质量",
  "核对工程值", "核对样本时间", "现场值", "容差", "核对人", "确认时间（客户端）"];

function value(text: string | undefined) {
  return text === "true" || text === "false" ? text : scalar(text) || "不可核验";
}

function pointDetail(snapshot: Observation, row: PointResult, actor: string, input?: ReportInput) {
  const check = input?.checks.get(row.pointId);
  const owner = check?.sample.owner;
  if (check && (!owner || owner.deviceId !== snapshot.deviceId || owner.version !== snapshot.version
    || owner.revision !== snapshot.revision || owner.generation !== snapshot.runtime.generation || owner.runtimeId !== snapshot.runtimeId
    || check.sample.pointId !== row.pointId || check.actor !== actor || !count(check.confirmedAt) || !check.confirmedAt
    || compareField(check.sample, check).passed !== check.passed)) throw new Error();
  const requirement = !input ? "未指定" : input.requirements.critical.has(row.pointId) ? "关键" : "普通";
  return [snapshot.deviceId, reportId(row.pointId), row.state, reportText(row.reason) || "原因已隐藏", requirement,
    check ? (check.passed ? "一致" : "不一致") : "未执行", String(snapshot.revision), String(snapshot.version),
    String(snapshot.runtime.generation), iso(snapshot.at), reportText(row.dataType) || "未提供", scalar(row.precision) || "未指定",
    reportText(row.byteOrder) || "不可核验", scalar(row.scale) || "未知", scalar(row.offset) || "未知", reportText(row.unit) || "未提供",
    row.event ? "事件" : count(row.cadence) && row.cadence ? String(row.cadence) : "未知", value(row.raw), value(row.engineering),
    scalar(row.quality) || "未知", iso(row.sampleAt), check ? value(check.sample.raw) : "", check ? scalar(check.sample.quality) || "未知" : "",
    check ? value(check.sample.engineering) : "", check ? iso(check.sample.sampleAt) : "", check?.reference.trim() ?? "",
    check ? `${check.relative ? "相对" : "绝对"} ${check.tolerance.trim()} ${check.relative ? "%" : reportText(check.unit)}` : "",
    check ? actor : "", check ? iso(check.confirmedAt) : ""];
}

export const verdicts = ["通过", "部分通过", "失败", "受阻", "未执行", "不适用"] as const;

/** 旁查设备仅复用应采计数。没有本面板的回执、观察窗和人工记录，不能从一次正常采样推导验收通过。 */
export function freezeReport(snapshot: Observation, actor: string, extra: Awaited<ReturnType<typeof supplements>>, input?: ReportInput) {
  const { deviceId, diagnostics, scope, runtime } = snapshot;
  if (input && (input.snapshot !== snapshot || !input.result || (input.operation && input.operation.deviceId !== deviceId)
    || (input.receipt && input.receipt.deviceId !== deviceId))) throw new Error();
  const result = input?.result ?? assess(snapshot, { critical: new Set(), seconds: 0, percent: 100, manual: false }, new Map(), 0, "未执行持续观察");
  const { expected, good, failed, waiting, unknown } = result;
  const verdict = input ? verdicts.find(label => label === result.verdict) : snapshot.status ? "受阻" : !expected ? "不适用"
    : failed && !good ? "失败" : "未执行";
  if (!verdict) throw new Error();
  const reason = input ? result.reason : snapshot.status || (!expected ? "没有应采点" : "仅当次旁查，未关联启动回执或稳定观察");
  const { receipt, operation, requirements } = input ?? {};
  const request = operation ?? receipt?.startOperation;
  const first = diagnostics?.evidence.first;
  const worst = diagnostics?.worstPoint;
  const checked = input ? [...input.requirements.critical].filter(id => input.checks.has(id)) : [];
  const facts = [
    ["本地设备", reportId(deviceId)], ["目录归属", `${reportText(scope.path) || "名称已隐藏"} · ${scope.groupId || "未分组"}`],
    ["配置快照", `${reportText(snapshot.protocol)} · 修订 ${snapshot.revision} · 配置版本 ${snapshot.version} · ${snapshot.rows.length} 点`],
    ["保存凭证", receipt ? `修订 ${scalar(receipt.persistedRevision)} · 版本 ${scalar(receipt.configVersion)} · ${reportText(receipt.startStatus)}` : "未提供"],
    ["启停回执", request ? `${reportText(request.operationId)} · ${iso(request.acceptedAt)}` : "未关联；仅可查阅"],
    ["本代启动归属", reportText(diagnostics?.evidence.start?.operation?.operationId) || "未核实"],
    ["运行证据", `${reportId(snapshot.runtimeId)} · 代次 ${runtime.generation} · ${iso(snapshot.at)} · ${reportText(runtime.phase) || "未知"} · ${runtime.connected ? "已连接" : "未连接"} · 协议 ${reportText(runtime.protocol) || "未知"}`],
    ["本代首采", first ? `${reportId(first.pointId)} · ${iso(first.sampleAt)} · 流水线接收 ${iso(first.pipelineReceivedAt)} · 核心提交 ${iso(first.committedAt)}` : "未核实"],
    ["首采时间依据", reportText(first?.timeNote) || reportText(first?.timeSource) || "来源未核实"],
    ["接入结论", `${verdict} · ${reason}`],
    ["实时质量", `应采 ${expected} · 正常 ${good} · 失败 ${failed} · 等待事件 ${waiting} · 未评估 ${unknown}`],
    ["观察要求", requirements && input ? `正常 ≥ ${requirements.percent}% · ${input.rounds} 轮，连续 ${input.elapsed}/${requirements.seconds} 秒` : "未执行"],
    ["关键参考核对", requirements && input ? `关键 ${requirements.critical.size} 点${requirements.manual ? "，须人工确认" : ""} · 已核 ${checked.length} · 不一致 ${checked.filter(id => !input.checks.get(id)?.passed).length}` : "未取得人工证据"],
    ["恢复观测", input?.recovery == null ? "未观测到完整故障恢复" : `最近故障至全点恢复约 ${input.recovery} ms（客户端抽样）`],
    ["周期诊断", worst && snapshot.rows.some(row => row.pointId === worst.pointId)
      ? `最差点 ${reportId(worst.pointId)} · 自 ${iso(worst.fromAt)} · 计划 ${scalar(worst.effectiveMs) || "未知"} ms · 实际起读 P95 ${scalar(worst.startP95Ms) || "未知"} ms · 有效间隔 P95 ${scalar(worst.validP95Ms) || "未知"} ms${diagnostics?.cadenceIncomplete ? " · 观测不完整" : ""}` : "未评估"],
    ...extra.facts
  ];
  return { deviceId, verdict, facts, trace: extra.trace, expected, good, failed, waiting, unknown,
    rows: snapshot.rows.map(row => pointDetail(snapshot, row, actor, input)) };
}
