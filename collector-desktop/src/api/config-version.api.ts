import { classifyConfigCommitResponse } from "./config.api";
import { requestApiData, requestEnvelope } from "./http";
import type { DeviceConfigBundleRequest, LocalDeviceConfigRequest, LocalDeviceConfigResponse } from "@/types/config";

export type ChangeKind = "CREATE" | "TEMPLATE_CREATE" | "LOCAL" | "BUNDLE" | "RESTORE";
export type ConfigDraft = LocalDeviceConfigRequest | DeviceConfigBundleRequest;
export type ConfigChange = {
  kind: ChangeKind;
  catalogRevision?: string;
  baseRevision: number;
  baseVersion: number;
  targetRevision?: number;
  device?: ConfigDraft["device"];
  connection?: ConfigDraft["connection"];
  points?: ConfigDraft["points"];
  replaceAll: boolean;
  startAfterSave: boolean;
};

export interface DeviceVersion {
  revision: number;
  deviceId: string;
  incarnation: string;
  actor: string;
  source: string;
  operation: "CREATE" | "UPDATE" | "DELETE";
  createdMs: number;
  changeSummary?: string;
}

export interface VersionHistory {
  deviceId: string;
  baseRevision: number;
  configVersion: number;
  versions: DeviceVersion[];
}

export interface ConfigFieldChange {
  pointId?: string;
  path: string;
  operation: "ADD" | "REMOVE" | "MODIFY";
  before?: string | null;
  after?: string | null;
  physical: boolean;
}

export interface ConfigImpact {
  added: number;
  removed: number;
  modified: number;
  physicalChanges: number;
  alarmLinks: number;
  reportLinks: number;
  connectionRebuild: boolean;
  cycleChanged: boolean;
  cloudChanged: boolean;
  replaceAll: boolean;
  reordered: boolean;
  interruption: "POSSIBLE" | "UNKNOWN" | "UNCHANGED";
  identityConflicts: string[];
  fields: ConfigFieldChange[];
  truncated: boolean;
  maskedValue: boolean;
}

export interface ConfigPreview {
  deviceId: string;
  configSource: "local";
  kind: ChangeKind;
  baseRevision: number;
  configVersion: number;
  targetRevision?: number | null;
  impact: ConfigImpact;
  changed: boolean;
  confirmationRequired: boolean;
  blockedReason?: string;
  ticket?: string;
  expiresAt?: number;
}

export interface AppliedRevision {
  revision: number;
  savedAt: number;
  effectiveAt: number;
  boundaryRevision: number;
  protocol: string;
  unit?: string | null;
}

export interface PointSemantics {
  deviceId: string;
  pointId: string;
  baseRevision: number;
  incarnation?: string | null;
  startsAtCreation: boolean;
  applied?: AppliedRevision[];
  boundaries: Array<{
    revision: number;
    savedAt: number;
    effectiveAt?: number | null;
    previousUnit?: string | null;
    unit?: string | null;
    status: "UNKNOWN" | "EFFECTIVE";
    fields: string[];
  }>;
}

function path(id: string) {
  if (!id || id !== id.trim()) throw new Error("设备身份无效");
  return `/api/config/device/${encodeURIComponent(id)}`;
}

function valid(n: number): boolean {
  return Number.isSafeInteger(n) && n >= 0;
}

export async function getDeviceVersions(id: string): Promise<VersionHistory> {
  const data = await requestApiData<VersionHistory>({ method: "GET", url: `${path(id)}/versions` });
  if (data?.deviceId !== id || !valid(data.baseRevision) || !valid(data.configVersion) || !Array.isArray(data.versions)
    || data.versions.some((v, i, rows) => v?.deviceId !== id || !valid(v.revision) || !v.revision || !valid(v.createdMs)
      || typeof v.incarnation !== "string" || !v.incarnation.trim() || v.incarnation !== rows[0].incarnation
      || (i > 0 && rows[i - 1].revision <= v.revision) || !["CREATE", "UPDATE", "DELETE"].includes(v.operation)
      || (v.operation === "DELETE" && (i !== 0 || data.baseRevision !== 0))
      || (v.operation === "CREATE" && i !== rows.length - 1))
    || (data.versions.length && (data.baseRevision ? data.versions[0].revision !== data.baseRevision : data.versions[0].operation !== "DELETE"))) {
    throw new Error("版本清单身份或修订无效");
  }
  return data;
}

export async function getPointSemantics(id: string, pointId: string): Promise<PointSemantics> {
  const data = await requestApiData<PointSemantics>({ method: "GET", url: `${path(id)}/versions/semantics`, params: { pointId } });
  if (data?.deviceId !== id || data.pointId !== pointId || !valid(data.baseRevision) || !data.baseRevision
    || !Array.isArray(data.boundaries) || typeof data.startsAtCreation !== "boolean"
    || data.boundaries.some((b, i, rows) => !valid(b.revision) || b.revision > data.baseRevision || !valid(b.savedAt)
      || (i > 0 && b.revision <= rows[i - 1].revision) || !Array.isArray(b.fields)
      || (b.status === "EFFECTIVE" ? !valid(b.effectiveAt ?? -1) || Number(b.effectiveAt) < b.savedAt
        : b.status !== "UNKNOWN" || b.effectiveAt != null))) throw new Error("点位语义证据无法核实");
  return data;
}

