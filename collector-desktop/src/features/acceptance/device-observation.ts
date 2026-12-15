import { getAcquisitionDiagnostics, type AcquisitionDevice } from "@/api/acquisition-diagnostics.api";
import { getDeviceConfigBundle } from "@/api/config.api";
import { getDeviceRealtimeData } from "@/api/data.api";
import { getDeviceRuntimeSnapshot } from "@/api/device.api";
import { verifyPointIdentities } from "@/features/point/utils/point-readback";
import type { DeviceRuntimeSnapshot, DeviceOperationResponse, StartOperation } from "@/types/device";
import type { DataPoint } from "@/types/point";
import type { PointRealtimePayload } from "@/types/monitor";
import { count, readScope, validId } from "./evidence";
import { scalar, type FieldCheck, type FieldSample } from "./field-check";
import { ownsStart, sameFirst, startIdentity } from "@/features/device/utils/start-evidence";

export interface PointResult extends FieldSample {
  state: "正常" | "失败" | "未评估" | "等待事件" | "不适用";
  reason: string;
  cadence?: number;
  event: boolean;
  quality?: number;
}
export interface Requirements { seconds: number; percent: number; critical: ReadonlySet<string>; manual: boolean }
export interface Observation {
  deviceId: string;
  scope: Awaited<ReturnType<typeof readScope>>;
  revision: number;
  version: number;
  protocol: string;
  runtimeId: string;
  runtime: DeviceRuntimeSnapshot;
  diagnostics?: AcquisitionDevice;
  at: number;
  binding: string;
  status: string;
  rows: PointResult[];
}

function definition(point: DataPoint) {
  return [point.address, point.dataType, point.precision, point.scalingFactor, point.offset, point.unit, point.status, point.readWrite,
    point.collectionMode, point.unitId, point.commonAddress, point.additionalConfig?.byteOrder, point.additionalConfig?.driverDataType];
}

function pointResult(point: DataPoint, sample: PointRealtimePayload | undefined, byteOrder: unknown, active: boolean): PointResult {
  // 以服务实际计划为准；配置为订阅但已降级为轮询时不能豁免新样本要求。
  const event = sample?.acquisitionMode === "EVENT";
  const order = point.additionalConfig?.byteOrder ?? byteOrder;
  const row: PointResult = { pointId: point.pointId!, address: point.address ?? "", dataType: point.dataType ?? "",
    byteOrder: typeof order === "string" ? order : "", precision: point.precision, scale: point.scalingFactor, offset: point.offset, unit: point.unit ?? "",
    // 兼容接口的 rawValue 可能只是质量处理器的输入，不能当作转换前的原值。
    sampleAt: sample?.lastSuccessfulCollectionAt, raw: scalar(sample?.metadata?.collectorRawValue), engineering: scalar(sample?.value),
    quality: typeof sample?.quality === "number" ? sample.quality : undefined, event, cadence: sample?.currentCollectionInterval ?? point.baseCollectionInterval,
    usable: false, state: "未评估", reason: "本代无有效样本" };
  const writeOnly = point.readWrite?.toUpperCase() === "W";
  if (point.status !== 1 || writeOnly) return { ...row, state: "不适用", reason: writeOnly ? "只写" : "未启用" };
  if (!active) return row;
  if (!sample) return { ...row, reason: "实时清单缺行" };
  if (event && !sample.lastValueAt && sample.realtimeStatus === "WAITING" && !sample.failureType
    && !sample.stale && sample.processSuccess !== false) {
    return { ...row, state: "等待事件", reason: "未收到事件" };
  }
  if (sample.stale === true || sample.qualityAcceptable === false || sample.processSuccess === false || sample.failureType) {
    return { ...row, state: "失败", reason: sample.stale ? "已过期" : sample.failureType || "质量或处理未通过" };
  }
  if (sample.realtimeStatus === "GOOD" && !["EVENT", "HYBRID", "POLLING"].includes(sample.acquisitionMode ?? "")) {
    return { ...row, reason: "本代采集方式未核实，请核对运行诊断" };
  }
  if (sample.realtimeStatus === "GOOD" && sample.qualityAvailable === true && sample.qualityAcceptable === true
    && sample.processSuccess === true && sample.stale === false && sample.hasCachedValue === true && sample.value != null
    && count(row.sampleAt) && row.sampleAt > 0 && row.sampleAt === sample.lastValueAt && sample.skipped !== true) {
    return { ...row, state: "正常", reason: "本代有效", usable: !!row.engineering };
  }
  if (sample.realtimeStatus && !["GOOD", "UNASSESSED", "CONNECTING", "NO_VALUE", "WAITING"].includes(sample.realtimeStatus)) {
    return { ...row, state: "失败", reason: sample.realtimeStatus };
  }
  return row;
}

