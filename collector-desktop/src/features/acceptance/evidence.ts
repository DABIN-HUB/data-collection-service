import { getBuildOrigin } from "@/api/build-origin.api";
import { projectCatalog, type Directory } from "@/api/project-catalog.api";
export { verifyActor } from "@/stores/access.store";

export function count(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

export function validId(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.trim() === value && value !== "." && value !== "..";
}

/** 仅在按需读取的授权目录内匹配本地身份，不以项目名称或缓存选择替代归属。 */
export function projectScope(directory: Directory, deviceId: string) {
  const members = directory.members.filter(member => member.deviceId === deviceId);
  if (!validId(deviceId) || !/^\d+$/.test(directory.revision) || members.length !== 1) throw new Error();
  const path: string[] = [];
  const groups = new Map(directory.groups.map(group => [group.groupId, group]));
  if (groups.size !== directory.groups.length) throw new Error();
  let groupId = members[0].groupId;
  while (groupId != null) {
    const item = groups.get(groupId);
    if (!item || !validId(groupId) || !item.name || path.length >= 4) throw new Error();
    path.unshift(item.name);
    groupId = item.parentId;
  }
  return { deviceId, path: path.join(" / ") || "未分组", groupId: members[0].groupId ?? "", revision: directory.revision };
}

export async function readScope(deviceId: string) {
  return projectScope(await projectCatalog.groups(), deviceId);
}

export async function candidate(requireReadable = false) {
  const request = getBuildOrigin();
  const result = requireReadable ? await request : await request.catch(() => null);
  // 旧报告使用过候选证据时，读取不可用不能按已确认的版本变化处理。
  if (requireReadable && (!result || result.status === "UNAVAILABLE")) throw new Error();
  const origin = result?.origin;
  if (result?.status !== "ENTRY_MATCHED" || !origin || !/^[a-f\d]{64}$/i.test(origin.entrySha256)) return "";
  return `网页入口 ${origin.desktopVersion} · ${origin.revision ?? "修订未知"} · ${origin.modified === false ? "干净" : "有变化或未知"} · SHA256 ${origin.entrySha256}`;
}

export interface Report {
  title: string;
  actor: string;
  generatedAt: number;
  facts: string[][];
  headers: string[];
  rows: string[][];
}

/** 交付清单只接受显式投影后的字段。拒绝疑似凭据、链接、控制字符和超长自由文本。 */
export function safeText(text: unknown) {
  return typeof text === "string" && text.length <= 256 && !/[\p{Cc}\p{Cf}]|:\/\/|[?&=]|secret|password|bearer|token|密钥|密码|口令|private.key/iu.test(text)
    ? text.trim() : "";
}

export function iso(time?: number | null) {
  return count(time) && time > 0 && time <= 8640000000000000 ? new Date(time).toISOString() : "未提供";
}
