import { requestApiData } from "./http";

const base = "/api/ops/diagnostics";
const maxBytes = 256 * 1024;
const maxEvents = 300;
const digest = /^[0-9a-f]{64}$/;
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;

export const evidenceSources = {
  CONFIG: "配置修订", OPERATION: "管理审计", RUNTIME: "运行窗口", POINT: "点位质量",
  LOG: "运行日志", ALARM: "告警历史", OUTBOX: "上报积压", REPORT: "投递终态"
} as const;
export type Source = keyof typeof evidenceSources;
export interface DiagnosticEvent {
  at: number;
  source: Source;
  kind: string;
  basis: "EVENT" | "INFERENCE" | "SNAPSHOT";
  generation?: string;
  pointId?: string;
  requestId?: string;
  revision?: string;
  durationMs?: number;
  unresolved: boolean;
}
interface Scope {
  deviceId: string;
  revision: string;
  fromMs: number;
  toMs: number;
  notices: string[];
}
export interface Timeline extends Scope {
  generatedAt: number;
  boundaryMs?: number;
  capability?: { protocol: string };
  quality?: { at: number; generation: string; configVersion: string; participating: number; good: number; failed: number; stale: number; waiting: number };
  events: DiagnosticEvent[];
}
export interface PackagePreview extends Scope {
  backendVersion?: string;
  webVersion?: string;
  configuration?: { pointCount: number; enabledCount: number; connectionPresent: boolean };
  handle: string;
  expiresAt: number;
  events: number;
  bytes: number;
  sha256: string;
  files: { name: string; bytes: number; sha256: string }[];
}
export const capacityNames = { APP: "应用磁盘", LOG: "运行日志", CONFIG: "配置库", CACHE: "本地缓存", REDIS: "远端缓存", HISTORY: "历史存储" } as const;
export const capacityLevels = {
  NORMAL: "未达阈值", WARNING: "预警", CRITICAL: "紧急", UNKNOWN: "风险未知",
  DISABLED: "已关闭", DENIED: "权限不足", UNAVAILABLE: "读取失败"
} as const;
export interface CapacityReading {
  area: keyof typeof capacityNames;
  level: keyof typeof capacityLevels;
  at: number;
  source: string;
  policy: string;
  advice: string;
  capacity?: number;
  used?: number;
  available?: number;
  fileBytes?: number;
  windowMs?: number;
  growthPerDay?: number;
  daysLeft?: number;
  trendSupported?: boolean;
  localPolicy?: { logPeriods?: number; writeSeconds?: number; accessSeconds?: number };
}

function url(id: string, action: string) {
  if (!id || id.trim() !== id || id.length > 256 || /[/\\;]/.test(id) || id === "." || id === "..") throw new Error("无效的设备标识");
  return `${base}/${encodeURIComponent(id)}/${action}`;
}

function checkScope(result: Scope, id: string, hours: number, end?: number) {
  if (result?.deviceId !== id || typeof result.revision !== "string" || !/^\d+$/.test(result.revision)
    || !Number.isSafeInteger(result.toMs) || !Number.isSafeInteger(result.fromMs) || result.fromMs <= 0 || (end != null && result.toMs !== end)
    || !Number.isInteger(hours) || hours < 1 || hours > 168
    || result.toMs - result.fromMs !== hours * 3600000 || !Array.isArray(result.notices)
    || !result.notices.every(note => typeof note === "string")) throw new Error("诊断范围不符");
}

export async function getDiagnosticTimeline(id: string, hours: number, toMs?: number) {
  const data = await requestApiData<Timeline>({ method: "GET", url: url(id, "timeline"), params: toMs == null ? { hours } : { hours, toMs } });
  checkScope(data, id, hours, toMs);
  if (!Number.isSafeInteger(data.generatedAt) || data.generatedAt < data.toMs
    || !Array.isArray(data.events) || data.events.length > maxEvents || data.events.some(row => !Number.isSafeInteger(row.at)
    || row.at < data.fromMs || row.at > data.toMs || !Object.hasOwn(evidenceSources, row.source)
    || typeof row.unresolved !== "boolean" || (row.durationMs != null && (!Number.isSafeInteger(row.durationMs) || row.durationMs < 0))
    || (row.source === "CONFIG" && (typeof row.revision !== "string" || !/^[1-9]\d{0,18}$/.test(row.revision)))
    || (row.requestId != null && (typeof row.requestId !== "string" || !uuid.test(row.requestId)))
    || (row.pointId != null && (typeof row.pointId !== "string" || !row.pointId.trim() || row.pointId.length > 256))
    || typeof row.kind !== "string" || !["EVENT", "INFERENCE", "SNAPSHOT"].includes(row.basis))) throw new Error("时间线无效");
  return data;
}

