import type { Detail, TemplateKind } from "@/api/project-catalog.api";
import { buildConnectionPayload, buildProtocolInitialModel, setPathValue, validateProtocolModel, type ProtocolFormModel } from "@/components/protocol/protocol-form-utils";
import { createLocalDeviceId } from "@/features/device/utils/local-device-editor-utils";
import { buildLocalDevicePayload, createLocalPointId, DEFAULT_ADAPTIVE_CONFIG, type CloudTargetConfig, type LocalDevicePayload } from "@/features/device/utils/local-device-utils";
import { localIssues, protocolPointFieldPath } from "@/features/device/utils/local-device-validation";
import { preparePointJson } from "@/features/point/utils/point-json-draft";
import { instanceField, templateTarget } from "./template-target";
import { checkPortable, remapLinks, TemplateInputError, type CopySource } from "./template-references";
import type { DataPoint } from "@/types/point";
import type { ProtocolSchema } from "@/types/protocol";

/** P10 共用的输入是服务端已检查的便携格式，不接受原设备 Bundle。 */
export interface TemplateProfile {
  path: string[];
  protocol: string;
  interval: number;
  points: Array<Pick<DataPoint, "pointCode" | "pointName" | "address" | "dataType" | "unit" | "scalingFactor" | "offset">>;
}
export interface TemplateDocument {
  format: 1;
  name: string;
  model: string;
  kind: TemplateKind;
  profiles: TemplateProfile[];
}
export interface TemplateInstance {
  readonly deviceId: string;
  readonly path: string;
  readonly schema: ProtocolSchema;
  interval: number;
  readonly originalInterval: number;
  readonly connectionLinks: Record<string, string | string[]>;
  readonly reenter: string[];
  deviceName: string;
  cloudTarget: CloudTargetConfig;
  connection: ProtocolFormModel;
  points: Array<{ readonly point: DataPoint; readonly original: Readonly<DataPoint>; extensions: ProtocolFormModel; reportField: string }>;
}
export interface PreviewIssue { reason: string; pointIndex?: number }
export interface TemplatePreview { deviceId: string; issues: PreviewIssue[]; payload?: LocalDevicePayload }

function blankModel(fields: NonNullable<ProtocolSchema["connectionFields"]>) {
  const model = buildProtocolInitialModel(fields);
  for (const field of fields) {
    if (field.name.split(".").some(part => !part || ["__proto__", "prototype", "constructor"].includes(part)
      || /(?:point|device)(?:ids?|refs?)$/i.test(part))) throw new TemplateInputError("协议字段含不可编辑的身份或引用路径，不能安全生成实例。");
    if (instanceField(field)) model[field.name] = null;
  }
  return model;
}

/** 每个实例仅生成一次身份。重复预览不调用此函数，也不共享表单对象。 */
export function createTemplateInstances(document: TemplateDocument, schemas: ProtocolSchema[], copies = 1, source?: CopySource): TemplateInstance[] {
  checkPortable(document);
  if (!Number.isInteger(copies) || copies < 1
    || document.profiles.length * copies > 100 || document.profiles.reduce((n, p) => n + p.points.length, 0) * copies > 5000) {
    throw new TemplateInputError("请填写正整数份数，每次最多 100 台、5000 个点位。");
  }
  if (source && (document.kind !== "DEVICE" || source.idsByCode.size !== document.profiles[0].points.length)) {
    throw new TemplateInputError("来源与复制点表不一致，无法重映射。");
  }
  const identities = new Set(source ? [source.deviceId, ...source.idsByCode.values()] : []);
  function reserve(id: string) {
    if (!id || identities.has(id)) throw new TemplateInputError("生成身份重复，未建立草稿。");
    identities.add(id);
    return id;
  }
  return Array.from({ length: copies }, () => document.profiles.map((profile, index) => {
    const matches = schemas.filter(s => s.protocol === profile.protocol);
    const schema = matches[0];
    if (matches.length !== 1 || schema?.implemented !== true || !schema.connectionFields?.length) {
      throw new TemplateInputError(`第 ${index + 1} 台协议不可用、重复或缺少连接字段。`);
    }
    const deviceId = reserve(createLocalDeviceId());
    const mapping = new Map<string, string>();
    if (source) mapping.set(source.deviceId, deviceId);
    const allocated = profile.points.map(({ pointCode, dataType, address }, i) => {
      const previous = source?.idsByCode.get(pointCode ?? "");
      if ((source && (!previous || mapping.has(previous))) || !schema.dataTypes?.includes(dataType ?? "")
        || (address && schema.capabilityMatrix?.addressingMode !== "NUMERIC")) {
        throw new TemplateInputError(`第 ${index + 1} 台第 ${i + 1} 点：引用、类型或地址不兼容，未生成草稿。`);
      }
      const pointId = reserve(createLocalPointId());
      if (previous) mapping.set(previous, pointId);
      return { pointId, previous };
    });
    return {
      deviceId, deviceName: "", path: profile.path.join(" / "), interval: profile.interval, originalInterval: profile.interval, schema,
      connectionLinks: remapLinks(source?.connection, mapping),
      reenter: [...(source?.reenter ?? [])],
      connection: blankModel(schema.connectionFields),
      cloudTarget: { enabled: false, topologyEnabled: false, deviceType: "SUB_DEVICE" },
      points: profile.points.map(({ pointCode, pointName, address, dataType, unit, scalingFactor, offset }, i) => {
        const { pointId, previous } = allocated[i];
        const original = Object.freeze({ pointId, deviceId, pointName, pointCode, dataType, address,
          unit: unit ?? undefined, scalingFactor: scalingFactor ?? undefined, offset: offset ?? undefined,
          additionalConfig: remapLinks(previous ? source?.points.get(previous) : undefined, mapping) });
        return { original, point: { ...original }, reportField: "", extensions: blankModel(schema.pointFields ?? []) };
      })
    };
  })).flat();
}

