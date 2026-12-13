export interface CloudOutboxListItem {
  messageId: string;
  localDeviceId?: string;
  cloudDeviceId?: string;
  gatewayDeviceId?: string;
  status?: string;
  retryCount?: number;
  createdAt?: number;
  nextAttemptAt?: number;
  lastError?: string;
}

export interface CloudOutboxDetail { summary: CloudOutboxListItem; shadowVersion?: number; windowStart?: number; windowEnd?: number; reportData?: unknown; commits?: unknown[]; }

export type CloudReportResultStatus = "PUBLISHED" | "ACK_CONFIRMED" | "FAILED";
export type CloudReportReadStatus = "SUCCESS" | "UNAVAILABLE" | "DISABLED";

export interface CloudReportResultItem {
  messageId: string;
  localDeviceIds?: string[];
  cloudDeviceId?: string;
  gatewayDeviceId?: string;
  status?: CloudReportResultStatus | string;
  publishedAt?: number;
  ackAt?: number;
  completedAt?: number;
  attempts?: number;
  createdAt?: number;
  errorMessage?: string;
}

export interface CloudReportResultPage {
  /** 旧服务可能未声明本次读取状态；不能根据空数组或完整性推断。 */
  readStatus?: CloudReportReadStatus | null;
  items: CloudReportResultItem[];
  ackCount: number | null;
  total: number | null;
  complete: boolean;
  pendingCount: number | null;
  missingCount: number | null;
}

export interface CloudReportResultQueryParams {
  deviceId?: string;
  startTs?: number;
  endTs?: number;
  page?: number;
  limit?: number;
}

export interface CloudFlushResponse { accepted: boolean; pendingBefore: number; isolated: number; triggeredAt: number; }
export interface CloudTestResponse { enabled: boolean; configured: boolean; connected?: boolean | null; message?: string; checkedAt: number; }
