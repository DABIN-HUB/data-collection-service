import type { ThreadPoolSnapshot } from "@/types/monitor";
import { requestRaw } from "./http";

import type { AcquisitionEvidence } from "@/types/device";
export type { AcquisitionEvidence, AcquisitionSample } from "@/types/device";

export interface StageTiming {
  stage: "DISPATCH" | "CONNECT" | "READ" | "CONVERT" | "QUALITY" | "CACHE" | "STREAM" | "HISTORY" | "REPORT" | "STORE" | "SEND" | "ACK";
  requests: number;
  inFlight: number;
  completed: number;
  failed: number;
  rejected: number;
  cancelled: number;
  samples: number;
  p50Ms?: number | null;
  p95Ms?: number | null;
  queueP95Ms?: number | null;
  latestMs?: number | null;
  latestAt?: number | null;
  latestOutcome?: "COMPLETED" | "FAILED" | "REJECTED" | "CANCELLED" | null;
}

export interface PollingCadence {
  pointId: string;
  configuredMs: number;
  effectiveMs: number;
  fromAt: number;
  expected: number;
  executed: number;
  overdue: number;
  consecutiveFailures: number;
  intervalSamples: number;
  validSamples: number;
  startP95Ms?: number | null;
  validP95Ms?: number | null;
  startGapMs?: number | null;
  validGapMs?: number | null;
  compliancePct?: number | null;
}

export interface AcquisitionDevice {
  deviceId: string;
  protocolType?: string | null;
  generation: number;
  configVersion: number;
  evidence: AcquisitionEvidence;
  stages: StageTiming[];
  periodicPoints: number;
  evaluatedPoints: number;
  latePoints: number;
  worstPoint?: PollingCadence | null;
  cadenceIncomplete: boolean;
  /** 本代应采点有效核心提交累计次数，含轮询和推送。 */
  validSampleCount?: number | null;
  /** 本代采集器显式调用驱动读取的累计次数；缺测不表示零。 */
  driverReadRequestCount?: number | null;
}

export interface QualityObservation {
  minutes: number;
  observations: number;
  fromAt?: number | null;
  throughAt?: number | null;
  expected: number;
  valid: number;
  failed: number;
  stale: number;
  readFailed: number;
  processFailed: number;
  unassessed: number;
  lastValidAt?: number | null;
}

interface QualityReport {
  generation: number;
  configVersion: number;
  current: QualityObservation;
  windows: QualityObservation[];
}

export interface AcquisitionDetail {
  quality?: Record<string, QualityReport>;
  acquisition: {
    runtimeId: string;
    enabled: boolean;
    generatedAt: number;
    stageWindowSize: number;
    intervalWindowSize: number;
    devices: AcquisitionDevice[];
  };
  executors?: Record<string, ThreadPoolSnapshot> | null;
}

/** 原始只读响应。缺少窗口或代次不一致时拒绝拼接首采证据。 */
export async function getAcquisitionDiagnostics(): Promise<AcquisitionDetail> {
  const detail = await requestRaw<AcquisitionDetail>({ url: "/api/monitor/acquisition", method: "GET" });
  const data = detail?.acquisition;
  if (typeof data?.enabled !== "boolean" || !data.runtimeId || !Number.isSafeInteger(data.generatedAt)
    || !Array.isArray(data.devices) || data.devices.some(row => !row?.deviceId || !Array.isArray(row.stages)
      || !Number.isSafeInteger(row.generation) || row.generation <= 0 || row.evidence?.runtimeId !== data.runtimeId
      || row.evidence.generation !== row.generation || !Number.isSafeInteger(row.configVersion))) {
    throw new Error("无法核实采集窗口与本次运行代次");
  }
  if (new Set(data.devices.map(row => row.deviceId)).size !== data.devices.length) {
    throw new Error("设备诊断身份重复");
  }
  return detail;
}
