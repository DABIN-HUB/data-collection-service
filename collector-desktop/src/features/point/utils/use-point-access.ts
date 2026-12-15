import { computed, onBeforeUnmount, onMounted, watch } from "vue";
import { useAccessStore } from "@/stores/access.store";
import { useAppStore } from "@/stores/app.store";

/** 弹窗和点位面板复用同一授权；刷新期间不得使用上一主体的写权限。 */
export function usePointAccess(active: () => boolean) {
  const app = useAppStore();
  const access = useAccessStore();
  const writable = computed(() => active() && app.initialized && !app.sessionChanges && access.can("CONFIG_MANAGE"));
  const notice = computed(() => access.loading ? "正在核对配置权限" : access.error || "未确认配置管理权限，暂不能修改配置。");
  function refresh() {
    if (active() && app.initialized && !app.sessionChanges && !access.loading) void access.refresh();
  }
  function recheck() {
    if (active()) void access.recheck();
  }
  watch([active, () => app.initialized, () => app.sessionEpoch, () => app.sessionChanges], () => {
    if (!access.snapshot) refresh();
    else recheck();
  }, { immediate: true });
  onMounted(() => window.addEventListener("focus", recheck));
  onBeforeUnmount(() => window.removeEventListener("focus", recheck));
  return { access, writable, notice, refresh };
}