function validCapacity(row: CapacityReading) {
  const { area, capacity, used, available, fileBytes, windowMs, growthPerDay, daysLeft, trendSupported, localPolicy } = row;
  const measured = ["NORMAL", "WARNING", "CRITICAL"].includes(row.level);
  const nonNegative = (value?: number) => value != null && Number.isSafeInteger(value) && value >= 0;
  if ([capacity, used, available, fileBytes].some(value => value != null && !nonNegative(value))) return false;
  if (measured) {
    if (area === "HISTORY" || !capacity || used == null || available == null || available > capacity) return false;
    if (area === "CACHE" || area === "REDIS") {
      if (available !== Math.max(0, capacity - used)) return false;
    } else if (used > capacity) return false;
  } else if (capacity != null || available != null || fileBytes != null
      || (used != null && !(area === "REDIS" && row.level === "UNKNOWN"))) return false;
  if (fileBytes != null && area !== "CONFIG" && area !== "LOG") return false;
  if (trendSupported != null && (typeof trendSupported !== "boolean" || (trendSupported && used == null))) return false;
  if ((windowMs == null) !== (growthPerDay == null)) return false;
  if (windowMs != null && (used == null || trendSupported === false || !Number.isSafeInteger(windowMs)
      || windowMs < 60000 || windowMs > 86400000 || !Number.isFinite(growthPerDay))) return false;
  if (daysLeft != null && (!Number.isFinite(daysLeft) || daysLeft < 0 || !measured || growthPerDay == null || growthPerDay <= 0)) return false;
  if (measured && growthPerDay != null && growthPerDay > 0 && daysLeft == null) return false;
  if (localPolicy == null) return true;
  if (!measured || typeof localPolicy !== "object") return false;
  const { logPeriods, writeSeconds, accessSeconds } = localPolicy;
  if (area === "LOG") return nonNegative(logPeriods) && writeSeconds == null && accessSeconds == null;
  return area === "CACHE" && logPeriods == null && nonNegative(writeSeconds) && nonNegative(accessSeconds);
}

export async function getDiagnosticCapacity() {
  const data = await requestApiData<CapacityReading[]>({ method: "GET", url: `${base}/capacity` });
  if (!Array.isArray(data) || data.length !== Object.keys(capacityNames).length || new Set(data.map(row => row.area)).size !== data.length
    || data.some(row => !Object.hasOwn(capacityNames, row.area) || !Object.hasOwn(capacityLevels, row.level)
      || !Number.isSafeInteger(row.at) || row.at <= 0 || ![row.source, row.policy, row.advice].every(text => typeof text === "string" && text.trim())
      || !validCapacity(row))) {
    throw new Error("容量来源不完整");
  }
  return data;
}

export async function previewDiagnostic(id: string, hours: number, toMs?: number) {
  const data = await requestApiData<PackagePreview>({ method: "POST", url: url(id, "preview"), data: { hours, toMs } });
  checkScope(data, id, hours, toMs);
  const { backendVersion, webVersion, configuration } = data;
  if ((backendVersion != null && (typeof backendVersion !== "string" || !/^\d{1,8}(?:\.\d{1,8}){1,3}(?:-SNAPSHOT)?$/.test(backendVersion)))
    || (webVersion != null && (typeof webVersion !== "string" || !/^\d{1,8}(?:\.\d{1,8}){1,3}$/.test(webVersion)))) {
    throw new Error("构建版本无效");
  }
  if (configuration != null && (!Number.isSafeInteger(configuration.pointCount) || configuration.pointCount < 0
    || !Number.isSafeInteger(configuration.enabledCount) || configuration.enabledCount < 0
    || configuration.enabledCount > configuration.pointCount || typeof configuration.connectionPresent !== "boolean")) {
    throw new Error("配置统计无效");
  }
  const names = ["summary.json", "timeline.json", "manifest.json"];
  if (typeof data.handle !== "string" || !uuid.test(data.handle) || typeof data.sha256 !== "string" || !digest.test(data.sha256)
    || !Number.isSafeInteger(data.expiresAt) || data.expiresAt <= Date.now()
    || !Number.isInteger(data.events) || data.events < 0 || data.events > maxEvents
    || !Number.isInteger(data.bytes) || data.bytes <= 0 || data.bytes > maxBytes || !Array.isArray(data.files)
    || data.files.length !== names.length || data.files.some((part, i) => part.name !== names[i] || typeof part.sha256 !== "string" || !digest.test(part.sha256)
      || !Number.isInteger(part.bytes) || part.bytes <= 0 || part.bytes > maxBytes)
    || data.files.reduce((total, part) => total + part.bytes, 0) > maxBytes) throw new Error("文件清单无效");
  return data;
}

/** 共享代理只传 JSON；按冻结的长度、摘要和目标检查后才交给当前页面。 */
export async function downloadDiagnostic(preview: PackagePreview) {
  const verifier = globalThis.crypto?.subtle;
  if (!verifier || preview.expiresAt <= Date.now()) throw new Error("无法安全下载归档");
  const result = await requestApiData<{ deviceId: string; sha256: string; archive: string }>({
    method: "POST", url: url(preview.deviceId, "download"),
    data: { handle: preview.handle, sha256: preview.sha256, confirmed: true }
  });
  if (result?.deviceId !== preview.deviceId || result.sha256 !== preview.sha256 || typeof result.archive !== "string"
    || result.archive.length !== Math.ceil(preview.bytes / 3) * 4) throw new Error("归档与预览不符");
  const raw = atob(result.archive);
  if (raw.length !== preview.bytes || !raw.startsWith("PK\u0003\u0004")) throw new Error("归档长度或格式错误");
  const bytes = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
  const hash = await verifier.digest("SHA-256", bytes);
  if (Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, "0")).join("") !== preview.sha256) {
    throw new Error("归档摘要不匹配");
  }
  return new Blob([bytes], { type: "application/zip" });
}
