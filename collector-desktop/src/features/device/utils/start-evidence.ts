import type { AcquisitionEvidence, DeviceRuntimeSnapshot, StartOperation } from "@/types/device";

function positive(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

/** 只保存服务创建的标识和受理时间，不把配置响应或实时快照整体传给父页。 */
export function startIdentity(deviceId: string, operation?: StartOperation | null): Readonly<StartOperation> | undefined {
  if (!operation || operation.deviceId !== deviceId || !positive(operation.acceptedAt)
    || typeof operation.operationId !== "string" || !/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(operation.operationId)) return;
  return Object.freeze({ deviceId, operationId: operation.operationId, acceptedAt: operation.acceptedAt });
}

/** 时间来源仅限服务端已声明的枚举；入口回填不能独立证明源样本的新鲜度。 */
function comparableSource(source: unknown) {
  return source === "COLLECTOR_READ" || source === "COLLECTOR_PUSH" || source === "UPSTREAM" || source === "COLLECTION_METADATA";
}

/** 同一后端窗口：核实同一次核心提交和接收证据，不使用浏览器时间。 */
export function sameFirst(runtime: DeviceRuntimeSnapshot, evidence?: AcquisitionEvidence | null) {
  const live = runtime.acquisitionEvidence;
  const sample = evidence?.first;
  return !!live && !!evidence && !!live.runtimeId && live.runtimeId === evidence.runtimeId
    && positive(runtime.generation) && live.generation === runtime.generation && live.generation === evidence.generation
    && positive(live.openedAt) && live.openedAt === evidence.openedAt && !!sample && !!sample.pointId
    && live.first?.pointId === sample.pointId && positive(sample.sampleAt) && sample.sampleAt >= live.openedAt
    && sample.sampleAt === runtime.firstSampleAt && live.first.sampleAt === sample.sampleAt
    && positive(sample.committedAt) && sample.committedAt >= sample.sampleAt && live.first.committedAt === sample.committedAt
    && comparableSource(sample.timeSource) && sample.timeSource === live.first.timeSource
    && positive(sample.pipelineReceivedAt) && live.first.pipelineReceivedAt === sample.pipelineReceivedAt
    && sample.pipelineReceivedAt >= sample.sampleAt && sample.pipelineReceivedAt <= sample.committedAt
    && (sample.origin === "PUSH" || sample.origin === "POLLING") && sample.origin === live.first.origin;
}

/** 不比较浏览器时钟。重复启动或自动重启不会继承先前操作对本代首采的所有权。 */
export function ownsStart(request: StartOperation, runtime: DeviceRuntimeSnapshot, version: number, revision: number,
  evidence: AcquisitionEvidence | null | undefined = runtime.acquisitionEvidence) {
  const start = evidence?.start;
  const live = runtime.acquisitionEvidence;
  const recorded = startIdentity(runtime.deviceId, start?.operation);
  return !!recorded && !!live?.start && !!start && runtime.running === true && runtime.desiredState === "RUNNING"
    && live.runtimeId === evidence?.runtimeId && !!live.runtimeId && live.generation === runtime.generation
    && positive(runtime.generation) && evidence?.generation === runtime.generation && live.openedAt === evidence.openedAt
    && positive(live.openedAt) && recorded.acceptedAt <= live.openedAt && recorded.acceptedAt === request.acceptedAt
    && request.deviceId === recorded.deviceId && request.operationId === recorded.operationId
    && live.start.operation?.operationId === recorded.operationId && live.start.operation.deviceId === recorded.deviceId
    && live.start.operation.acceptedAt === recorded.acceptedAt && typeof start.incarnation === "string"
    && !!start.incarnation.trim() && live.start.incarnation === start.incarnation
    && positive(version) && version === runtime.configVersion && version === start.configVersion && version === live.start.configVersion
    && Number.isSafeInteger(revision) && revision >= 0 && revision === start.persistedRevision && revision === live.start.persistedRevision;
}
