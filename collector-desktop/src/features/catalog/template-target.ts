import type { TemplateTarget } from "@/api/project-catalog.api";
import type { AccessSnapshot } from "@/api/access.api";
import type { ProtocolFieldConfig } from "@/types/protocol";
import type { LocalDevicePayload } from "@/features/device/utils/local-device-utils";
import { getPathValue } from "@/components/protocol/protocol-form-utils";

const endpoints = ["url", "endpointUrl", "endpoint", "brokerUrl", "plc4xConnectionString", "bridgeBaseUrl"];
const stations = ["slaveId", "unitId", "stationId", "stationNo", "commonAddress", "meterAddress", "remoteDeviceInstance", "plcNode", "slot", "linkAddress", "targetAmsNetId"];
const destination = new Set(["host", "endpointHost", "port", "endpointPort", "serialPort", ...endpoints, ...stations]);

export function secretField(field: ProtocolFieldConfig) {
  return field.type === "password" || field.type === "object"
    || /password|token|secret|credential|apiKey|accessKey|privateKey|authParams|community|passphrase|headers|authorization|cookie/i.test(field.name);
}

/** 不从协议示例补出实际目标。对象字段可以包含整组认证信息，要求逐台录入。 */
export function instanceField(field: ProtocolFieldConfig) {
  const key = field.name.split(".").at(-1) ?? "";
  return destination.has(key) || secretField(field)
    || /(?:topics?|endpoint|username|clientId|productKey|certPath|keyPath|storeFile|storePath|certificateFile|proxyHost|bbmdHost|pingAddress|macAddress|serverProgId|nodeIdPrefix|securityName)$/i.test(key)
    || /^(?:nodeId|itemId|itemPath|identifier|path|jsonPath|responseKey|requestAddress|subscriptionAddress|addressHex|reportField)$/.test(key);
}

/** 同一属性的多种存储别名必须一致，空字段不能遮挡扩展中的非空目标。 */
function unique(values: string[], ignoreCase = false) {
  const present = values.filter(Boolean);
  if (new Set(ignoreCase ? present.map(value => value.toLowerCase()) : present).size > 1) throw new Error();
  return present[0] ?? "";
}

function text(value: unknown): string {
  if (value == null) return "";
  if ((typeof value !== "string" && typeof value !== "number") || String(value).trim() !== String(value)) throw new Error();
  return String(value);
}

/** 与占用查询保持相同的投影。拒绝带认证材料的连接串，不把连接或点表传给目录接口。 */
export function templateTarget(device: Record<string, unknown>, connection: Record<string, unknown>): TemplateTarget {
  const field = (name: string) => unique([text(connection[name]), text(getPathValue(connection.extJson, name))]);
  const url = unique(endpoints.map(field));
  const host = unique([field("host"), field("endpointHost"), text(device.ipAddress)], true);
  const serialPort = field("serialPort");
  const portText = unique([field("port"), field("endpointPort"), text(device.port)]);
  const port = portText ? Number(portText) : null;
  if ((!host && !serialPort && !url) || (serialPort && (url || host)) || (portText && !/^\d{1,5}$/.test(portText))
    || /[\s@?#=]/.test(url) || /[\s@?#=/]/.test(host) || /[@?#=]/.test(serialPort)
    || (port !== null && (!Number.isSafeInteger(port) || port < 1 || port > 65535))) throw new Error();
  if (url) {
    const parsed = new URL(url);
    const explicit = url.match(/^[a-z][a-z\d+.-]*:\/\/(?:\[[^\]]+\]|[^/:]+):(\d+)(?:\/|$)/i)?.[1];
    if (!parsed.hostname || parsed.username || parsed.password || (host && host.toLowerCase() !== parsed.hostname.toLowerCase())
      || (explicit && (!Number(explicit) || (port && port !== Number(explicit))))) throw new Error();
  }
  unique([field("slaveId"), field("unitId")]);
  const station = stations.map(field).find(Boolean) ?? "";
  const target = { deviceId: text(device.deviceId), deviceName: text(device.deviceName), protocol: text(device.protocolType),
    host, port, serialPort, url, station, productKey: text(getPathValue(device.cloudTarget, "productKey")),
    cloudName: text(getPathValue(device.cloudTarget, "deviceName")) };
  if (!target.deviceId || !target.deviceName || !target.protocol || !!target.productKey !== !!target.cloudName) throw new Error();
  return target;
}

export function reservation(payload: LocalDevicePayload) {
  const t = templateTarget(payload.device, payload.connection);
  const values = new Map<string, string>();
  const add = (reason: string, ...parts: unknown[]) => values.set(JSON.stringify([reason, ...parts]), reason);
  add("名称", t.deviceName.toLowerCase());
  add("身份", t.deviceId);
  for (const point of payload.points) {
    if (!point.pointId || point.deviceId !== t.deviceId || values.has(JSON.stringify(["身份", point.pointId]))) throw new Error();
    add("身份", point.pointId);
  }
  const station = /^\d+$/.test(t.station) ? t.station.replace(/^0+(?=\d)/, "") : t.station;
  const hostKey = (host: string, port: number | null) => add("连接目标", t.protocol, "host", host.toLowerCase().replace(/\.$/, ""), port, station);
  if (t.host) hostKey(t.host, t.port);
  if (t.serialPort) add("串口目标", t.protocol, t.serialPort.toLowerCase(), station);
  if (t.url) {
    const parsed = new URL(t.url);
    parsed.hostname = parsed.hostname.toLowerCase();
    add("连接地址", t.protocol, parsed.href, station);
    const port = Number(parsed.port) || t.port || (parsed.protocol === "https:" ? 443 : parsed.protocol === "http:" ? 80 : null);
    if (!parsed.pathname || parsed.pathname === "/") hostKey(parsed.hostname, port);
  }
  if (t.productKey && t.cloudName) add("云端目标", t.productKey, t.cloudName);
  return values;
}

// 重进弹窗仍保留同一授权快照下未决的占用键，不缓存连接包、凭据或可重放载荷。
interface ReviewLocks {
  templates: Set<string>;
  instances: Map<string, ReturnType<typeof reservation>>;
}
const uncertainBySession = new WeakMap<AccessSnapshot, ReviewLocks>();
export function reviewLocks(session: AccessSnapshot | null) {
  const locks: ReviewLocks = { templates: new Set(), instances: new Map() };
  if (!session) return locks;
  const existing = uncertainBySession.get(session);
  if (existing) return existing;
  uncertainBySession.set(session, locks);
  return locks;
}

/** 批内逐台定位冲突；已提交的行仍占用其身份与目标，不能作为新的待提交项。 */
export function batchConflict(payloads: LocalDevicePayload[], reserved: Iterable<Map<string, string>> = []) {
  const owners = new Map<string, number>();
  for (const item of reserved) for (const key of item.keys()) owners.set(key, -1);
  for (const [index, payload] of payloads.entries()) {
    for (const [key, reason] of reservation(payload)) {
      const previous = owners.get(key);
      if (previous != null) return { index, previous, reason };
      owners.set(key, index);
    }
  }
}
