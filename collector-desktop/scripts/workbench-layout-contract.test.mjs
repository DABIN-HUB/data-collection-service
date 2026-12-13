import { readFileSync } from "node:fs";

import { parse as parseSfc } from "@vue/compiler-sfc";
import postcss from "postcss";
import { describe, expect, it } from "vitest";

const sourcePaths = {
  baseCss: "../src/styles/base.css",
  elementPlusCss: "../src/styles/element-plus.css",
  utilitiesCss: "../src/styles/utilities.css",
  deviceOperationShell: "../src/features/device/components/DeviceOperationShell.vue",
  deviceConfigPanel: "../src/components/device/DeviceConfigPanel.vue",
  deviceWorkbenchView: "../src/views/device/DeviceWorkbenchView.vue",
  controlView: "../src/views/control/ControlView.vue",
  shadowView: "../src/views/shadow/ShadowView.vue",
  localDeviceEditor: "../src/features/device/components/LocalDeviceEditor.vue",
  localPointFieldGrid: "../src/features/device/components/LocalDevicePointFieldGrid.vue",
  pointEditor: "../src/features/point/components/PointEditor.vue",
  alarmTablePanel: "../src/components/alarm/AlarmTablePanel.vue",
  logPanel: "../src/components/log/LogPanel.vue",
  workbenchProtocolForm: "../src/features/protocol/components/WorkbenchProtocolForm.vue",
  controlPanel: "../src/features/control/components/ControlPanel.vue",
  shadowPanel: "../src/features/shadow/components/ShadowPanel.vue"
};

const sources = Object.fromEntries(Object.entries(sourcePaths).map(([key, path]) => [key, readFileSync(new URL(path, import.meta.url), "utf8")]));
const templates = {};
const styles = Object.fromEntries(Object.entries(sourcePaths).map(([key, path]) => {
  const fileUrl = new URL(path, import.meta.url);
  if (path.endsWith(".css")) return [key, [postcss.parse(sources[key])]];
  const { descriptor, errors } = parseSfc(sources[key], { filename: fileUrl.pathname });
  expect(errors, `${path} 应可解析`).toEqual([]);
  if (descriptor.template) templates[key] = descriptor.template.ast;
  return [key, descriptor.styles.map((style) => {
    // 跟随组件真实的外部样式引用，不能靠拼接无关 CSS 满足布局断言。
    const css = style.src ? readFileSync(new URL(style.src, fileUrl), "utf8") : style.content;
    return postcss.parse(css);
  })];
}));
const allStyles = Object.values(styles).flat().map((style) => style.toString()).join("\n");
const oldLegacyAnchor = "body." + "modao" + "-exact ." + "legacy" + "-console";

function expectStyleContains(key, selector, declarations, media = "") {
  const matched = [];
  styles[key].forEach((style) => style.walkRules((rule) => {
    if (!rule.selectors.includes(selector)) return;
    const mediaQueries = [];
    for (let parent = rule.parent; parent; parent = parent.parent) {
      if (parent.type === "atrule" && parent.name === "media") mediaQueries.unshift(parent.params);
      if (parent.type === "atrule" && parent.name === "container") mediaQueries.unshift(`@container ${parent.params}`);
    }
    if (mediaQueries.join(" / ") === media) matched.push(rule);
  }));
  expect(matched.length, `${key} 缺少样式规则：${selector} ${media}`).toBeGreaterThan(0);
  // 同选择器及断点按源码顺序取最终声明，不让前面的失效规则掩盖覆盖回归。
  const actual = Object.fromEntries(matched.flatMap((rule) => rule.nodes.filter((node) => node.type === "decl").map((node) => [node.prop, node.value])));
  for (const [property, value] of Object.entries(declarations)) {
    expect(actual[property], `${key} ${selector} ${media} 的 ${property}`).toBe(value);
  }
}

// 在实际模板子树中核对结构和绑定，避免注释、其他分支或同名样式误命中。
function elements(root) {
  return root.children.flatMap((child) => child.tag ? [child, ...elements(child)] : []);
}

function attrs(node) {
  return Object.fromEntries(node.props.map((prop) => [prop.rawName ?? prop.name, prop.exp?.content ?? prop.value?.content ?? true]));
}

function bindings(root, tag) {
  return elements(root).filter((node) => node.tag === tag).map(attrs);
}

