<template>
  <Teleport to="body">
    <div ref="menu" :id="menuId" class="device-action-menu" role="menu" :aria-label="`${name}（${deviceId}）更多操作`" @keydown="navigate">
      <div class="device-menu-title">
        <strong v-if="name !== deviceId">{{ name }}</strong>
        <span>设备 ID：{{ deviceId }}</span>
      </div>
      <div v-for="group in groups" :key="group.label" class="device-menu-group" :class="{ 'is-danger': group.danger }" role="group" :aria-label="group.label">
        <span class="device-menu-group-label" aria-hidden="true">{{ group.label }}</span>
        <button
          v-for="item in group.items" :key="item.action" type="button" role="menuitem" tabindex="-1"
          class="device-menu-item" :aria-disabled="Boolean(item.reason)"
          @click="!item.reason && emit('choose', menuId, item.action)"
        >
          <DeviceListIcon :name="item.icon" />
          <span>{{ item.label }}</span>
          <span v-if="item.reason" class="device-menu-hint">{{ item.reason }}</span>
        </button>
      </div>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from "vue";

import DeviceListIcon from "@/features/device/components/DeviceListIcon.vue";
import type { DeviceMenuAction, DeviceMenuGroup } from "@/features/device/utils/device-list-menu";

const props = defineProps<{
  menuId: string;
  trigger: HTMLButtonElement;
  deviceId: string;
  name: string;
  groups: DeviceMenuGroup[];
  focusLast: boolean;
}>();
const emit = defineEmits<{ choose: [menuId: string, action: DeviceMenuAction]; close: [restore: boolean] }>();
const menu = ref<HTMLElement | null>(null);

function items() {
  return Array.from(menu.value?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]') || []);
}

function navigate(event: KeyboardEvent) {
  if (event.key === "Escape" || event.key === "Tab") {
    // 弹层传送到 body；把顺序焦点起点交回原按钮，Tab 再按清单的 DOM 顺序离开。
    if (event.key === "Escape") event.preventDefault();
    event.stopPropagation();
    emit("close", true);
    return;
  }
  const buttons = items();
  if (!buttons.length) return;
  const current = buttons.findIndex(button => button === document.activeElement);
  let next: number;
  switch (event.key) {
    case "Home": next = 0; break;
    case "End": next = buttons.length - 1; break;
    case "ArrowDown": case "ArrowRight": next = (current + 1) % buttons.length; break;
    case "ArrowUp": case "ArrowLeft": next = (current + buttons.length - 1) % buttons.length; break;
    default: return;
  }
  event.preventDefault();
  event.stopPropagation();
  buttons[next].focus();
}

function dismissOutside(event: Event) {
  if (event.target instanceof Node && !menu.value?.contains(event.target) && !props.trigger.contains(event.target)) emit("close", false);
}

function dismiss() {
  emit("close", true);
}

onMounted(() => {
  const panel = menu.value;
  if (!panel || !props.trigger.isConnected) return dismiss();
  const anchor = props.trigger.getBoundingClientRect();
  const gap = 8;
  const below = anchor.bottom + gap;
  if (below + panel.offsetHeight <= window.innerHeight - gap) panel.style.top = `${below}px`;
  else panel.style.bottom = `${Math.max(gap, Math.min(window.innerHeight - anchor.top + gap, window.innerHeight - panel.offsetHeight - gap))}px`;
  panel.style.left = `${Math.max(gap, Math.min(anchor.right - panel.offsetWidth, window.innerWidth - panel.offsetWidth - gap))}px`;
  const buttons = items();
  buttons[props.focusLast ? buttons.length - 1 : 0]?.focus();
  document.addEventListener("pointerdown", dismissOutside, true);
  document.addEventListener("focusin", dismissOutside, true);
  window.addEventListener("resize", dismiss);
});

onBeforeUnmount(() => {
  document.removeEventListener("pointerdown", dismissOutside, true);
  document.removeEventListener("focusin", dismissOutside, true);
  window.removeEventListener("resize", dismiss);
});
</script>

<style scoped>
.device-action-menu {
  position: fixed;
  z-index: 2000;
  box-sizing: border-box;
  width: min(320px, calc(100vw - 16px));
  max-height: calc(100vh - 16px);
  overflow: auto;
  overscroll-behavior: contain;
  padding: 0 6px 4px;
  color: var(--console-text-primary);
  border: 1px solid var(--console-border);
  border-radius: var(--console-radius-md);
  background: var(--console-panel);
  box-shadow: var(--console-overlay-shadow);
  font: var(--app-font-size-body)/1.5 var(--app-font-family);
  scrollbar-color: var(--console-scrollbar-thumb) var(--console-bg-soft);
}

.device-menu-title {
  display: grid;
  padding: 9px;
  overflow-wrap: anywhere;
}

.device-menu-title span,
.device-menu-group-label,
.device-menu-hint {
  color: var(--console-text-muted);
  font-size: var(--app-font-size-secondary);
}

.device-menu-group {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(134px, 100%), 1fr));
  gap: 2px;
  padding: 6px 0;
  border-top: 1px solid var(--console-border-soft);
}

.device-menu-group-label {
  grid-column: 1 / -1;
  padding-inline: 9px;
}

.device-menu-item {
  box-sizing: border-box;
  min-width: 0;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 2px 6px;
  align-items: center;
  align-content: start;
  min-height: var(--app-control-height);
  padding: 7px 9px;
  color: inherit;
  border: 0;
  border-radius: 4px;
  background: transparent;
  font: inherit;
  text-align: left;
  overflow-wrap: anywhere;
  cursor: pointer;
}

.device-menu-hint { grid-column: 1 / -1; }
.is-danger .device-menu-item,
.is-danger .device-menu-group-label { color: var(--console-danger-text); }
.device-menu-item[aria-disabled="true"] {
  color: var(--console-text-muted);
  cursor: not-allowed;
}

.device-menu-item[aria-disabled="false"]:hover { background: var(--console-bg-soft); }
.device-menu-item:focus-visible {
  outline: 2px solid var(--console-input-border-focus);
  outline-offset: -2px;
}
</style>