/** 仅在用户放弃原身份后建立一份新草稿；既有连接引用和点位引用必须一起换号。 */
export function renewIdentity(row: TemplateInstance, batch: TemplateInstance[]): TemplateInstance {
  const reserved = new Set(batch.flatMap(item => [item.deviceId, ...item.points.map(entry => entry.original.pointId)]));
  const mapping = new Map<string, string>();
  function allocate(previous: string | undefined, next: string) {
    if (!previous || !next || reserved.has(next) || mapping.has(previous)) throw new TemplateInputError("身份重复，原草稿未改动。");
    reserved.add(next);
    mapping.set(previous, next);
    return next;
  }
  const deviceId = allocate(row.deviceId, createLocalDeviceId());
  const ids = row.points.map(entry => allocate(entry.original.pointId, createLocalPointId()));
  return { ...row, deviceId, connectionLinks: remapLinks(row.connectionLinks, mapping),
    points: row.points.map((entry, i) => {
      // 原始扩展仅由生成器写入已验证的引用，不从用户填写的扩展字符串猜测身份。
      const links = entry.original.additionalConfig as TemplateInstance["connectionLinks"];
      const identity = { deviceId, pointId: ids[i], additionalConfig: remapLinks(links, mapping) };
      return { ...entry, original: Object.freeze({ ...entry.original, ...identity }), point: { ...entry.point, ...identity } };
    }) };
}

export function activeTemplate(detail: Detail, latest: Detail) {
  return detail.outline.latest && detail.outline.active && !detail.portable.incompatible
    && latest.outline.templateId === detail.outline.templateId && latest.outline.version === detail.outline.version
    && latest.outline.latest === true && latest.outline.active === true && !latest.portable.incompatible
    && latest.portable.document === detail.portable.document;
}

