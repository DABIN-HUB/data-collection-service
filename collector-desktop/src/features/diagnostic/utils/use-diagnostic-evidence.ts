import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch, type ComputedRef } from "vue";
import { useRoute, useRouter } from "vue-router";
import { getAccess } from "@/api/access.api";
import { downloadDiagnostic, evidenceSources, getDiagnosticCapacity, getDiagnosticTimeline, previewDiagnostic,
  type CapacityReading, type DiagnosticEvent, type PackagePreview, type Source, type Timeline } from "@/api/diagnostic.api";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";
import { riskViewQuery } from "@/features/dashboard/utils/device-risk-summary";

// 返回时只定位同一条证据；展示时间和来源相同并不代表点位、请求或修订相同。
function evidenceKey(row: DiagnosticEvent) {
  return JSON.stringify([row.at, row.source, row.kind, row.basis, row.generation, row.pointId, row.requestId, row.revision]);
}

const pageSize = 10;
const windows = [1, 6, 24, 72, 168];
const maxEndAgeMs = 31 * 24 * 3600000;
const previewLifetimeMs = 120000;

/** 目标必须来自本轮已核实的显式路由。全局页不使用默认选中的设备代替导出目标。 */
export function useDiagnosticEvidence(deviceId: ComputedRef<string>) {
  const route = useRoute();
  const router = useRouter();
  const access = useAccessStore();
  const app = useAppStore();
  const canRead = computed(() => app.initialized && !!access.actorId && access.can("VIEW"));
  const canExport = computed(() => route.path === "/diagnostic" && !!deviceId.value && canRead.value && access.can("SECURITY_MANAGE"));
  const canVerifyArchive = typeof globalThis.crypto?.subtle?.digest === "function";
  const hours = ref(24);
  const endTime = ref<Date | null>(null);
  const timelineOpen = ref(typeof route.query.deviceId === "string" && !!route.query.deviceId);
  const source = ref<Source | "">("");
  const unresolved = ref(false);
  const page = ref(1);
  const timeline = shallowRef<Timeline>();
  const readings = shallowRef<CapacityReading[]>([]);
  const preview = shallowRef<PackagePreview>();
  const confirmed = ref(false);
  const timelineBusy = ref(false);
  const capacityBusy = ref(false);
  const packageBusy = ref(false);
  const timelineError = ref("");
  const positionNotice = ref("");
  const capacityError = ref("");
  const packageMessage = ref("");
  const rows = computed(() => (timeline.value?.events ?? []).filter(row => (!source.value || row.source === source.value)
    && (!unresolved.value || row.unresolved)));
  const pages = computed(() => Math.max(1, Math.ceil(rows.value.length / pageSize)));
  const visible = computed(() => rows.value.slice((page.value - 1) * pageSize, page.value * pageSize));
  let timelineOwner = 0;
  let capacityOwner = 0;
  let packageOwner = 0;
  let active = true;
  let expiry: ReturnType<typeof setTimeout> | undefined;

  function revoke() {
    packageOwner++;
    if (expiry !== undefined) clearTimeout(expiry);
    preview.value = undefined;
    confirmed.value = false;
    packageBusy.value = false;
    packageMessage.value = "";
  }

  function resetDevice() {
    timelineOwner++;
    timeline.value = undefined;
    timelineError.value = "";
    positionNotice.value = "";
    timelineBusy.value = false;
    page.value = 1;
    revoke();
  }

  function invalidate() {
    resetDevice();
    capacityOwner++;
    capacityBusy.value = false;
    readings.value = [];
    capacityError.value = "";
  }

  function validWindow() {
    const end = endTime.value?.getTime();
    const now = Date.now();
    if (windows.includes(hours.value) && (end == null || (end <= now && end >= now - maxEndAgeMs))) return true;
    timelineError.value = "截止时间须在最近 31 天内，时间窗最长 7 天。";
    return false;
  }

  async function loadTimeline(restoring = false) {
    const id = deviceId.value;
    const span = hours.value;
    const toMs = endTime.value?.getTime();
    if (!active || !id || !canRead.value || packageBusy.value || timelineBusy.value || !validWindow()) return;
    resetDevice();
    const owner = timelineOwner;
    timelineBusy.value = true;
    try {
      const result = await getDiagnosticTimeline(id, span, toMs);
      if (owner !== timelineOwner || !canRead.value || id !== deviceId.value) return;
      if (restoring && route.query.diagRevision != null && route.query.diagRevision !== result.revision) {
        timelineError.value = "设备修订已变化，未恢复原定位。请重新查询。";
        return;
      }
      timeline.value = result;
      if (restoring) {
        const key = router.options.history.state.diagnosticKey;
        const matches = rows.value.map((row, index) => ({ row, index }))
          .filter(({ row }) => row.at === Number(route.query.diagAt) && row.source === route.query.diagKind
            && typeof key === "string" && evidenceKey(row) === key);
        const position = matches.length === 1 ? matches[0].index : -1;
        if (position < 0) positionNotice.value = "原记录已无法定位，已恢复时间窗和筛选，请核对本次查询结果。";
        const saved = Number(route.query.diagPage);
        page.value = position >= 0 ? Math.floor(position / pageSize) + 1
          : Number.isInteger(saved) ? Math.max(1, Math.min(pages.value, saved)) : 1;
        await nextTick();
        if (owner === timelineOwner && timelineOpen.value) {
          document.getElementById(position < 0 ? "diagnostic-evidence" : `proof-${position % pageSize}`)?.focus();
        }
      }
    } catch {
      if (owner === timelineOwner) timelineError.value = `设备 ${id} 的时间线不可用，请核对本地配置、授权和服务状态。`;
    } finally {
      if (owner === timelineOwner) timelineBusy.value = false;
    }
  }

  async function loadCapacity() {
    if (!active || !canRead.value || capacityBusy.value) return;
    const owner = ++capacityOwner;
    readings.value = [];
    capacityError.value = "";
    capacityBusy.value = true;
    try {
      const result = await getDiagnosticCapacity();
      if (owner === capacityOwner && canRead.value) readings.value = result;
    } catch {
      if (owner === capacityOwner) capacityError.value = "容量读取失败，无法评估风险。请核实权限后重试。";
    } finally {
      if (owner === capacityOwner) capacityBusy.value = false;
    }
  }

  async function prepare() {
    if (!active || !canVerifyArchive || !canExport.value || packageBusy.value || timelineBusy.value || preview.value || !validWindow()) return;
    revoke();
    const owner = packageOwner;
    const id = deviceId.value;
    const span = hours.value;
    const current = timeline.value;
    packageBusy.value = true;
    try {
      const result = await previewDiagnostic(id, span, current?.toMs ?? endTime.value?.getTime());
      if (owner !== packageOwner || !canExport.value || id !== deviceId.value) return;
      if (current && current.revision !== result.revision) {
        packageMessage.value = "设备配置已变化，请重新读取时间线后再预览。";
        return;
      }
      preview.value = result;
      expiry = setTimeout(() => {
        if (owner !== packageOwner || packageBusy.value) return;
        revoke();
        packageMessage.value = "预览已过期，请重新生成。";
      }, Math.min(previewLifetimeMs, Math.max(0, result.expiresAt - Date.now())));
    } catch {
      if (owner === packageOwner) packageMessage.value = `设备 ${id} 预览失败。请核实修订、审计和权限，或缩短时间窗。`;
    } finally {
      if (owner === packageOwner) packageBusy.value = false;
    }
  }

  async function download() {
    const selected = preview.value;
    const subject = access.snapshot;
    if (!active || !selected || !subject || !canVerifyArchive || !canExport.value || !confirmed.value
      || selected.deviceId !== deviceId.value || packageBusy.value) return;
    if (Date.now() >= selected.expiresAt) {
      revoke();
      packageMessage.value = "预览已过期，请重新生成。";
      return;
    }
    const owner = packageOwner;
    const current = () => active && owner === packageOwner && preview.value === selected && access.snapshot === subject
      && canExport.value && selected.deviceId === deviceId.value;
    packageBusy.value = true;
    confirmed.value = false;
    try {
      // 焦点复核可能仍在进行，不能将其并发短路当作本次下载已验权。
      const fresh = await getAccess().catch(() => null);
      if (!current()) return;
      if (!fresh || fresh.actorId !== subject.actorId || fresh.scopes.length !== subject.scopes.length
        || subject.scopes.some(scope => !fresh.scopes.includes(scope))) {
        access.invalidate("主体或权限无法核实，已撤销导出确认。请重新核对权限。");
        return;
      }
      if (Date.now() >= selected.expiresAt) {
        packageMessage.value = "预览已过期，请重新生成。";
        return;
      }
      const blob = await downloadDiagnostic(selected);
      if (!current()) return;
      if (Date.now() >= selected.expiresAt) {
        packageMessage.value = "归档返回时预览已过期，未下载。请先核对审计。";
        return;
      }
      const url = URL.createObjectURL(blob);
      try {
        const anchor = document.createElement("a");
        anchor.href = url;
        anchor.download = `diagnostic-${selected.toMs}.zip`;
        anchor.click();
        packageMessage.value = `已请求下载设备 ${selected.deviceId} 的脱敏包，请核对保存结果。SHA-256：${selected.sha256}`;
      } finally {
        URL.revokeObjectURL(url);
      }
    } catch {
      if (owner === packageOwner) packageMessage.value = `设备 ${selected.deviceId} 下载未确认。请先核实保存结果和审计，不自动重试。`;
    } finally {
      if (owner === packageOwner) {
        clearTimeout(expiry);
        packageBusy.value = false;
        preview.value = undefined;
      }
    }
  }

  /** 仅保留设备、范围与定位，不把预览句柄、请求标识或诊断内容放入返回地址。 */
  async function follow(row: DiagnosticEvent, path: "/log" | "/device" | "/realtime" | "/history" | "/alarm") {
    const current = timeline.value;
    if (!current || !canRead.value || deviceId.value !== current.deviceId || !visible.value.includes(row) || packageBusy.value) return;
    const owner = timelineOwner;
    const key = evidenceKey(row);
    const dashboard = route.query.from === "dashboard" ? { from: "dashboard", ...riskViewQuery(route.query) } : {};
    const query = { ...dashboard, deviceId: current.deviceId, diagRevision: current.revision,
      diagEnd: String(current.toMs), diagHours: String(hours.value), diagSource: source.value,
      diagOpen: unresolved.value ? "1" : "0", diagPage: String(page.value), diagAt: String(row.at), diagKind: row.source };
    const cancelled = await router.replace({ path: "/diagnostic", query, state: { diagnosticKey: key }, force: true });
    if (cancelled || !active || owner !== timelineOwner || !canRead.value || packageBusy.value
      || route.path !== "/diagnostic" || current.deviceId !== deviceId.value || current !== timeline.value
      || !visible.value.includes(row) || row.at !== Number(route.query.diagAt)
      || router.options.history.state.diagnosticKey !== key) return;
    if (path === "/device" && access.can("CONFIG_MANAGE")) {
      // 只有配置事件带历史修订，其余来源只定位本次调查使用的配置，不推断事件发生时的配置。
      await router.push({ path: "/device/workbench", query: { deviceId: current.deviceId, diagBase: current.revision,
        diagRevision: row.source === "CONFIG" ? row.revision : undefined }, state: { fromDiagnostic: true } });
      return;
    }
    const pointId = path === "/realtime" || path === "/history" ? row.pointId : undefined;
    // 日志页的 deviceId 只过滤已返回的行；服务端先按日志请求号或设备关键词检索。
    const keyword = path === "/log" ? (row.source === "LOG" && row.requestId) || current.deviceId : undefined;
    if (path === "/history" || path === "/alarm") {
      if (path === "/history" && (!pointId || pointId.trim() !== pointId)) return;
      // 两页都固定到本次服务端时间窗，避免查看旧故障时按客户端当前时间扩展或偏移。
      await router.push({ path, query: { deviceId: current.deviceId, pointId,
        diagFrom: String(current.fromMs), diagTo: String(current.toMs) }, state: { fromDiagnostic: true } });
      return;
    }
    await router.push({ path, query: { deviceId: current.deviceId, pointId, keyword } });
  }

  watch([source, unresolved], () => { page.value = 1; positionNotice.value = ""; }, { flush: "sync" });
  watch([hours, endTime], resetDevice, { flush: "sync" });
  // 仅消费本次进入页面时的返回定位；完整诊断或重新验权也会令设备短暂失效，不应重放旧查询。
  let restoreTarget: string | undefined = typeof route.query.deviceId === "string" ? route.query.deviceId : undefined;
  watch(() => route.query.deviceId, id => {
    restoreTarget = typeof id === "string" ? id : undefined;
    timelineOpen.value = typeof id === "string" && !!id;
    endTime.value = null;
    hours.value = 24;
  }, { flush: "sync" });
  watch(deviceId, () => {
    resetDevice();
    source.value = "";
    unresolved.value = false;
  }, { flush: "sync" });
  watch([() => app.sessionEpoch, () => app.sessionChanges, () => app.serverUrl, () => app.hasCredential,
    () => access.generation, () => access.actorId, canRead, () => access.can("SECURITY_MANAGE")],
    invalidate, { flush: "sync" });
  watch([deviceId, canRead], ([id, allowed]) => {
    if (!active || !id || !allowed || restoreTarget !== id || route.path !== "/diagnostic") return;
    restoreTarget = undefined;
    if (typeof route.query.diagEnd !== "string" || !/^\d+$/.test(route.query.diagEnd)) return;
    const end = Number(route.query.diagEnd);
    const span = Number(route.query.diagHours);
    timelineOpen.value = true;
    if (!Number.isSafeInteger(end) || !Number.isFinite(new Date(end).getTime())
      || typeof route.query.diagHours !== "string" || !windows.includes(span)) {
      timelineError.value = "无法还原原时间窗，请重新选择查询时间。";
      return;
    }
    const filter = route.query.diagSource;
    source.value = typeof filter === "string" && Object.hasOwn(evidenceSources, filter) ? filter as Source : "";
    unresolved.value = route.query.diagOpen === "1";
    hours.value = span;
    endTime.value = new Date(end);
    void loadTimeline(true);
  }, { immediate: true });
  function checkAccess() {
    if (active && app.initialized && !access.loading && !app.sessionChanges) void access.refresh();
  }
  // 外壳拥有初始化；只在首次就绪且没有授权快照时读取一次，失败后由用户重试。
  watch(() => app.initialized, () => { if (!access.snapshot) checkAccess(); }, { immediate: true });
  onBeforeUnmount(() => { active = false; invalidate(); });

  return { access, canRead, canExport, canVerifyArchive, checkAccess, windows, hours, endTime, timelineOpen,
    source, unresolved, rows, visible, page, pages, timeline, readings,
    preview, confirmed, timelineBusy, capacityBusy, packageBusy, timelineError, positionNotice, capacityError, packageMessage,
    loadTimeline, loadCapacity, prepare, download, revoke, follow };
}
