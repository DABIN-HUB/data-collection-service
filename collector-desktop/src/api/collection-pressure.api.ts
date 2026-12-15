import { requestRaw } from "./http";

const lanes = ["ENTRY", "CACHE", "STREAM", "HISTORY", "REPORT", "REPLAY"] as const;
export type PressureLane = typeof lanes[number];

interface Impact {
  deviceId?: string | null;
  pointId?: string | null;
  generation?: number | null;
  sampleAt: number;
  at: number;
  reason: string;
}

export interface StagePressure {
  stage: PressureLane;
  queued: number;
  active: number;
  capacity: number;
  compensating: number;
  rejected: number;
  failed: number;
  compensated: number;
  uncompensated: number;
  paused: number;
  shutdown: number;
  latest?: Impact | null;
}

interface Recovery {
  failures: number;
  nextRetryAt: number;
  attemptedAt: number;
  connectedAt: number;
}

export interface DevicePressure {
  dispatch: {
    deviceId: string;
    generation: number;
    busy: boolean;
    elapsedMs: number;
    waiting: number;
    yields: number;
    timeouts: number;
    lastDurationMs: number;
    lastLimitAt: number;
    reason?: string | null;
    lastValidAt: number;
    recovery?: { pointId: string; detectedAt: number; recoveredAt: number; durationMs: number } | null;
    reconnect?: (Recovery & { active: boolean; lastDurationMs: number; reason?: string | null }) | null;
  };
  heartbeat?: (Recovery & { reconnecting: boolean }) | null;
}

interface IngressPressure {
  enabled: boolean;
  queued: number;
  capacity: number;
  redisLimit: number;
  dropped: number;
  isolated: number;
  retained: number;
  unconfirmed: number;
  stopping: boolean;
}

export interface CollectionPressure {
  ingress?: IngressPressure | null;
  generatedAt: number;
  devices: DevicePressure[];
  stages: StagePressure[];
}

function counts(...values: number[]) {
  return values.every(value => Number.isSafeInteger(value) && value >= 0);
}

function recoveryValid(row: Recovery) {
  return counts(row.failures, row.nextRetryAt, row.attemptedAt, row.connectedAt);
}

export async function getCollectionPressure(): Promise<CollectionPressure> {
  const data = await requestRaw<CollectionPressure>({ method: "GET", url: "/api/monitor/collection-pressure" });
  if (!data?.generatedAt || !counts(data.generatedAt) || !Array.isArray(data.devices)
    || (data.ingress != null && (typeof data.ingress.enabled !== "boolean" || typeof data.ingress.stopping !== "boolean"
      || !counts(data.ingress.queued, data.ingress.capacity, data.ingress.redisLimit, data.ingress.dropped,
        data.ingress.isolated, data.ingress.retained, data.ingress.unconfirmed)
      || data.ingress.capacity < 1 || data.ingress.queued > data.ingress.capacity || data.ingress.redisLimit < 1))
    || !Array.isArray(data.stages) || data.stages.length !== lanes.length
    || !lanes.every(lane => data.stages.some(row => row?.stage === lane))
    || data.stages.some(row => !counts(row.compensating, row.rejected, row.failed, row.compensated,
      row.uncompensated, row.paused, row.shutdown) || ![row.queued, row.active, row.capacity].every(
      value => Number.isSafeInteger(value) && value >= -1)
      || (row.latest && (!row.latest.reason || !counts(row.latest.at))))
    || data.devices.some(row => {
      const d = row?.dispatch;
      const recovery = d?.recovery;
      return !d?.deviceId || !d.generation || typeof d.busy !== "boolean" || !Number.isSafeInteger(d.lastDurationMs)
        || !counts(d.generation, d.elapsedMs, d.waiting, d.yields, d.timeouts, d.lastLimitAt, d.lastValidAt)
        || (recovery != null && (typeof recovery.pointId !== "string" || !recovery.pointId.trim()
          || !counts(recovery.detectedAt, recovery.recoveredAt, recovery.durationMs)
          || !recovery.detectedAt || !recovery.recoveredAt || !d.lastValidAt))
        || (d.reconnect && (!recoveryValid(d.reconnect) || typeof d.reconnect.active !== "boolean"))
        || (row.heartbeat && (!recoveryValid(row.heartbeat) || typeof row.heartbeat.reconnecting !== "boolean"));
    })) {
    throw new Error("未能核实压力快照");
  }
  return data;
}