function sameRun(a: DeviceRuntimeSnapshot, b: DeviceRuntimeSnapshot) {
  return a.deviceId === b.deviceId && a.generation === b.generation && a.runtimeStartedAt === b.runtimeStartedAt
    && a.acquisitionEvidence?.runtimeId === b.acquisitionEvidence?.runtimeId
    && a.acquisitionEvidence?.openedAt === b.acquisitionEvidence?.openedAt
    && a.acquisitionEvidence?.start?.operation?.operationId === b.acquisitionEvidence?.start?.operation?.operationId
    && a.configVersion === b.configVersion && a.startedAt === b.startedAt && a.running === b.running;
}

/** 前后夹读运行代次；只取授权的本地配置。采样值来自实时处理结果，不向配置回写。 */
export async function observe(deviceId: string, current: () => boolean): Promise<Observation> {
  if (!validId(deviceId) || !current()) throw new Error();
  const [scope, before] = await Promise.all([readScope(deviceId), getDeviceRuntimeSnapshot(deviceId)]);
  if (!current() || before.deviceId !== deviceId) throw new Error();
  const [bundle, detail] = await Promise.all([getDeviceConfigBundle(deviceId), getAcquisitionDiagnostics()]);
  const { configVersion: version, persistedRevision: revision, points, connection, device } = bundle;
  if (!current() || bundle.deviceId !== deviceId || bundle.configSource !== "local" || bundle.temporaryConfig !== true
    || (device?.id ?? device?.deviceId) !== deviceId || (connection?.deviceId && connection.deviceId !== deviceId)
    || !count(version) || !count(revision) || !Array.isArray(points) || !device?.protocolType) throw new Error();
  verifyPointIdentities(points, deviceId);
  const { generatedAt: at, runtimeId, enabled, devices } = detail.acquisition;
  const diagnostics = devices.find(item => item.deviceId === deviceId);
  const matches = !!diagnostics && diagnostics.generation === before.generation && diagnostics.configVersion === version && before.configVersion === version;
  const live = before.running && matches && points.length ? await getDeviceRealtimeData(deviceId) : null;
  if (!current()) throw new Error();
  const runtime = await getDeviceRuntimeSnapshot(deviceId);
  if (!current() || !sameRun(before, runtime) || !count(runtime.runtimeStartedAt) || !runtime.runtimeStartedAt
    || !count(runtime.generation) || !count(at) || !at || typeof runtime.running !== "boolean" || typeof runtime.connected !== "boolean") throw new Error();
  const first = matches ? diagnostics?.evidence.first : undefined;
  if (first && (!count(first.sampleAt) || !first.sampleAt || !count(first.committedAt) || !first.committedAt
    || !points.some(point => point.pointId === first.pointId))) throw new Error();
  const status = runtime.phase === "FAILED" ? "启动或采集失败" : runtime.starting ? "启动中" : runtime.running !== true ? "已停止"
    : runtime.configVersion !== version ? "配置待生效" : !enabled ? "采集诊断未启用" : !matches ? "代次证据不足"
      : first?.timeSource === "INGRESS_FALLBACK" ? "首采采用入口回填时间，无法核实源样本新鲜度"
      : first && !sameFirst(runtime, diagnostics?.evidence) ? "本代首次核心提交证据不一致"
        : !runtime.connected ? "尚未连接" : live && live.status !== "success" ? "实时读取失败" : "";
  const values = live?.status === "success" ? live.data : undefined;
  if (live?.status === "success" && (live.deviceId !== deviceId || !values || Array.isArray(values)
    || !count(live.dataCount) || Object.keys(values).length !== live.dataCount || live.dataCount > points.length)) throw new Error();
  const owner = Object.freeze({ deviceId, revision, version, runtimeId, generation: runtime.generation });
  const rows = points.map(point => {
    const key = point.pointId!;
    const sample = values && Object.hasOwn(values, key) ? values[key] : undefined;
    if (sample && (sample.deviceId !== deviceId || sample.pointId !== key || JSON.stringify(definition(point)) !== JSON.stringify(definition(sample)))) throw new Error();
    const result = pointResult(point, sample, connection?.byteOrder ?? connection?.extJson?.byteOrder, !status);
    if (result.state === "正常" && !diagnostics?.evidence.first) {
      result.usable = false;
      result.state = "未评估";
      result.reason = "首采归属未确认";
    }
    return Object.freeze({ ...result, owner });
  });
  const binding = JSON.stringify([scope, version, revision, runtimeId, runtime.runtimeStartedAt, runtime.generation, runtime.startedAt, runtime.running,
    runtime.acquisitionEvidence?.openedAt, runtime.acquisitionEvidence?.start?.operation?.operationId,
    runtime.acquisitionEvidence?.start?.incarnation,
    device.protocolType, rows.map((row, index) => [row.pointId, row.byteOrder, ...definition(points[index])])]);
  return { deviceId, scope, revision, version, runtimeId, runtime, diagnostics: matches ? diagnostics : undefined,
    protocol: device.protocolType, binding, status, at, rows };
}

