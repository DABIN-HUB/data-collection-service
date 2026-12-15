import { defineStore } from "pinia";

import { classifyConfigCommitResponse, getDeviceConfigBundle, validateDeviceConfigBundle } from "@/api/config.api";
import { ConfigPreviewError, saveWithConfigImpact } from "@/features/device/composables/useConfigSaveImpact";
import { ApiRequestError } from "@/api/http";
import { applyPointBatchEdit, buildIncrementalPoints, defaultCollectionMode, normalizePointRows, type BuildIncrementalPointsOptions, type PointBatchEditPayload } from "@/features/point/utils/point-editor-utils";
import type { DataPoint } from "@/types/point";
import { computed, reactive, watch } from "vue";
import { pointJsonText, preparePointJson, type PointJsonField, type PointJsonIssue, type PointJsonText } from "@/features/point/utils/point-json-draft";
import { pointDifferences, verifyPointIdentities } from "@/features/point/utils/point-readback";
import type { DeviceConfigBundleResponse } from "@/types/config";
import type { ProtocolFieldConfig } from "@/types/protocol";
import { useAccessStore } from "./access.store";
import { useAppStore } from "./app.store";
import { createUniqueCode } from "@/features/point/utils/point-draft-utils";

type Bundle = Required<Pick<DeviceConfigBundleResponse, "device" | "connection" | "points" | "configVersion" | "persistedRevision">>;
type SavePhase = "validate" | "commit" | "readback";
interface PointDraft {
  actor: string;
  session: number;
  version: number;
  generation: number;
  loading: boolean;
  dirty: boolean;
  replaceAll?: boolean;
  error: string;
  notice: string;
  review: string;
  base?: Bundle;
  points: DataPoint[];
  selected: string[];
  raw: Map<string, PointJsonText>;
  issue?: PointJsonIssue;
  comparison?: { bundle: Bundle; differences: string[]; version: number };
}

function validVersion(value: unknown): value is number {
  return Number.isSafeInteger(value) && Number(value) >= 0;
}

function verifiedBundle(response: DeviceConfigBundleResponse, id: string): Bundle {
  const { device, connection, points, configVersion, persistedRevision } = response;
  if (response.deviceId !== id || device?.deviceId !== id || !connection || typeof connection !== "object" || Array.isArray(connection)
    || (connection.deviceId != null && connection.deviceId !== id) || !Array.isArray(points)
    || !validVersion(configVersion) || !validVersion(persistedRevision)) throw new Error("设备配置或修订不完整");
  verifyPointIdentities(points, id);
  return { device, connection, points, configVersion, persistedRevision };
}

function clone<T>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T;
}

function install(draft: PointDraft, bundle: Bundle) {
  const rows = clone(bundle.points);
  draft.base = bundle;
  draft.points = rows;
  draft.selected = [];
  draft.raw.clear();
  draft.comparison = draft.issue = undefined;
  draft.error = draft.review = draft.notice = "";
  draft.dirty = false;
  draft.replaceAll = false;
  draft.version++;
}
function changed(draft: PointDraft) {
  draft.version++;
  draft.dirty = true;
  draft.comparison = draft.issue = undefined;
  draft.notice = draft.error = "";
}

