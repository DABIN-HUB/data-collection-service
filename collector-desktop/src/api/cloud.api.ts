import { requestApiData } from "./http";
import type {
  CloudFlushResponse,
  CloudOutboxDetail,
  CloudOutboxListItem,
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