export function operationStatus(snapshot: Observation, operation?: DeviceOperationResponse, saved?: StartOperation) {
  if (operation && (operation.accepted !== true || !["START", "START_LOCAL"].includes(operation.action))) {
    return operation.action === "STOP" ? "已收到停采操作，请核对当前运行状态" : "未确认启动受理";
  }
  const request = startIdentity(snapshot.deviceId, operation ?? saved);
  if (!request) return "未关联新启动回执，仅可查阅；请核对原操作，不要重复启动";
  const run = operation?.runtime;
  if (run && (run.deviceId !== snapshot.deviceId || run.runtimeStartedAt !== snapshot.runtime.runtimeStartedAt
    || run.generation !== snapshot.runtime.generation || run.configVersion !== snapshot.version)) return "原启动已被替代或配置尚未生效";
  if (snapshot.status) return snapshot.status;
  const evidence = snapshot.diagnostics?.evidence;
  if (!evidence || snapshot.runtimeId !== evidence.runtimeId || !ownsStart(request, snapshot.runtime, snapshot.version, snapshot.revision, evidence)) {
    return "当前窗口不属于该启动，或应用修订未确认；请核对原回执和诊断";
  }
  return "";
}

export function assess(snapshot: Observation, requirements: Requirements, checks: ReadonlyMap<string, FieldCheck>, elapsed: number, blocked: string, waitingUpdate = false) {
  const rows = snapshot.rows.filter(row => row.state !== "不适用");
  const good = rows.filter(row => row.state === "正常").length;
  const waiting = rows.filter(row => row.state === "等待事件").length;
  const failed = rows.filter(row => row.state === "失败").length;
  const critical = rows.filter(row => requirements.critical.has(row.pointId));
  const expected = rows.length;
  const issue = blocked || snapshot.status;
  const first = snapshot.diagnostics?.evidence.first;
  const rejected = critical.some(row => row.state === "失败" || checks.get(row.pointId)?.passed === false);
  const mismatch = rows.some(row => checks.get(row.pointId)?.passed === false);
  const missing = critical.length !== requirements.critical.size || critical.some(row => row.state !== "正常"
    || (requirements.manual && !checks.get(row.pointId)?.passed));
  const eligible = !issue && !mismatch && !!first && sameFirst(snapshot.runtime, snapshot.diagnostics?.evidence) && snapshot.runtime.protocol === "READY" && snapshot.runtime.running === true
    && !snapshot.runtime.reconnecting && expected > 0 && !rejected && !missing && good > 0
    && good * 100 >= requirements.percent * expected;
  const verdict = issue ? "受阻" : !expected ? "不适用" : rejected || (failed && !good) ? "失败" : !first ? "未执行"
    : !eligible || waitingUpdate || elapsed < requirements.seconds || good !== expected ? "部分通过" : "通过";
  const reason = issue || (!expected ? "没有应采点" : rejected ? "关键点未通过" : !first ? "等待本代首采"
    : mismatch ? "存在现场核对不一致的点位" : missing ? "关键点或人工确认不完整" : snapshot.runtime.protocol !== "READY" ? "协议尚未就绪" : !eligible ? "质量未达标或正在恢复"
      : waitingUpdate ? "仍有轮询点的采样时间未推进，等待新样本" : elapsed < requirements.seconds ? "稳定观察时间不足"
        : good < expected ? "达到设定比例，仍有未通过点" : "本窗口达到设定要求");
  return { expected, good, failed, waiting, unknown: expected - good - failed - waiting, eligible, verdict, reason };
}
