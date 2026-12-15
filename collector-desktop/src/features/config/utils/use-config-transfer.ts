import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { exportConfigs } from "@/api/config.api";
import { useAccessStore, verifyActor } from "@/stores/access.store";
import { buildConfigExportFilename, normalizeConfigExportText } from "./config-transfer-utils";

/** 复制、下载与写入绑定发起操作的授权会话；重读授权期间不沿用旧版导出。 */
export function useConfigTransfer(resetImport: () => void) {
  const access = useAccessStore();
  const allowed = computed(() => access.can("CONFIG_MANAGE"));
  const exporting = ref(false);
  const exportText = ref("");
  let active = true;
  let epoch = 0;
  function reset() {
    ++epoch;
    exporting.value = false;
    exportText.value = "";
    resetImport();
  }
  watch(() => access.generation, reset, { flush: "sync" });
  onBeforeUnmount(() => { active = false; reset(); });

  function capture() {
    const ticket = epoch;
    const actor = access.actorId;
    const current = () => active && ticket === epoch && !!actor && actor === access.actorId && allowed.value;
    return { current, verify: () => verifyActor(actor, current) };
  }

  async function runExport(action: "preview" | "download" | "savePreview") {
    const owner = capture();
    if (exporting.value || !owner.current()) return;
    exporting.value = true;
    if (action !== "savePreview") exportText.value = "";
    try {
      let text = exportText.value;
      if (action !== "savePreview") {
        const data = await exportConfigs();
        if (!owner.current()) return;
        if (!Array.isArray(data?.bundles) || !data.recoveryNotice?.trim()
          || (data.transferScope !== "SQLITE_CONFIGURATION" && data.transferScope !== "RUNTIME_CONTEXTS")) {
          ElMessage.error("未确认导出范围和脱敏版本，请核对服务版本。未显示或下载配置。");
          return;
        }
        text = normalizeConfigExportText(data);
      }
      if (!text) return;
      await owner.verify();
      if (!owner.current()) return;
      if (action === "preview") {
        exportText.value = text;
        return;
      }
      const url = URL.createObjectURL(new Blob([text], { type: "application/json;charset=utf-8" }));
      try {
        const anchor = document.createElement("a");
        anchor.href = url;
        anchor.download = buildConfigExportFilename();
        anchor.click();
        ElMessage.success("已请求下载脱敏配置，仍含设备标识和地址，请妥善保管。文件不能替代项目备份。");
      } finally {
        URL.revokeObjectURL(url);
      }
    } catch {
      if (owner.current()) ElMessage.error("无法导出配置，请重新核对服务和配置管理权限。");
    } finally {
      if (owner.current()) exporting.value = false;
    }
  }
  return { allowed, capture, exporting, exportText, runExport, reset };
}
