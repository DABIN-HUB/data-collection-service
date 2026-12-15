import { requestEnvelope } from "@/api/http";

export interface Group {
  groupId: string;
  parentId?: string | null;
  name: string;
  sortOrder: number;
}
export interface Directory {
  revision: string;
  groups: Group[];
  members: Array<{ deviceId: string; groupId?: string | null }>;
}
export interface Removal { baseRevision: string; groupId: string; targetId: string }
export interface Migration { removal: Removal; deviceIds: string[] }
export interface Receipt { id: string; revision: string }
export interface Selection { templateId: string; version: number }
export interface Outline extends Selection {
  name: string;
  protocol: string;
  model: string;
  active: boolean;
  latest: boolean;
}
export interface Library { revision: string; versions: Outline[] }
export interface Portable { document: string; incompatible: string }
export interface Detail { outline: Outline; portable: Portable }
export interface TemplateTarget {
  deviceId: string;
  deviceName: string;
  protocol: string;
  host: string;
  port: number | null;
  url: string;
  serialPort: string;
  station: string;
  productKey: string;
  cloudName: string;
}
export type TemplateKind = "DEVICE" | "POINTS" | "PROJECT";
export interface Extraction {
  baseRevision: string;
  kind: TemplateKind;
  sourceId: string;
  name: string;
  model: string;
}

const base = "/api/config/catalog";
async function catalog<T>(path: string, data?: object): Promise<T> {
  const result = await requestEnvelope<T>({ url: base + path, method: data ? "POST" : "GET", data });
  if (result?.code !== 200 || (result.status !== undefined && result.status !== "success")
    || result.data == null || result.success === false) throw new Error("目录响应未确认");
  return result.data;
}

/** 移至未分组的回执 ID 是空串；新增对象则必须返回新身份。修订始终按字符串核对。 */
async function commit(path: string, data: object, baseRevision: string, expected?: string) {
  const receipt = await catalog<Receipt>(path, data);
  if (typeof receipt?.id !== "string" || (expected === undefined ? !receipt.id.trim() : receipt.id !== expected)
    || typeof receipt.revision !== "string" || !/^\d+$/.test(receipt.revision)
    || BigInt(receipt.revision) < BigInt(baseRevision) || (path.startsWith("/templates/") && BigInt(receipt.revision) === BigInt(baseRevision))
    || "committed" in receipt) throw new Error("目录回执未确认");
  return receipt;
}

function portable(value: Portable) {
  if (typeof value?.document !== "string" || !value.document || typeof value.incompatible !== "string") {
    throw new Error("模板兼容性未确认");
  }
  return value;
}

function validOutline(value: Outline) {
  return typeof value?.templateId === "string" && !!value.templateId.trim() && Number.isSafeInteger(value.version)
    && value.version > 0 && typeof value.active === "boolean" && typeof value.latest === "boolean"
    && [value.name, value.model, value.protocol].every(text => typeof text === "string" && !!text.trim());
}

function key(item: Selection): Selection {
  return { templateId: item.templateId, version: item.version };
}

export const projectCatalog = {
  groups: () => catalog<Directory>("/groups"),
  save: (baseRevision: string, group: Group) => commit("/groups/save", { baseRevision, ...group }, baseRevision, group.groupId || undefined),
  assign: (baseRevision: string, targetId: string, deviceIds: string[]) =>
    commit("/groups/assign", { baseRevision, targetId, deviceIds }, baseRevision, targetId),
  preview: (removal: Removal) => catalog<Migration>("/groups/preview", removal),
  remove: (migration: Migration) => commit("/groups/remove", migration, migration.removal.baseRevision, migration.removal.groupId),
  async library() {
    const result = await catalog<Library>("/templates");
    if (typeof result.revision !== "string" || !/^\d+$/.test(result.revision) || !Array.isArray(result.versions)
      || !result.versions.every(validOutline)) throw new Error("模板清单不完整");
    const seen = new Set<string>();
    const heads = new Map<string, number>();
    for (const item of result.versions) {
      const id = `${item.templateId}:${item.version}`;
      if (seen.has(id)) throw new Error("模板版本重复");
      seen.add(id);
      heads.set(item.templateId, Math.max(item.version, heads.get(item.templateId) ?? 0));
    }
    if (result.versions.some(item => item.latest !== (item.version === heads.get(item.templateId)) || (item.active && !item.latest))) {
      throw new Error("模板最新版本无法核实");
    }
    return result;
  },
  async detail(item: Selection) {
    const result = await catalog<Detail>("/templates/detail", key(item));
    if (!validOutline(result.outline) || result.outline.templateId !== item.templateId || result.outline.version !== item.version) {
      throw new Error("模板版本不匹配");
    }
    portable(result.portable);
    return result;
  },
  async checkTarget(baseRevision: string, target: TemplateTarget) {
    const result = await catalog<{ deviceId: string; revision: string; occupied: boolean }>("/templates/check-target", { baseRevision, target });
    if (result.deviceId !== target.deviceId || result.revision !== baseRevision || typeof result.occupied !== "boolean") {
      throw new Error("设备目标预检回执无法核实");
    }
    return result.occupied;
  },
  extract: (input: Extraction) => catalog<Portable>("/templates/extract", input).then(portable),
  inspect: (document: string) => catalog<Portable>("/templates/inspect", { document }).then(portable),
  publish: (baseRevision: string, document: string, previous?: Selection) =>
    commit("/templates/publish", { baseRevision, document, previous: previous && key(previous) }, baseRevision, previous?.templateId),
  disable: (baseRevision: string, item: Selection) =>
    commit("/templates/disable", { baseRevision, selection: key(item) }, baseRevision, item.templateId)
};
