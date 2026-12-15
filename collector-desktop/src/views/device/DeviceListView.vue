<template>
  <section class="exact-page device-list-view" @scroll.self="closeDeviceMenu()">
    <header class="device-page-heading">
      <div class="device-title-block">
        <div class="device-title-line">
          <h1>设备管理</h1>
        </div>
      </div>
      <div class="device-heading-actions">
        <button type="button" class="device-button" @click="refreshDeviceListContext"><DeviceListIcon name="refresh" />刷新列表</button>
        <div class="device-transfer-actions" aria-label="配置导入与导出">
          <span class="device-transfer-label">配置导入 / 导出</span>
          <button type="button" class="device-button" aria-label="导出配置数据" title="脱敏设备配置，非项目备份" :disabled="!transferAllowed || configFileExporting || configFileImporting" @click="runExport('download')"><DeviceListIcon name="download" />导出</button>
          <button type="button" class="device-button" aria-label="导入配置数据" :disabled="!transferAllowed || configFileExporting || configFileImporting" @click="openConfigImportFile"><DeviceListIcon name="upload" />导入</button>
        </div>
        <button type="button" class="device-button primary" @click="openLocalEditor"><DeviceListIcon name="plus" />新增本地设备</button>
      </div>
    </header>

    <div class="device-summary" aria-label="设备汇总">
      <div v-for="item in devicePrimarySummaryItems" :key="item.label" class="device-summary-item" :class="item.tone">
        <span>{{ item.label }}</span><strong>{{ item.value }}</strong>
      </div>
    </div>

    <ProjectCatalogBar :selected-id="listedSelection" :disabled="listActionBlocked" @open="preparePanel">
      <DeviceBatchPanel :scope="batchScope" :selected-id="listedSelection" :context="contextEpoch"
        :disabled="listActionBlocked" @open="preparePanel" @completed="refreshAfterBatch" />
    </ProjectCatalogBar>
    <div class="device-toolbar">
      <div class="device-list-heading">
        <h2 ref="deviceListTitle" tabindex="-1">设备清单</h2>
        <span class="device-unknown-count">未知 / 过期：{{ deviceUnknownSummary }}</span>
        <button v-if="returnLabel" type="button" class="device-button" @click="router.back()">{{ returnLabel }}</button>
      </div>
      <div class="device-filters">
        <label class="device-search">
          <DeviceListIcon name="search" />
          <input v-model="deviceKeyword" type="search" aria-label="搜索设备名称、ID 或地址" placeholder="搜索设备名称、ID 或地址" />
        </label>
        <select v-model="protocolFilter" class="device-protocol-filter" aria-label="协议筛选">
          <option value="">全部协议</option>
          <option v-for="protocolItem in protocolStore.protocols" :key="protocolItem.protocol" :value="protocolItem.protocol">
            {{ protocolItem.title || protocolItem.protocol }}
          </option>
        </select>
        <select v-model="statusFilter" class="device-status-filter" aria-label="状态筛选">
          <option value="">全部状态</option>
          <option value="ONLINE">在线</option>
          <option value="OFFLINE">离线</option>
          <option value="ERROR">异常</option>
          <option value="UNKNOWN">未知</option>
          <option value="STALE">过期</option>
          <option value="CONNECTING">连接中/等待首采</option>
        </select>
        <select v-model="quality" class="device-status-filter" aria-label="采集质量筛选">
          <option v-for="key in deviceFilters" :key="key" :value="key">{{ qualityOptions[key] }}</option>
        </select>
      </div>
      <div class="device-toolbar-actions">
        <button type="button" class="device-button" :disabled="deviceStore.syncOperating" @click="syncDevices"><DeviceListIcon name="refresh" />同步远端配置</button>
        <div class="device-view-switch" role="group" aria-label="设备列表显示方式">
          <button type="button" :class="{ active: deviceView === 'cards' }" aria-label="卡片视图" :aria-pressed="deviceView === 'cards'" @click="closeDeviceMenu(); deviceView = 'cards'"><Grid /></button>
          <button type="button" :class="{ active: deviceView === 'table' }" aria-label="表格视图" :aria-pressed="deviceView === 'table'" @click="closeDeviceMenu(); deviceView = 'table'"><List /></button>
        </div>
      </div>
    </div>

    <div v-if="deviceErrorMessage" class="device-error-banner" role="alert">
      <DeviceListIcon name="alert" /><span>{{ deviceErrorMessage }}</span>
    </div>
    <div class="device-register" :class="`device-view-${deviceView}`" :role="deviceView === 'table' ? 'table' : undefined" aria-label="设备清单">
      <div ref="deviceListBody" class="device-register-body" :role="deviceView === 'table' ? 'rowgroup' : undefined" @scroll="closeDeviceMenu()">
        <div v-if="deviceView === 'table'" class="device-register-head" role="row">
          <span role="columnheader">设备身份 / 来源</span><span role="columnheader">连接与采集</span><span role="columnheader">运行阶段 / 通信状态</span><span role="columnheader">采集健康 / 有效样本</span><span role="columnheader">操作</span>
        </div>
        <template v-if="filteredDevices.length === 0 && deviceStore.loading && !deviceStore.error">
          <div class="device-loading-caption" role="status">{{ deviceListEmptyText }}</div>
          <div v-for="row in 4" :key="row" class="device-skeleton-row" aria-hidden="true">
            <div v-for="column in 5" :key="column"><i class="device-loading-line"></i><i class="device-loading-line"></i><i class="device-loading-line"></i></div>
          </div>
        </template>
        <div v-else-if="filteredDevices.length === 0" class="device-empty">
          <div class="device-empty-illustration"><DeviceListIcon :name="deviceStore.error ? 'alert' : hasDeviceFilters ? 'search' : 'box'" /></div>
          <h2>{{ deviceEmptyTitle }}</h2>
          <p v-if="!deviceStore.error && quality !== 'ALL' && (qualityIncomplete || deviceStore.remoteUnavailable || deviceStore.unverifiedDeviceIds.length)">仅核对了当前可用的运行快照，不能排除其他设备存在同类情况。</p>
          <p v-if="deviceStore.error">请打开导航中的“运维令牌与连接”保存令牌后，点击“刷新列表”。</p>
          <p v-else-if="deviceListEmptyText !== deviceEmptyTitle">{{ deviceListEmptyText }}</p>
          <p v-if="!deviceStore.error && hasDeviceFilters">请调整上方关键词、协议或状态筛选。</p>
        </div>
        <article
          v-for="{ device, target, key, reason } in visibleRows"
          :key="key"
          class="device-row"
          :class="{ 'is-selected': !reason && deviceStore.selectedDeviceId === target.id }"
          :role="deviceView === 'table' ? 'row' : undefined"
          :data-device-id="target.id"
          :aria-label="`${target.name}（${target.id}）${reason || '，按回车选择设备'}`"
          :aria-current="!reason && deviceStore.selectedDeviceId === target.id ? 'true' : undefined"
          tabindex="0"
          @click="runRowAction(target, 'select')"
          @keydown.enter.self.prevent="runRowAction(target, 'select')"
          @keydown.space.self.prevent="runRowAction(target, 'select')"
        >
          <template v-if="deviceView === 'cards'">
            <header class="device-card-heading">
              <h2 :title="device.displayName || device.normalizedId">{{ device.displayName || device.normalizedId }}</h2>
              <span class="device-phase" :class="devicePresentation(device).fault ? 'is-error' : devicePresentation(device).healthy ? 'is-online' : 'is-unknown'"><i class="device-dot"></i>{{ devicePresentation(device).phase }}</span>
            </header>
            <dl class="device-card-facts">
              <div><dt>设备 ID</dt><dd>{{ device.normalizedId }}</dd></div>
              <div v-if="device.configSource === 'local'"><dt>分组路径</dt><dd><ProjectGroupPath :device="device" passive /></dd></div>
              <div><dt>协议</dt><dd>{{ device.displayProtocol || '-' }}</dd></div>
              <div><dt>地址</dt><dd>{{ deviceAddress(device) }}</dd></div>
              <div><dt>通信</dt><dd>{{ devicePresentation(device).transport }}</dd></div>
              <div><dt>有效 / 应采</dt><dd>{{ devicePresentation(device).valid }}</dd></div>
              <div><dt>本代首采</dt><dd>{{ devicePresentation(device).first }}</dd></div>
              <div><dt>最近有效</dt><dd>{{ devicePresentation(device).last }}</dd></div>
              <div><dt>采集健康</dt><dd><span class="device-health" :class="devicePresentation(device).fault ? 'is-warning' : devicePresentation(device).healthy ? 'is-good' : ''"><i class="device-dot"></i>{{ devicePresentation(device).health }}</span></dd></div>
            </dl>
          </template>
          <template v-else>
            <div class="device-cell device-identity" role="cell">
              <h2 :title="device.displayName || device.normalizedId">{{ device.displayName || device.normalizedId }}</h2>
              <span class="device-id device-mono" :title="device.normalizedId">{{ device.normalizedId }}</span>
              <span class="device-source">{{ deviceListSource(device) }}<template v-if="device.configSource === 'local'"> · <ProjectGroupPath :device="device" passive /></template></span>
            </div>
            <div class="device-cell device-connection" role="cell">
              <strong class="device-protocol-name">{{ device.displayProtocol || '-' }}</strong>
              <span class="device-address device-mono" :title="deviceAddress(device)">{{ deviceAddress(device) }}</span>
              <span class="device-collection-meta">{{ typeof device.pointCount === 'number' && Number.isFinite(device.pointCount) && device.pointCount >= 0 ? device.pointCount : Array.isArray(device.points) ? device.points.length : '未知' }} 点位 / {{ device.collectionInterval == null ? '-' : `${device.collectionInterval} ms` }}</span>
            </div>
            <div class="device-cell device-lifecycle" role="cell">
              <span class="device-phase" :class="devicePresentation(device).fault ? 'is-error' : devicePresentation(device).healthy ? 'is-online' : 'is-unknown'"><i class="device-dot"></i>{{ devicePresentation(device).phase }}</span>
              <span class="device-transport">{{ devicePresentation(device).transport }}</span>
            </div>
            <div class="device-cell device-quality" role="cell">
              <span class="device-health" :class="devicePresentation(device).fault ? 'is-warning' : devicePresentation(device).healthy ? 'is-good' : ''"><i class="device-dot"></i>{{ devicePresentation(device).health }}</span>
              <span class="device-last-valid">有效 / 应采：{{ devicePresentation(device).valid }}</span>
              <span class="device-last-valid">本代首采：{{ devicePresentation(device).first }}</span>
              <span class="device-last-valid">最近有效：{{ devicePresentation(device).last }}</span>
            </div>
          </template>
          <div class="device-cell device-actions" :role="deviceView === 'table' ? 'cell' : undefined" @click.stop>
            <span v-if="deviceView === 'table'" class="device-action-id">{{ target.id }}</span>
            <button type="button" class="device-button" :class="{ primary: deviceView === 'cards' }" :disabled="!!reason" @click="runRowAction(target, 'config')">工作台</button>
            <button type="button" class="device-button" :disabled="!!reason" @click="runRowAction(target, 'runtime')">运行状态</button>
            <button type="button" class="device-button" :disabled="!!reason || deviceStore.isDeviceOperating(target.id)" @click="runRowAction(target, 'edit')">编辑</button>
            <button
              type="button" class="device-button device-more" :aria-label="`${target.name}（${target.id}）更多操作`" aria-haspopup="menu"
              :aria-expanded="activeMenu?.target.id === target.id" :aria-controls="activeMenu?.target.id === target.id ? activeMenu.menuId : undefined"
              :aria-disabled="!!reason" @click="toggleDeviceMenu(target, $event)"
              @keydown.down.prevent="toggleDeviceMenu(target, $event)" @keydown.up.prevent="toggleDeviceMenu(target, $event, true)"
            ><DeviceListIcon v-if="deviceView === 'cards'" name="more" /><template v-else>更多</template></button>
          </div>
          <div v-if="reason" class="device-row-notice"><DeviceListIcon name="info" /><span>{{ reason }}</span></div>
          <div class="device-row-notice device-row-quality" :class="statusBadgeClass(device)" @click.stop>
            <DeviceListIcon v-if="devicePresentation(device).advice" name="alert" />
            <span>{{ devicePresentation(device).counts }} {{ devicePresentation(device).advice }}</span>
            <button type="button" class="device-button" :disabled="!!reason" @click="runRowAction(target, 'quality')">实时质量</button>
          </div>
          <div v-if="deviceStore.deviceErrors[device.normalizedId]" class="device-row-notice is-error" role="alert"><DeviceListIcon name="alert" /><span>{{ deviceStore.deviceErrors[device.normalizedId] }}</span></div>
          <div v-if="deviceStore.isDeviceOperating(device.normalizedId)" class="device-row-notice is-busy" role="status"><DeviceListIcon name="info" /><span>设备操作进行中；启动、停止及配置缓存操作暂不可重复提交。</span></div>
        </article>
      </div>
      <footer class="device-register-footer">
        <span aria-live="polite">{{ deviceResultLabel }}</span>
        <div class="device-pagination" aria-label="设备列表分页">
          <select v-model.number="devicePageSize" aria-label="每页设备数" :disabled="!hasLoadedDeviceList">
            <option :value="20">每页 20 台</option>
            <option :value="50">每页 50 台</option>
          </select>
          <button type="button" class="device-button" :disabled="devicePage <= 1 || !hasLoadedDeviceList" @click="devicePage--">上一页</button>
          <span class="device-page-number" aria-live="polite">{{ hasLoadedDeviceList ? `${devicePage} / ${devicePageCount}` : '—' }}</span>
          <button type="button" class="device-button" :disabled="devicePage >= devicePageCount || !hasLoadedDeviceList" @click="devicePage++">下一页</button>
        </div>
        <details class="device-list-help">
          <summary><DeviceListIcon name="info" />操作与状态说明</summary>
          <div class="device-list-help-content">
            <p>选择设备后可进入工作台或查看运行状态。更多菜单中用方向键移动，按回车执行，按 Esc 返回原设备。</p>
            <p>运行阶段、通信就绪与采集健康是独立状态。设备已连接或启动请求已受理，不代表当前点位有效。</p>
          </div>
        </details>
      </footer>
    </div>

    <DeviceListMenu
      v-if="activeMenu" :key="activeMenu.menuId" :menu-id="activeMenu.menuId" :trigger="activeMenu.trigger"
      :name="activeMenu.target.name" :device-id="activeMenu.target.id" :focus-last="activeMenu.focusLast"
      :groups="menuGroups" @choose="runMenuAction" @close="closeDeviceMenu"
    />
    <DeviceWriteConfirmation ref="configConfirmation" />
    <LocalDeviceDeleteDialog v-if="deleteTargetId" :key="deleteTargetId" :device-id="deleteTargetId" @close="closeDeleteDialog" @deleted="applyRouteDeviceContext" />
    <LocalDeviceEditor v-model="localEditorVisible" :editing-bundle="editingBundle" :protocols="protocolStore.protocols" @saved="handleLocalSaved" />
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, useId, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { Grid, List } from "@element-plus/icons-vue";
import { useRoute, useRouter } from "vue-router";