/** 草稿与写锁属于设备，页面只持有一次挂载的会话号，设备 ID 相同不能恢复旧回调的写入权。 */
export const usePointStore = defineStore("point", () => {
  const app = useAppStore();
  const access = useAccessStore();
  const drafts = reactive(new Map<string, PointDraft>());
  const writes = reactive(new Map<string, SavePhase>());
  let sequence = 0;
  const isSaving = (id: string) => writes.has(id);
  const isLoading = (id: string) => !!drafts.get(id)?.loading;
  const getPoints = (id: string) => drafts.get(id)?.points ?? [];
  const getSelectedIds = (id: string) => drafts.get(id)?.selected ?? [];
  const errorFor = (id: string) => drafts.get(id)?.error ?? "";
  function protectedDraft(id: string) {
    const draft = drafts.get(id);
    return !!(draft?.dirty || draft?.raw.size || draft?.review || isSaving(id));
  }
  function beforeUnload(event: BeforeUnloadEvent) {
    event.preventDefault();
    event.returnValue = "";
  }
  watch(() => writes.size > 0 || [...drafts.keys()].some(protectedDraft), (value, _, cleanup) => {
    if (!value || typeof window === "undefined") return;
    window.addEventListener("beforeunload", beforeUnload);
    cleanup(() => window.removeEventListener("beforeunload", beforeUnload));
  }, { flush: "sync" });
  watch([() => app.sessionEpoch, () => app.serverUrl, () => app.sessionChanges], () => drafts.clear(), { flush: "sync" });
  watch(() => access.actorId, actor => {
    if (actor) for (const [id, draft] of drafts) if (actor !== draft.actor) drafts.delete(id);
  }, { flush: "sync" });

  function open(id: string) {
    if (!id || id !== id.trim() || !access.can("CONFIG_MANAGE")) return 0;
    const session = ++sequence;
    const draft = drafts.get(id);
    if (draft && protectedDraft(id) && draft.actor === access.actorId) {
      draft.session = session;
      draft.generation++;
      draft.loading = false;
      draft.comparison = undefined;
    } else {
      drafts.set(id, { actor: access.actorId, session, version: 0, generation: 0, loading: false,
        dirty: false, error: "", notice: "", review: "", points: [], selected: [], raw: new Map() });
    }
    return session;
  }
  function close(id: string, session: number, discard = false) {
    const draft = drafts.get(id);
    if (!draft || draft.session !== session) return;
    draft.session = 0;
    draft.generation++;
    draft.loading = false;
    draft.comparison = undefined;
    const phase = writes.get(id);
    if (phase === "commit" || phase === "readback") {
      draft.review = phase === "commit" ? "提交结果尚未核实，请回读对比，勿重复提交。" : "已保存，但回读被中断，请重新回读对比。";
    }
    if (!protectedDraft(id) || (discard && !phase)) drafts.delete(id);
  }
  function current(id: string, session: number) {
    const draft = drafts.get(id);
    return !!session && draft?.session === session && draft.actor === access.actorId && access.can("CONFIG_MANAGE");
  }
  function editable(id: string) {
    const draft = drafts.get(id);
    return draft?.base && current(id, draft.session) && !draft.loading && !draft.review && !isSaving(id) ? draft : undefined;
  }
  async function load(id: string, explicit = false, isCurrent: (target: string) => boolean = () => true) {
    const draft = drafts.get(id);
    if (!draft || !current(id, draft.session) || isSaving(id) || !isCurrent(id) || (!explicit && protectedDraft(id))) return;
    const { session, version } = draft;
    const generation = ++draft.generation;
    const auth = access.generation;
    const ownsRead = () => current(id, session) && isCurrent(id) && generation === draft.generation && auth === access.generation && version === draft.version;
    draft.loading = true;
    draft.error = draft.notice = "";
    draft.comparison = undefined;
    try {
      const response = await getDeviceConfigBundle(id);
      if (!ownsRead()) return;
      const bundle = verifiedBundle(response, id);
      if (protectedDraft(id)) {
        if (draft.base && (draft.base.persistedRevision !== bundle.persistedRevision || draft.base.configVersion !== bundle.configVersion)) {
          draft.review ||= "草稿基线与回读版本不同，请对比后决定是否放弃草稿。";
        }
        const differences = pointDifferences(draft.points, bundle.points, id);
        if (draft.raw.size) differences.unshift("未应用的 JSON 原文已保留，以下仅比较表单中的字段。");
        draft.comparison = { bundle, differences, version };
      } else install(draft, bundle);
    } catch {
      if (!ownsRead()) return;
      if (!protectedDraft(id)) draft.base = undefined;
      draft.error = "读取失败或设备、点位、修订无法核实，请重新读取配置。";
    } finally {
      if (draft.generation === generation) draft.loading = false;
    }
  }
  function adopt(id: string, session: number, version: number, generation: number) {
    const draft = drafts.get(id);
    if (!draft?.comparison || !current(id, session) || isSaving(id) || draft.loading || version !== draft.version
      || version !== draft.comparison.version || draft.generation !== generation) return;
    install(draft, draft.comparison.bundle);
  }
  function setSelectedIds(id: string, ids: string[]) {
    const draft = editable(id);
    if (draft) draft.selected = ids;
  }
  function updateCell(id: string, pointId: string, field: keyof DataPoint, value: unknown) {
    const draft = editable(id);
    const point = draft?.points.find(row => row.pointId === pointId);
    if (!draft || !point || field === "pointId" || field === "deviceId" || field === "id") return;
    if ((field === "alarmRule" || field === "additionalConfig") && draft.raw.has(pointId)) return;
    point[field] = value;
    changed(draft);
  }
  function editJson(id: string, row: DataPoint, field: PointJsonField, value: string) {
    const draft = editable(id);
    if (!draft || !row.pointId || !draft.points.includes(row)) return;
    const raw = draft.raw.get(row.pointId) ?? pointJsonText(row);
    draft.raw.set(row.pointId, { ...raw, [field]: value });
    changed(draft);
  }
  function discardJson(id: string, pointId: string) {
    const draft = editable(id);
    if (draft?.raw.delete(pointId)) changed(draft);
  }
  function applyJson(id: string, fields: ProtocolFieldConfig[], point?: DataPoint, formatOnly = false) {
    const draft = editable(id);
    if (!draft || (point && !draft.points.includes(point))) return false;
    const pending = new Map(draft.raw);
    if (point?.pointId && !pending.has(point.pointId)) pending.set(point.pointId, pointJsonText(point));
    // 定位其他行错误后可能同时有多行原文，应用和格式化不得略过其中一行。
    const rows = point ? draft.points.filter(row => pending.has(row.pointId ?? "")) : draft.points;
    const result = preparePointJson(rows, fields, pending);
    if (!result.ok) {
      const index = Math.max(0, draft.points.indexOf(rows[result.issue.index]));
      draft.issue = { ...result.issue, index, message: result.issue.message.replace(/^点位 \d+/, `点位 ${index + 1}`) };
      return false;
    }
    draft.issue = undefined;
    if (!pending.size) return true;
    result.points.forEach((candidate, i) => {
      if (!candidate.pointId || !pending.has(candidate.pointId)) return;
      if (formatOnly) draft.raw.set(candidate.pointId, pointJsonText(candidate));
      else {
        const row = rows[i];
        row.additionalConfig = candidate.additionalConfig;
        row.alarmRule = candidate.alarmRule;
        draft.raw.delete(candidate.pointId);
      }
    });
    changed(draft);
    return true;
  }
  function mutateRows(id: string, change: (draft: PointDraft, mode: string) => DataPoint[], clearSelection = false) {
    const draft = editable(id);
    if (!draft || draft.raw.size) return false;
    const next = change(draft, defaultCollectionMode(draft.base?.device.protocolType));
    verifyPointIdentities(next, id);
    draft.points = next;
    if (clearSelection) draft.selected = [];
    changed(draft);
    return true;
  }
  function addEmptyPoint(id: string, address = "") {
    return mutateRows(id, (draft, mode) => {
      const suffix = String(draft.points.length + 1).padStart(3, "0");
      return [...draft.points, ...normalizePointRows([{ deviceId: id, pointCode: createUniqueCode(draft.points, `point_${suffix}`), pointName: `点位${suffix}`,
        address, readWrite: "R", collectionMode: mode }], mode)];
    });
  }
  function appendGeneratedPoints(id: string, options: BuildIncrementalPointsOptions) {
    return mutateRows(id, (draft, mode) => [...draft.points,
      ...buildIncrementalPoints({ ...options, collectionMode: options.collectionMode || mode }).map(row => ({ ...row, deviceId: id }))]);
  }
  function replacePoints(id: string, points: DataPoint[], replaceAll = !!drafts.get(id)?.replaceAll) {
    return mutateRows(id, draft => {
      const next = clone(points);
      verifyPointIdentities(next, id);
      draft.replaceAll = replaceAll;
      return next;
    }, true);
  }
  function applyBatch(id: string, payload: PointBatchEditPayload) {
    mutateRows(id, draft => applyPointBatchEdit(draft.points, draft.selected, payload));
  }
  function removeSelected(id: string) {
    mutateRows(id, draft => {
      const selected = new Set(draft.selected);
      return draft.points.filter(point => !selected.has(point.pointId ?? ""));
    }, true);
  }

  async function save(id: string, isCurrent: (target: string) => boolean = () => false, fields: ProtocolFieldConfig[] = []) {
    const draft = editable(id);
    if (!draft?.base || !isCurrent(id) || !applyJson(id, fields)) return;
    const { session, version, generation, base } = draft;
    const auth = access.generation;
    const ownsWrite = () => current(id, session) && isCurrent(id) && auth === access.generation && version === draft.version
      && generation === draft.generation && draft.base === base;
    const payload = clone({ baseVersion: base.configVersion, baseRevision: base.persistedRevision,
      device: base.device, connection: base.connection, points: draft.points });
    draft.error = draft.notice = "";
    draft.comparison = undefined;
    writes.set(id, "validate");
    try {
      verifyPointIdentities(payload.points, id);
      const validation = await validateDeviceConfigBundle(id, payload);
      if (!ownsWrite()) return;
      const revision: unknown = "currentRevision" in validation ? validation.currentRevision : undefined;
      if (validation.currentVersion !== payload.baseVersion || (revision !== undefined && revision !== payload.baseRevision)) {
        draft.review = "配置版本或持久修订已变化，未提交。请回读对比。";
        return;
      }
      if (validation.valid !== true) { draft.error = "配置校验未通过，请检查设备、连接和点位字段。"; return; }
      if (!ownsWrite()) return;
      const result = await saveWithConfigImpact(id, payload, ownsWrite, !!draft.replaceAll, () => writes.set(id, "commit"));
      if (!result || !ownsWrite()) return;
      const outcome = classifyConfigCommitResponse(result, id);
      if (outcome !== "normal") {
        draft.review = outcome === "reconciled" ? "已提交并完成权威对账，请回读对比。" : "已提交，运行态待恢复，请回读核对并检查服务状态。";
        return;
      }
      if (!validVersion(result.configVersion) || !validVersion(result.persistedRevision) || result.persistedRevision < base.persistedRevision
        || result.reconciled === false || result.deviceIds !== undefined || result.previousVersion !== base.configVersion
        || result.pointCount !== payload.points.length) throw new Error("回执不完整");
      writes.set(id, "readback");
      const response = await getDeviceConfigBundle(id);
      if (!ownsWrite()) return;
      const bundle = verifiedBundle(response, id);
      const differences = pointDifferences(payload.points, bundle.points, id);
      if (bundle.configVersion !== result.configVersion || bundle.persistedRevision !== result.persistedRevision || differences.length) {
        draft.review = "已保存，但回读版本或点位字段不一致。请显式回读对比。";
        return;
      }
      install(draft, bundle);
      draft.notice = `点位已保存并核对，持久修订 ${bundle.persistedRevision}。`;
    } catch (error) {
      if (!ownsWrite()) return;
      if (error instanceof ConfigPreviewError) {
        if (error.conflict) draft.review = error.message;
        else draft.error = error.message;
      } else if (writes.get(id) === "readback") draft.review = "已保存，但回读失败。请重新回读对比。";
      else if (error instanceof ApiRequestError && (error.httpStatus === 409 || error.machineCode === "CONFIG_VERSION_CONFLICT"
        || error.machineCode === "CONFIG_PERSISTENCE_CONFLICT")) draft.review = "配置版本冲突，请回读对比。";
      else if (writes.get(id) === "validate") draft.error = "校验失败，未提交。请检查配置和服务连接。";
      else if (error instanceof ApiRequestError && error.machineCode !== "CONFIG_COMMIT_UNCONFIRMED" && [400, 422].includes(error.httpStatus ?? 0)) {
        draft.error = "提交被拒绝，请检查点位配置。";
      } else draft.review = "提交结果未确认，请显式回读对比，勿重复提交。";
    } finally {
      // 目标或协议在请求中失效，即使尚未卸载，也只允许原草稿进入核对状态。
      const phase = writes.get(id);
      if (drafts.get(id) === draft && draft.session === session && draft.base === base && !ownsWrite()
        && (phase === "commit" || phase === "readback")) {
        draft.review ||= phase === "readback" ? "已保存，但回读上下文已变化，请重新回读对比。" : "提交结果未核实，请回读对比，勿重复提交。";
      }
      writes.delete(id);
    }
  }

  function byDevice<T>(select: (base: Bundle) => T) {
    return computed(() => Object.fromEntries([...drafts].map(([id, draft]) => [id, draft.base && select(draft.base)])));
  }
  return { drafts, writes, open, close, current, editable, protectedDraft, getPoints, getSelectedIds, isSaving, isLoading, errorFor,
    configVersionByDevice: byDevice(base => base.configVersion), persistedRevisionByDevice: byDevice(base => base.persistedRevision),
    bundleDeviceByDevice: byDevice(base => base.device), bundleConnectionByDevice: byDevice(base => base.connection),
    load, adopt, setSelectedIds, updateCell, editJson, discardJson, applyJson, addEmptyPoint, appendGeneratedPoints,
    replacePoints, applyBatch, removeSelected, save };
});
