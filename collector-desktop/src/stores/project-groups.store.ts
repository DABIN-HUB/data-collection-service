import { defineStore } from "pinia";
import { computed, ref, shallowRef, watch } from "vue";
import { projectCatalog, type Directory, type Group } from "@/api/project-catalog.api";
import { useAccessStore } from "@/stores/access.store";
import { useDeviceStore } from "@/stores/device.store";
import type { DeviceViewModel } from "@/types/device";

export const UNGROUPED = "ungrouped";
export const levels = ["项目", "区域", "车间", "产线"];

interface GroupPath extends Group {
  depth: number;
  path: string;
  ancestors: string[];
  count: number;
}

function project(view: Directory) {
  if (typeof view.revision !== "string" || !/^\d+$/.test(view.revision) || !Array.isArray(view.groups) || !Array.isArray(view.members)) throw new Error();
  const paths = new Map<string, GroupPath>();
  const children = new Map<string, Group[]>();
  for (const group of view.groups) {
    const parent = group.parentId ?? "";
    if (!children.has(parent)) children.set(parent, []);
    children.get(parent)?.push(group);
  }
  function walk(parent: string, prefix: string, ids: string[]) {
    for (const group of children.get(parent) ?? []) {
      const id = group.groupId;
      if (typeof id !== "string" || !id.trim() || id !== id.trim() || id === UNGROUPED || typeof group.name !== "string"
        || !group.name.trim() || !Number.isInteger(group.sortOrder) || ids.length >= levels.length || paths.has(id)) throw new Error();
      const path = prefix + group.name;
      const ancestors = [...ids, id];
      paths.set(id, { ...group, path, depth: ids.length, ancestors, count: 0 });
      walk(id, path + " / ", ancestors);
    }
  }
  walk("", "", []);
  if (paths.size !== view.groups.length) throw new Error();
  const members = new Map<string, string>();
  let ungrouped = 0;
  for (const member of view.members) {
    const id = member.deviceId;
    if (!id || id !== id.trim() || members.has(id)) throw new Error();
    if (member.groupId === UNGROUPED) throw new Error();
    const group = member.groupId ?? UNGROUPED;
    members.set(id, group);
    if (group === UNGROUPED) ungrouped++;
    else {
      const found = paths.get(group);
      if (!found) throw new Error();
      for (const ancestor of found.ancestors) {
        const item = paths.get(ancestor);
        if (item) item.count++;
      }
    }
  }
  return { revision: view.revision, paths, members, ungrouped };
}

/** 工作台与列表共享分组投影。主清单仍归设备 Store，分组关系并不赋予任何操作权。 */
export const useProjectGroups = defineStore("project-groups", () => {
  const access = useAccessStore();
  const devices = useDeviceStore();
  const filter = ref("");
  const directory = shallowRef<ReturnType<typeof project>>();
  const error = ref("");
  const loading = ref(false);
  const allowed = computed(() => access.can("CONFIG_MANAGE"));
  const paths = computed(() => Array.from(directory.value?.paths.values() ?? []));
  const local = computed(() => {
    const map = new Map<string, DeviceViewModel>();
    if (!allowed.value || !directory.value || devices.catalogState !== "ready") return map;
    const unknown = new Set(devices.unverifiedDeviceIds);
    for (const device of devices.devices) {
      const id = device.normalizedId;
      if (device.configSource === "local" && device.deviceId === id && device.temporaryConfig === true && !unknown.has(id)
        && directory.value.members.has(id)) map.set(id, device);
    }
    return map;
  });
  const verified = computed(() => allowed.value && !!directory.value && devices.catalogState === "ready"
    && local.value.size === directory.value.members.size && !devices.unverifiedDeviceIds.length
    && new Set(devices.devices.map(d => d.normalizedId)).size === devices.devices.length
    && devices.devices.every(d => d.configSource === "remote" || local.value.get(d.normalizedId) === d));
  let ticket = 0;

  watch(() => access.generation, () => {
    ticket++;
    directory.value = undefined;
    error.value = "";
    filter.value = "";
    loading.value = false;
  }, { flush: "sync" });

  async function reload() {
    if (!allowed.value) return;
    const current = ++ticket;
    directory.value = undefined;
    loading.value = true;
    error.value = "";
    try {
      const response = await projectCatalog.groups();
      if (ticket !== current || !allowed.value) return;
      const view = project(response);
      directory.value = view;
      if (filter.value !== UNGROUPED && !view.paths.has(filter.value)) filter.value = "";
      return view;
    } catch {
      if (ticket === current) error.value = "分组读取失败，请核对权限与配置库。";
    } finally {
      if (ticket === current) loading.value = false;
    }
  }

  function label(id: string) {
    if (!allowed.value) return access.loading ? "权限核对中" : access.snapshot ? "分组未授权" : "权限未核实";
    if (loading.value) return "分组读取中";
    const group = local.value.has(id) ? directory.value?.members.get(id) : undefined;
    if (!group) return "分组不可用";
    return group === UNGROUPED ? "未分组" : directory.value?.paths.get(group)?.path ?? "分组未知";
  }

  function matches(device: DeviceViewModel) {
    if (!filter.value) return true;
    if (local.value.get(device.normalizedId) !== device) return false;
    const group = directory.value?.members.get(device.normalizedId);
    return group === filter.value || !!(group && directory.value?.paths.get(group)?.ancestors.includes(filter.value));
  }

  return { directory, allowed, local, verified, paths, filter, loading, error, reload, label, matches };
});
