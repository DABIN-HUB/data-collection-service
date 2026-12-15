export type ControlOutcome = "REJECTED" | "FAILED" | "UNKNOWN" | "ACKNOWLEDGED" | "MATCHED"
  | "MISMATCH" | "READBACK_UNKNOWN" | "PARTIAL" | "COMPLETED";

export interface ControlPreview {
  operationId: string;
  confirmation: string;
  validForMs: number;
  actorId: string;
  deviceId: string;
  protocol: string;
  action: "SINGLE" | "BATCH" | "COMMAND";
  revision: { persistedRevision: string; configVersion: string; generation: string; runtimeStartedAt: string };
  command?: string | null;
  unitId?: number | null;
  points: {
    pointId: string;
    address: string;
    unitId: number;
    dataType: string;
    requestedValue: number | boolean;
    readback: boolean;
    currentValue?: number | boolean | null;
    quality: string;
    stale: boolean;
    sampledAt?: number | null;
  }[];
}

export type ControlDraft =
  | { action: "SINGLE"; pointId: string; body: PointWriteRequest }
  | { action: "BATCH"; body: PointWriteRequest }
  | { action: "COMMAND"; body: DeviceCommandRequest };

export interface PointWriteRequest {
  value?: unknown;
  /**
   * 批量写入字段到写入值的映射。
   * 只接受本地设备下唯一且完全匹配的点位 ID，不使用别名。
   */
  values?: Record<string, unknown>;
}

export interface PointWriteResultResponse {
  outcome: ControlOutcome;
  pointId?: string;
  pointCode?: string;
  pointName?: string;
  value?: unknown;
  success?: boolean;
  error?: string;
  operationId: string;
  deviceId?: string;
  requestedValue?: unknown;
  accepted?: boolean;
  writeSuccess?: boolean;
  readbackAttempted?: boolean;
  readbackSuccess?: boolean;
  readbackValue?: unknown;
  startedAt?: number;
  completedAt?: number;
  message?: string;
}

export interface BatchPointWriteFieldResponse {
  readbackAttempted?: boolean;
  outcome: ControlOutcome;
  readbackValue?: unknown;
  mapped?: boolean;
  success?: boolean;
  error?: string;
  pointId?: string;
  pointCode?: string;
  value?: unknown;
}

export interface BatchPointWriteResponse {
  outcome: ControlOutcome;
  operationId: string;
  deviceId?: string;
  fields?: Record<string, BatchPointWriteFieldResponse>;
  total?: number;
  mapped?: number;
  success?: number;
}

export interface DeviceCommandRequest {
  command: string;
  params?: Record<string, unknown>;
}

export interface DeviceCommandResponse {
  outcome: ControlOutcome;
  operationId: string;
  deviceId?: string;
  command?: string;
  params?: Record<string, unknown>;
  result?: unknown;
}

export type ControlResultResponse =
  | PointWriteResultResponse
  | BatchPointWriteResponse
  | DeviceCommandResponse;
