export interface DeviceInfo {
  id?: string;
  deviceId?: string;
  deviceName?: string;
  deviceAlias?: string;
  productKey?: string;
  productName?: string;
  groupId?: string;
  groupName?: string;
  protocolType?: string;
  connectionType?: string;
  ipAddress?: string;
  port?: number;
  authConfig?: Record<string, unknown>;
  collectionInterval?: number;
  reportInterval?: number;
  cloudTarget?: Record<string, unknown>;
  status?: string;
  lastOnlineTime?: string | number;
  lastOfflineTime?: string | number;
  lastError?: string;
  retryCount?: number;
  maxRetryCount?: number;
  createTime?: string | number;
  updateTime?: string | number;
  remark?: string;
  configSource?: string;
  temporaryConfig?: boolean;
  pointCount?: number;
  points?: unknown[];
  [key: string]: unknown;
}

export type DeviceRuntimePhase = "STOPPED" | "STARTING" | "CONNECTING" | "WAITING_FIRST_SAMPLE" | "ONLINE" | "DEGRADED" | "RECONNECTING" | "FAILED";
export interface DeviceRuntimeSnapshot {
  deviceId: string;
  phase?: string;
  running?: boolean;
  starting?: boolean;
  connected?: boolean;
  reconnecting?: boolean;
  reconnectNextRetryAt?: number;
  startedAt?: number;
  /** 服务进程启动时间，不是设备本次启动时间；旧服务可能没有此字段。 */
  runtimeStartedAt?: number;
  generation?: number;
  lastSuccessfulCollectionAt?: number;
  consecutiveFailures?: number;
  backoffUntil?: number;
  degradedReason?: string;
  generatedAt?: number;
  ready?: boolean;
  firstSampleAt?: number;
  configuredPointCount?: number;
  lastError?: string;
  configVersion?: number;
  desiredState?: string;
  transport?: string;
  protocol?: string;
  deviceHealth?: string;
  healthReason?: string;
  goodPointCount?: number;
  failedPointCount?: number;
  stalePointCount?: number;
  waitingPointCount?: number;
  lastValidSampleAt?: number;
  participatingPointCount?: number;
}

export interface DeviceOperationResponse {
  operationId: string;
  deviceId: string;
  action: string;
  accepted: boolean;
  acceptedAt: number;
  completedAt: number;
  runtime?: DeviceRuntimeSnapshot;
}
export interface DeviceStatisticsResponse {
  deviceId?: string;
  isRunning?: boolean;
  runningDuration?: number;
  totalExecutions?: number;
  successfulExecutions?: number;
  failedExecutions?: number;
  totalPoints?: number;
  currentTaskPoints?: number;
  averageExecutionTime?: number;
  successRate?: number;
  lastExecutionTime?: number;
}

export interface DevicePerformanceResponse {
  deviceId?: string;
  totalPoints?: number;
  successfulBatches?: number;
  failedBatches?: number;
  averageBatchTime?: number;
  currentBatchSize?: number;
  maxBatchSize?: number;
  successRate?: number;
  healthScore?: number;
  failureRisk?: string;
  consecutiveFailures?: number;
  averageResponseTime?: number;
  recentResponseTimes?: number[];
}

export interface DeviceStatusResponse {
  deviceId?: string;
  isRunning?: boolean;
  isStarting?: boolean;
  connected?: boolean;
  reconnecting?: boolean;
  reconnectNextRetryAt?: number;
  statistics?: DeviceStatisticsResponse;
  performance?: DevicePerformanceResponse;
}

export interface ConfigDeviceListResponse {
  remoteStatus?: "AVAILABLE" | "COMMIT_PENDING" | "UNAVAILABLE";
  devices?: DeviceInfo[];
  count?: number;
}

export interface DeviceViewModel extends DeviceInfo {
  normalizedId: string;
  displayName: string;
  displayGroup: string;
  displayProtocol: string;
  runtime?: DeviceRuntimeSnapshot;
  runtimeStale?: boolean;
  runtimeError?: string;
}
