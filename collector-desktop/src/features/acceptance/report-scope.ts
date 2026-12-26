import { projectCatalog, type Directory } from "@/api/project-catalog.api";
import { levels, UNGROUPED } from "@/stores/project-groups.store";
import { candidate, projectScope, safeText, validId } from "./evidence";
import type { Observation } from "./device-observation";

export type ReportMode = "单机" | "项目";
export const scenes = ["未核实", "仿真", "实机（人工声明）"];
export const MAX_DEVICES = 32;
export const MAX_POINTS = 20000;

/** 标识不能用相同的“已隐藏”占位，否则无法按设备和点位回查。 */
export function reportText(value: unknown) {
  const text = safeText(value);
  return /^[=+@＝＋－＠-]|[\p{Cs}<>\\]|(?:\d{1,3}\.){3}\d{1,3}|[\w.-]+@[\w.-]+|(?:api|access|device|product)[_ -]?key|authorization|cookie|credential|凭据|令牌|证书私钥|\beyJ[\w-]+\./iu.test(text) ? "" : text;
}

export function reportId(value: unknown) {
  if (!validId(value) || reportText(value) !== value) throw new Error();
  return value;
}

export async function reportCandidate(requireReadable = false) {
  const build = await candidate(requireReadable);
  // 只接受构建来源接口可核验的网页入口，不将它解释成安装包或整机版本。
  return /^网页入口 [\w.+-]+ · (?:[a-f\d]{40}|[a-f\d]{64}|修订未知) · (?:干净|有变化或未知) · SHA256 [a-f\d]{64}$/iu.test(build) ? build : "";
}

/** 只按当前设备所属顶层项目的稳定身份展开后代；同名、未分组、页面筛选均不形成项目。 */
function resolveScope(directory: Directory, anchor: string, mode: ReportMode, requiredMembers: readonly string[]) {
  if ((mode !== "单机" && mode !== "项目") || typeof directory.revision !== "string" || !/^\d+$/u.test(directory.revision)
    || !Array.isArray(directory.groups) || !Array.isArray(directory.members)) throw new Error();
  const origin = projectScope(directory, reportId(anchor));
  const groups = new Map(directory.groups.map(group => [group.groupId, group]));
  const paths = new Map<string, string[]>();
  for (const group of groups.values()) {
    if (!validId(group.groupId)) throw new Error();
    let id: string | null | undefined = group.groupId;
    const ids: string[] = [];
    while (id != null) {
      const item = groups.get(id);
      if (!item || !validId(id) || id === UNGROUPED || !validId(item.name) || ids.length >= levels.length) throw new Error();
      ids.unshift(id);
      id = item.parentId;
    }
    paths.set(group.groupId, ids);
  }
  const root = paths.get(origin.groupId)?.[0];
  const seen = new Set<string>();
  const members = [];
  for (const { deviceId, groupId } of directory.members) {
    if (!validId(deviceId) || seen.has(deviceId) || (groupId != null && !paths.has(groupId))) throw new Error();
    seen.add(deviceId);
    const ids = groupId == null ? [] : paths.get(groupId)!;
    if (mode === "单机" ? deviceId !== anchor : !root || ids[0] !== root) continue;
    const names = ids.map(id => groups.get(reportId(id))!.name);
    members.push({ deviceId: reportId(deviceId), groupId: groupId ?? "", ids, path: names.join(" / ") || "未分组" });
  }
  // 设备移出原项目仍可回查，但从本次可读目录消失时不能展示旧证据。
  if (requiredMembers.some(deviceId => !seen.has(deviceId))) throw new Error();
  // 原入口仍可读取但已移出项目时，旧项目仅可回查，不能形成新的项目范围。
  if (mode === "项目" && !root) return null;
  if (!members.some(item => item.deviceId === anchor)) throw new Error();
  members.sort((a, b) => a.deviceId < b.deviceId ? -1 : a.deviceId > b.deviceId ? 1 : 0);
  const project = root ? `${reportText(groups.get(root)?.name) || "名称已隐藏"}（${reportId(root)}）` : "未分组";
  return { mode, anchor, project, revision: directory.revision, members };
}

export type ReportScope = NonNullable<ReturnType<typeof resolveScope>>;
export async function readCurrentReportScope(anchor: string, mode: ReportMode, requiredMembers: readonly string[] = []) {
  return resolveScope(await projectCatalog.groups(), anchor, mode, requiredMembers);
}

export async function readReportScope(anchor: string, mode: ReportMode) {
  const scope = await readCurrentReportScope(anchor, mode);
  if (!scope) throw new Error();
  return scope;
}

export function sameScope(a: ReportScope, b: ReportScope | null) {
  return b !== null && JSON.stringify(a) === JSON.stringify(b);
}

export function matchesMember(scope: ReportScope, snapshot: Observation) {
  const member = scope.members.find(item => item.deviceId === snapshot.deviceId);
  return !!member && snapshot.scope.deviceId === member.deviceId && snapshot.scope.groupId === member.groupId
    && snapshot.scope.path === member.path && snapshot.scope.revision === scope.revision;
}
