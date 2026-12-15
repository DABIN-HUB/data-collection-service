import { requestRaw } from "./http";

export interface AcceptanceHost {
  runtimeId: string;
  startedAt: number;
  uptimeMs: number;
  generatedAt: number;
  processors: number;
  architecture: string;
  gcCount?: number | null;
  gcTimeMs?: number | null;
  usableBytes?: number | null;
}

/** 只读进程计数；不在客户端启动压测或采集。 */
export function readAcceptanceHost() {
  return requestRaw<AcceptanceHost>({ url: "/api/monitor/acceptance/host", method: "GET" });
}