function expectClassList(key, classes, root = templates[key]) {
  const match = elements(root).find((node) => {
    const tokens = attrs(node).class?.split(/\s+/) ?? [];
    return classes.every((token) => tokens.includes(token));
  });
  expect(match, `${key} 缺少同一元素上的 class：${classes.join(" ")}`).toBeDefined();
  return match;
}

describe("本地临时设备点位建模布局", () => {
  it("已选中点位时空态应完全隐藏，不占用详情面板空间", () => {
    expectStyleContains("baseCss", ".empty-state.hidden", { display: "none" });
  });

  it("点位列表和详情堆栈应从顶部开始，避免网格拉伸形成大块空白", () => {
    expect(sources.localDeviceEditor).toContain('<style scoped src="./local-device-editor.css">');
    expectClassList("localDeviceEditor", ["step-grid", "step-grid-points"]);
    expectClassList("localDeviceEditor", ["point-list-card"]);
    expectClassList("localDeviceEditor", ["point-detail-panel"]);
    expectStyleContains("localDeviceEditor", ".step-grid", { display: "grid", "align-items": "start" });
    expectStyleContains("localDeviceEditor", ".step-grid-points", { "grid-template-columns": "minmax(0, 1fr)" });
    expectStyleContains("localDeviceEditor", ".detail-stack", { display: "flex", "flex-direction": "column", "min-width": "0" });
  });

  it("点位详情中的宽字段应横向填满实际字段网格", () => {
    expect(sources.localDeviceEditor).toContain('import PointFieldGrid from "./LocalDevicePointFieldGrid.vue"');
    expect(sources.localDeviceEditor).toContain('<PointFieldGrid layout="four-column"');
    expect(sources.localPointFieldGrid).toContain('"point-field-full": field.fullWidth');
    expectStyleContains("localDeviceEditor", ".wide-field", { "grid-column": "1 / -1" });
    expectStyleContains("localPointFieldGrid", ".point-field-grid", { display: "grid", "min-width": "0" });
    expectStyleContains("localPointFieldGrid", ".point-field-grid > .point-field-full", { "grid-column": "1 / -1" });
    expectStyleContains("localPointFieldGrid", ".point-field-full .point-field-control", { width: "100%" });
  });
});