import { clearDeviceConfig, getLocalDevice, importConfigs, refreshDeviceConfig } from "@/api/config.api";
import LocalDeviceDeleteDialog from "@/features/device/components/LocalDeviceDeleteDialog.vue";
import ProjectCatalogBar from "@/features/catalog/ProjectCatalogBar.vue";
import ProjectGroupPath from "@/features/catalog/ProjectGroupPath.vue";
import DeviceBatchPanel from "@/features/device/components/DeviceBatchPanel.vue";
import { UNGROUPED, useProjectGroups } from "@/stores/project-groups.store";
import LocalDeviceEditor from "@/features/device/components/LocalDeviceEditor.vue";
import DeviceListIcon from "@/features/device/components/DeviceListIcon.vue";
import DeviceListMenu from "@/features/device/components/DeviceListMenu.vue";
import DeviceWriteConfirmation from "@/features/device/components/DeviceWriteConfirmation.vue";
import { deviceListSource, deviceMenuGroups, type DeviceMenuAction } from "@/features/device/utils/device-list-menu";
import { resolveOperationTarget } from "@/features/device/utils/resolve-operation-target";
import { deviceFilter, deviceFilters, deviceQuality, qualityOptions } from "@/features/realtime/utils/acquisition-quality";
import { verifiedLocalReadback, type LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import { resolveEditorDeviceId } from "@/features/device/utils/local-device-editor-utils";
import { extractLocalDeviceBundle, type LocalDeviceBundle } from "@/features/device/utils/local-device-utils";
import { buildConfigImportRequest, countConfigImportBundles, parseConfigImportText } from "@/features/config/utils/config-transfer-utils";
import { useConfigTransfer } from "@/features/config/utils/use-config-transfer";
import { DEVICE_CONFIG_ACTIONS, buildDeviceConfigActionMessage, normalizeDeviceConfigActionResult, type DeviceConfigActionType } from "@/features/device/utils/device-config-actions-utils";
import { buildDeviceListEmptyText } from "@/features/device/utils/device-list-utils";
import { useAppStore } from "@/stores/app.store";
import { runtimeOperationMessage } from "@/features/diagnostic/utils/device-runtime-utils";
import { isLocalDevice, useDeviceStore } from "@/stores/device.store";
import { useProtocolStore } from "@/stores/protocol.store";
import type { DeviceViewModel } from "@/types/device";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const protocolStore = useProtocolStore();
const projectGroups = useProjectGroups();
const route = useRoute();
const router = useRouter();

// 仅恢复当前浏览历史项的界面状态，不复用清单、授权、选中设备或写入目标。
const savedList = router.options.history.state.qualityList;
const saved: Record<string, unknown> = savedList && typeof savedList === "object" && !Array.isArray(savedList)
  ? savedList as Record<string, unknown> : {};
const deviceKeyword = ref(typeof saved.keyword === "string" ? saved.keyword : "");
const deviceView = ref<"cards" | "table">(saved.view === "table" ? "table" : "cards");
const devicePage = ref(typeof saved.page === "number" && Number.isSafeInteger(saved.page) && saved.page > 0 ? saved.page : 1);
const devicePageSize = ref(saved.size === 50 ? 50 : 20);
const deviceListBody = ref<HTMLElement | null>(null);
const deviceListTitle = ref<HTMLElement | null>(null);
const protocolFilter = ref(typeof saved.protocol === "string" ? saved.protocol : "");
const statusFilter = ref(typeof saved.status === "string" ? saved.status : "");
const quality = ref(deviceFilter(saved.quality ?? route.query.quality));
const origin = router.options.history.state.qualityFrom;
const returnLabel = origin === "dashboard" ? "返回概览" : origin === "realtime" ? "返回实时数据" : "";
if (typeof saved.group === "string" && projectGroups.allowed && (saved.group === UNGROUPED || projectGroups.directory?.paths.has(saved.group))) {
  projectGroups.filter = saved.group;
}
const menuPrefix = useId();
let menuSequence = 0;
const activeMenu = shallowRef<{ menuId: string; target: ListTarget; trigger: HTMLButtonElement; focusLast: boolean } | null>(null);
const configConfirmation = ref<InstanceType<typeof DeviceWriteConfirmation> | null>(null);
const pendingConfig = shallowRef<ListTarget | null>(null);
const deleteTargetId = ref("");
const localEditorVisible = ref(false);
const editingBundle = ref<LocalDeviceBundle | null>(null);
const configImportInput = shallowRef<HTMLInputElement>();
const configFileImporting = ref(false);
const { capture, allowed: transferAllowed, exporting: configFileExporting, runExport, reset: resetTransfer } = useConfigTransfer(() => {
  configImportInput.value?.remove();
  configImportInput.value = undefined;
  configFileImporting.value = false;
});
const detailError = ref("");
let editorSession = 0;
let active = true;
const contextEpoch = ref(0);
const awaitingCatalog = ref(true);
onBeforeUnmount(() => {
  active = false;
  ++editorSession;
  configConfirmation.value?.cancel();
});

watch(localEditorVisible, (visible) => { if (!visible) ++editorSession; });
watch(() => deviceStore.selectedDeviceId, () => { ++editorSession; }, { flush: "sync" });

const projections = computed(() => {
  const excluded = new Set(deviceStore.unverifiedDeviceIds);
  return new Map(deviceStore.devices.map(device => [device, deviceQuality(device,
    deviceStore.catalogState === "ready" && !excluded.has(device.normalizedId))]));
});

function devicePresentation(device: DeviceViewModel) {
  return projections.value.get(device) ?? deviceQuality(device, false);
}

const filteredDevices = computed(() => {
  const keyword = deviceKeyword.value.trim().toLowerCase();
  return deviceStore.devices.filter((device) => {
    if (!projectGroups.matches(device) || !devicePresentation(device).filters.includes(quality.value)) return false;
    const protocol = String(device.displayProtocol || device.protocolType || device.connectionType || "");
    const status = deviceFilterStatus(device);
    const text = [device.displayName, device.normalizedId, device.deviceId, device.id, device.ipAddress, device["host"], protocol, status, deviceAddress(device)]
      .join(" ")
      .toLowerCase();
    return (!keyword || text.includes(keyword)) && (!protocolFilter.value || protocol === protocolFilter.value) && (!statusFilter.value || status === statusFilter.value);
  });
});

// 先按原条件筛选完整清单，再对展示集合分页；不改变设备选择和汇总口径。
const devicePageCount = computed(() => Math.max(1, Math.ceil(filteredDevices.value.length / devicePageSize.value)));
const visibleDevices = computed(() => {
  const start = (Math.min(devicePage.value, devicePageCount.value) - 1) * devicePageSize.value;
  return filteredDevices.value.slice(start, start + devicePageSize.value);
});

// 使用完整清单分桶，筛选或分页不能把重复身份变成唯一匹配。仅缓存投影引用，不复制设备数据。
const devicesById = computed(() => {
  const index = new Map<string, DeviceViewModel[]>();
  for (const device of deviceStore.devices) {
    const bucket = index.get(device.normalizedId);
    if (bucket) bucket.push(device);
    else index.set(device.normalizedId, [device]);
  }
  return index;
});

function verifiedDevice(id: string) {
  if (awaitingCatalog.value) return null;
  return resolveOperationTarget(id, deviceStore.catalogState, devicesById.value.get(id) || [],
    deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable).device;
}

const listActionBlocked = computed(() => awaitingCatalog.value || deviceStore.catalogState !== "ready" || localEditorVisible.value
  || !!deleteTargetId.value || !!pendingConfig.value || configFileImporting.value || deviceStore.syncOperating || !!appStore.sessionChanges);
// 范围取当前筛选的所有页，身份仍按完整清单核对。批量候选只能在此范围内缩小，不能回退到全库。
const batchScope = computed(() => {
  const scope = new Map<string, string>();
  if (listActionBlocked.value || (projectGroups.filter && !projectGroups.verified)) return scope;
  for (const device of filteredDevices.value) {
    const id = device.normalizedId;
    if (verifiedDevice(id) !== device || deviceStore.isDeviceOperating(id)) continue;
    if (device.configSource === "remote" || (device.configSource === "local" && device.temporaryConfig === true)) {
      scope.set(id, device.configSource);
    }
  }
  return scope;
});
const listedSelection = computed(() => batchScope.value.has(deviceStore.selectedDeviceId) ? deviceStore.selectedDeviceId : "");

function preparePanel() {
  ++editorSession;
  closeDeviceMenu(false);
}

async function refreshAfterBatch() {
  const context = contextEpoch.value;
  const refresh = deviceStore.refresh();
  const generation = deviceStore.refreshGeneration;
  const [result] = await Promise.allSettled([refresh]);
  if (!active || context !== contextEpoch.value || generation !== deviceStore.refreshGeneration) return;
  if (result.status === "rejected" || deviceStore.catalogState !== "ready" || deviceStore.error
    || deviceStore.remoteUnavailable || deviceStore.unverifiedDeviceIds.length) {
    ElMessage.warning("设备清单或运行状态未完整刷新，请按批量回执手动核对。");
  }
}

function rowTarget(device: DeviceViewModel) {
  const id = device.normalizedId;
  return {
    id, name: device.displayName || id, source: device.configSource, temporary: device.temporaryConfig,
    context: contextEpoch.value, catalog: deviceStore.refreshGeneration, epoch: deviceStore.deviceEpochs[id],
    runtimeStartedAt: device.runtime?.runtimeStartedAt,
    generation: device.runtime?.generation
  };
}
type ListTarget = ReturnType<typeof rowTarget>;

const visibleRows = computed(() => visibleDevices.value.map((device, index) => {
  const target = rowTarget(device);
  const duplicate = (devicesById.value.get(target.id)?.length || 0) > 1;
  const reason = verifiedDevice(target.id) === device ? ""
    : awaitingCatalog.value || deviceStore.catalogState === "loading" ? "清单刷新中，暂不可操作"
      : deviceStore.catalogState === "failed" ? "清单读取失败，请刷新后操作"
        : duplicate ? "设备 ID 重复，无法确认操作对象" : "当前清单无法核实设备身份，请刷新后操作";
  return { device, target, key: duplicate ? `duplicate:${index}:${target.id}` : `device:${target.id}`, reason };
}));

// 仅用原行的目标快照复核，不按选中项、行号或默认设备重定向。
function currentDevice(target: ListTarget) {
  if (!active || target.context !== contextEpoch.value || target.catalog !== deviceStore.refreshGeneration
    || target.epoch !== deviceStore.deviceEpochs[target.id]) return null;
  const device = verifiedDevice(target.id);
  if (!device || !visibleDevices.value.includes(device) || device.configSource !== target.source
    || device.runtime?.runtimeStartedAt !== target.runtimeStartedAt
    || device.temporaryConfig !== target.temporary || device.runtime?.generation !== target.generation
    || (device.displayName || device.normalizedId) !== target.name) return null;
  return device;
}

const menuGroups = computed(() => {
  const device = activeMenu.value && currentDevice(activeMenu.value.target);
  return device ? deviceMenuGroups(device, appStore.capabilities, deviceStore.isDeviceOperating(device.normalizedId)) : [];
});

const deviceListEmptyText = computed(() => buildDeviceListEmptyText({
  loading: deviceStore.loading,
  errorMessage: deviceStore.error,
  hasFilters: hasDeviceFilters.value
}));
const deviceErrorMessage = computed(() => {
  const message = [detailError.value, deviceStore.error, deviceStore.syncError].find(Boolean) || "";
  if (!message) return "";
  if (/(401|unauthorized|forbidden|token|令牌|expired|过期|invalid|无效)/i.test(message)) {
    return "设备配置读取失败：访问未获授权，请在“运维令牌与连接”中更新令牌后刷新列表。";
  }
  return message;
});

onMounted(async () => {
  await appStore.initialize();
  if (active) await refreshDeviceListContext();
});

let pendingRouteSelection = true;
watch(() => route.query.deviceId, () => {
  ++editorSession;
  pendingRouteSelection = true;
  applyRouteDeviceContext();
});

async function refreshDeviceListContext() {
  const refresh = deviceStore.refresh();
  awaitingCatalog.value = false;
  await Promise.allSettled([refresh, protocolStore.refresh()]);
}

function selectDevice(deviceId: string) {
  ++editorSession;
  deviceStore.selectDevice(deviceId);
}

function applyRouteDeviceContext() {
  if (!pendingRouteSelection || awaitingCatalog.value || deviceStore.catalogState !== "ready") return;
  pendingRouteSelection = false;
  const id = route.query.deviceId;
  if (id === undefined) return;
  const device = typeof id === "string" && verifiedDevice(id);
  deviceStore.selectDevice(device ? device.normalizedId : "");
  if (!device) return;
  const index = filteredDevices.value.indexOf(device);
  if (index >= 0 && !saved.page) devicePage.value = Math.floor(index / devicePageSize.value) + 1;
}

// 选中项的保留与移除由 Store 负责；旧路由不能在每次刷新后抢回用户刚选的设备。
watch(() => deviceStore.refreshGeneration, () => {
  configConfirmation.value?.cancel();
  closeDeviceMenu();
}, { flush: "sync" });
watch(() => deviceStore.catalogState, state => {
  applyRouteDeviceContext();
  if (state === "ready" && (!projectGroups.filter || projectGroups.directory)) devicePage.value = Math.min(devicePage.value, devicePageCount.value);
});
watch(() => route.query.quality, value => { quality.value = deviceFilter(value); });

async function syncDevices() {
  const result = await deviceStore.syncRemoteDevices();
  if (!result.ok) {
    ElMessage.error(result.error || "远端配置同步失败");
    return;
  }
  if (result.refreshError) ElMessage.warning(`远端同步已触发，列表暂不可用：${result.refreshError}`);
  else ElMessage.success("已触发远端配置同步并刷新设备列表");
}

async function startSelectedDevice(deviceId: string) {
  const result = await deviceStore.startSmart(deviceId);
  if (!result.ok) {
    ElMessage.error(`设备 ${deviceId}：${result.error}`);
    return;
  }
  if (result.refreshError) ElMessage.warning(`设备 ${deviceId} 操作已受理，运行状态暂不可用：${result.refreshError}`);
  else ElMessage.success(`设备 ${deviceId}：${runtimeOperationMessage(result.runtime, "START")}`);
}

async function stopSelectedDevice(deviceId: string) {
  const result = await deviceStore.stop(deviceId);
  if (!result.ok) {
    ElMessage.error(`设备 ${deviceId}：${result.error}`);
    return;
  }
  if (result.refreshError) ElMessage.warning(`设备 ${deviceId} 操作已受理，运行状态暂不可用：${result.refreshError}`);
  else ElMessage.success(`设备 ${deviceId}：${runtimeOperationMessage(result.runtime, "STOP")}`);
}

function closeDeleteDialog() {
  const id = deleteTargetId.value;
  deleteTargetId.value = "";
  void nextTick(() => restoreDeviceFocus(id));
}

function invalidateActions() {
  ++contextEpoch.value;
  ++editorSession;
  closeDeviceMenu(false);
  configConfirmation.value?.cancel();
  deleteTargetId.value = "";
}

watch(() => route.fullPath, () => { invalidateActions(); resetTransfer(); }, { flush: "sync" });
watch([() => appStore.sessionEpoch, () => appStore.sessionChanges, () => appStore.serverUrl, () => appStore.token, () => appStore.hasCredential], () => {
  invalidateActions();
  awaitingCatalog.value = true;
  pendingRouteSelection = true;
  // 旧服务清单上的同名设备不能授权新会话。等连接参数同步完成再刷新。
  if (appStore.initialized && !appStore.sessionChanges) {
    void nextTick(() => {
      if (active && awaitingCatalog.value && !appStore.sessionChanges) void refreshDeviceListContext();
    });
  }
}, { flush: "sync" });

async function operateDeviceConfig(target: ListTarget, type: DeviceConfigActionType) {
  const deviceId = target.id;
  const owner = configConfirmation.value;
  const option = DEVICE_CONFIG_ACTIONS.find((item) => item.type === type);
  if (!owner || !option || pendingConfig.value || !currentDevice(target) || deviceStore.isDeviceOperating(deviceId)) return;
  pendingConfig.value = target;
  const confirmed = await owner.confirm(`${target.name}\n设备 ID：${deviceId}\n${option.confirmText}`, `确认${option.label}？`, option.label);
  pendingConfig.value = null;
  if (target.context !== contextEpoch.value || owner !== configConfirmation.value) return;
  restoreDeviceFocus(deviceId);
  if (!confirmed || !currentDevice(target) || deviceStore.isDeviceOperating(deviceId)) return;
  const operation = await deviceStore.operate(() => type === "clear" ? clearDeviceConfig(deviceId) : refreshDeviceConfig(deviceId), deviceId);
  if (!active || target.context !== contextEpoch.value) return;
  if (!operation.ok) {
    ElMessage.error(`设备 ${deviceId}：${operation.error}`);
    return;
  }
  if (operation.result?.deviceId !== deviceId) {
    ElMessage.warning(`设备 ${deviceId}：配置操作回执身份无法核实，请刷新后核对`);
    return;
  }
  const result = normalizeDeviceConfigActionResult(operation.result, deviceId);
  ElMessage.success(buildDeviceConfigActionMessage(type, result));
  if (operation.refreshError) ElMessage.warning(`设备 ${deviceId} 状态暂不可用：${operation.refreshError}`);
}

function openLocalEditor() {
  ++editorSession;
  detailError.value = "";
  editingBundle.value = null;
  localEditorVisible.value = true;
}

async function handleLocalSaved(deviceId: string, outcome: LocalSaveOutcome) {
  if (!active || !deviceId || deviceId !== deviceId.trim() || outcome?.kind !== "saved" || outcome.deviceId !== deviceId
    || (editingBundle.value && editingBundle.value.device?.deviceId !== deviceId)) return;
  // 保存回执、修订和启动结果由编辑器持有。清单刷新不替换协议、编辑包或 v-model。
  await deviceStore.refresh();
}

function openConfigImportFile() {
  const owner = capture();
  if (!owner.current() || configFileExporting.value || configFileImporting.value) return;
  // 每次选择绑定独立节点；旧文件对话框不能沿用新会话的授权。
  const input = document.createElement("input");
  configImportInput.value = input;
  input.type = "file";
  input.accept = "application/json,.json";
  input.onchange = () => {
    if (input !== configImportInput.value || !owner.current() || configFileExporting.value || configFileImporting.value) return;
    configImportInput.value = undefined;
    const file = input.files?.[0];
    input.value = "";
    if (file) void handleConfigImportFile(file, owner);
  };
  input.click();
}

async function handleConfigImportFile(file: File, owner: ReturnType<typeof capture>) {
  if (!file.name.toLowerCase().endsWith(".json")) {
    ElMessage.warning("请选择 JSON 配置文件");
    return;
  }
  if (file.size > 5 * 1024 * 1024) {
    ElMessage.warning("配置文件不能超过 5MB");
    return;
  }
  configFileImporting.value = true;
  let submitted = false;
  try {
    const text = await file.text();
    if (!owner.current()) return;
    const parsed = parseConfigImportText(text);
    const bundleCount = countConfigImportBundles(parsed);
    if (bundleCount === 0) {
      throw new Error("导入配置包 bundles 不能为空");
    }
    try {
      await ElMessageBox.confirm(`将导入 ${bundleCount} 个设备配置包，可能覆盖同名标识的现有配置。点位掩码须重新填写，连接凭据不得跨目标沿用。确认已核对目标和修订？`, "导入设备配置数据", {
        confirmButtonText: "确认导入",
        cancelButtonText: "取消",
        customClass: "device-list-confirmation",
        customStyle: deviceConfirmationStyle,
        type: "warning"
      });
    } catch {
      return;
    }
    await owner.verify();
    if (!owner.current()) return;
    submitted = true;
    const result = await importConfigs(buildConfigImportRequest(parsed, true));
    if (!owner.current()) return;
    if (result?.total !== bundleCount || result.success !== bundleCount || !Array.isArray(result.failedDevices) || result.failedDevices.length) throw new Error();
    ElMessage.success(`已导入 ${bundleCount} 个设备配置包`);
    void refreshDeviceListContext().catch(() => {
      if (owner.current()) ElMessage.warning("导入已确认，列表刷新失败，请手动刷新。");
    });
  } catch {
    if (owner.current()) ElMessage.error(submitted ? "导入未获完整确认，请先回读设备及修订，勿重复提交。" : "未提交。请核对权限、文件格式和设备配置包。");
  } finally {
    if (owner.current()) configFileImporting.value = false;
  }
}

async function editDevice(device: DeviceViewModel, target: ListTarget) {
  if (deviceStore.isDeviceOperating(target.id) || localEditorVisible.value) return;
  selectDevice(device.normalizedId);
  const session = editorSession;
  detailError.value = "";
  if (isLocalDevice(device)) {
    const isCurrent = () => session === editorSession && deviceStore.selectedDeviceId === target.id
      && !!currentDevice(target) && !deviceStore.isDeviceOperating(target.id);
    try {
      const detail = await getLocalDevice(target.id);
      if (!isCurrent()) return;
      const bundle = detail.bundle ? verifiedLocalReadback(detail, target.id) : extractLocalDeviceBundle(detail);
      if (!bundle || bundle.device?.deviceId !== target.id || resolveEditorDeviceId(bundle, target.id) !== target.id
        || (detail.deviceId !== undefined && detail.deviceId !== target.id)
        || (detail.configSource !== undefined && detail.configSource !== "local") || detail.temporaryConfig === false
        || (bundle.device.configSource !== undefined && bundle.device.configSource !== "local") || bundle.device.temporaryConfig === false
        || detail.reloadRequired || detail.committed === "UNKNOWN") {
        throw new Error("本地配置身份或状态无法核实，请刷新后重试");
      }
      editingBundle.value = bundle;
      localEditorVisible.value = true;
    } catch (caught) {
      if (!isCurrent()) return;
      detailError.value = `设备 ${device.normalizedId}：${caught instanceof Error ? caught.message : "本地设备详情加载失败"}`;
    }
    return;
  }
  openDeviceOperation(device, "config");
}

function openDeviceDiff(device: DeviceViewModel) {
  selectDevice(device.normalizedId);
  router.push({ path: "/collect", query: { deviceId: device.normalizedId } }).catch(() => undefined);
  ElMessage.info("已切换到采集配置，可查看当前设备相关配置");
}

function openDeviceRuntimeStatus(device: DeviceViewModel) {
  selectDevice(device.normalizedId);
  router.push({ path: "/diagnostic", query: { deviceId: device.normalizedId } }).catch(() => undefined);
  ElMessage.info("已切换到运行设备状态面板");
}

function openDeviceAlarmHistory(device: DeviceViewModel) {
  selectDevice(device.normalizedId);
  router.push({ path: "/alarm", query: { deviceId: device.normalizedId } }).catch(() => undefined);
}

function openDeviceOperation(device: DeviceViewModel, tab: "config" | "control" | "shadow") {
  selectDevice(device.normalizedId);
  const path = tab === "control" ? "/control" : (tab === "shadow" ? "/shadow" : "/device/workbench");
  router.push({ path, query: { deviceId: device.normalizedId } }).catch(() => undefined);
}

function deviceAddress(device: DeviceViewModel): string {
  const host = device.ipAddress || device["host"] || device["url"];
  return [host, device.port].filter((value) => value !== null && value !== undefined && value !== "").join(":") || "-";
}

function statusBadgeClass(device: DeviceViewModel): string {
  const phase = String(device.runtime?.phase || "UNKNOWN").toUpperCase();
  const status = String(device.status || device["runtimeStatus"] || "UNKNOWN").toUpperCase();
  if (phase === "FAILED" || phase === "DEGRADED" || status === "ERROR") return "is-error";
  // 配置 ONLINE / 运行阶段 ONLINE 不能证明当前点位质量 GOOD。
  return "";
}

function deviceFilterStatus(device: DeviceViewModel): string {
  if (device.runtimeStale) return device.runtime ? "STALE" : "UNKNOWN";
  if (!device.runtime || device.runtimeError || device.runtime.deviceId !== device.normalizedId) return "UNKNOWN";
  const phase = String(device.runtime?.phase || "").toUpperCase();
  if (["STARTING", "CONNECTING", "WAITING_FIRST_SAMPLE", "RECONNECTING"].includes(phase)) return "CONNECTING";
  const status = String(device.status || device["runtimeStatus"] || "").toUpperCase();
  if (["FAILED", "DEGRADED"].includes(phase) || status === "ERROR") return "ERROR";
  if (phase === "STOPPED") return "OFFLINE";
  return phase === "ONLINE" && status === "ONLINE" ? "ONLINE" : "UNKNOWN";
}

const deviceConfirmationStyle = {
  width: "500px",
  maxWidth: "calc(100vw - 40px)",
  padding: "0",
  "--app-overlay-bg": "var(--app-confirmation-bg)",
  "--app-overlay-border": "var(--app-confirmation-border)",
  "--app-overlay-shadow": "var(--app-confirmation-shadow)",
  fontFamily: "var(--app-font-family)"
};

const hasDeviceFilters = computed(() => Boolean(deviceKeyword.value.trim() || protocolFilter.value || statusFilter.value || quality.value !== "ALL" || projectGroups.filter));
const hasLoadedDeviceList = computed(() => deviceStore.lastUpdatedAt > 0 || deviceStore.devices.length > 0);
const faultCount = computed(() => [...projections.value.values()].filter(item => item.fault).length);
const qualityIncomplete = computed(() => [...projections.value.values()].some(item => item.filters.includes("UNKNOWN")));
const deviceSummaryItems = computed(() => {
  if (!hasLoadedDeviceList.value || deviceStore.catalogState !== "ready" || deviceStore.error) {
    return ["设备总数", "在线", "采集异常", "离线", "未知", "配置点位"].map((label) => ({ label, value: "—", tone: "" }));
  }
  const statusCount = (status: string) => deviceStore.devices.filter((device) => deviceFilterStatus(device) === status).length;
  const unknownCount = deviceStore.devices.filter((device) => ["UNKNOWN", "STALE"].includes(deviceFilterStatus(device))).length;
  const pointCounts = deviceStore.devices.map((device) => {
    if (typeof device.pointCount === "number" && Number.isFinite(device.pointCount) && device.pointCount >= 0) return device.pointCount;
    if (Array.isArray(device.points)) return device.points.length;
    return undefined;
  });
  const totalPoints = pointCounts.every((count) => count !== undefined)
    ? pointCounts.reduce((total, count) => total + (count || 0), 0)
    : "—";
  return [
    { label: "设备总数", value: deviceStore.devices.length, tone: "" },
    { label: "在线", value: statusCount("ONLINE"), tone: "" },
    { label: "采集异常", value: faultCount.value || (unknownCount || deviceStore.remoteUnavailable || deviceStore.unverifiedDeviceIds.length || qualityIncomplete.value ? "未知" : 0), tone: "is-error" },
    { label: "离线", value: statusCount("OFFLINE"), tone: "" },
    { label: "未知", value: unknownCount, tone: "" },
    { label: "配置点位", value: totalPoints, tone: "" }
  ];
});
const devicePrimarySummaryItems = computed(() => deviceSummaryItems.value.filter((item) => item.label !== "未知"));
const deviceUnknownSummary = computed(() => deviceSummaryItems.value.find((item) => item.label === "未知")?.value ?? "—");
const deviceResultLabel = computed(() => {
  if (projectGroups.filter && !projectGroups.directory) return projectGroups.loading ? "正在核对分组…" : "分组范围未核实";
  if (!hasLoadedDeviceList.value) return deviceStore.error ? "设备列表暂不可用" : deviceStore.loading ? "正在获取设备列表" : "设备列表尚未加载";
  const retained = deviceStore.loading || deviceStore.error ? "（显示上次数据）" : "";
  return `共 ${filteredDevices.value.length} 台，本页 ${visibleDevices.value.length} 台${retained}`;
});
const deviceEmptyTitle = computed(() => deviceStore.error ? "设备配置暂不可用"
  : projectGroups.filter && !projectGroups.directory ? deviceResultLabel.value
    : hasDeviceFilters.value ? "没有符合筛选条件的设备" : "当前没有设备配置");
async function openQuality(target: ListTarget, path: "/device/workbench" | "/realtime") {
  const qualityList = { keyword: deviceKeyword.value, protocol: protocolFilter.value, status: statusFilter.value,
    quality: quality.value, view: deviceView.value, page: devicePage.value, size: devicePageSize.value,
    group: projectGroups.filter };
  try {
    const cancelled = await router.replace({ path: route.path, query: route.query, hash: route.hash, force: true, state: { qualityList } });
    if (cancelled || !currentDevice(target)) return;
    selectDevice(target.id);
    await router.push({ path, query: { deviceId: target.id, quality: qualityList.quality }, state: { qualityFrom: "device" } });
  } catch {
    if (active) ElMessage.error("无法打开设备质量视图，请刷新重试。");
  }
}

function runRowAction(target: ListTarget, action: "select" | "edit" | "config" | "runtime" | "quality") {
  const device = currentDevice(target);
  if (!device) return;
  switch (action) {
    case "select": return selectDevice(target.id);
    case "edit": return editDevice(device, target);
    case "config": return openQuality(target, "/device/workbench");
    case "quality": return openQuality(target, "/realtime");
    case "runtime": return openDeviceRuntimeStatus(device);
  }
}

function restoreDeviceFocus(id: string) {
  if (!active || activeMenu.value || localEditorVisible.value || deleteTargetId.value) return;
  const rows = Array.from(deviceListBody.value?.querySelectorAll<HTMLElement>(".device-row") || []);
  const matches = rows.filter(row => row.dataset.deviceId === id);
  const trigger = matches.length === 1 && matches[0].querySelector<HTMLButtonElement>(".device-more");
  (trigger || deviceListTitle.value)?.focus({ preventScroll: true });
}

function closeDeviceMenu(restore = true) {
  const menu = activeMenu.value;
  if (!menu) return;
  activeMenu.value = null;
  if (restore) restoreDeviceFocus(menu.target.id);
}

function toggleDeviceMenu(target: ListTarget, event: Event, focusLast = false) {
  const trigger = event.currentTarget;
  if (!(trigger instanceof HTMLButtonElement) || !currentDevice(target)) return;
  if (activeMenu.value?.trigger === trigger) return closeDeviceMenu();
  selectDevice(target.id);
  activeMenu.value = { menuId: `${menuPrefix}-${++menuSequence}`, target, trigger, focusLast };
}

function runMenuAction(menuId: string, action: DeviceMenuAction) {
  if (activeMenu.value?.menuId !== menuId) return;
  const { target } = activeMenu.value;
  const item = menuGroups.value.flatMap(group => group.items).find(entry => entry.action === action);
  if (!item || item.reason) return;
  closeDeviceMenu();
  const device = currentDevice(target);
  if (!device) return;
  switch (action) {
    case "alarms": return openDeviceAlarmHistory(device);
    case "diff": return openDeviceDiff(device);
    case "control": case "shadow": return openDeviceOperation(device, action);
    case "start": return startSelectedDevice(target.id);
    case "stop": return stopSelectedDevice(target.id);
    case "refresh": case "clear": return operateDeviceConfig(target, action);
    case "delete":
      if (!deleteTargetId.value && !deviceStore.isDeviceOperating(target.id)
        && device.configSource === "local" && device.temporaryConfig === true) deleteTargetId.value = target.id;
  }
}

watch(visibleRows, rows => {
  if (pendingConfig.value && !currentDevice(pendingConfig.value)) configConfirmation.value?.cancel();
  const menu = activeMenu.value;
  if (menu && !currentDevice(menu.target)) closeDeviceMenu();
  // 清单刷新开始时已还焦；若返回后原行被移除，不能把焦点留在 body 或交给替补行。
  const focused = document.activeElement;
  if (!(focused instanceof HTMLElement) || !deviceListBody.value?.contains(focused)) return;
  const id = focused.closest<HTMLElement>(".device-row")?.dataset.deviceId;
  if (id && rows.filter(row => row.target.id === id).length !== 1) deviceListTitle.value?.focus();
});

function resetDeviceListScroll() {
  if (deviceListBody.value) deviceListBody.value.scrollTop = 0;
}

watch([deviceKeyword, protocolFilter, statusFilter, quality, devicePageSize, () => projectGroups.filter], () => {
  devicePage.value = 1;
  closeDeviceMenu();
  resetDeviceListScroll();
});
watch([devicePageCount, () => projectGroups.directory], ([count]) => {
  if (deviceStore.catalogState === "ready" && (!projectGroups.filter || projectGroups.directory) && devicePage.value > count) devicePage.value = count;
});
watch([devicePage, deviceView], () => {
  closeDeviceMenu();
  resetDeviceListScroll();
});

</script>

<style scoped src="@/features/device/components/device-list.css"></style>
<style scoped>
.device-row-quality {
  flex-wrap: wrap;
  align-items: center;
}
.device-row-quality > span { flex: 1 1 130px; }
.device-row-quality > button { margin-inline-start: auto; }
</style>
