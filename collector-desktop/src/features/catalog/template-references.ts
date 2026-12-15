import { verifyPointIdentities } from "@/features/point/utils/point-readback";
import type { LocalDeviceBundle } from "@/features/device/utils/local-device-utils";
import type { TemplateDocument, TemplateProfile } from "./template-session";
import { getPathValue } from "@/components/protocol/protocol-form-utils";
import type { ProtocolFieldConfig } from "@/types/protocol";
import { secretField } from "./template-target";

/** 仅此类错误可直接显示。位置由本地生成，不拼入配置值或任意扩展键。 */
export class TemplateInputError extends Error {}

function reject(location: string, reason: string): never {
  throw new TemplateInputError(`${location}：${reason}，未生成草稿。`);
}

function fields(value: unknown, allowed: string[], location: string) {
  if (!value || typeof value !== "object" || Array.isArray(value) || Object.keys(value).some(key => !allowed.includes(key))) {
    reject(location, "存在格式 1 之外的字段，不能安全重映射身份、引用或扩展");
  }
}

/** 格式 1 不支持内嵌原设备、身份、规则或扩展。不能靠解构悄悄丢弃新格式的引用。 */
export function portableDocument(text: string): TemplateDocument {
  let document: TemplateDocument;
  try { document = JSON.parse(text); }
  catch { throw new TemplateInputError("模板不是有效的 JSON 文档。"); }
  checkPortable(document);
  return document;
}

export function checkPortable(document: TemplateDocument) {
  fields(document, ["format", "kind", "name", "model", "profiles"], "模板");
  if (document.format !== 1 || !["DEVICE", "POINTS", "PROJECT"].includes(document.kind)
    || typeof document.name !== "string" || typeof document.model !== "string"
    || !Array.isArray(document.profiles) || !document.profiles.length || document.profiles.length > 100
    || (document.kind !== "PROJECT" && document.profiles.length !== 1)) reject("模板", "版本、类别或设备数量不兼容");
  let total = 0;
  document.profiles.forEach((profile, index) => {
    const label = `第 ${index + 1} 台`;
    fields(profile, ["path", "protocol", "interval", "points"], label);
    if (typeof profile.protocol !== "string" || !Array.isArray(profile.path) || profile.path.some(part => typeof part !== "string")
      || (document.kind === "PROJECT") !== !!profile.path.length || !Number.isSafeInteger(profile.interval)
      || profile.interval < 100 || profile.interval > 2147483647 || !Array.isArray(profile.points) || !profile.points.length
      || (total += profile.points.length) > 5000) reject(label, "路径、周期或点表不兼容");
    const codes = new Set<string>();
    profile.points.forEach((point, i) => {
      const at = `${label}第 ${i + 1} 点`;
      fields(point, ["pointCode", "pointName", "address", "dataType", "unit", "scalingFactor", "offset"], at);
      const code = point.pointCode;
      if (typeof code !== "string" || !code.trim() || code !== code.trim() || codes.has(code)) reject(at, "点位标识缺失或重复，不能唯一映射");
      codes.add(code);
      if (typeof point.pointName !== "string" || !point.pointName.trim() || typeof point.dataType !== "string" || !point.dataType.trim()
        || (point.unit != null && typeof point.unit !== "string") || typeof point.address !== "string" || !/^\d{0,10}$/.test(point.address)
        || [point.scalingFactor, point.offset].some(value => value != null && !Number.isFinite(value))) reject(at, "点位建模字段不兼容");
    });
  });
}

type Links = Record<string, string | string[]>;
export interface CopySource {
  deviceId: string;
  revision: number;
  idsByCode: Map<string, string>;
  connection: Links;
  points: Map<string, Links>;
  reenter: string[];
}

