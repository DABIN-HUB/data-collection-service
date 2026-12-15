import { defineStore } from "pinia";
import { shallowRef, watch } from "vue";
import type { FrozenDelivery } from "@/features/acceptance/project-report";
import { useAccessStore } from "./access.store";

export const MAX_REPORTS = 5;
export type DeliveryEntry = FrozenDelivery & { invalid: string };

/** 报告仅在本次授权的内存中留存，不向浏览器存储写入点位证据及归属串。 */
export const useDeliveryStore = defineStore("delivery", () => {
  const access = useAccessStore();
  const entries = shallowRef<DeliveryEntry[]>([]);
  watch(() => access.generation, () => { entries.value = []; }, { flush: "sync" });

  function keep(entry: DeliveryEntry) {
    if (!access.can("CONFIG_MANAGE") || access.actorId !== entry.report.actor || entries.value.length >= MAX_REPORTS) return false;
    entries.value = [...entries.value, entry];
    return true;
  }

  function invalidate(matches: (entry: DeliveryEntry) => boolean, reason: string) {
    entries.value = entries.value.map(item => !item.invalid && matches(item) ? { ...item, invalid: reason } : item);
  }

  function discard(entry: DeliveryEntry) {
    if (access.can("CONFIG_MANAGE") && entry.report.actor === access.actorId) {
      entries.value = entries.value.filter(item => item !== entry);
    }
  }
  return { entries, keep, invalidate, discard };
});
