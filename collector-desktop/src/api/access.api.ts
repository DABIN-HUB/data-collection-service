import { requestApiData } from "./http";

export type AuthScope = "VIEW" | "DEVICE_CONTROL" | "CONFIG_MANAGE" | "SECURITY_MANAGE" | "EDGE_INGEST"
  | "CLOUD_OPERATE" | "DEVICE_WRITE" | "DEVICE_DEBUG" | "CONFIG_RESTORE" | "ALARM_ACK" | "AUDIT_VIEW";

export interface AccessSnapshot {
  readonly actorId: string;
  readonly scopes: readonly string[];
}

/** Web 与桌面使用相同的认证链；只接收当前主体的有效授权，不接收令牌或角色推断。 */
export async function getAccess(): Promise<AccessSnapshot> {
  const data = await requestApiData<AccessSnapshot>({ method: "GET", url: "/api/ops/access" });
  if (typeof data?.actorId !== "string" || !data.actorId.trim() || !Array.isArray(data.scopes)
    || !data.scopes.every(scope => typeof scope === "string" && /^[A-Z][A-Z_]*$/.test(scope))
    || !data.scopes.includes("VIEW")) {
    throw new Error("服务端未返回有效的权限信息");
  }
  return Object.freeze({ actorId: data.actorId, scopes: Object.freeze([...data.scopes]) });
}
