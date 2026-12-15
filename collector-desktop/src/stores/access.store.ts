import { defineStore } from "pinia";
import { computed, onScopeDispose, ref, shallowRef, watch } from "vue";

import { getAccess, type AccessSnapshot, type AuthScope } from "@/api/access.api";
import { onAccessDenied } from "@/api/http";
import { useAppStore } from "@/stores/app.store";

/** 每个 Pinia 实例独立持有授权代次。系统能力、设备在线及登录标记都不能代替授权。 */
export const useAccessStore = defineStore("access", () => {
  const app = useAppStore();
  const snapshot = shallowRef<AccessSnapshot | null>(null);
  const generation = ref(0);
  const loading = ref(false);
  const error = ref("");
  const actorId = computed(() => snapshot.value?.actorId ?? "");
  let checking = false;

  function invalidate(reason = "") {
    generation.value += 1;
    snapshot.value = null;
    app.currentUser = "";
    loading.value = false;
    error.value = reason;
  }

  function can(scope: AuthScope): boolean {
    return app.sessionChanges === 0 && !loading.value && snapshot.value?.scopes.includes(scope) === true;
  }

  async function refresh(): Promise<AccessSnapshot | null> {
    invalidate();
    const ticket = generation.value;
    if (app.sessionChanges !== 0) return null;
    loading.value = true;
    try {
      await app.initialize();
      if (ticket !== generation.value) return null;
      const result = await getAccess();
      if (ticket !== generation.value) return null;
      snapshot.value = result;
      app.currentUser = result.actorId;
      return result;
    } catch {
      if (ticket === generation.value) error.value = "权限读取失败，请检查服务地址、版本和访问令牌后重试。";
      return null;
    } finally {
      if (ticket === generation.value) loading.value = false;
    }
  }

  /** 窗口重新获得焦点时核对主体；未变化不重建面板，变更或无法核实则撤销确认。 */
  async function recheck() {
    const previous = snapshot.value;
    const ticket = generation.value;
    if (!previous || checking || app.sessionChanges) return;
    checking = true;
    try {
      const current = await getAccess();
      if (ticket !== generation.value) return;
      if (previous.actorId !== current.actorId || previous.scopes.length !== current.scopes.length
        || previous.scopes.some((scope, index) => scope !== current.scopes[index])) {
        invalidate("主体或授权已变化，旧确认已撤销。请重新核对权限。");
      }
    } catch {
      if (ticket === generation.value) invalidate("无法核实当前授权，旧确认已撤销。请重新核对权限。");
    } finally {
      checking = false;
    }
  }

  watch([() => app.sessionEpoch, () => app.sessionChanges], () => invalidate(), { flush: "sync" });
  const unsubscribe = onAccessDenied(status => invalidate(status === 401
    ? "身份认证失败，请重新提供有效的访问令牌。"
    : "服务端拒绝操作，请核对主体权限和目标路径授权。"));
  onScopeDispose(() => {
    unsubscribe();
    invalidate();
  });

  return { snapshot, actorId, generation, loading, error, can, refresh, recheck, invalidate };
});

/** 导出前单独等待本次服务端裁决；不能将另一处尚在进行的焦点检查当成已完成。 */
export async function verifyActor(actor: string, current: () => boolean) {
  const access = useAccessStore();
  const generation = access.generation;
  if (!current() || actor !== access.actorId || !access.can("CONFIG_MANAGE")) throw new Error();
  const fresh = await getAccess().catch(() => null);
  if (!current() || generation !== access.generation) throw new Error();
  if (!fresh || fresh.actorId !== actor || !fresh.scopes.includes("CONFIG_MANAGE")
    || fresh.scopes.length !== access.snapshot?.scopes.length || fresh.scopes.some(scope => !access.snapshot?.scopes.includes(scope))) {
    access.invalidate("无法确认同一操作人及权限，请重新核对。");
    throw new Error();
  }
}
