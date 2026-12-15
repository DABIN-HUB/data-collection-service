import { getLocalDevice } from "@/api/config.api";
import { previewConfigChange } from "@/api/config-version.api";
import { projectCatalog, type Extraction } from "@/api/project-catalog.api";
import { verifiedLocalReadback, type LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import { getPathValue } from "@/components/protocol/protocol-form-utils";
import type { LocalDevicePayload } from "@/features/device/utils/local-device-utils";
import { pointDifferences } from "@/features/point/utils/point-readback";
import { templateTarget } from "./template-target";
import { copySource, portableDocument, TemplateInputError } from "./template-references";

import { useProjectGroups } from "@/stores/project-groups.store";
import { useProtocolStore } from "@/stores/protocol.store";
import { verifyActor } from "@/features/acceptance/evidence";

/** 与保存绑定的服务端主体复核；焦点触发的并行检查不能替代本次结果。 */
export async function verifyCatalog(actor: string, revision: string, current: () => boolean) {
  if (!current()) throw new Error();
  const library = await projectCatalog.library();
  if (!current() || library.revision !== revision) throw new TemplateInputError("目录修订已变化，未提交。请重读并重新核对。");
  await verifyActor(actor, current);
  if (!current()) throw new Error();
}

/** 提取接口只含便携字段，按同一目录快照的成员顺序逐个核实被省略的身份和引用。 */
export async function extractChecked(input: Extraction, copying: boolean, current: () => boolean) {
  const groups = useProjectGroups();
  const view = groups.directory;
  if (!current() || !groups.verified || !view || view.revision !== input.baseRevision) throw new Error();
  const ids = input.kind === "PROJECT" ? Array.from(view.members).filter(([, group]) =>
    view.paths.get(group)?.ancestors.includes(input.sourceId)).map(([id]) => id) : [input.sourceId];
  const owns = () => current() && view === groups.directory && groups.verified;
  if (!ids.length || ids.length > 100 || ids.some(id => !groups.local.has(id))) throw new Error();
  const portable = await projectCatalog.extract(input);
  if (!owns()) throw new Error();
  const doc = portableDocument(portable.document);
  if (doc.kind !== input.kind || doc.name !== input.name || doc.model !== input.model || doc.profiles.length !== ids.length) throw new Error();
  let source;
  for (const [i, id] of ids.entries()) {
    if (!owns()) throw new Error();
    const { snapshot } = await localSnapshot(id);
    if (!owns()) throw new Error();
    const profile = doc.profiles[i];
    const checked = copySource(snapshot, id, profile, copying, i, useProtocolStore().protocolMap[profile.protocol]?.connectionFields);
    if (copying) source = checked;
  }
  if ((await projectCatalog.library()).revision !== input.baseRevision || !owns()) {
    throw new TemplateInputError("提取期间目录发生变化，请重读清单后重新选择来源。");
  }
  return { portable, source };
}

/** 批前仅审阅。票据不跨行复用，正式保存仍由共享流程重新校验和确认。 */
export async function checkInstance(payload: LocalDevicePayload, revision: string, current: () => boolean) {
  if (!current()) throw new Error();
  const { device, connection, points } = payload;
  const target = templateTarget(device, connection);
  if (await projectCatalog.checkTarget(revision, target)) return "设备身份、名称、连接目标或云端身份已被占用";
  if (!current()) return "清单或草稿已变化";
  const check = await previewConfigChange(target.deviceId, {
    kind: "TEMPLATE_CREATE", catalogRevision: revision, baseRevision: 0, baseVersion: 0, replaceAll: false, startAfterSave: false,
    device, connection, points
  });
  if (check.impact.identityConflicts.length) return "点位身份已被占用";
  if (check.impact.maskedValue) return "请重新输入敏感字段，不能使用掩码";
  if (!current() || check.blockedReason || !check.changed || check.impact.added !== points.length
    || check.impact.replaceAll || check.impact.physicalChanges || !check.expiresAt || check.expiresAt <= Date.now()
    || check.impact.removed || check.impact.modified || !check.ticket) return "新增影响与草稿不符，请核对点表和目标";
  return "";
}

async function localSnapshot(id: string) {
  const response = await getLocalDevice(id);
  const snapshot = verifiedLocalReadback(response, id);
  const { device, connection, points } = snapshot;
  if (!device || !connection || !Array.isArray(points) || response.persistedRevision == null
    || (response.bundle?.persistedRevision != null && response.bundle.persistedRevision !== response.persistedRevision)
    || (response.pointCount != null && response.pointCount !== points.length)
    || response.committed !== undefined || response.deviceIds !== undefined || response.reconciled === false
    || device.configSource !== "local" || device.temporaryConfig !== true
    || (device.sourceScope != null && device.sourceScope !== "local:default")
    || (device.id != null && device.id !== id) || connection.deviceId !== id
    || points.some(point => point.deviceId !== id)) throw new TemplateInputError("本地来源、修订或点位归属不一致，无法安全映射。");
  return { snapshot, response, device, connection, points };
}

function connectionLinks(value: unknown) {
  return JSON.stringify(Object.entries(value ?? {}).filter(([key]) => /(?:point|device)Ids?$/i.test(key)).sort());
}

/** 回读只保留能比对的投影，不保留可重发的连接与凭据。 */
export function reviewSnapshot({ device, connection, points }: LocalDevicePayload) {
  return { target: templateTarget(device, connection), device, points, links: connectionLinks(connection.extJson) };
}

/** 禁止将回读当成提交回执；仅报告可比较的字段范围，不回显值、凭据或错误原文。 */
export async function compareInstance(id: string, submitted: ReturnType<typeof reviewSnapshot>, receipt?: LocalSaveOutcome) {
  const { response, device, connection, points } = await localSnapshot(id);
  if (!response.persistedRevision) throw new Error();
  const expected = submitted.target;
  const actual = templateTarget(device, connection);
  const differences: string[] = [];
  if (receipt && (receipt.configVersion !== response.configVersion || receipt.persistedRevision !== response.persistedRevision)) {
    differences.push("回执版本");
  }
  if (actual.deviceId !== id || expected.deviceId !== id || device.collectionInterval !== submitted.device.collectionInterval
    || device.connectionType !== submitted.device.connectionType || connection.connectionType !== expected.protocol
    || connection.deviceName !== expected.deviceName
    || JSON.stringify(actual) !== JSON.stringify(expected)) differences.push("设备或连接目标");
  if (submitted.links !== connectionLinks(connection.extJson)) differences.push("连接内部引用");
  const cloud = device.cloudTarget;
  if (!cloud || typeof cloud !== "object" || Array.isArray(cloud)
    || !["enabled", "deviceType", "topologyEnabled"].every(name => getPathValue(cloud, name) === getPathValue(submitted.device.cloudTarget, name))) {
    differences.push("云端设置");
  }
  if (pointDifferences(submitted.points, points, id).length || points.some((p, i) => p.pointId !== submitted.points[i]?.pointId)) {
    differences.push("点位身份、顺序或内容");
  }
  const status = differences.length ? `${differences.join("、")}与提交草稿有差异` : "设备身份、目标、周期及点表核对一致";
  return { matches: differences.length === 0,
    message: `当前修订 ${response.persistedRevision}：${status}。不核对凭据；当前快照不能证明本次提交或运行状态。` };
}
