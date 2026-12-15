import { requestApiData } from "@/api/http";

export const auditResults = {
  ATTEMPT: "尝试", REJECTED: "已拒绝", FAILED: "失败", UNKNOWN: "结果未确认",
  ACCEPTED: "应用已受理", COMPLETED: "已完成", COMMITTED: "事务已提交"
} as const;

export interface AuditFilters {
  actor?: string;
  deviceId?: string;
  action?: string;
  source?: string;
  result?: keyof typeof auditResults;
  fromMs?: number;
  toMs?: number;
}

export interface AuditEvent {
  sequence: number;
  requestId: string;
  actor: string;
  source: string;
  deviceId?: string | null;
  action: string;
  result: keyof typeof auditResults;
  occurredMs: number;
  revision?: number | null;
}

export interface AuditPage {
  events: AuditEvent[];
  before?: number | null;
  retention: number;
  earlierRemoved: boolean;
  missingEvents: number;
}

export function readAudit(filters: AuditFilters, before?: number) {
  return requestApiData<AuditPage>({ url: "/api/ops/audit", method: "GET", params: { ...filters, before } });
}
