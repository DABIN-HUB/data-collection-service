import { computed, ref, shallowRef, type Ref } from "vue";
import type { DataPoint } from "@/types/point";

// 结构化比较忽略对象字段顺序和 JSON 缩进，但保留点表顺序及字段类型。
export function fingerprint(value: unknown): string {
  return JSON.stringify(value, (_key, item: unknown) => {
    if (!item || typeof item !== "object" || Array.isArray(item)) return item;
    const record = item as Record<string, unknown>;
    return Object.fromEntries(Object.keys(record).sort().map(key => [key, record[key]]));
  });
}

export function useLocalDeviceDraft(projection: () => unknown) {
  const baseline = ref("");
  const configJson = ref("");
  const originalJson = ref("");
  const jsonPending = computed(() => {
    if (configJson.value === originalJson.value) return false;
    try { return fingerprint(JSON.parse(configJson.value)) !== fingerprint(JSON.parse(originalJson.value)); }
    catch { return true; }
  });
  const dirty = computed(() => baseline.value !== "" && fingerprint(projection()) !== baseline.value);
  function syncJson(snapshot: unknown) {
    configJson.value = originalJson.value = JSON.stringify(snapshot, null, 2);
  }
  function confirmBaseline() { baseline.value = fingerprint(projection()); }
  function clearDraft() { baseline.value = originalJson.value = configJson.value = ""; }
  return { configJson, jsonPending, dirty, confirmBaseline, syncJson, clearDraft };
}

export interface LocalPointRow {
  point: DataPoint;
  sourceIndex: number;
  rowKey: string;
}

/** 草稿已分配业务 UUID；另建会话键以便 JSON 重排后定位，绝不写入点位对象。 */
export function useLocalPointRows(points: Ref<DataPoint[]>) {
  const persisted = shallowRef(new Set<string>());
  const temporary = new Map<string, string>();
  const selectedKey = ref("");
  let sequence = 0;
  function resetKeys(stored: DataPoint[]) {
    selectedKey.value = "";
    temporary.clear();
    persisted.value = new Set(stored.map(point => point.pointId).filter((id): id is string => !!id));
  }
  function rowKeyFor(point: DataPoint): string {
    const id = point.pointId;
    if (!id) throw new Error("点位身份缺失");
    if (persisted.value.has(id)) return `point:${id}`;
    const known = temporary.get(id);
    if (known) return known;
    const key = `draft:${++sequence}`;
    temporary.set(id, key);
    return key;
  }
  const pointRows = computed<LocalPointRow[]>(() => points.value.map((point, sourceIndex) => ({ point, sourceIndex, rowKey: rowKeyFor(point) })));
  const byKey = computed(() => new Map(pointRows.value.map(row => [row.rowKey, row])));
  const selectedPoint = computed(() => byKey.value.get(selectedKey.value)?.point ?? null);
  return { pointRows, byKey, selectedKey, selectedPoint, resetKeys, rowKeyFor };
}