function checked(impact: ConfigImpact): ConfigImpact {
  if (!impact || !Array.isArray(impact.fields) || !Array.isArray(impact.identityConflicts)
    || impact.identityConflicts.some(id => typeof id !== "string" || !id.trim())
    || impact.fields.some(field => !field || typeof field.path !== "string" || !field.path
      || !["ADD", "REMOVE", "MODIFY"].includes(field.operation) || typeof field.physical !== "boolean")
    || ![impact.added, impact.removed, impact.modified, impact.physicalChanges, impact.alarmLinks, impact.reportLinks].every(valid)
    || ![impact.connectionRebuild, impact.cloudChanged, impact.cycleChanged, impact.replaceAll, impact.reordered,
      impact.maskedValue, impact.truncated].every(flag => typeof flag === "boolean")
    || !["POSSIBLE", "UNKNOWN", "UNCHANGED"].includes(impact.interruption)) throw new Error("变更影响无法核实");
  return impact;
}

export async function getConfigVersionDiff(id: string, baseRevision: number, revision: number, fromRevision?: number) {
  return checked(await requestApiData<ConfigImpact>({ method: "GET", url: `${path(id)}/versions/${revision}/diff`,
    params: { baseRevision, fromRevision } }));
}

export async function previewConfigChange(id: string, change: ConfigChange): Promise<ConfigPreview> {
  const data = await requestApiData<ConfigPreview>({ method: "POST", url: `${path(id)}/changes/preview`, data: change });
  if (data?.deviceId !== id || data.configSource !== "local" || data.kind !== change.kind || data.baseRevision !== change.baseRevision
    || data.configVersion !== change.baseVersion || (data.targetRevision ?? undefined) !== change.targetRevision
    || typeof data.confirmationRequired !== "boolean" || typeof data.changed !== "boolean"
    || (change.kind === "RESTORE" && !data.blockedReason && (!data.changed || !data.confirmationRequired))
    || (!data.blockedReason && (typeof data.ticket !== "string" || !/^[a-f0-9]{64}$/u.test(data.ticket)
      || !valid(data.expiresAt ?? -1)))) throw new Error("配置预览不匹配");
  const impact = checked(data.impact);
  if ((change.replaceAll && !impact.replaceAll) || (!data.confirmationRequired && (change.startAfterSave
    || impact.removed > 0 || impact.replaceAll || impact.cloudChanged || impact.physicalChanges > 0))) {
    throw new Error("预览缺少风险确认，请重新核对");
  }
  return data;
}

export async function commitConfigChange(id: string, change: ConfigChange, preview: ConfigPreview,
  risksAccepted: boolean, keepIdentity: boolean): Promise<LocalDeviceConfigResponse> {
  const { ticket, expiresAt } = preview;
  if (!ticket || !expiresAt || expiresAt <= Date.now() || preview.blockedReason || preview.deviceId !== id
    || preview.configSource !== "local" || preview.kind !== change.kind || preview.baseRevision !== change.baseRevision
    || preview.configVersion !== change.baseVersion || (preview.targetRevision ?? undefined) !== change.targetRevision
    || preview.impact.identityConflicts.length || preview.impact.maskedValue || (preview.confirmationRequired && !risksAccepted)
    || (preview.impact.physicalChanges && !keepIdentity)) throw new Error("尚未确认配置影响");
  const result = await requestEnvelope<LocalDeviceConfigResponse>({ method: "POST", url: `${path(id)}/changes/commit`,
    data: { ...change, confirmation: { ticket, expiresAt, risksAccepted, keepIdentity } } });
  const receipt = result?.data;
  if (!receipt || result.success === false || (result.status !== "success" && result.success !== true)) {
    throw new Error("无法确认提交结果，请回读配置");
  }
  if (classifyConfigCommitResponse(receipt, id) === "normal" && (receipt.configSource !== "local"
    || receipt.temporaryConfig !== true || receipt.saved !== true || !valid(receipt.configVersion ?? -1)
    || receipt.previousVersion !== change.baseVersion || receipt.reconciled === false || receipt.deviceIds !== undefined
    || receipt.startRequested !== change.startAfterSave || !valid(receipt.pointCount ?? -1)
    || (!change.startAfterSave && (receipt.started !== false || receipt.startStatus !== "NOT_REQUESTED" || receipt.startOperation != null))
    || (change.points !== undefined && receipt.pointCount !== change.points.length)
    || !valid(receipt.persistedRevision ?? -1) || receipt.changed !== preview.changed
    || (preview.changed ? Number(receipt.persistedRevision) <= change.baseRevision : receipt.persistedRevision !== change.baseRevision))) {
    throw new Error("提交回执与预览不一致，请回读配置");
  }
  return receipt;
}
