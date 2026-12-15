import { requestApiData } from "./http";

type Measurement = number | null | undefined;

export interface HistoryQueue {
  pending?: Measurement;
  capacity: number;
  oldestAt?: Measurement;
  firstEvent?: Measurement;
  lastEvent?: Measurement;
  incoming: number;
  outgoing: number;
  recovered: number;
  exhaustionSeconds?: Measurement;
}

export interface HistoryEvidenceScope {
  deviceId: string;
  pointId: string;
  rows: number;
  firstEvent: number;
  lastEvent: number;
}

export interface HistoryRecovery {
  enabled: boolean;
  tier: "NORMAL" | "IMPORTANT" | "STRICT";
  sampledAt: number;
  memory: HistoryQueue;
  memoryCharacters: number;
  memoryCharacterLimit: number;
  redis: HistoryQueue;
  processing?: Measurement;
  isolated?: Measurement;
  isolationCapacity: number;
  redisSampledAt: number;
  pressurePauses: number;
  liveUtilization?: Measurement;
  disk: {
    state: "DISABLED" | "READY" | "FULL" | "BLOCKED" | "TARGET_MISMATCH" | "CORRUPT";
    maxBytes: number;
    usedBytes?: Measurement;
    remainingBytes?: Measurement;
    pending?: Measurement;
    confirmed?: Measurement;
    checkpoint?: Measurement;
    offset?: Measurement;
    unknownSince?: Measurement;
    unknownUntil?: Measurement;
    exhaustionSeconds?: Measurement;
    flow: HistoryQueue;
  };
  untracedDiskRows?: Measurement;
  evidence: Array<{
    kind: "DROPPED" | "UNKNOWN" | "RECOVERED" | "PRESSURE";
    reason: string;
    rows: number;
    firstEvent?: Measurement;
    lastEvent?: Measurement;
    lastSeen: number;
    scopes?: HistoryEvidenceScope[];
    unscopedRows?: number;
  }>;
}

const count = (value: Measurement): value is number => value != null && Number.isSafeInteger(value) && value >= 0;
const timestamp = (value: Measurement): value is number => count(value) && value > 0 && Number.isFinite(new Date(value).getTime());
const identity = (value: string) => typeof value === "string" && value.length <= 128 && value.trim().length > 0;

/** 只接受有界且能与原因汇总对齐的原始身份。旧版汇总不能反推点位。 */
function validEvidence(item: HistoryRecovery["evidence"][number]) {
  if (!item || !["UNKNOWN", "RECOVERED", "DROPPED", "PRESSURE"].includes(item.kind)
    || typeof item.reason !== "string" || !/^[A-Z_]{1,64}$/.test(item.reason)
    || !count(item.rows) || !item.rows || !timestamp(item.lastSeen)) return false;
  const { firstEvent, lastEvent, scopes, unscopedRows } = item;
  if ((firstEvent != null || lastEvent != null)
    && (!timestamp(firstEvent) || !timestamp(lastEvent) || firstEvent > lastEvent)) return false;
  if (scopes === undefined && unscopedRows === undefined) return true;
  if (!Array.isArray(scopes) || scopes.length > 16 || !count(unscopedRows)) return false;
  let total = unscopedRows;
  const seen = new Set<string>();
  for (const scope of scopes) {
    if (!scope || !identity(scope.deviceId) || !identity(scope.pointId) || !count(scope.rows) || !scope.rows
      || firstEvent == null || lastEvent == null || !timestamp(scope.firstEvent) || !timestamp(scope.lastEvent)
      || scope.firstEvent > scope.lastEvent || scope.firstEvent < firstEvent || scope.lastEvent > lastEvent) return false;
    const key = JSON.stringify([scope.deviceId, scope.pointId]);
    if (seen.has(key)) return false;
    seen.add(key);
    total += scope.rows;
  }
  return total === item.rows;
}

export async function getHistoryBuffer(): Promise<HistoryRecovery | null> {
  const result = await requestApiData<{ historyEnabled: boolean; buffer?: HistoryRecovery | null }>({
    url: "/api/monitor/history-buffer", method: "GET"
  });
  if (result?.historyEnabled === false) return null;
  const data = result?.buffer;
  if (result?.historyEnabled !== true || !data || typeof data.enabled !== "boolean" || !data.memory
    || !data.redis || !data.disk?.flow || !timestamp(data.sampledAt) || !Array.isArray(data.evidence)
    || data.evidence.length > 64 || !data.evidence.every(validEvidence)
    || new Set(data.evidence.map(item => item.reason)).size !== data.evidence.length
    || (data.untracedDiskRows != null && !count(data.untracedDiskRows))
    || !["NORMAL", "IMPORTANT", "STRICT"].includes(data.tier)
    || !["DISABLED", "READY", "FULL", "BLOCKED", "TARGET_MISMATCH", "CORRUPT"].includes(data.disk.state)) {
    throw new Error("历史缓冲指标不完整");
  }
  return data;
}
