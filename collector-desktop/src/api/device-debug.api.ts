import { requestApiData } from "./http";
import type { DataPoint } from "@/types/point";

export type DebugAction = "CHECK" | "CONNECT" | "BROWSE" | "READ";
export type DebugState = "VALIDATED" | "QUEUED" | "CONNECTING" | "READING" | "CLOSING" | "COMPLETE" | "PARTIAL" | "FAILED" | "CANCELLED" | "TIMEOUT";
export type DebugStatus = "PENDING" | "SUCCESS" | "READ_FAILED" | "CONVERSION_FAILED" | "UNEVALUATED" | "TIMEOUT" | "NOT_EXECUTED" | "CANCELLED";
export interface DebugDevice {
  id?: string | number;
  deviceId?: string;
  normalizedId?: string;
  protocolType?: string;
}
/** 工作台本地关联信息；只允许将 debugTarget 投影后的字段提交给服务。 */
export interface WorkbenchDebugDraft {
  device: { normalizedId: string; protocolType: string };
  draftId: string;
  connection: Record<string, unknown>;
  configVersion: number;
  persistedRevision: number;
  current: () => boolean;
}
export interface DebugTarget {
  deviceId: string;
  draftId: string;
  protocol: string;
  endpoint: string;
  options: Record<string, string>;
}
export interface DebugPoint {
  pointId: string;
  address: string;
  dataType: string;
  readWrite: "R" | "RW";
  unitId?: number;
  unit?: string;
  scalingFactor?: number;
  offset?: number;
  precision?: number;
  options: Record<string, string>;
}
export type BrowsePoint = Pick<DebugPoint, "pointId" | "address" | "dataType" | "options">;
export interface DebugAddition extends BrowsePoint {
  deviceId: string;
  draftId: string;
}
export interface DebugTicket {
  taskId: string;
  deviceId: string;
  draftId: string;
}
export interface DebugRow {
  pointId: string;
  status: DebugStatus;
  reason: string;
  raw?: string | null;
  engineering?: string | null;
  quality?: "GOOD" | "BAD" | "UNCERTAIN" | "UNKNOWN" | null;
  source?: "RESPONSE" | "EVENT" | "RETAINED" | "JSON_FIELD" | null;
  receivedAt?: number | null;
  sourceAt?: number | null;
  elapsedMs: number;
}
export interface DebugSnapshot {
  ticket: DebugTicket;
  action: DebugAction;
  state: DebugState;
  evidence?: "TRANSPORT_ONLY" | "SESSION" | "HTTP_RESPONSE" | "SUBSCRIBED" | "READ_RESPONSE" | null;
  message: string;
  completed: number;
  total: number;
  elapsedMs: number;
  cleanup: "NOT_OPENED" | "PENDING" | "CLOSE_RETURNED" | "UNCONFIRMED";
  rows: DebugRow[];
  nodes: string[];
  browsePoints?: BrowsePoint[];
}

const post = (path: string, data: unknown) => requestApiData<DebugSnapshot>({
  url: `/api/device-debug/${path}`, method: "POST", timeout: 8000, data
});
export const deviceDebug = {
  submit: (target: DebugTarget, action: DebugAction, points: DebugPoint[], confirmed: boolean, browseRoot?: string) =>
    post("submit", { ...target, action, points, confirmed, browseRoot }),
  progress: (ticket: DebugTicket) => post("progress", ticket),
  cancel: (ticket: DebugTicket) => post("cancel", ticket)
};

function valueText(value: unknown): string {
  return typeof value === "string" || typeof value === "number" ? String(value) : "";
}

function required(value: unknown): string {
  const text = valueText(value);
  if (!text || text.trim() !== text) throw new Error("请先在连接草稿中明确目标与必要的协议参数。");
  return text;
}

