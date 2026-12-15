import { requestApiData } from "./http";
import type {
  CloudFlushResponse,
  CloudOutboxDetail,
  CloudOutboxListItem,
  CloudReconciliationReport,
  CloudReconciliationScope,
  CloudReportResultPage,
  CloudReportResultQueryParams,
  CloudTestResponse
} from "@/types/cloud";

export function listCloudOutbox(params: { status?: string; deviceId?: string; limit?: number } = {}): Promise<CloudOutboxListItem[]> {
  return requestApiData<CloudOutboxListItem[]>({ url: "/api/cloud/outbox", method: "GET", params });
}
export function getCloudOutboxDetail(messageId: string): Promise<CloudOutboxDetail> {
  return requestApiData<CloudOutboxDetail>({ url: `/api/cloud/outbox/${encodeURIComponent(messageId)}`, method: "GET" });
}
export async function listCloudResults(params: CloudReportResultQueryParams = {}): Promise<CloudReportResultPage> {
  const page = await requestApiData<CloudReportResultPage>({ url: "/api/cloud/results", method: "GET", params });
  const status = page?.readStatus;
  const readStatus = status === "SUCCESS" || status === "UNAVAILABLE" || status === "DISABLED" ? status : null;
  if (readStatus === "DISABLED" || readStatus === "UNAVAILABLE") {
    return { ...page, readStatus, items: [], total: null, ackCount: null, complete: false };
  }
  if (!readStatus && page && !Array.isArray(page.items)) {
    return { readStatus: null, items: [], total: null, ackCount: null, complete: false, pendingCount: null, missingCount: null };
  }
  if (!Array.isArray(page?.items) || page.items.some(row => typeof row?.messageId !== "string" || !row.messageId.trim())) {
    throw new Error("上报历史响应缺少有效记录列表");
  }
  return { ...page, readStatus };
}
export function replayCloudOutbox(messageId: string): Promise<unknown> {
  return requestApiData({ url: `/api/cloud/outbox/${encodeURIComponent(messageId)}/replay`, method: "POST" });
}
export function flushCloudOutbox(): Promise<CloudFlushResponse> {
  return requestApiData<CloudFlushResponse>({ url: "/api/cloud/flush", method: "POST" });
}
export function testCloudLink(): Promise<CloudTestResponse> {
  return requestApiData<CloudTestResponse>({ url: "/api/cloud/test", method: "POST" });
}

const validCount = (value: unknown) => typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
const validTime = (value: unknown): value is number => typeof value === "number" && validCount(value)
  && value > 0 && Number.isFinite(new Date(value).getTime());
const validText = (value: unknown) => typeof value === "string" && value.trim().length > 0 && value.length <= 256;
const validStatus = (value: unknown) => value == null || value === "PUBLISHED" || value === "FAILED" || value === "ACK_CONFIRMED";

export async function reconcileCloudResults(params: CloudReconciliationScope): Promise<CloudReconciliationReport> {
  const report = await requestApiData<CloudReconciliationReport>({
    url: "/api/cloud/results/reconciliation", method: "GET", params
  });
  const scope = report?.scope;
  if (!scope || scope.startTs !== params.startTs || scope.endTs !== params.endTs
      || (scope.deviceId ?? "") !== (params.deviceId ?? "") || (scope.gatewayDeviceId ?? "") !== (params.gatewayDeviceId ?? "")
      || (scope.cloudDeviceId ?? "") !== (params.cloudDeviceId ?? "") || !validTime(report.observedAt)
      || !["READY", "STARTING", "DISABLED", "UNAVAILABLE"].includes(report.evidenceState)
      || !["SUCCESS", "DISABLED", "UNAVAILABLE"].includes(report.readStatus)
      || (report.pendingCount != null && !validCount(report.pendingCount))
      || (report.missingCount != null && !validCount(report.missingCount))
      || (report.firstCheckpoint != null && !validTime(report.firstCheckpoint))
      || (report.lastCheckpoint != null && !validTime(report.lastCheckpoint))
      || typeof report.complete !== "boolean" || typeof report.closed !== "boolean" || typeof report.truncated !== "boolean"
      || !Array.isArray(report.warnings) || !report.warnings.every(validText) || !Array.isArray(report.items) || report.items.length > 500
      || report.items.some(row => !validText(row?.messageId) || !Array.isArray(row.devices) || row.devices.length > 64
        || !row.devices.every(validText) || new Set(row.devices).size !== row.devices.length
        || (row.gateway != null && !validText(row.gateway)) || (row.cloud != null && !validText(row.cloud))
        || !validStatus(row.terminal) || !validStatus(row.archived)
        || (row.completedAt != null && (!validTime(row.completedAt) || row.completedAt < params.startTs || row.completedAt >= params.endTs))
        || !Array.isArray(row.stages) || !row.stages.every(validText) || !Array.isArray(row.differences)
        || !row.differences.every(validText) || typeof row.opening !== "boolean"
        || typeof row.closing !== "boolean" || typeof row.added !== "boolean"
        || (scope.deviceId && !row.devices.includes(scope.deviceId)) || (scope.gatewayDeviceId && row.gateway !== scope.gatewayDeviceId)
        || (scope.cloudDeviceId && row.cloud !== scope.cloudDeviceId))
      || new Set(report.items.map(row => row.messageId)).size !== report.items.length
      || (report.closed && (report.truncated || report.warnings.length > 0
        || report.readStatus !== "SUCCESS" || report.evidenceState !== "READY" || report.pendingCount !== 0
        || report.missingCount !== 0 || !report.firstCheckpoint || report.firstCheckpoint >= params.startTs
        || !report.lastCheckpoint || report.lastCheckpoint < params.endTs || report.lastCheckpoint > report.observedAt))
      || (report.complete && (!report.closed || report.items.some(row => row.differences.length || row.closing
        || row.devices.length === 0 || (row.terminal ?? null) !== (row.archived ?? null)
        || (row.terminal != null && !row.completedAt) || row.stages.some(stage => ["REPORT_REJECTED", "PREPARATION_UNKNOWN",
          "STAGE_UNKNOWN", "NOT_STAGED", "HISTORY_MISSING", "STAGING_FAILED"].includes(stage)))))) {
    throw new Error("云结果对账响应不完整或归属不符");
  }
  return report;
}