describe("设备操作工作台布局", () => {
  it("三页复用 DeviceOperationShell 的设备标题、操作和导航，仅向已核实目标开放工作区", () => {
    const key = "deviceOperationShell";
    const shell = expectClassList(key, ["local-editor", "local-device-panel", "local-device-web-dialog", "device-operation-panel", "config-workspace"]);
    expect(attrs(shell).id).toBe("deviceOperationPanel");
    const title = expectClassList(key, ["local-editor-title"], shell);
    expect(attrs(title)["v-if"]).toBe("selectedDevice");
    const identity = expectClassList(key, ["operation-device-identity"], title);
    expectClassList(key, ["operation-status-chip"], identity);
    const fields = expectClassList(key, ["config-overview-fields"], identity);
    for (const field of ["selectedDeviceId", "selectedDeviceProtocol", "deviceAddress(selectedDevice)", "configSource", "displayGroup", "collectionInterval"]) {
      expect(fields.loc.source).toContain(field);
    }
    const actions = expectClassList(key, ["config-overview-actions"], title);
    expect(bindings(actions, "button").map((button) => button["@click"])).toEqual(expect.arrayContaining([
      "operateDeviceConfig(selectedDeviceId, 'refresh')", "openSelectedDeviceRuntimeStatus", "openSelectedDeviceAlarmHistory",
      "operateDeviceConfig(selectedDeviceId, 'clear')", "backToDeviceList"
    ]));
    expect(attrs(expectClassList(key, ["operation-target-state"], shell))["v-if"]).toBe("!selectedDevice");
    const layout = expectClassList(key, ["local-editor-layout"], shell);
    expect(attrs(layout)).toMatchObject({ "v-else": true, ":key": "selectedDeviceId" });
    const body = expectClassList(key, ["local-editor-body", "device-operation-body"], layout);
    const snapshot = expectClassList(key, ["operation-runtime"], body);
    expect(snapshot.tag).toBe("details");
    expect(attrs(snapshot)["v-if"]).toBe("activeTab !== 'config'");
    expect(bindings(body, "slot")).toMatchObject([
      { ":device-id": "selectedDeviceId", ":device": "selectedDevice", ":is-current": "isCurrent" }
    ]);

    const tabs = expectClassList(key, ["local-editor-tabs"], shell);
    const buttons = bindings(tabs, "button");
    expect(buttons).toHaveLength(3);
    for (const [view, tab, panel] of [["deviceWorkbenchView", "config", "DeviceConfigPanel"], ["controlView", "control", "ControlPanel"], ["shadowView", "shadow", "ShadowPanel"]]) {
      expect(buttons).toContainEqual(expect.objectContaining({ class: "local-editor-tab", ":disabled": "!selectedDevice", "@click": `openWorkbenchTab('${tab}')` }));
      const host = templates[view].children.find((node) => node.tag === "DeviceOperationShell");
      expect(host, `${view} 应由 DeviceOperationShell 承载`).toBeDefined();
      expect(attrs(host)["active-tab"]).toBe(tab);
      const target = tab === "config" ? { ":device": "device" } : { ":device-id": "deviceId" };
      expect(bindings(host, panel)).toMatchObject([{ ...target, ":is-current": "isCurrent" }]);
    }
    expectStyleContains(key, ".config-workspace .local-editor-tabs", { "min-height": "44px" });
    expectStyleContains(key, ".config-workspace button.local-editor-tab.is-active", { "border-bottom": "2px solid var(--console-primary)" });
  });

  it("三页普通面板共用主题背景且无装饰外框，控件、焦点与风险提示保留边界", () => {
    expectClassList("deviceConfigPanel", ["local-editor-pane", "device-config-workbench-pane"]);
    expectClassList("controlPanel", ["control-workbench"]);
    expectClassList("shadowPanel", ["shadow-workbench"]);
    for (const [key, card] of [
      ["deviceOperationShell", "operation-runtime"], ["deviceConfigPanel", "local-section-card"],
      ["controlPanel", "operation-panel"], ["controlPanel", "result-panel"], ["controlPanel", "control-conditions-panel"],
      ["controlPanel", "control-history-panel"], ["shadowPanel", "shadow-panel"]
    ]) {
      expectClassList(key, [card]);
      expectStyleContains(key, `.${card}`, { "min-width": "0", border: "0", background: "var(--console-panel)" });
    }
    const input = { border: "1px solid var(--console-input-border)", background: "var(--console-input-bg)" };
    expectStyleContains("deviceOperationShell", ".config-workspace .config-overview-actions button", input);
    expectStyleContains("controlPanel", ".control-workbench textarea.json-editor", input);
    expectStyleContains("shadowPanel", ".shadow-workbench .desired-body textarea", input);
    for (const [key, selector] of [
      ["deviceOperationShell", ".config-workspace button"], ["deviceConfigPanel", ".protocol-config-collapse > summary"],
      ["controlPanel", ".control-workbench :is(button, input, select, textarea, summary)"],
      ["shadowPanel", ".shadow-workbench :is(button, textarea, input, summary, pre)"]
    ]) {
      expectStyleContains(key, `${selector}:focus-visible`, { outline: "2px solid var(--console-input-border-focus)" });
    }
    for (const [key, warning] of [["controlPanel", "control-risk"], ["shadowPanel", "capability-warning"], ["shadowPanel", "desired-help"]]) {
      expectClassList(key, [warning]);
      expectStyleContains(key, `.${warning}`, { "border-left": "3px solid var(--console-warning)" });
    }

    const batch = expectClassList("controlPanel", ["batch-editor-grid"]);
    expectClassList("controlPanel", ["json-editor"], batch);
    expectClassList("controlPanel", ["preview-table"], batch);
    expectStyleContains("controlPanel", ".preview-table", { border: "0", overflow: "auto" });
    expectStyleContains("controlPanel", ".result-body.has-result", { overflow: "auto" });
    const shadow = expectClassList("shadowPanel", ["shadow-grid"]);
    const snapshot = expectClassList("shadowPanel", ["shadow-snapshot-column"], shadow);
    for (const panel of ["state-panel", "saved-desired-panel", "independent-delta-panel"]) {
      expectClassList("shadowPanel", ["shadow-panel", panel], snapshot);
    }
    expectClassList("shadowPanel", ["shadow-panel", "desired-panel"], shadow);
    expectClassList("shadowPanel", ["shadow-panel", "history-panel"]);
    expectStyleContains("shadowPanel", ".raw-json", { border: "0", overflow: "auto", background: "var(--console-code-bg)" });
    for (const [key, grid, columns, breakpoint] of [
      ["controlPanel", ".control-grid", "minmax(0, 1.9fr) minmax(280px, 1fr)", 1000],
      ["controlPanel", ".batch-editor-grid", "minmax(0, 1.05fr) minmax(0, 1fr)", 680],
      ["shadowPanel", ".shadow-grid", "minmax(0, 1.65fr) minmax(330px, 1fr)", 950]
    ]) {
      expectStyleContains(key, grid, { display: "grid", "grid-template-columns": columns });
      expectStyleContains(key, grid, { "grid-template-columns": "minmax(0, 1fr)" }, `@container (max-width: ${breakpoint}px)`);
    }
  });

  it("设备操作工作台应纵向排列并保留标题、页签及内容滚动边界，不依赖旧 body 锚点", () => {
    expectStyleContains("deviceOperationShell", ".device-operation-panel.config-workspace", { display: "flex", "flex-direction": "column", height: "100%", "min-height": "0", overflow: "auto" });
    expectStyleContains("deviceOperationShell", ".config-workspace .local-editor-title", { "flex-shrink": "0" });
    expectStyleContains("deviceOperationShell", ".config-workspace .local-editor-tabs", { display: "flex", "flex-shrink": "0", "overflow-x": "auto", "border-bottom": "1px solid var(--console-border-soft)" });
    expectStyleContains("deviceOperationShell", ".local-editor-layout", { "min-width": "0", "min-height": "0" });
    expectStyleContains("deviceOperationShell", ".device-operation-body", { "min-width": "0", "min-height": "0" });
    expect(allStyles).not.toContain(oldLegacyAnchor);
  });

  it("配置面板按运行摘要、默认折叠的协议表单、数据区纵向排列，窄屏换行且启停受目标保护", () => {
    const key = "deviceConfigPanel";
    expectClassList("deviceWorkbenchView", ["precision-config-view"]);
    // 布局由子组件拥有，防止父视图再将摘要挤入左轨或强制详情下置。
    styles.deviceWorkbenchView.forEach((style) => style.walkRules((rule) => {
      expect(rule.selector).not.toMatch(/:deep\(\.(device-config-workbench-pane|workbench-config-rail|run-control-card|control-status-row|run-control-actions|device-data-panel|point-data-grid|compact-point-detail)\)/);
    }));
    const rail = expectClassList(key, ["workbench-config-rail"]);
    const runtime = expectClassList(key, ["local-section-card", "run-control-card"], rail);
    const protocol = expectClassList(key, ["local-section-card", "protocol-config-collapse"], rail);
    const data = expectClassList(key, ["local-section-card", "device-data-panel"]);
    expect(runtime.loc.start.offset).toBeLessThan(protocol.loc.start.offset);
    expect(rail.loc.end.offset).toBeLessThan(data.loc.start.offset);
    expect(protocol.tag).toBe("details");
    expect(protocol.props.some((prop) => prop.name === "open" || prop.arg?.content === "open")).toBe(false);
    expect(protocol.children.some((child) => child.tag === "summary")).toBe(true);
    expect(bindings(protocol, "WorkbenchProtocolForm")).toMatchObject([
      { "v-model": "protocolModel", ":fields": "protocolFields", "@validate": "protocolErrors = $event" }
    ]);
    expectStyleContains(key, ".device-config-workbench-pane", { display: "flex", "flex-direction": "column", "min-width": "0", "min-height": "0" });
    expectStyleContains(key, ".workbench-config-rail", { display: "grid", "grid-template-columns": "minmax(0, 1fr)", "align-content": "start" });
    expectStyleContains(key, ".run-control-card", {
      display: "grid", "grid-template-columns": "minmax(0, 1fr) auto", "align-items": "start",
      "grid-template-areas": '"heading actions" "facts actions" "note note"'
    });
    expectClassList(key, ["control-status-row"], runtime);
    expectStyleContains(key, ".control-status-row", { display: "grid", "grid-area": "facts", "grid-template-columns": "repeat(4, minmax(0, 1fr))", "min-width": "0" });
    expectStyleContains(key, ".run-control-actions", { display: "flex", "grid-area": "actions", "flex-wrap": "wrap", "justify-content": "flex-end" });
    expectStyleContains(key, ".run-control-card", { "grid-template-columns": "minmax(0, 1fr)", "grid-template-areas": '"heading" "facts" "actions" "note"' }, "(max-width: 1240px)");
    expectStyleContains(key, ".run-control-actions", { "justify-content": "flex-start" }, "(max-width: 1240px)");
    expectStyleContains(key, ".control-status-row", { "grid-template-columns": "repeat(2, minmax(0, 1fr))" }, "(max-width: 720px), (min-width: 901px) and (max-width: 980px)");
    expectStyleContains(key, ".control-status-row", { "grid-template-columns": "minmax(0, 1fr)" }, "(max-width: 480px)");

    const actions = expectClassList(key, ["run-control-actions"], runtime);
    const buttons = bindings(actions, "el-button");
    expect(buttons).toContainEqual(expect.objectContaining({ "@click": "loadConnectionStatus" }));
    for (const [event, type] of [["start", "primary"], ["stop", "danger"]]) {
      expect(buttons).toContainEqual(expect.objectContaining({
        type, ":disabled": "savingConnection || !ownsTarget(device.normalizedId)",
        "@click": `ownsTarget(device.normalizedId) && $emit('${event}', device.normalizedId)`
      }));
    }
  });

  it("协议字段应由工作台真实表单按字段宽度换行，窄屏转单列而非压缩固定列", () => {
    expect(sources.deviceConfigPanel).toContain('import WorkbenchProtocolForm from "@/features/protocol/components/WorkbenchProtocolForm.vue"');
    expect(sources.deviceConfigPanel).toContain(":fields=\"protocolFields\"");
    expectClassList("workbenchProtocolForm", ["protocol-field-grid"]);
    expect(sources.workbenchProtocolForm).toContain("presentation.slotWidth");
    expectStyleContains("workbenchProtocolForm", ".workbench-protocol-form .protocol-field-grid", { display: "flex", "flex-wrap": "wrap", "min-width": "0", gap: "18px 26px" });
    expectStyleContains("workbenchProtocolForm", ".workbench-protocol-form .protocol-field-slot", { width: "min(var(--slot-width), 100%)", "min-width": "0", flex: "0 0 auto" });
    expectStyleContains("workbenchProtocolForm", ".workbench-protocol-form .protocol-field-control", { width: "min(var(--control-width), 100%)", "min-width": "0" });
    expectStyleContains("workbenchProtocolForm", ".workbench-protocol-form .protocol-field-grid", { "flex-direction": "column", gap: "16px" }, "(max-width: 600px)");
  });

  it("点位表限高并局部滚动，详情在宽屏居右、窄屏下置，保留实时和历史入口", () => {
    const key = "deviceConfigPanel";
    const data = expectClassList(key, ["device-data-panel"]);
    const grid = expectClassList(key, ["point-content", "point-data-grid"], data);
    const column = expectClassList(key, ["point-data-table-column", "table-area"], grid);
    const detail = expectClassList(key, ["compact-point-detail"], grid);
    expect(grid.children.filter((child) => child.tag)).toEqual([column, detail]);
    const scroll = expectClassList(key, ["table-scroll"], column);
    const pointTable = expectClassList(key, ["industrial-point-table"], scroll);
    expect(pointTable.tag).toBe("el-table");
    expect(pointTable.props.some((prop) => prop.name === "height" || prop.arg?.content === "height")).toBe(false);
    expect(attrs(pointTable)).toMatchObject({
      "max-height": "340", ":data": "pagedPointRows", ":row-key": "pointRowKey",
      ":row-class-name": "pointRowClassName", "@row-click": "selectWorkbenchPoint", "highlight-current-row": true
    });
    const pagination = expectClassList(key, ["industrial-pagination-row"], column);
    expect(scroll.loc.end.offset).toBeLessThan(pagination.loc.start.offset);
    expect(bindings(pagination, "el-pagination")).toMatchObject([{ ":total": "pointRows.length" }]);
    expectStyleContains(key, ".device-data-panel", { display: "flex", "flex-direction": "column", "min-width": "0", "min-height": "0", "flex-shrink": "0", overflow: "hidden" });
    expectStyleContains(key, ".device-inner-tabbar", { "overflow-x": "auto" });
    expectStyleContains(key, ".point-data-grid", { display: "grid", "min-width": "0", "min-height": "0", "align-items": "stretch", "grid-template-columns": "minmax(0, 1fr) 248px" });
    expectStyleContains(key, ".point-data-table-column", { display: "flex", "flex-direction": "column", "min-width": "0", "min-height": "0", overflow: "hidden" });
    expectStyleContains(key, ".table-scroll", { "min-width": "0", "min-height": "0", overflow: "auto" });
    expectStyleContains(key, ".industrial-pagination-row :deep(.el-pagination)", { "max-width": "100%", "overflow-x": "auto" });
    expectStyleContains(key, ".industrial-point-table :deep(.is-selected-point td:first-child)", { "box-shadow": "inset 3px 0 var(--console-primary)" });
    expectStyleContains(key, ".compact-point-detail", { "min-width": "0", "min-height": "0", "border-left": "1px solid var(--console-border-soft)" });
    expectStyleContains(key, ".point-data-grid", { "grid-template-columns": "minmax(0, 1fr)" }, "(max-width: 1380px)");
    expectStyleContains(key, ".compact-point-detail", { "border-top": "1px solid var(--console-border-soft)", "border-left": "0" }, "(max-width: 1380px)");
    expectStyleContains(key, ".compact-detail-fields", { "grid-template-columns": "repeat(2, minmax(0, 1fr))" }, "(max-width: 1380px)");
    expectStyleContains(key, ".compact-detail-fields", { "grid-template-columns": "minmax(0, 1fr)" }, "(max-width: 480px)");

    const actions = expectClassList(key, ["compact-detail-actions"], detail);
    const clicks = bindings(actions, "button").map((button) => button["@click"]);
    expect(clicks).toContain("openPointRealtime(selectedWorkbenchPoint)");
    expect(clicks).toContainEqual(expect.stringMatching(/^\$emit\('open-history', \{ deviceId: device\.normalizedId, pointRef: String\(selectedWorkbenchPoint\.pointId/));
    expect(bindings(templates.deviceWorkbenchView, "DeviceConfigPanel")).toMatchObject([{
      "@start": "startSelectedDevice", "@stop": "stopSelectedDevice",
      "@open-realtime": "isCurrent($event.deviceId) && openWorkbenchPoint('/realtime', $event)",
      "@open-history": "isCurrent($event.deviceId) && openWorkbenchPoint('/history', $event)"
    }]);
  });

  it("告警筛选应只有一个关键词输入和一个时间范围控件，筛选区可换行且不裁切", () => {
    expect((sources.alarmTablePanel.match(/v-model="keyword"/g) || [])).toHaveLength(1);
    expect((sources.alarmTablePanel.match(/<el-input(?=[\s>])/g) || [])).toHaveLength(2);
    expect((sources.alarmTablePanel.match(/type="datetimerange"/g) || [])).toHaveLength(1);
    expectStyleContains("alarmTablePanel", ".table-actions", { display: "flex", "flex-wrap": "nowrap" });
    expectStyleContains("alarmTablePanel", ".alarm-filter-bar", { display: "flex", "flex-wrap": "wrap", overflow: "visible" });
  });

  it("日志筛选应只有一个关键词输入且 toolbar 单行", () => {
    expect((sources.logPanel.match(/v-model="keyword"/g) || [])).toHaveLength(1);
    expect((sources.logPanel.match(/<el-input(?=[\s>])/g) || [])).toHaveLength(1);
    expect(sources.logPanel).not.toContain("log-source-filter");
    expectStyleContains("logPanel", ".table-actions", { display: "flex", "flex-wrap": "nowrap" });
  });

  it("告警统计应保留四项摘要和紧凑分隔布局，窄屏转两列", () => {
    expect((sources.alarmTablePanel.match(/class="alarm-stat-card /g) || [])).toHaveLength(4);
    for (const metric of ["total", "active", "recovered", "acknowledged"]) {
      expect(sources.alarmTablePanel).toContain(`{{ summary.${metric} }}`);
    }
    expectStyleContains("alarmTablePanel", ".alarm-stat-list", { display: "grid", "grid-template-columns": "repeat(4, minmax(0, 1fr))", gap: "0" });
    expectStyleContains("alarmTablePanel", ".alarm-stat-card", { "min-height": "0", padding: "0 16px", "border-right": "1px solid var(--console-border-soft)", background: "transparent" });
    expectStyleContains("alarmTablePanel", ".alarm-stat-list", { "grid-template-columns": "repeat(2, minmax(0, 1fr))", "row-gap": "16px" }, "(max-width: 1280px)");
  });
});