/** 只生成新增候选，不传沿用修订、不覆盖、不触发采集；原始草稿与返回载荷相互隔离。 */
export function previewTemplateInstance(draft: TemplateInstance): TemplatePreview {
  const { deviceId, deviceName, schema, connection, interval } = draft;
  const issues: PreviewIssue[] = [];
  const connectionFields = schema.connectionFields ?? [];
  const pointFields = schema.pointFields ?? [];
  const cloudTarget = draft.cloudTarget.enabled ? { ...draft.cloudTarget }
    : { enabled: false, topologyEnabled: false, deviceType: "SUB_DEVICE" };
  const adaptive = { ...DEFAULT_ADAPTIVE_CONFIG, baseCollectionInterval: interval,
    minCollectionInterval: Math.min(interval, DEFAULT_ADAPTIVE_CONFIG.minCollectionInterval),
    maxCollectionInterval: Math.max(interval, DEFAULT_ADAPTIVE_CONFIG.maxCollectionInterval) };
  try {
    if (!cloudTarget.enabled && (draft.cloudTarget.topologyEnabled || draft.cloudTarget.productKey?.trim() || draft.cloudTarget.deviceName?.trim())) {
      issues.push({ reason: "请启用云上报，或清空云端身份与拓扑注册" });
    }
    if (interval > 2147483647) issues.push({ reason: "采集周期超出允许范围" });
    for (const field of connectionFields) {
      if (!draft.reenter.includes(field.name) && !field.required) continue;
      const value = String(connection[field.name] ?? "").trim();
      if (!value || (field.type === "object" && /^(?:null|\{\s*\})$/.test(value))) {
        if (value || !field.required) issues.push({ reason: `${field.label || field.name} 须逐台重新录入` });
      }
    }
    if (connection.authType === "USERNAME" && (!String(connection.username ?? "").trim() || !String(connection.password ?? "").trim())) {
      issues.push({ reason: "用户名认证须重新输入用户名及密码" });
    }
    if (connection.snmpVersion === "3" && (!connection.snmpSecurityName
      || (connection.snmpSecurityLevel !== "noAuthNoPriv" && !connection.snmpAuthPassword)
      || (connection.snmpSecurityLevel === "authPriv" && !connection.snmpPrivPassword))) {
      issues.push({ reason: "请按 SNMPv3 安全级别重新输入认证信息" });
    }
    const positions = new Map<DataPoint, number>();
    const reports = new Set<string>();
    const points = draft.points.map(({ point, original, extensions, reportField }, pointIndex) => {
      const fieldName = reportField.trim() || point.pointCode?.trim() || "";
      if (reports.has(fieldName)) issues.push({ pointIndex, reason: `第 ${pointIndex + 1} 点上报映射重复` });
      reports.add(fieldName);
      const row = { ...point, deviceName: deviceName.trim(), additionalConfig: { ...original.additionalConfig, reportField: fieldName } };
      if (!point.pointId || point.pointId !== original.pointId || point.deviceId !== original.deviceId || point.deviceId !== deviceId
        || !schema.dataTypes?.includes(point.dataType ?? "")) {
        issues.push({ pointIndex, reason: "点位身份、归属或数据类型不兼容" });
      }
      for (const reason of validateProtocolModel(pointFields, extensions)) issues.push({ pointIndex, reason });
      for (const field of pointFields) {
        const value = extensions[field.name];
        if (value == null || value === "") continue;
        if (field.name.split(".").some(segment => ["__proto__", "prototype", "constructor"].includes(segment))) {
          throw new Error();
        }
        try { setPathValue(row, protocolPointFieldPath(field), field.type === "object" ? JSON.parse(String(value)) : value); }
        catch { issues.push({ pointIndex, reason: "点位扩展必须是有效的 JSON 对象" }); }
      }
      positions.set(row, pointIndex);
      return row;
    });
    for (const issue of localIssues({ deviceId, deviceName, protocol: schema.protocol, connection, connectionFields,
      pointFields, adaptive, cloudTarget, points }, point => String(positions.get(point)))) {
      issues.push({ reason: issue.reason, pointIndex: issue.rowKey == null ? undefined : Number(issue.rowKey) });
    }
    if (issues.length) return { deviceId, issues };
    const checked = preparePointJson(points, pointFields);
    if (!checked.ok) return { deviceId, issues: [{ pointIndex: checked.issue.index, reason: "点位扩展类型、范围或选项不符" }] };
    const candidate = buildConnectionPayload(connectionFields, connection, { deviceId, deviceName: deviceName.trim(), connectionType: schema.protocol });
    Object.assign(candidate.extJson as Record<string, unknown>, draft.connectionLinks);
    const payload = buildLocalDevicePayload({ deviceId, deviceName, protocol: schema.protocol, adaptive, points,
      connection: candidate,
      cloudTarget, overwrite: false, startAfterSave: false });
    if (payload.device.id !== deviceId || payload.device.deviceId !== deviceId || payload.connection.deviceId !== deviceId
      || payload.points.some((p, i) => p.pointId !== draft.points[i].point.pointId || p.deviceId !== deviceId)
      || payload.connection.connectionType !== schema.protocol || payload.connection.deviceName !== payload.device.deviceName
      || /\*{6}|"(?:\*{3,}|•{3,}|\[REDACTED\])"/i.test(JSON.stringify(payload))) {
      return { deviceId, issues: [{ reason: "身份或归属不符，或存在掩码；请重新录入" }] };
    }
    try {
      const target = templateTarget(payload.device, payload.connection);
      if (target.host && !target.url && !target.port && connectionFields.some(field => ["port", "endpointPort"].includes(field.name))) {
        return { deviceId, issues: [{ reason: "使用主机地址时须重新填写端口" }] };
      }
    }
    catch { return { deviceId, issues: [{ reason: "请填写唯一、无凭据和查询串的端点或串口，核对主机、端口和地址别名" }] }; }
    return { deviceId, issues, payload };
  } catch {
    return { deviceId, issues: [...issues, { reason: "连接或点位扩展格式不正确" }] };
  }
}
