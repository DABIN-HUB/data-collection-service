import { h, onScopeDispose, ref, watch } from "vue";
import { ElMessageBox } from "element-plus";
import { ApiRequestError } from "@/api/http";
import { commitConfigChange, previewConfigChange, type ConfigChange, type ConfigDraft, type ConfigPreview } from "@/api/config-version.api";
import { useAccessStore } from "@/stores/access.store";
import type { LocalDeviceConfigResponse } from "@/types/config";
import ConfigImpactDetails from "../components/ConfigImpactDetails.vue";

/** 预览失败不代表写入不明。只有正式提交的异常才交给原保存回执与回读流程处理。 */
export class ConfigPreviewError extends Error {
  constructor(message: string, readonly conflict = false) {
    super(message);
    this.name = "ConfigPreviewError";
  }
}

function buildChange(payload: ConfigDraft, replaceAll: boolean, catalogRevision?: string): ConfigChange {
  const local = "overwrite" in payload;
  const create = local && !payload.overwrite;
  const baseRevision = create ? payload.baseRevision ?? 0 : payload.baseRevision;
  const baseVersion = create ? payload.baseVersion ?? 0 : payload.baseVersion;
  if (baseRevision == null || !Number.isSafeInteger(baseRevision) || baseRevision < 0 || create !== (baseRevision === 0)
    || baseVersion == null || !Number.isSafeInteger(baseVersion) || baseVersion < 0 || !Array.isArray(payload.points)) {
    throw new ConfigPreviewError("缺少本地配置修订或运行版本，请核对草稿来源。");
  }
  if (catalogRevision !== undefined && (!create || !/^(0|[1-9]\d{0,18})$/u.test(catalogRevision)
    || replaceAll || (local && payload.startAfterSave))) throw new ConfigPreviewError("模板清单已失效，请重新核对。");
  const kind = catalogRevision !== undefined ? "TEMPLATE_CREATE" : create ? "CREATE" : local ? "LOCAL" : "BUNDLE";
  return { kind, catalogRevision, baseRevision, baseVersion, replaceAll,
    startAfterSave: local && payload.startAfterSave, device: payload.device, connection: payload.connection, points: payload.points };
}

/** 两次确认均为文本或 Vue 节点，不解析后端字段中的标记。取消时不发送写请求。 */
async function confirmImpact(id: string, preview: ConfigPreview, start: boolean, current: () => boolean): Promise<boolean> {
  const { impact } = preview;
  const blocked = !!preview.blockedReason || impact.identityConflicts.length > 0 || impact.maskedValue;
  try {
    await ElMessageBox.confirm(h(ConfigImpactDetails, { impact, isCurrent: current }),
      `${id} · ${preview.kind === "TEMPLATE_CREATE" ? "新建模板实例" : preview.kind === "CREATE" ? "新建配置" : `修订 ${preview.baseRevision}`} · ${start ? "保存并启动" : "仅保存"}`, {
        confirmButtonText: blocked ? "返回修改" : preview.confirmationRequired ? "继续核对" : "确认保存",
        cancelButtonText: "取消", closeOnClickModal: false, autofocus: false
      });
    if (!current() || blocked) return false;
    if (preview.confirmationRequired) {
      const risks = [impact.removed && `删除 ${impact.removed} 个点位`, impact.replaceAll && "整表替换",
        impact.cloudChanged && "变更云端目标", start && "提交后请求启动设备",
        impact.physicalChanges && `保留 ${impact.physicalChanges} 个点位身份并按物理含义分段`].filter(Boolean);
      await ElMessageBox.confirm(`再次确认对 ${id} 执行以下变更：${risks.join("、")}？`,
      "确认风险", { type: "warning", confirmButtonText: impact.physicalChanges ? "保留身份并保存" : "确认保存",
        cancelButtonText: "返回修改", closeOnClickModal: false, autofocus: false });
    }
    return current();
  } catch (error) {
    if (error === "cancel" || error === "close") return false;
    throw error;
  }
}

/** 非组件入口可直接调用。isCurrent 必须同步核验目标、草稿代次与页面归属，不能只比较设备名称。 */
export async function saveWithConfigImpact(id: string, payload: ConfigDraft, isCurrent: () => boolean,
  replaceAll = false, onCommit?: () => void, catalogRevision?: string): Promise<LocalDeviceConfigResponse | null> {
  const access = useAccessStore();
  const generation = access.generation;
  const raw = JSON.stringify(buildChange(payload, replaceAll, catalogRevision));
  const change: ConfigChange = JSON.parse(raw);
  const owns = () => generation === access.generation && access.can("CONFIG_MANAGE")
    && (!change.startAfterSave || access.can("DEVICE_CONTROL")) && isCurrent();
  if (!owns() || !id || change.device?.deviceId !== id) throw new ConfigPreviewError("当前目标或权限无法核实，未保存。");
  const invalid = ref(false);
  const stop = watch([owns, () => payload], () => { invalid.value = true; }, { deep: true, flush: "sync" });
  const active = () => !invalid.value && owns();
  let preview: ConfigPreview;
  try {
    preview = await previewConfigChange(id, change);
    if (!active() || !await confirmImpact(id, preview, change.startAfterSave, active)) return null;
    if (!active() || raw !== JSON.stringify(buildChange(payload, replaceAll, catalogRevision))) return null;
    if (!preview.expiresAt || preview.expiresAt <= Date.now()) throw new ConfigPreviewError("确认已过期，请重新预览。");
  } catch (error) {
    if (!active()) return null;
    if (error instanceof ConfigPreviewError) throw error;
    if (error instanceof ApiRequestError && (error.httpStatus === 409 || error.code === 409)) {
      throw new ConfigPreviewError("配置已变化，请保留草稿并重新核对。", true);
    }
    throw new ConfigPreviewError("影响预览失败，未提交。请核对点位身份、配置字段和服务状态。");
  } finally {
    stop();
  }
  if (!active()) return null;
  // 发送后不取消、不重试。调用方沿用原目标快照核对提交回执及回读，不覆盖新草稿。
  onCommit?.();
  return commitConfigChange(id, change, preview, true, preview.impact.physicalChanges > 0);
}

/** 每个编辑器实例独立持有请求代次；取消/过期返回空或抛出预览错误，永不降级到旧写接口。 */
export function useConfigSaveImpact() {
  const busy = ref(false);
  let epoch = 0;
  let disposed = false;
  function invalidate() { epoch++; }
  onScopeDispose(() => { disposed = true; invalidate(); });
  async function save(id: string, payload: ConfigDraft, isCurrent: () => boolean, replaceAll = false) {
    if (disposed || busy.value) return null;
    const ticket = ++epoch;
    busy.value = true;
    try {
      return await saveWithConfigImpact(id, payload, () => ticket === epoch && !disposed && isCurrent(), replaceAll);
    } finally {
      if (!disposed) busy.value = false;
    }
  }
  return { busy, invalidate, save };
}
