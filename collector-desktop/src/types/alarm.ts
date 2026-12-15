export type AlarmLifecycleState = "ACTIVE" | "ACKED" | "RECOVERED";

export interface AlarmLifecycleItem {
  alarmId: string;
  deviceId?: string;
  deviceName?: string;
  pointId?: string;
  pointCode?: string;
  ruleId?: string;
  ruleName?: string;
  level?: string;
  message?: string;
  lifecycleState: AlarmLifecycleState;
  acknowledged: boolean;
  qualityUnknown: boolean;
  suppressed: boolean;
  lastSampleAt?: number;
  recoverySince?: number;
  canMaintain: boolean;
  delivery?: "DIRECT" | "AGGREGATED" | "SUPPRESSED" | "SUMMARY";
  acknowledgedAt?: number;
  acknowledgedBy?: string;
  acknowledgementNote?: string;
  stateWriteRisk?: "MEMORY_ONLY" | "PENDING" | "UNKNOWN" | null;
  startedAt?: number;
  occurredAt?: number;
  lastOccurredAt?: number;
  recoveredAt?: number;
  durationMillis?: number;
  value?: unknown;
  unit?: string;
}

export interface AlarmLifecycleResponse {
  status: "success" | "disabled";
  items: AlarmLifecycleItem[];
  limitReached?: boolean;
  count: number;
}

export interface AlarmLifecycleQuery {
  deviceId?: string;
  pointId?: string;
  pointCode?: string;
  ruleId?: string;
  level?: string;
  state?: AlarmLifecycleState | "UNKNOWN" | "SUPPRESSED";
  startTs?: number;
  endTs?: number;
  limit?: number;
}

export interface AlarmMaintenance {
  id: string;
  alarmId: string;
  deviceId: string;
  pointId: string;
  ruleId: string;
  reason: string;
  actor: string;
  permission: string;
  createdAt: number;
  expiresAt: number;
  cancelledAt?: number;
  cancelledBy?: string;
}

export interface AlarmWindow {
  deviceId: string;
  startAt: number;
  raw: number;
  critical: number;
  suppressed: number;
  grouped: number;
  summaries: number;
}

export interface AlarmNotifications {
  status: "success" | "disabled" | "unavailable";
  revision?: string;
  serverTime: number;
  leases: AlarmMaintenance[];
  windows: AlarmWindow[];
  threshold: number;
}

export type AlarmMaintenanceRequest = { revision: string; cancelId: string }
  | (Pick<AlarmMaintenance, "alarmId" | "deviceId" | "pointId" | "ruleId" | "reason"> & {
    revision: string;
    minutes: number;
  });