// 仅识别直接、类型明确的本机 ID。表达式、嵌套结构及 pointRef（可表示地址或编码）都不能猜。
const known = /^(?:(?:source|target|linked|parent)(?:Point|Device)|point|device)Ids?$/;
const reference = /(?:device|point)[_.-]?(?:ids?|refs?|references?)$|^(?:refs?|references?|dependencies|expression|formula|script)$/i;
const embedded = /(?:point|device)[_.-]?(?:ids?|refs?)\s*["']?\s*[:=]|\b(?:point|device)\s*\(/i;

function containsLink(value: unknown, ids: Set<string>, depth = 0): boolean {
  if (depth > 24) return true;
  if (typeof value === "string") return ids.has(value) || embedded.test(value)
    || (value.match(/[\w.-]+/g) ?? []).some(token => ids.has(token));
  return !!value && typeof value === "object" && Object.entries(value).some(([key, item]) =>
    reference.test(key) || ids.has(key) || containsLink(item, ids, depth + 1));
}

/** 原始回读只在本函数内核对；返回值不含原始连接、规则、凭据、端点或云映射。 */
export function copySource(bundle: LocalDeviceBundle, deviceId: string, profile: TemplateProfile, copying: boolean,
  index = 0, connectionFields: ProtocolFieldConfig[] = []): CopySource {
  const label = `来源第 ${index + 1} 台`;
  const { device, connection, points, persistedRevision } = bundle;
  if (!device || !connection || !points || persistedRevision == null || points.length !== profile.points.length
    || (device.protocolType ?? device.connectionType) !== profile.protocol || connection.deviceId !== deviceId) {
    reject(label, "来源协议、身份或点表与提取快照不符");
  }
  try { verifyPointIdentities(points, deviceId); }
  catch { reject(label, "点位身份重复、缺失或归属不明，无法重映射"); }
  const idsByCode = new Map<string, string>();
  const ids = new Set([deviceId]);
  const portable = new Map(profile.points.map(point => [point.pointCode, point]));
  for (const [i, point] of points.entries()) {
    const code = point.pointCode;
    const field = portable.get(code);
    if (!code || !point.pointId || ids.has(point.pointId) || point.deviceId !== deviceId || idsByCode.has(code) || !field
      || field.dataType !== point.dataType || field.pointName !== point.pointName || (field.address && field.address !== point.address)
      || (field.unit ?? "") !== (point.unit ?? "") || (field.scalingFactor ?? null) !== (point.scalingFactor ?? null)
      || (field.offset ?? null) !== (point.offset ?? null)) {
      reject(`${label}第 ${i + 1} 点`, "无法按唯一标识匹配来源点位");
    }
    ids.add(point.pointId);
    idsByCode.set(code, point.pointId);
  }
  if (containsLink(device.authConfig, ids) || containsLink(connection.authParams, ids)) {
    reject(label, "认证参数疑似包含内部引用，不能安全重映射");
  }
  function links(extra: unknown, at: string): Links {
    const result: Links = {};
    if (extra == null) return result;
    if (typeof extra !== "object" || Array.isArray(extra)) reject(at, "扩展结构不明，无法重映射");
    for (const [key, value] of Object.entries(extra)) {
      if (!reference.test(key) && !ids.has(key) && !containsLink(value, ids)) continue;
      if (!copying) reject(at, "格式 1 不能保存内部引用，请改用设备复制或先处理引用");
      if (!known.test(key)) reject(at, "存在嵌套、表达式或未知引用，不能安全重映射");
      const many = key.endsWith("Ids");
      const list: unknown[] = many && Array.isArray(value) ? value : [value];
      if (many !== Array.isArray(value) || !list.length || list.some(id => typeof id !== "string" || !ids.has(id)
        || /device/i.test(key) !== (id === deviceId))) reject(at, `${key} 引用缺失、跨设备或类型不符`);
      result[key] = value as string | string[];
    }
    return result;
  }
  // 仅记需要重填的字段名。别名一侧为空，并不能证明另一侧没有凭据。
  const reenter = connectionFields.filter(field => (secretField(field) || /username|securityName/i.test(field.name))
    && (field.type !== "object" || /authParams|headers/i.test(field.name))
    && [connection, connection.extJson].some(container => {
      const value = getPathValue(container, field.name);
      return value != null && (typeof value === "object" ? Object.keys(value).length > 0 : !!String(value).trim());
    })).map(field => field.name);
  const source: CopySource = { deviceId, revision: persistedRevision, idsByCode, points: new Map(), reenter,
    connection: links(connection.extJson, `${label}连接扩展`) };
  for (const [i, point] of points.entries()) {
    const at = `${label}第 ${i + 1} 点`;
    const field = portable.get(point.pointCode);
    if ([field?.pointCode, field?.pointName, field?.unit, field?.address].some(value => value && containsLink(value, ids))) {
      reject(at, "建模字段含来源身份，不能作为普通文本复制");
    }
    let rule: unknown = point.alarmRule;
    if (typeof rule === "string" && rule.trim()) {
      try { rule = JSON.parse(rule); }
      catch { reject(at, "告警规则无法解析，不能核实内部引用"); }
    }
    if (containsLink(rule, ids)) reject(at, "告警规则可能包含内部引用，无法安全重映射");
    const refs = links(point.additionalConfig, `${at}扩展`);
    if (point.pointId && Object.keys(refs).length) source.points.set(point.pointId, refs);
  }
  return source;
}

/** 先完成全表分配，再解析前向、反向及自引用。不复制任何非引用扩展。 */
export function remapLinks(links: Links | undefined, mapping: Map<string, string>): Links {
  function resolve(old: string) {
    const id = mapping.get(old);
    if (!id || id === old) reject("来源", "引用没有独立的新身份");
    return id;
  }
  return Object.fromEntries(Object.entries(links ?? {}).map(([key, id]) => [key, Array.isArray(id) ? id.map(resolve) : resolve(id)]));
}
