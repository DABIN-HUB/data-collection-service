import { observe, type Observation } from "./device-observation";
import { freezeReport, pointHeaders, supplements, verdicts, type ReportInput } from "./device-report";
import { verifyActor, type Report } from "./evidence";
import { matchesMember, MAX_DEVICES, MAX_POINTS, readReportScope, reportCandidate, reportId, reportText,
  sameScope, scenes, type ReportScope } from "./report-scope";

type DeviceReport = ReturnType<typeof freezeReport>;
export interface DeliveryReport extends Report {
  devices: Omit<DeviceReport, "rows">[];
}

/** 归属串仅供面板内精确比对，不属于可预览或输出的报告。 */
export interface FrozenDelivery {
  report: DeliveryReport;
  scope: ReportScope;
  build: string;
  bindings: ReadonlyMap<string, string>;
}

export function isDelivery(report: Report): report is DeliveryReport {
  return "devices" in report && Array.isArray(report.devices);
}

function seal<T extends object>(target: T): T {
  for (const value of Object.values(target)) {
    if (value && typeof value === "object" && !Object.isFrozen(value)) seal(value);
  }
  return Object.freeze(target);
}

function assemble(scope: ReportScope, actor: string, hardware: string, scene: string, build: string, results: DeviceReport[]): DeliveryReport {
  const rows: string[][] = [];
  const devices = results.map(({ rows: points, ...device }) => {
    for (const row of points) rows.push(row);
    return device;
  });
  const sum = (key: "expected" | "good" | "failed" | "waiting" | "unknown") => devices.reduce((n, item) => n + item[key], 0);
  const totals = verdicts.map(label => `${label} ${devices.filter(item => item.verdict === label).length}`).join(" · ");
  const facts = [
    ["项目 / 目录", `${scope.project} · 目录修订 ${scope.revision}`],
    ["确定范围", `${scope.mode === "项目" ? "顶层项目及全部下级分组" : "仅当前设备，不代表项目全量"} · ${devices.length} 台本地设备 · 入口 ${scope.anchor}`],
    ["候选版本", build || "网页入口版本无法核实，仅供回查"],
    ["现场声明", `${scene} · ${hardware}（本次范围的人工说明，不替代实机认证）`],
    ["接入结论分布", `${totals}；不涵盖历史、云或容量，不作项目整体通过认定`],
    ["冻结全量", `配置 ${rows.length} 点 · 应采 ${sum("expected")} · 正常 ${sum("good")} · 失败 ${sum("failed")} · 等待事件 ${sum("waiting")} · 未评估 ${sum("unknown")} · 不适用 ${rows.length - sum("expected")}`],
    ["证据来源", "项目目录、本地配置、运行与采集诊断、实时点表、调度、历史与云对账。原值仅为采集端标量，并非报文。"],
    ["证据有效期", "仅代表各设备所列采样时刻和窗口，逐台读取并非同一时刻。目录、配置、候选、进程或运行代次变更后不再适用。"],
    ["核对边界", "只关联入口设备本轮观察及人工核对。其他设备无历史确认，按点位标识升序抽查首个应采点，不能外推全量。"]
  ];
  return seal({ title: scope.mode === "项目" ? "项目交付报告" : "单机交付报告", actor, generatedAt: Date.now(),
    facts, headers: [...pointHeaders], rows, devices });
}

async function confirmScope(scope: ReportScope, current: () => boolean) {
  if (!current()) throw new Error();
  const latest = await readReportScope(scope.anchor, scope.mode);
  if (!current() || !sameScope(scope, latest)) throw new Error();
}

/** 冻结结束、主动复核和每次输出都核实整个范围，绝不按筛选结果缩减权限检查。 */
export async function verifyDelivery(scope: ReportScope, bindings: ReadonlyMap<string, string>, build: string, current: () => boolean) {
  if (!current() || scope.members.length !== bindings.size) throw new Error();
  await confirmScope(scope, current);
  for (const { deviceId } of scope.members) {
    const latest = await observe(deviceId, current);
    if (!current() || !matchesMember(scope, latest) || latest.binding !== bindings.get(deviceId)) throw new Error();
  }
  await confirmScope(scope, current);
  if (!current()) throw new Error();
  const candidate = await reportCandidate();
  if (!current() || candidate !== build) throw new Error();
}

function historyPoint(snapshot: Observation, selected?: string) {
  const eligible = snapshot.rows.filter(row => row.state !== "不适用");
  if (selected === undefined) return eligible.sort((a, b) => a.pointId < b.pointId ? -1 : a.pointId > b.pointId ? 1 : 0)[0];
  if (!selected) return;
  const point = eligible.find(row => row.pointId === selected);
  if (!point) throw new Error();
  return point;
}

export async function freezeDelivery(input: ReportInput, scope: ReportScope, actor: string, hardware: string,
  scene: string, selected: string, current: () => boolean): Promise<FrozenDelivery> {
  const anchor = input.snapshot;
  if (!anchor || !input.result || scope.anchor !== anchor.deviceId || !matchesMember(scope, anchor) || !scenes.includes(scene)
    || !hardware || hardware !== reportText(hardware) || scope.members.length > MAX_DEVICES || !current()) throw new Error();
  await verifyActor(reportId(actor), current);
  await confirmScope(scope, current);
  const build = await reportCandidate();
  const results: DeviceReport[] = [];
  const bindings = new Map<string, string>();
  let points = 0;
  // 串行读取，任一归属未证实则整份停止，不能静默丢设备或拿其他设备的证据补齐。
  for (const { deviceId } of scope.members) {
    if (!current()) throw new Error();
    const primary = deviceId === scope.anchor;
    const snapshot = primary ? anchor : await observe(deviceId, current);
    points += snapshot.rows.length;
    if (!current() || snapshot.deviceId !== deviceId || !matchesMember(scope, snapshot) || points > MAX_POINTS
      || snapshot.runtimeId !== anchor.runtimeId || snapshot.runtime.runtimeStartedAt !== anchor.runtime.runtimeStartedAt) throw new Error();
    const point = historyPoint(snapshot, primary ? selected : undefined);
    if (point) reportId(point.pointId);
    const extra = await supplements(snapshot, point, current);
    if (!current()) throw new Error();
    results.push(freezeReport(snapshot, actor, extra, primary ? input : undefined));
    bindings.set(deviceId, snapshot.binding);
  }
  await verifyDelivery(scope, bindings, build, current);
  await verifyActor(actor, current);
  if (!current()) throw new Error();
  return { scope, bindings, build, report: assemble(scope, actor, hardware, scene, build, results) };
}