/** 只投影调试允许的配置。不将连接对象、认证材料、客户端标识或生产请求头传到调试接口。 */
export function debugTarget(device: DebugDevice, connection: Record<string, unknown>, deviceId: string, draftId: string): DebugTarget {
  const local = device.normalizedId ?? device.id ?? device.deviceId;
  const protocol = required(device.protocolType);
  if (!deviceId || !draftId || valueText(local) !== deviceId || (connection.deviceId && connection.deviceId !== deviceId)) {
    throw new Error("请先核对当前本地设备、连接归属及草稿标识。");
  }
  const ext = connection.extJson;
  if (ext != null && (typeof ext !== "object" || Array.isArray(ext))) throw new Error("连接扩展参数无效，请先核对草稿。");
  const fields = (ext ?? {}) as Record<string, unknown>;
  const read = (key: string) => {
    const direct = connection[key];
    const nested = fields[key];
    if (direct != null && nested != null && String(direct) !== String(nested)) {
      throw new Error("连接字段与扩展中的同名参数不一致，请核对后再调试。");
    }
    return direct ?? nested;
  };
  // 不能用空的顶层值遮蔽扩展中的凭据或掩码，也不将字符串形式的口令当作开关。
  for (const key of ["username", "password", "deviceSecret", "authToken", "authParams", "sslKeyPath", "plc4xConnectionString",
    "proxyHost", "authUrl", "headers", "insecureSkipVerify", "willTopic"]) {
    for (const value of [connection[key], fields[key]]) {
      if (value == null || value === "" || (key === "insecureSkipVerify" && (value === false || value === "false"))) continue;
      if ((key === "headers" || key === "authParams") && typeof value === "object" && !Array.isArray(value)
        && !Object.keys(value).length) continue;
      throw new Error("仅允许无凭据、无代理、无自定义连接串或遗嘱的独立调试草稿。");
    }
  }
  const options: Record<string, string> = {};
  const pick = (...keys: string[]) => {
    for (const key of keys) options[key] = required(read(key));
  };
  let endpoint: string;
  if (protocol === "MODBUS_TCP" || protocol === "SIEMENS_S7") {
    if (read("url") || read("pingAddress")) throw new Error("调试不接受替代地址或额外探测目标。");
    const scheme = protocol === "MODBUS_TCP" ? "modbus-tcp" : "s7";
    endpoint = `${scheme}://${required(read("host"))}:${required(read("port"))}`;
    if (protocol === "MODBUS_TCP") pick("slaveId", "addressMode", "byteOrder");
    else pick("rack", "slot", "controllerType");
  } else {
    const urls = [read("url"), read("endpointUrl"), read("brokerUrl"), read("endpoint")].filter(Boolean);
    if (new Set(urls).size !== 1) throw new Error("请提供唯一且完整的协议端点，不能混用冲突的地址别名。");
    endpoint = required(urls[0]);
    const authority = endpoint.split("://")[1]?.split("/")[0];
    const [host, port] = authority?.split(":") ?? [];
    if ((read("host") && read("host") !== host) || (read("port") && valueText(read("port")) !== port)) {
      throw new Error("端点与主机或端口存在冲突，请先核对后再调试。");
    }
    if (protocol === "HTTP") {
      pick("method", "requestMode");
      if (options.method !== "GET" || options.requestMode !== "DIRECT" || read("path") || read("apiPrefix")) {
        throw new Error("仅支持直接 GET，请在完整地址内给出路径，不拼接参数。");
      }
    } else if (protocol === "MQTT") {
      pick("version");
      if (endpoint.startsWith("ssl://") !== [true, "true"].includes(read("sslEnabled") as boolean | string)) {
        throw new Error("请核对消息代理的加密设置。");
      }
    } else if (protocol === "OPC_UA") {
      pick("securityPolicy", "securityMode", "authType");
      for (const key of Object.keys(options)) options[key] = options[key].toUpperCase();
      if (options.securityPolicy !== "NONE" || options.securityMode !== "NONE" || options.authType !== "ANONYMOUS"
        || (read("messageSecurity") && read("messageSecurity") !== "NONE") || read("nodeIdPrefix")) {
        throw new Error("此预览仅适用于明确授权的隔离匿名端点；请勿降低正式连接的安全设置。");
      }
    } else throw new Error("此协议没有可隔离的只读调试适配器。");
  }
  if (!/^[a-z][a-z0-9.-]*:\/\/(?:\d{1,3}\.){3}\d{1,3}:\d{1,5}(?:\/[\w.~-]+)*\/?$/.test(endpoint)) {
    throw new Error("请明确填写内网 IPv4 和端口；地址不能包含凭据、查询串或片段。");
  }
  return { deviceId, draftId, protocol, endpoint, options };
}

export function debugPoint(point: DataPoint, target: DebugTarget): DebugPoint {
  if (!point.pointId || !point.dataType || (point.readWrite !== "R" && point.readWrite !== "RW")
    || (point.deviceId && point.deviceId !== target.deviceId)) throw new Error("点位身份、类型、归属或读取权限不明确。");
  const config = point.additionalConfig ?? {};
  const options: Record<string, string> = {};
  const keys: Record<string, string[]> = {
    MODBUS_TCP: ["addressMode", "registerType"], SIEMENS_S7: ["driverDataType"], MQTT: ["jsonPath"]
  };
  for (const key of keys[target.protocol] ?? []) if (config[key]) options[key] = required(config[key]);
  const override = target.protocol === "MQTT" ? config.topic : target.protocol === "HTTP" ? config.responseKey
    : target.protocol === "OPC_UA" ? config.nodeId : undefined;
  const address = required(override || point.address);
  if (config.plc4xAddress || config.s7Address || [config.arraySize, config.s7ArraySize].some(size => size != null && Number(size) !== 1)
    || (target.protocol === "OPC_UA" && config.id != null && config.id !== address) || (override && point.address && override !== point.address)
    || (config.wordOrder && target.protocol === "MODBUS_TCP") || (config.byteOrder && config.byteOrder !== target.options.byteOrder)) {
    throw new Error("存在替代地址、数组或不同字节序，请先核对所选行；预览仅支持单一标量地址。");
  }
  if ([point.offset, point.scalingFactor].some(value => value != null && !Number.isFinite(value))) throw new Error("缩放或偏移不是有限数值。");
  if (point.precision != null && (!Number.isInteger(point.precision) || point.precision < 0 || point.precision > 308)) {
    throw new Error("精度须为 0 至 308 之间的整数。");
  }
  return { pointId: point.pointId, address, dataType: point.dataType, readWrite: point.readWrite,
    unitId: point.unitId, unit: point.unit, scalingFactor: point.scalingFactor, offset: point.offset, precision: point.precision, options };
}
