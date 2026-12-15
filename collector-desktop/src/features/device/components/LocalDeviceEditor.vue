<template>
  <Teleport to="body">
    <div v-if="opened" id="localEditorBackdrop" class="local-editor-backdrop" aria-hidden="true" @click="requestClose()"></div>

    <div
      v-if="opened"
      id="localDevicePanel"
      ref="editorPanel"
      class="local-editor local-device-panel local-device-web-dialog"
      tabindex="-1"
      role="dialog"
      aria-modal="true"
      :aria-label="editingDeviceId ? '编辑本地临时设备' : '新增本地临时设备'"
      @click.stop
    >
      <header class="local-editor-title" :inert="!!prompt">
        <div class="local-title-copy">
          <div class="local-title-line"><span class="device-symbol"><LocalDeviceEditorIcon name="device" /></span><h3 id="localEditorTitle">{{ editingDeviceId ? "编辑本地临时设备" : "新增本地临时设备" }}</h3><span class="pill">本地临时配置</span></div>

        </div>
        <div class="local-editor-title-actions">
          <div class="local-editor-stats">
            <div class="local-editor-stat">
              <strong id="localEditorProtocolText">{{ currentProtocolDisplay }}</strong>
              <span>当前协议</span>
            </div>
            <div class="local-editor-stat">
              <strong id="localEditorPointCount">{{ points.length }}</strong>
              <span>点位数</span>
            </div>
          </div>
          <button type="button" class="ghost-button" :aria-pressed="advancedMode" :disabled="editingLocked || pointDialog || jsonPending"
            title="展开协议扩展、告警、云端上报与 JSON，切换不会清空草稿" @click="toggleEditorMode">
            {{ advancedMode ? '返回普通模式' : '高级设置' }}
          </button>
          <button id="cancelLocalDeviceBtn" :disabled="busy" type="button" class="ghost-button" @click="requestClose()">关闭 <LocalDeviceEditorIcon name="close" /></button>
        </div>
      </header>

      <div class="local-editor-workspace" :inert="editingLocked">
      <nav class="local-editor-tabs" role="tablist" aria-label="新增设备配置分区">
        <button
          v-for="(step, index) in visibleEditorSteps"
          :key="step.key"
          type="button"
          class="local-editor-tab"
          :data-local-editor-section="step.key"
          role="tab"
          :aria-selected="!showReceipt && activeStep === index"
          :aria-controls="`localEditorPane-${step.key}`"
          :class="{ 'is-active': !showReceipt && activeStep === index, 'is-complete': completedSteps.has(index) }"
          @click="requestStep(index)"
        >
          <LocalDeviceEditorIcon :name="step.key" />
          <span class="local-tab-copy"><strong>{{ step.label }}</strong><small>{{ step.desc }}</small></span>
        </button>
      </nav>

      <main class="local-editor-main">
        <header class="local-editor-chapter-header">
          <h2>{{ showReceipt ? '保存结果' : localEditorSteps[activeStep].label }}</h2>
          <div class="local-editor-chapter-context">
            <span v-if="showReceipt">提交已结束</span>
            <span v-else-if="activeStep === 0">{{ currentProtocolDisplay }}<template v-if="currentProtocolDisplay !== protocol"> ({{ protocol }})</template></span>
            <span v-else-if="activeStep === 1">共 {{ points.length }} 个点位</span>
            <span v-else-if="activeStep === 2">{{ alarmRuleRows.length }} 条规则 · {{ enabledAlarmRuleCount }} 条已启用</span>
            <span v-else-if="activeStep === 3">{{ totalReportFieldCount }} 个上报属性</span>
            <div v-else class="inline-actions table-actions local-json-actions"><span v-if="jsonPending" class="check-warn">未应用</span><button type="button" @click="formatConfigJson">格式化</button><button type="button" class="primary-soft" @click="applyConfigJson">校验并应用</button><button type="button" @click="restoreJson">恢复当前配置</button></div>
          </div>
        </header>
        <div ref="editorBody" class="local-editor-body">
        <template v-if="showReceipt && receipt">
          <LocalSaveReceipt :outcome="receipt" :name="savedName" @edit="requestStep(0)" @logs="visitResult('/log')" />
          <DeviceAcceptancePanel :key="receipt.deviceId" :device-id="receipt.deviceId" :receipt="receipt" :is-current="ownsReceipt" />
        </template>
        <template v-else>
        <el-alert v-if="editError" :title="editError" type="warning" :closable="false" />
        <div v-if="showIssues && issues.length" class="local-issues" role="alert">
          <strong>请修正以下配置（{{ issues.length }}）</strong>
          <button v-for="item in issues" :key="issueKey(item)" type="button" @click="locate(item)">{{ localEditorSteps[item.step].label }} · {{ item.reason }}</button>
        </div>

        <section v-show="activeStep === 0" id="localEditorPane-setup" role="tabpanel" class="local-editor-pane" data-local-editor-pane="setup">
          <div class="step-grid step-grid-setup">
            <div class="local-setup-stable-column">
              <section class="local-section-card local-setup-card">
                <div class="form-grid setup-identity-grid">
                  <label class="identity-id-field">设备 ID *<input id="localDeviceId" v-model="deviceId" type="text" readonly placeholder="自动生成 UUID"><small class="field-description">自动生成；本次编辑不可修改。</small></label>
                  <label class="identity-name-field">设备名称 *<input id="localDeviceName" v-model="deviceName" type="text" placeholder="本地测试设备"></label>
                  <label class="identity-protocol-field"><span class="protocol-label"><span id="localProtocolMetaHelp" class="protocol-meta-anchor"></span><span>协议 *</span></span><select id="localProtocolSelect" v-model="protocol" :disabled="saving || protocolSwitching" @change="onProtocolChanged"><option v-if="!visibleProtocols.some(item => item.protocol === protocol)" :value="protocol" disabled>{{ protocol || '请选择协议' }}（无定义）</option><option v-for="item in visibleProtocols" :key="item.protocol" :value="item.protocol">{{ item.title || item.protocol }} ({{ item.protocol }})</option></select></label>
                </div>
                <div class="setup-adaptive-group">
                  <h3>自适应采集</h3>
                  <div class="form-grid setup-adaptive-grid">
                  <label class="adaptive-field">基础采集周期<span class="native-unit-control"><input id="localCollectionInterval" v-model.number="adaptive.baseCollectionInterval" type="number" min="100" step="100" @change="syncAdaptiveToPoints"><span>ms</span></span></label>
                  <label class="adaptive-field">最小采集周期<span class="native-unit-control"><input id="localMinCollectionInterval" v-model.number="adaptive.minCollectionInterval" type="number" min="100" step="100" @change="syncAdaptiveToPoints"><span>ms</span></span></label>
                  <label class="adaptive-field">最大采集周期<span class="native-unit-control"><input id="localMaxCollectionInterval" v-model.number="adaptive.maxCollectionInterval" type="number" min="100" step="100" @change="syncAdaptiveToPoints"><span>ms</span></span></label>
                  <label class="adaptive-field">点位变化阈值<input id="localPointChangeThreshold" v-model.number="adaptive.pointChangeThreshold" type="number" min="0" step="0.01" @change="syncAdaptiveToPoints"></label>
                  </div>
                </div>
              </section>
              <section class="local-section-card local-connection-card">
              <EditorSectionHeader title="协议通信参数"><template #actions><span class="pill">{{ connectionFields.length }} 个字段</span></template></EditorSectionHeader>
              <div class="local-connection-body">
                <form id="localConnectionForm" class="dynamic-form" @submit.prevent>
                  <ProtocolDynamicForm v-if="schemaReady" :key="protocol" v-model="connectionModel" :protocol="protocol" :fields="connectionFields" @validate="connectionErrors = $event" />
                  <span v-else-if="schemaLoading" role="status">正在加载协议字段…</span>
                  <button v-else type="button" @click="ensureProtocolSchema(protocol)">重新读取协议字段</button>
                </form>
              </div>
              </section>
              <details v-if="schemaReady && activeStep === 0" class="local-section-card supplement-collapse">
                <summary>协议能力与通信调试 <span>仅试读，不保存或启动采集</span></summary>
                <ProtocolCapabilityPanel :protocol="protocol" />
                <DeviceDebugPanel v-if="debugConnection" :device="debugDevice" :schema="protocolSchema" :connection="debugConnection" :points="points"
                  :target-device-id="deviceId" :draft-id="pointDraftKey" :disabled="pointToolsLocked || pointDialog"
                  @add="debugAdd" @locate="debugLocate" />
                <p v-else role="status">请先检查设备标识和连接参数。</p>
              </details>
              <details v-show="advancedMode" class="local-section-card local-cloud-target-card supplement-collapse">
                <summary>共享云平台身份 <span>与“云平台上报”为同一份配置</span></summary>
                <CloudTargetForm :cloud-target="cloudTarget" :topic-preview="cloudTopicPreview" @update-field="updateCloudTargetField" />
              </details>
            </div>
            <EditorProgressRail :validation-title="validationTitle" :items="localEditorChecklist" />
          </div>
        </section>

        <section v-show="activeStep === 1" id="localEditorPane-points" role="tabpanel" class="local-editor-pane" data-local-editor-pane="points">
          <div class="step-grid step-grid-points">
            <section class="local-section-card list-card point-list-card">
              <div class="inline-actions table-actions modeling-toolbar point-filter-actions">
                <input id="localPointSearch" v-model="pointKeyword" class="compact-select" type="search" aria-label="搜索点位" placeholder="搜索点位编码 / 名称 / 地址">
                <select v-model="pointDataTypeFilter" aria-label="筛选数据类型" class="compact-select"><option value="">全部类型</option><option v-for="item in pointDataTypes" :key="item" :value="item">{{ item }}</option></select>
                <select v-model="pointReadWriteFilter" aria-label="筛选读写类型" class="compact-select"><option value="">全部读写</option><option v-for="item in readWriteOptions" :key="String(item.value)" :value="String(item.value)">{{ item.label }}</option></select>
                <span class="modeling-filter-count">{{ filteredPoints.length }} / {{ points.length }}</span>
                <button id="addLocalPointBtn" type="button" class="primary-soft" :disabled="pointToolsLocked || pointDialog" title="Alt+N" @click="addPoint()">＋ 新增点位</button>
                <button type="button" :disabled="pointToolsLocked || pointDialog" @click="generateOpen = true">批量生成</button>
                <button type="button" :disabled="pointToolsLocked || pointDialog || !checkedPoints.size" @click="batchOpen = true">批量编辑（{{ checkedPoints.size }}）</button>
                <button v-if="checkedPoints.size" type="button" :disabled="pointDialog" @click="checkedPoints.clear()">取消选择</button>
                <PointExchange :device-id="deviceId" :protocol="protocol" :schema="protocolSchema" :revision="baseRevision" :interval-bounds="adaptive" :points="points"
                  :config-version="baseVersion" :editor-session="editorSession"
                  :draft-key="pointDraftKey" :disabled="pointToolsLocked || generateOpen || batchOpen || activeStep !== 1"
                  :replace="importRows" :replace-all="replacedSheet" @busy="exchangeOpen = $event" />
                <PointGenerateDialog v-if="generateOpen" v-model="generateOpen" :device-id="deviceId" :protocol="protocol" :schema="protocolSchema"
                  :connection="debugConnection" :existing="points" :draft-key="pointDraftKey" @generate="generateRows" />
                <PointBatchEditDialog v-if="batchOpen" v-model="batchOpen" :selected-count="checkedPoints.size" :schema="protocolSchema" @apply="applyBatchRows" />
              </div>
              <div class="table-wrap compact point-table-wrap">
                <table class="point-table editor-table modeling-table">
                  <colgroup><col class="point-index-column"><col class="point-identity-column"><col span="4" class="point-value-column"><col class="point-ops-column"></colgroup>
                  <thead><tr><th><input type="checkbox" aria-label="全选当前页" :checked="pageChecked" :disabled="pointToolsLocked || pointDialog" @change="checkPage($event)"></th><th>点位名称 / 标识 *</th><th v-for="field in matrixValueFields" :key="field.path" :data-matrix-field="field.path">{{ field.label }}<span v-if="field.required" class="field-required"> *</span></th><th>操作</th></tr></thead>
                  <tbody id="localPointRows">
                    <tr v-for="{ point: row, rowKey, sourceIndex } in visibleRows" :key="rowKey" :data-row-key="rowKey" :class="{ 'is-selected': rowKey === selectedKey }" @click="selectPoint(rowKey)">
                      <td class="point-index-cell"><input v-if="row.pointId" v-model="checkedPoints" :value="row.pointId" type="checkbox" :disabled="pointToolsLocked || pointDialog" :aria-label="`选择第 ${sourceIndex + 1} 行`" @click.stop>{{ sourceIndex + 1 }}</td>

                      <td><div class="point-identity-cell"><component v-for="field in matrixIdentityFields" :is="fieldComponent(field)" :key="field.path" :data-matrix-field="field.path" v-bind="fieldProps(field, row)" :aria-label="`点位 ${sourceIndex + 1} ${field.label}`" :title="String(getPointFieldValue(field.path, row) ?? '')" :placeholder="field.label" @update:model-value="updateRowPointField(rowKey, field, $event)" /></div></td>
                      <td v-for="field in matrixValueFields" :key="field.path" :data-matrix-field="field.path">
                        <component :is="fieldComponent(field)" v-bind="fieldProps(field, row)" :aria-label="`点位 ${sourceIndex + 1} ${field.label}`" :title="String(getPointFieldValue(field.path, row) ?? '')" @update:model-value="updateRowPointField(rowKey, field, $event)">
                          <el-option v-for="option in field.options || []" :key="String(option.value)" :label="option.label" :value="option.value" />
                        </component>
                      </td>
                      <td class="action-cell"><div class="row-actions"><button type="button" class="text-action" :data-select-local-point="rowKey" @click.stop="openPointDetails(rowKey)">详情</button><button type="button" class="text-action" @click.stop="duplicatePoint(rowKey)">复制</button><button type="button" class="text-action danger" @click.stop="removePoint(rowKey)">删除</button></div></td>
                    </tr>
                    <tr v-if="visibleRows.length === 0"><td colspan="7">{{ points.length ? '没有匹配的点位' : '暂无点位，请新增点位' }}</td></tr>
                  </tbody>
                </table>
              </div>
              <el-pagination v-if="matchedRows.length > pageSize" v-model:current-page="pointPage" :total="matchedRows.length" :page-size="pageSize" layout="total, prev, pager, next" />
              <div class="modeling-list-footer">
                <div class="modeling-checks"><span>必填项 <strong :class="pointCompletenessText === '100%' ? 'check-ok' : 'check-warn'">{{ pointCompletenessText }}</strong></span><span :class="duplicatePointCode ? 'check-error' : 'check-ok'" :title="duplicatePointCode || undefined">{{ duplicatePointCode ? `编码重复：${duplicatePointCode}` : '编码无重复' }}</span><span :class="missingPointAddressCount ? 'check-warn' : 'check-ok'">{{ missingPointAddressCount ? `${missingPointAddressCount} 个地址待完善` : '地址已填写' }}</span></div>
                <button v-if="revealedRow" class="text-action" type="button" @click="revealKey = ''">已临时显示筛选外的点位 · 恢复筛选</button>
                <span v-else>{{ selectedPoint && !filteredPoints.some(row => row.rowKey === selectedKey) ? '当前点位不在筛选结果中' : '选择点位后编辑下方参数' }}</span>
              </div>
            </section>
            <section ref="pointDetails" tabindex="-1" class="local-section-card editor-card point-detail-panel" aria-label="点位参数">
              <header v-if="selectedPoint" class="modeling-detail-heading"><h3>点位参数 <strong>{{ selectedPoint.pointCode || selectedPoint.pointName || '未命名点位' }}</strong></h3><span>{{ selectedPoint.dataType || '-' }} / {{ selectedPoint.address || '-' }} / {{ selectedPoint.readWrite || '-' }}</span></header>
              <div v-if="selectedPoint" :key="selectedKey" class="point-detail-stack">
                <nav class="point-detail-tabs" role="tablist" aria-label="点位参数分组"><button v-for="tab in visiblePointTabs" :key="tab.key" type="button" role="tab" :aria-selected="pointDetailTab === tab.key" :aria-controls="`localPointDetail-${tab.key}`" :class="{ 'is-active': pointDetailTab === tab.key }" @click="pointDetailTab = tab.key">{{ tab.label }}</button></nav>
                <div v-show="pointDetailTab === 'base'" id="localPointDetail-base" class="modeling-fields" role="tabpanel">
                  <PointFieldGrid layout="four-column" :fields="collectionPointFields" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" />
                </div>
                <div v-show="pointDetailTab === 'data'" id="localPointDetail-data" class="modeling-fields" role="tabpanel"><PointFieldGrid layout="four-column" :fields="dataPointFields" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" /></div>
                <div v-show="pointDetailTab === 'report'" id="localPointDetail-report" class="modeling-fields" role="tabpanel"><PointFieldGrid layout="four-column" :fields="reportPointFields" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" /></div>
                <div v-show="pointDetailTab === 'protocol'" id="localPointDetail-protocol" class="modeling-fields" role="tabpanel">
                  <h3 class="modeling-subheading">{{ protocolPointTitle }}</h3>
                  <div class="protocol-point-note"><p v-if="protocolPointNotes.addressHints.length">当前协议地址示例：<code v-for="hint in protocolPointNotes.addressHints" :key="hint">{{ hint }}</code></p><p v-for="message in protocolPointNotes.messages" :key="message">{{ message }}</p></div>
                  <PointFieldGrid v-if="protocolPointFields.length" layout="four-column" :fields="protocolPointFields" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" />
                  <p v-else class="field-description">当前协议没有额外的点位扩展字段。</p>
                </div>
                <div v-show="pointDetailTab === 'readonly'" id="localPointDetail-readonly" class="modeling-fields" role="tabpanel"><div v-if="readonlyItems.length" class="readonly-grid"><div v-for="item in readonlyItems" :key="item.label" class="readonly-card"><small>{{ item.label }}</small><strong>{{ item.value }}</strong></div></div><p v-else class="field-description">当前点位没有额外只读运行态信息。</p></div>
              </div>
              <div v-else class="empty-state"><strong>暂无选中的点位</strong><span>先新增点位，或从列表选择已有点位。</span></div>
            </section>
          </div>
        </section>

        <section v-show="activeStep === 2" id="localEditorPane-alarm" role="tabpanel" class="local-editor-pane" data-local-editor-pane="alarm">
          <div class="step-grid step-grid-alarm">
            <section class="local-section-card list-card alarm-list-card" :class="{ 'is-empty': alarmRuleRows.length === 0 }">
              <div class="inline-actions table-actions modeling-toolbar alarm-filter-actions">
                <select v-model="alarmPointFilter" class="compact-select alarm-point-filter" aria-label="筛选关联点位" @change="selectAlarmPointFilter"><option value="">全部点位</option><option v-for="{ point, rowKey } in pointRows" :key="rowKey" :value="rowKey">{{ point.pointName || point.pointCode }}（{{ point.pointCode }}）</option></select>
                <select v-model="alarmLevelFilter" aria-label="筛选告警级别" class="compact-select"><option value="">全部级别</option><option v-for="level in alarmLevels" :key="level.value" :value="level.value">{{ level.label }}</option></select>
                <select v-model="alarmEnabledFilter" aria-label="筛选规则状态" class="compact-select"><option value="">全部状态</option><option value="true">启用</option><option value="false">禁用</option></select>
                <span class="modeling-filter-count" :title="selectedPoint?.pointCode">新增至：{{ selectedPoint?.pointName || selectedPoint?.pointCode || '请先选择点位' }}</span><button type="button" class="primary-soft" :disabled="!selectedPoint" @click="addAlarmRuleForCurrent">＋ 新增规则</button>
              </div>
              <div v-if="alarmRuleRows.length === 0" class="empty-state alarm-empty-state">
                <LocalDeviceEditorIcon name="alarm" />
                <strong>暂无告警规则</strong>
                <span>选择关联点位后新增规则，即可配置触发条件与告警级别。</span>
                <button type="button" class="primary-soft" :disabled="!selectedPoint" @click="addAlarmRuleForCurrent">新增规则</button>
              </div>
              <div v-else class="table-wrap compact alarm-table-wrap">
                <table class="point-table editor-table modeling-table">
                  <colgroup><col class="alarm-point-column"><col class="alarm-name-column"><col class="alarm-condition-column"><col class="alarm-level-column"><col class="alarm-state-column"><col class="alarm-ops-column"></colgroup>
                  <thead><tr><th>关联点位</th><th>规则名称</th><th>触发条件</th><th>告警级别</th><th>规则状态</th><th>操作</th></tr></thead>
                  <tbody>
                    <tr v-for="row in filteredAlarmRows" :key="row.ruleKey" :class="{ 'is-selected': row.rowKey === selectedKey && row.ruleKey === selectedRuleKey }" @click="selectAlarmRow(row)">
                      <td><strong class="modeling-cell-title" :title="row.point.pointName || row.point.pointCode">{{ row.point.pointName || row.point.pointCode }}</strong><small class="modeling-cell-subtitle" :title="`${row.point.pointCode || '-'} / ${row.point.address || '-'}`">{{ row.point.dataType || '-' }} / {{ row.point.address || '-' }}</small></td>
                      <td><strong class="modeling-cell-title" :title="row.rule.ruleName || row.rule.ruleId || '未命名规则'">{{ row.rule.ruleName || row.rule.ruleId || '未命名规则' }}</strong><small class="modeling-cell-subtitle" :title="String(row.rule.ruleId || '-')">ID: {{ row.rule.ruleId || '-' }}</small></td>
                      <td><strong class="modeling-cell-title" :title="`${row.rule.operator || '-'} ${alarmThresholdText(row)}`">{{ row.rule.operator || '-' }} {{ alarmThresholdText(row) }}</strong><small class="modeling-cell-subtitle">持续 {{ row.rule.duration ?? '-' }} s</small></td>
                      <td><span class="level-badge" :class="alarmLevelClass(row.rule.level)">{{ alarmLevelLabel(row.rule.level) }}</span></td><td><span class="state-badge" :class="row.rule.enabled === false ? 'is-off' : 'is-on'">{{ row.rule.enabled === false ? '禁用' : '启用' }}</span></td><td class="action-cell"><div class="row-actions"><button type="button" class="text-action" @click.stop="selectAlarmRow(row)">编辑</button><button type="button" class="text-action danger" @click.stop="removeAlarmRule(row)">删除</button></div></td>
                    </tr>
                    <tr v-if="filteredAlarmRows.length === 0"><td colspan="6">没有匹配的告警规则</td></tr>
                  </tbody>
                </table>
              </div>
              <div class="modeling-list-footer"><span>显示 {{ filteredAlarmRows.length }} / {{ alarmRuleRows.length }} 条规则</span><span>严重 {{ alarmLevelCounts.CRITICAL || 0 }} · 警告/错误 {{ (alarmLevelCounts.ERROR || 0) + (alarmLevelCounts.WARNING || 0) }} · 事件最小间隔 {{ eventIntervalSummary }}</span></div>
            </section>
            <section v-if="alarmRuleRows.length" class="local-section-card editor-card alarm-editor-card">
              <header class="modeling-detail-heading"><h3>规则配置 <strong>{{ currentAlarmRule?.ruleName || currentAlarmRule?.ruleId || '未选择规则' }}</strong></h3><span>当前配置草稿</span></header>
              <div v-if="selectedPoint && currentAlarmRule" :key="selectedRuleKey" class="alarm-rule-form">
                <div class="alarm-point-scope">
                  <div><strong>关联点位</strong><small>{{ selectedPoint.pointName || selectedPoint.pointCode || '-' }} · {{ selectedPoint.pointCode || '-' }} / {{ selectedPoint.dataType || '-' }} / {{ selectedPoint.address || '-' }}</small></div>
                  <label class="alarm-scope-toggle"><span><strong>启用该点位告警</strong><small>作用于当前点位的告警规则</small></span><el-switch aria-label="启用该点位告警" :model-value="Boolean(selectedPoint.alarmEnabled)" @update:model-value="updateSelectedPath('alarmEnabled', $event ? 1 : 0)" /></label>
                </div>
                <h3 class="modeling-subheading">规则基本信息</h3>
                <div class="form-grid alarm-rule-grid">
                  <label data-rule-field="ruleId" class="alarm-identifier-field">规则 ID<el-input :model-value="String(currentAlarmRule.ruleId || '')" @update:model-value="updateAlarmRule('ruleId', $event)" /></label>
                  <label data-rule-field="ruleName" class="alarm-name-field">规则名称<el-input :model-value="String(currentAlarmRule.ruleName || '')" @update:model-value="updateAlarmRule('ruleName', $event)" /></label>
                  <label data-rule-field="level">告警级别<el-select :model-value="String(currentAlarmRule.level || '')" clearable @update:model-value="updateAlarmRule('level', $event)"><el-option v-for="level in alarmLevels" :key="level.value" :label="level.label" :value="level.value" /></el-select></label>
                  <label data-rule-field="enabled">单条规则启用<el-select :model-value="currentAlarmRule.enabled === undefined ? '' : String(Boolean(currentAlarmRule.enabled))" clearable @update:model-value="updateAlarmRule('enabled', parseBooleanOption($event))"><el-option label="是" value="true" /><el-option label="否" value="false" /></el-select></label>
                </div>
                <h3 class="modeling-subheading alarm-trigger-heading">触发条件</h3>
                <AlarmRulePreview v-if="selectedAlarm" :rules="selectedAlarm.point.alarmRule" :enabled="!!selectedAlarm.point.alarmEnabled" />
                <div class="form-grid alarm-rule-grid alarm-trigger-grid">
                  <label data-rule-field="operator">运算符<el-select :model-value="String(currentAlarmRule.operator || '')" @update:model-value="updateAlarmRule('operator', $event)"><el-option v-for="operator in alarmOperators" :key="operator" :label="operator" :value="operator" /></el-select></label>
                  <label data-rule-field="threshold">阈值<el-input-number :model-value="toNumber(currentAlarmRule.threshold)" controls-position="right" :step="0.0001" @update:model-value="updateAlarmRule('threshold', $event)" /></label>
                  <label data-rule-field="duration">持续时间(s)<el-input-number :model-value="toNumber(currentAlarmRule.duration)" controls-position="right" :step="1" @update:model-value="updateAlarmRule('duration', $event)" /></label>
                  <label data-rule-field="description">描述<el-input :model-value="String(currentAlarmRule.description || '')" @update:model-value="updateAlarmRule('description', $event)" /></label>
                </div>
                <div class="alarm-condition-hint" :title="alarmTriggerHint"><span>触发预览</span><template v-for="(part, partIndex) in alarmLogicParts" :key="partIndex"><span v-if="partIndex" aria-hidden="true">›</span><strong :class="partIndex === alarmLogicParts.length - 1 ? alarmLevelClass(currentAlarmRule.level) : ''">{{ part }}</strong></template><small>仅描述条件，不执行告警</small></div>

              </div>
              <div v-else class="empty-state"><strong>暂无可编辑规则</strong><span>选择已有规则，或点击“新增规则”。</span></div>
            </section>
          </div>
        </section>

        <section v-show="activeStep === 3" id="localEditorPane-cloud" role="tabpanel" class="local-editor-pane" data-local-editor-pane="cloud">
          <div class="step-grid step-grid-cloud">
            <div class="detail-stack cloud-main-column">
            <section class="local-section-card cloud-identity-card">
              <EditorSectionHeader title="云端身份" />
              <CloudTargetForm id-prefix="cloud-" :cloud-target="cloudTarget" :topic-preview="cloudTopicPreview" @update-field="updateCloudTargetField" />
            </section>
            <details class="local-section-card cloud-strategy-card supplement-collapse">
              <summary>上报策略摘要<span>按当前草稿计算</span></summary>
              <FieldGroup title="上报策略">
                <div class="metric-stack">
                  <MetricItem label="周期上报" :value="`${adaptive.baseCollectionInterval} ms`" />
                  <MetricItem label="变化阈值" :value="String(adaptive.pointChangeThreshold)" />
                  <MetricItem label="最小变化间隔" :value="reportStrategySummary.changeMinInterval" />
                  <MetricItem label="事件最小间隔" :value="reportStrategySummary.eventMinInterval" />
                  <MetricItem label="缓存点位" :value="reportStrategySummary.cache" />
                </div>
              </FieldGroup>
            </details>
              <section class="local-section-card list-card mapping-list-card">
                <EditorSectionHeader title="云端属性映射"><template #actions><span class="pill">{{ totalReportFieldCount }} 个上报属性</span></template></EditorSectionHeader>
                <div class="table-wrap compact mapping-table-wrap">
                  <table class="point-table editor-table cloud-point-table">
                    <thead><tr><th>序号</th><th>点位名称</th><th>本地标识</th><th>云端属性编码</th><th>上报类型</th><th>转换规则</th><th>单位</th><th>启用状态</th><th>操作</th></tr></thead>
                    <tbody id="localCloudRows">
                      <tr v-for="{ point: row, rowKey, sourceIndex } in pointRows" :key="rowKey" :class="{ 'is-selected': rowKey === selectedKey }" @click="selectPoint(rowKey)">
                        <td>{{ sourceIndex + 1 }}</td><td :title="row.pointName || row.pointCode || '-'">{{ row.pointName || row.pointCode || '-' }}</td><td :title="row.pointCode || '-'">{{ row.pointCode || '-' }}</td><td :title="String(row.additionalConfig?.reportField || '-')">{{ row.additionalConfig?.reportField || '-' }}</td><td>{{ row.additionalConfig?.eventEnabled ? '属性+事件' : '属性' }}</td><td :title="transformRuleText(row)">{{ transformRuleText(row) }}</td><td :title="row.unit || '-'">{{ row.unit || '-' }}</td><td :title="cloudPointStatus(row, cloudTarget)"><span class="state-badge" :class="cloudPointStatus(row, cloudTarget) === '可上报' ? 'is-on' : 'is-off'">{{ cloudPointStatus(row, cloudTarget) }}</span></td><td class="action-cell"><div class="row-actions"><button type="button" class="text-action" @click.stop="openMapping(rowKey)">编辑</button></div></td>
                      </tr>
                      <tr v-if="points.length === 0"><td colspan="9">暂无点位</td></tr>
                    </tbody>
                  </table>
                </div>
              </section>
                <details ref="mappingDetails" class="local-section-card editor-card cloud-mapping-details supplement-collapse" open>
                  <summary>当前点位映射详情<span>{{ selectedPoint?.pointName || selectedPoint?.pointCode || '未选择点位' }}</span></summary>
                  <PointEditorHeader :point="selectedPoint" title="属性映射编辑" />
                  <FieldGroup v-if="selectedPoint" :key="selectedKey" title="云端属性映射"><PointFieldGrid layout="four-column" :fields="cloudReportFields" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" /></FieldGroup>
                  <FieldGroup title="事件预览"><ul class="hint-list"><li v-for="item in eventMappingPreview" :key="item">{{ item }}</li><li v-if="eventMappingPreview.length === 0">暂无事件上报配置</li></ul></FieldGroup>
                </details>
            </div>
                <section class="local-section-card payload-card">
                  <EditorSectionHeader title="Payload 预览">
                    <template #actions><select v-model="payloadPreviewMode" class="compact-select"><option value="property">属性上报</option><option value="event">事件上报</option><option value="full">完整配置摘要</option></select></template>
                  </EditorSectionHeader>
                  <pre class="json-preview">{{ payloadPreview }}</pre>
                </section>
          </div>
        </section>

        <section v-show="activeStep === 4" id="localEditorPane-json" role="tabpanel" class="local-editor-pane" data-local-editor-pane="json">
          <div class="step-grid step-grid-json">
            <section class="local-section-card json-editor-card">
              <p class="json-edit-note">{{ jsonPending ? '有未应用的 JSON 修改，请先校验并应用，或放弃本次文本修改。' : '编辑完整配置，校验通过后才会替换表单。' }}</p>
              <div class="json-editor-toolbar"><span>完整 JSON / {{ jsonSections.find(item => item.key === jsonSection)?.label }}</span><span>UTF-8</span></div>
              <p v-if="pointIssue" role="alert" class="check-error">{{ pointIssue.message }}</p>
              <textarea :aria-invalid="!!pointIssue" id="localPointsJson" aria-label="完整设备配置 JSON" v-model="configJson" class="point-json-textarea" spellcheck="false" autocomplete="off"></textarea>
              <label class="change-note-label">变更说明（仅用于本次编辑备注）<textarea v-model="changeDescription" class="change-note" placeholder="可选：记录本次配置调整目的"></textarea></label>
            </section>
            <details class="local-section-card json-sections supplement-collapse">
              <summary>配置章节<span>{{ jsonSections.find(item => item.key === jsonSection)?.label }}</span></summary>
              <button v-for="item in jsonSections" :key="item.key" type="button" class="json-nav-item" :class="{ 'is-active': jsonSection === item.key, 'is-modified': item.status === '有修改' }" @click="jsonSection = item.key"><span>{{ item.label }}</span><small>{{ item.status }}</small></button>
              <p class="json-nav-note">编辑器始终展示完整设备配置；章节仅用于标记关注范围。</p>
            </details>
            <aside class="local-section-card schema-card">
              <EditorSectionHeader title="协议字段参考" subtitle="参考来自当前协议元数据，保留完整字段与说明。" />
              <div class="schema-tabs"><button v-for="tab in schemaTabs" :key="tab.key" type="button" :class="{ 'is-active': schemaTab === tab.key }" @click="schemaTab = tab.key">{{ tab.label }}</button></div>
              <p class="schema-reference">{{ schemaTab === 'protocol' ? '协议字段类型与必填标记来自协议元数据。' : '字段参考：沿用现有界面的结构与必填说明，非完整 JSON Schema；保存仍按原规则校验。' }}</p>
              <div class="schema-table-wrap"><table class="schema-table"><thead><tr><th>字段 / 说明</th><th>{{ schemaTab === 'protocol' ? '类型' : '所属结构' }}</th><th>必填</th></tr></thead><tbody><tr v-for="row in activeSchemaRows" :key="row.field"><td>{{ row.field }}<small v-if="row.description">{{ row.description }}</small></td><td>{{ row.type }}</td><td>{{ row.required ? '是' : '否' }}</td></tr></tbody></table></div>
              <details class="json-validation-details supplement-collapse">
              <summary>配置校验<span>{{ jsonValidation.errors.length }} 错误 · {{ jsonValidation.warnings.length }} 警告</span></summary>
              <EditorSectionHeader title="配置校验" subtitle="已应用结构化配置的校验，不代表设备连通。" />
              <div class="json-validation-metrics"><MetricItem label="错误" :value="String(jsonValidation.errors.length)" :tone="jsonValidation.errors.length ? 'error' : 'ok'" /><MetricItem label="警告" :value="String(jsonValidation.warnings.length)" :tone="jsonValidation.warnings.length ? 'warn' : 'ok'" /><MetricItem label="章节" :value="String(jsonSections.length)" /><MetricItem label="点位" :value="String(points.length)" /></div>
              <ul class="validation-list"><li v-for="item in jsonValidation.errors" :key="issueKey(item)" class="is-error"><button class="text-action" type="button" @click="locate(item)">{{ localEditorSteps[item.step].label }} · {{ item.reason }}</button></li><li v-for="item in jsonValidation.warnings" :key="item" class="is-warn">{{ item }}</li><li v-if="!jsonValidation.errors.length && !jsonValidation.warnings.length" class="is-ok">已应用结构化配置校验通过</li></ul>
              <p class="json-validation-note">统计与提示只反映已应用状态，未应用的 JSON 草稿不计入。</p>
              </details>
              <details class="json-summary-details supplement-collapse">
              <summary>配置摘要<span>{{ currentProtocolDisplay }} · {{ points.length }} 个点位</span></summary>
              <FieldGroup title="配置摘要"><div class="metric-stack"><MetricItem label="协议类型" :value="protocol" /><MetricItem label="设备地址" :value="connectionAddressSummary" /><MetricItem label="上报平台" :value="cloudTargetSummary({} as DataPoint, cloudTarget)" /><MetricItem label="告警规则" :value="String(alarmRuleRows.length)" /><MetricItem label="编辑备注" :value="changeDescription ? '有说明' : '未填写'" /></div></FieldGroup>
              </details>
            </aside>
          </div>
        </section>
        </template>
        </div>
      </main>
      </div>

      <footer class="local-options local-editor-footer" :inert="!!prompt">
        <template v-if="showReceipt && receipt">
          <span>配置已保存，无需重复新增设备。</span>
          <div class="local-step-actions">
            <button type="button" @click="requestClose()">完成</button>
            <button type="button" class="primary" @click="visitResult('/diagnostic')">查看运行状态</button>
          </div>
        </template>
        <template v-else>
          <div class="local-footer-options">
            <label class="check-line"><input id="localStartAfterSave" v-model="startAfterSave" :disabled="busy || saveBlocked" type="checkbox"> 保存后立即本地启动</label>
            <button v-if="receipt && !review && !jsonPending" type="button" class="text-action" :disabled="busy" @click="displayReceipt">上次保存结果</button>
          </div>
          <div class="local-step-actions">
            <button type="button" :disabled="busy" @click="requestClose()">取消</button>
            <button id="localEditorPrevBtn" type="button" :disabled="editingLocked || activeStep === 0" @click="requestStep(activeStep - 1)">上一步</button>
            <button id="localEditorNextBtn" type="button" :disabled="editingLocked || activeStep >= localEditorSteps.length - 1" @click="requestStep(activeStep + 1)">{{ !advancedMode && activeStep === 1 ? '进入高级设置' : '下一步' }}</button>
            <button id="saveLocalDeviceBtn" type="button" class="primary" :disabled="!canSave" @click="save">{{ saving ? '保存中…' : startAfterSave ? '保存并启动' : '保存配置' }}</button>
          </div>
          <div v-if="!writable" class="local-footer-note check-warn" role="alert">{{ notice }} <button type="button" :disabled="busy || access.loading" @click="refresh">重新核对权限</button></div>
          <div v-if="siblingDirty" class="local-footer-note check-warn" role="alert">设备工作台仍有点位草稿或在途保存，请先核对。</div>
          <div v-if="loadError" class="local-footer-note check-error" role="alert">{{ error }}</div>
          <div v-else-if="review" id="localSaveBlockedHint" class="local-footer-note check-warn" role="status">
            {{ error }} 草稿已保留，不可重复保存。
            <button type="button" :disabled="busy || targetChanged || !writable" @click="readBack">{{ reading ? '回读中…' : '回读配置' }}</button>
            <span v-if="readbackError">{{ readbackError }}</span>
            <template v-if="readback">原修订 {{ baseRevision ?? '新建' }} · 当前修订 {{ readback.persistedRevision }} · {{ readback.points?.length }} 个点位
              <details v-if="differences.length"><summary>点位差异（{{ differences.length }}）</summary><ul><li v-for="(item, index) in differences" :key="index">{{ item }}</li></ul></details>
              <span v-else>点位字段一致，不代表上次请求成功。</span>
              <button type="button" :disabled="busy || targetChanged || !writable" @click="adoptReadback">放弃草稿并加载回读配置</button>
            </template>
          </div>
          <p v-else class="local-footer-note" role="status">{{ checkingSaved ? '已收到保存回执，正在回读核对点位。' : saving ? '正在提交，请等待保存结果。' : jsonPending ? '有未应用的 JSON 修改' : dirty ? '配置有未保存的修改' : '保存不会独立测试连接。' }}</p>
        </template>
        <div v-if="targetChanged" class="local-footer-note check-warn" role="alert">编辑目标已变化，当前草稿不能提交。<button type="button" :disabled="busy" @click="switchTarget">切换设备</button></div>
      </footer>
      <div v-if="prompt" class="draft-mask" @click.self="answer('stay')">
        <section role="alertdialog" aria-modal="true" aria-labelledby="localPromptTitle" class="draft-prompt">
          <h3 id="localPromptTitle">{{ prompt.title }}</h3>
          <p>{{ prompt.message }}</p>
          <div class="draft-actions">
            <button ref="stayButton" type="button" @click="answer('stay')">继续编辑</button>
            <button v-if="prompt.json" type="button" @click="answer('discard')">放弃本次 JSON</button>
            <button type="button" :class="prompt.json ? 'primary' : 'check-error'" @click="answer('confirm')">{{ prompt.confirm }}</button>
          </div>
        </section>
      </div>

    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, defineComponent, h, inject, nextTick, onBeforeUnmount, reactive, ref, shallowRef, watch, type PropType } from "vue";
import { ElInput, ElInputNumber, ElSelect, ElSwitch, ElOption } from "element-plus";

import { usePointAccess } from "@/features/point/utils/use-point-access";
import { preparePointJson, type PointJsonIssue } from "@/features/point/utils/point-json-draft";
import { pointDifferences, verifyPointIdentities } from "@/features/point/utils/point-readback";
import { usePointStore } from "@/stores/point.store";
import { matchedRouteKey, onBeforeRouteLeave, onBeforeRouteUpdate, routerKey } from "vue-router";
import { getLocalDevice } from "@/api/config.api";
import { ConfigPreviewError, saveWithConfigImpact } from "../composables/useConfigSaveImpact";
import AlarmRulePreview from "@/features/alarm/components/AlarmRulePreview.vue";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";
import LocalSaveReceipt from "./LocalSaveReceipt.vue";
import DeviceAcceptancePanel from "@/features/acceptance/DeviceAcceptancePanel.vue";
import { localSaveFailure, resolveLocalSave, validRevision, verifiedLocalReadback, type LocalSaveOutcome, type LocalSaveReview } from "../utils/local-save-outcome";
import { useLocalDeviceDraft, useLocalPointRows } from "../utils/useLocalDeviceDraft";
import { localIssues, protocolPointFieldPath, type LocalIssue } from "../utils/local-device-validation";

import { getProtocol } from "@/api/protocol.api";
import ProtocolDynamicForm from "./LocalDeviceProtocolForm.vue";
import DeviceDebugPanel from "./DeviceDebugPanel.vue";
import type { DebugAddition } from "@/api/device-debug.api";
import { browsedPoint } from "@/features/point/utils/point-editor-utils";
import ProtocolCapabilityPanel from "@/features/protocol/components/ProtocolCapabilityPanel.vue";
import PointExchange from "@/features/point/components/PointExchange.vue";
import PointGenerateDialog from "@/features/point/components/PointGenerateDialog.vue";
import PointBatchEditDialog from "@/features/point/components/PointBatchEditDialog.vue";
import { applyPointBatchEdit, buildIncrementalPoints, copyPointDraft, defaultCollectionMode, matchesPoint,
  type BuildIncrementalPointsOptions, type PointBatchEditPayload } from "@/features/point/utils/point-editor-utils";
import CloudTargetForm from "./LocalDeviceCloudTargetForm.vue";
import PointFieldGrid from "./LocalDevicePointFieldGrid.vue";
import LocalDeviceEditorIcon from "./LocalDeviceEditorIcon.vue";
import { buildConnectionPayload, buildProtocolInitialModel, displayProtocolFieldDescription, extractProtocolModel, getPathValue, setPathValue, type ConnectionPayload, type ProtocolFormModel } from "@/components/protocol/protocol-form-utils";
import { buildLocalDevicePayload, buildProtocolPointNotes, createLocalPointId, DEFAULT_ADAPTIVE_CONFIG, type AdaptiveConfig, type CloudTargetConfig, type LocalDeviceBundle } from "@/features/device/utils/local-device-utils";
import { buildReadonlyItems, createUniqueCode, alarmRules, supportsAlarmRuleEditing, parseBooleanOption, parseFieldValue, serializeAlarmRules, statusLabel, toNumber, type AlarmRule, type FieldValueType } from "@/features/point/utils/point-draft-utils";
import { buildLocalEditorChecklist, createLocalDeviceId, resolveEditorDeviceId, buildPointModelingOverview, cloneData, cloudPointStatus, cloudTargetSummary, countReportFields, defaultPointTemplate, firstPointValue, hasValue, isOpcUaProtocol, isPlainObject, normalizeCloudTarget, normalizeInitialPoints, sanitizePointForSave } from "@/features/device/utils/local-device-editor-utils";
import type { DataPoint } from "@/types/point";
import type { ProtocolFieldConfig, ProtocolSchema } from "@/types/protocol";

type ChecklistState = "ok" | "warn" | "error";
type FieldControl = "text" | "number" | "select" | "switch";
type JsonSectionKey = "connection" | "report" | "alarm" | "debug" | "metadata";
type SchemaTabKey = "protocol" | "point" | "report" | "alarm" | "metadata";

interface SelectOption { label: string; value: string | number | boolean }
interface PointEditorField { path: string; label: string; control?: FieldControl; valueType?: FieldValueType; options?: SelectOption[]; required?: boolean; description?: string; fullWidth?: boolean; disabled?: boolean; step?: number; span?: number }
interface AlarmRuleRow { point: DataPoint; rowKey: string; ruleKey: string; rule: AlarmRule; ruleIndex: number }
interface SchemaRow { field: string; type: string; required: boolean; description: string }

const EditorSectionHeader = defineComponent({
  name: "EditorSectionHeader",
  props: {
    badge: { type: String, default: "" },
    title: { type: String, required: true },
    subtitle: { type: String, default: "" }
  },
  setup(props, { slots }) {
    return () => h("header", { class: "editor-section-header" }, [
      h("div", { class: "editor-section-heading" }, [
        props.badge ? h("span", { class: "editor-section-badge" }, props.badge) : null,
        h("h3", { class: "editor-section-title" }, props.title),
        props.subtitle ? h("span", { class: "editor-section-subtitle", title: props.subtitle }, props.subtitle) : null
      ]),
      h("div", { class: "editor-section-actions" }, slots.actions?.())
    ]);
  }
});

const EditorProgressRail = defineComponent({
  name: "EditorProgressRail",
  props: { validationTitle: { type: String, required: true }, items: { type: Array as PropType<Array<{ label: string; state: ChecklistState }>>, required: true } },
  setup(props) {
    return () => h("aside", { class: "local-section-card overview-card progress-rail" }, [
      h(EditorSectionHeader, { title: "配置检查", subtitle: props.validationTitle }),
      h("ol", { id: "localEditorChecklist", class: "local-checklist" }, props.items.map((item) => h("li", { class: [`is-${item.state}`] }, [h("span", { class: "status-dot" }), h("span", item.label)]))),
      h("p", { class: "rail-note" }, "保存会提交完整设备配置。勾选“立即本地启动”后才会请求启动，启动受理不等于采集就绪。")
    ]);
  }
});

const MetricItem = defineComponent({
  name: "MetricItem",
  props: { label: { type: String, required: true }, value: { type: String, required: true }, tone: { type: String, default: "" } },
  setup(props) { return () => h("div", { class: ["metric-item", props.tone ? `is-${props.tone}` : ""] }, [h("span", props.label), h("strong", props.value)]); }
});

const FieldGroup = defineComponent({ name: "FieldGroup", props: { title: { type: String, required: true } }, setup(props, { slots }) { return () => h("section", { class: "field-group field-group-wide" }, [h("h3", props.title), slots.default?.()]); } });

const PointEditorHeader = defineComponent({
  name: "PointEditorHeader",
  props: { point: { type: Object as PropType<DataPoint | null>, default: null }, title: { type: String, default: "点位配置" } },
  setup(props) {
    return () => {
      if (!props.point) {
        return h("div", { class: "empty-state" }, [h("strong", "暂无选中的点位"), h("span", "先新增一个点位，或从列表选择已有点位。")]);
      }
      const pointName = props.point.pointName || props.point.pointCode || "未命名点位";
      const meta = `${props.point.pointCode || "-"} · ${props.point.dataType || "-"} · ${props.point.address || "未设置地址"} · ${props.point.readWrite || "-"}`;
      return h("header", { class: "editor-section-header editor-object-header" }, [
        h("div", { class: "editor-section-heading editor-object-heading" }, [
          h("span", { class: "editor-section-badge editor-object-badge" }, "当前点位"),
          h("h3", { class: "editor-section-title editor-object-title" }, props.title),
          h("strong", { class: "editor-object-name" }, pointName),
          h("span", { class: "editor-section-subtitle editor-object-meta", title: `${pointName} | ${meta}` }, meta)
        ]),
        h("div", { class: "editor-section-actions editor-object-actions" }, [h("span", { class: ["pill", statusLabel(props.point.status) === "启用" ? "is-on" : "is-off"] }, statusLabel(props.point.status))])
      ]);
    };
  }
});

const props = defineProps<{ modelValue: boolean; editingBundle?: LocalDeviceBundle | null; protocols: ProtocolSchema[]; initialProtocol?: string }>();
const emit = defineEmits<{ "update:modelValue": [value: boolean]; saved: [deviceId: string, outcome: LocalSaveOutcome] }>();

const editorPanel = ref<HTMLElement | null>(null);
const editorBody = ref<HTMLElement | null>(null);
const pointDetails = ref<HTMLElement | null>(null);
const pointDetailTabs = [
  { key: "base", label: "采集与换算" },
  { key: "data", label: "数据处理" },
  { key: "report", label: "上报与缓存" },
  { key: "protocol", label: "协议扩展" },
  { key: "readonly", label: "只读信息" }
] as const;
const pointDetailTab = ref<(typeof pointDetailTabs)[number]["key"]>("base");
let editorReturnFocus: HTMLElement | null = null;
let focusGeneration = 0;

const localEditorSteps = [
  { key: "setup", no: "01", label: "基础连接", desc: "设备通信与连接参数配置" },
  { key: "points", no: "02", label: "点位建模", desc: "采集点位定义与建模" },
  { key: "alarm", no: "03", label: "告警规则", desc: "点位告警策略配置" },
  { key: "cloud", no: "04", label: "云平台上报", desc: "云端映射与数据上报" },
  { key: "json", no: "05", label: "JSON 高级", desc: "高级配置与自定义扩展" }
] as const;

const activeStep = ref(0);
const advancedMode = ref(false);
const visibleEditorSteps = computed(() => advancedMode.value ? localEditorSteps : localEditorSteps.slice(0, 2));
const visiblePointTabs = computed(() => advancedMode.value ? pointDetailTabs : pointDetailTabs.slice(0, 2));
function toggleEditorMode() {
  if (editingLocked.value || pointDialog.value || jsonPending.value) return;
  if (advancedMode.value) {
    if (activeStep.value > 1) setActiveStep(1);
    pointDetailTab.value = "base";
  }
  advancedMode.value = !advancedMode.value;
}
const completedSteps = ref(new Set<number>());
const saving = ref(false);
const appStore = useAppStore();
const deviceStore = useDeviceStore();
const pointStore = usePointStore();
const router = inject(routerKey, null);
const opened = ref(false);
const { access, writable, notice, refresh } = usePointAccess(() => opened.value);
const pointIssue = shallowRef<PointJsonIssue>();
const submittedPoints = shallowRef<DataPoint[]>();
const differences = ref<string[]>([]);
const draftVersion = ref(0);
const replacedSheet = ref(false);
const checkedPoints = ref(new Set<string>());
const generateOpen = ref(false);
const batchOpen = ref(false);
const exchangeOpen = ref(false);
const pointDialog = computed(() => generateOpen.value || batchOpen.value || exchangeOpen.value);
const pointPage = ref(1);
const pageSize = 50;
const checkingSaved = ref(false);
const reading = ref(false);
const receipt = shallowRef<LocalSaveOutcome>();
const savedName = ref("");
const showReceipt = ref(false);
const review = ref<LocalSaveReview | "readback">();
const reviewMessages: Record<LocalSaveReview | "readback", string> = {
  readback: "配置已保存，但回读失败或版本、点位字段不一致。请显式回读对比。",
  conflict: "配置版本冲突，请重新加载并核对修改。",
  unknown: "提交状态、设备身份或版本未确认，请回读核对，勿重复提交。",
  reconciled: "配置已提交，已完成权威对账，请刷新配置。",
  recovery: "配置已提交，运行态待恢复，请刷新配置并核对运行状态。"
};
const readback = shallowRef<LocalDeviceBundle>();
const readbackError = ref("");
const loadError = ref("");
const showIssues = ref(false);
const revealKey = ref("");
const busy = computed(() => saving.value || reading.value);
const siblingDirty = computed(() => pointStore.protectedDraft(deviceId.value));
const saveBlocked = computed(() => !writable.value || !!review.value || !!loadError.value || targetChanged.value || siblingDirty.value);
const editingLocked = computed(() => busy.value || !!prompt.value || !!loadError.value || !!review.value || !writable.value || targetChanged.value);
const canSave = computed(() => opened.value && props.modelValue && !pointDialog.value && !busy.value && !prompt.value && !showReceipt.value
  && !saveBlocked.value && schemaReady.value && !protocolSwitching.value && protocol.value === acceptedProtocol.value);
let editorSession = 0;
let schemaGeneration = 0;
let targetGeneration = 0;

const schemaReady = ref(false);
const schemaLoading = ref(false);
const protocolSwitching = ref(false);
const acceptedProtocol = ref("");
const deviceBase = ref<Record<string, unknown>>({});
const connectionBase = ref<ConnectionPayload>({});
const baseVersion = ref<number | undefined>();
const baseRevision = ref<number | undefined>();
const editError = ref("");
// 字段反馈可以被下一次编辑清除，提交结果必须保留到显式回读或离开。
const error = computed(() => loadError.value || (review.value ? reviewMessages[review.value] : editError.value));
const editingDeviceId = ref("");
const deviceId = ref("");
const deviceName = ref("");
const protocol = ref("MODBUS_TCP");

const startAfterSave = ref(false);
const connectionModel = ref<ProtocolFormModel>({});
const connectionErrors = ref<string[]>([]);
const protocolDetails = ref<Record<string, ProtocolSchema>>({});
const points = ref<DataPoint[]>([]);
const { pointRows, byKey, selectedPoint, selectedKey, resetKeys, rowKeyFor } = useLocalPointRows(points);
const selectedRuleKey = ref("");
const ruleKeys = new Map<string, string[]>();
let ruleSequence = 0;

const pointKeyword = ref("");
const pointDataTypeFilter = ref("");
const pointReadWriteFilter = ref("");
const alarmPointFilter = ref("");
const alarmLevelFilter = ref("");
const alarmEnabledFilter = ref("");

const changeDescription = ref("");
const jsonSection = ref<JsonSectionKey>("connection");
const schemaTab = ref<SchemaTabKey>("protocol");
const payloadPreviewMode = ref<"property" | "event" | "full">("property");

const adaptive = reactive<AdaptiveConfig>({ ...DEFAULT_ADAPTIVE_CONFIG });
const cloudTarget = reactive<CloudTargetConfig>({ enabled: false, deviceType: "SUB_DEVICE", topologyEnabled: true });
const { configJson, jsonPending, dirty, confirmBaseline, syncJson, clearDraft } = useLocalDeviceDraft(() => {
  // 表单尚未通过校验时也必须识别修改。对无效连接保留原模型以阻止静默丢弃。
  try {
    const payload = buildPayload(false);
    // 构造请求会补齐空地址和编码；用户主动清空它们仍要触发离开保护。
    const incomplete = points.value.filter(point => !hasValue(point.pointCode) || !hasValue(point.pointName) || !hasValue(point.address));
    return { device: payload.device, connection: payload.connection, points: payload.points, adaptive: { ...adaptive }, incomplete };
  } catch {
    return { deviceBase: deviceBase.value, deviceName: deviceName.value, protocol: protocol.value, connectionBase: connectionBase.value,
      model: connectionModel.value, adaptive, cloudTarget, points: points.value };
  }
});
const requestedId = computed(() => {
  if (!props.editingBundle) return "";
  try { return resolveEditorDeviceId(props.editingBundle, "") || null; }
  catch { return null; }
});
const boundId = ref<string | null>("");
const targetChanged = computed(() => requestedId.value !== boundId.value && requestedId.value !== editingDeviceId.value);
function owns(session: number, targetId = deviceId.value) {
  return opened.value && props.modelValue && editorSession === session && targetId === deviceId.value && !targetChanged.value;
}

const booleanOptions: SelectOption[] = [{ label: "是", value: true }, { label: "否", value: false }];
const enableOptions: SelectOption[] = [{ label: "启用", value: 1 }, { label: "禁用", value: 0 }];
const readWriteOptions: SelectOption[] = [{ label: "只读 R", value: "R" }, { label: "只写 W", value: "W" }, { label: "读写 RW", value: "RW" }];
const collectionModeOptions: SelectOption[] = [{ label: "轮询", value: "POLLING" }, { label: "订阅", value: "SUBSCRIPTION" }, { label: "事件", value: "EVENT" }];
const alarmOperators = [">", ">=", "<", "<=", "==", "!="];
const alarmLevels = [{ label: "信息", value: "INFO" }, { label: "警告", value: "WARNING" }, { label: "错误", value: "ERROR" }, { label: "严重", value: "CRITICAL" }];
const schemaTabs: Array<{ key: SchemaTabKey; label: string }> = [{ key: "protocol", label: "协议配置" }, { key: "point", label: "点位配置" }, { key: "report", label: "上报配置" }, { key: "alarm", label: "告警配置" }, { key: "metadata", label: "元数据" }];

const visibleProtocols = computed(() => props.protocols.filter((item) => item.protocol));
const protocolSchema = computed(() => protocolDetails.value[protocol.value] || props.protocols.find((item) => item.protocol === protocol.value) || null);
const connectionFields = computed<ProtocolFieldConfig[]>(() => protocolSchema.value?.connectionFields || []);
const pointFields = computed<ProtocolFieldConfig[]>(() => protocolSchema.value?.pointFields || []);
const pointDataTypes = computed(() => protocolSchema.value?.dataTypes?.length ? protocolSchema.value.dataTypes : ["BOOLEAN", "INT", "FLOAT", "DOUBLE", "STRING"]);
const currentProtocolDisplay = computed(() => protocolSchema.value?.title || protocol.value.replace(/_/g, " ").replace(/\bTcp\b/i, "TCP"));

const pointModelingOverview = computed(() => buildPointModelingOverview(points.value));
const duplicatePointCode = computed(() => pointModelingOverview.value.duplicatePointCode);
const missingPointAddressCount = computed(() => pointModelingOverview.value.missingPointAddressCount);
const pointCompletenessText = computed(() => pointModelingOverview.value.completenessText);
const pointToolsLocked = computed(() => !opened.value || !props.modelValue || editingLocked.value || jsonPending.value || showReceipt.value
  || !schemaReady.value || protocolSwitching.value || protocol.value !== acceptedProtocol.value || !deviceId.value);
const pointDraftKey = computed(() => `local-${editorSession}-${draftVersion.value}`);
const debugDevice = computed(() => ({ normalizedId: deviceId.value, protocolType: protocol.value }));
const debugConnection = computed(() => {
  try {
    return { ...buildConnectionPayload(connectionFields.value, connectionModel.value,
      { ...connectionBase.value, deviceId: deviceId.value, connectionType: protocol.value }) };
  } catch { return null; }
});
const filteredPoints = computed(() => pointRows.value.filter(({ point }) =>
  matchesPoint(point, pointKeyword.value, pointDataTypeFilter.value, pointReadWriteFilter.value)));
const revealedRow = computed(() => revealKey.value && !filteredPoints.value.some(row => row.rowKey === revealKey.value)
  ? byKey.value.get(revealKey.value) : undefined);
const matchedRows = computed(() => revealedRow.value ? [revealedRow.value, ...filteredPoints.value] : filteredPoints.value);
const visibleRows = computed(() => matchedRows.value.slice((pointPage.value - 1) * pageSize, pointPage.value * pageSize));
const pageChecked = computed(() => visibleRows.value.length > 0 && visibleRows.value.every(row => checkedPoints.value.has(row.point.pointId ?? "")));
function checkPage(event: Event) {
  if (pointToolsLocked.value || pointDialog.value || !(event.target instanceof HTMLInputElement)) return;
  const next = new Set(checkedPoints.value);
  for (const { point } of visibleRows.value) {
    if (!point.pointId) continue;
    if (event.target.checked) next.add(point.pointId);
    else next.delete(point.pointId);
  }
  checkedPoints.value = next;
}
function pageFor(key: string) {
  const index = matchedRows.value.findIndex(row => row.rowKey === key);
  if (index >= 0) pointPage.value = Math.floor(index / pageSize) + 1;
}
const cloudTopicPreview = computed(() => cloudTarget.enabled && cloudTarget.productKey && cloudTarget.deviceName ? `/sys/${cloudTarget.productKey}/${cloudTarget.deviceName}/thing/property/post` : "未启用云上报或云身份不完整");
const totalReportFieldCount = computed(() => countReportFields(points.value));
const localEditorChecklist = computed<Array<{ label: string; state: ChecklistState }>>(() => {
  return buildLocalEditorChecklist({
    deviceId: deviceId.value,
    deviceName: deviceName.value,
    connectionErrors: connectionErrors.value,
    points: points.value,
    totalReportFieldCount: totalReportFieldCount.value,
    cloudTarget: { ...cloudTarget }
  });
});
const validationTitle = computed(() => {
  const errorCount = localEditorChecklist.value.filter((item) => item.state === "error").length;
  const warnCount = localEditorChecklist.value.filter((item) => item.state === "warn").length;
  if (errorCount > 0) return `${errorCount} 个必填项待处理`;
  return warnCount > 0 ? `${warnCount} 个建议项可完善` : "必填配置已完成";
});
const readonlyItems = computed(() => buildReadonlyItems(selectedPoint.value));
const primaryPointFields = computed<PointEditorField[]>(() => [
  { path: "pointName", label: "点位名称", required: true },
  { path: "pointCode", label: "点位标识", required: true, description: "修改点位标识时，云端属性未单独配置则同步更新。" },
  { path: "dataType", label: "数据类型", control: "select", options: pointDataTypes.value.map((value) => ({ label: value, value })) },
  { path: "address", label: "寄存器地址", required: true },
  { path: "readWrite", label: "读写类型", control: "select", options: protocolSchema.value?.writable ? readWriteOptions : readWriteOptions.slice(0, 1) },
  { path: "collectionMode", label: "采集方式", control: "select", options: collectionModeOptions },
  { path: "scalingFactor", label: "缩放系数", control: "number", valueType: "number", step: 0.0001 },
  { path: "offset", label: "偏移量", control: "number", valueType: "number", step: 0.0001 },
  { path: "unit", label: "工程单位" },
  { path: "precision", label: "小数位", control: "number", valueType: "integer", step: 1 },
  { path: "additionalConfig.readCount", label: "读取数量", control: "number", valueType: "integer", step: 1 },
  { path: "additionalConfig.byteOrder", label: "字节序" },
  { path: "pointChangeThreshold", label: "变化上报阈值", control: "number", valueType: "number", step: 0.0001, span: 2 },
  { path: "remark", label: "点位描述", fullWidth: true }
]);
const dataPointFields = computed<PointEditorField[]>(() => [{ path: "deadband", label: "死区", control: "number", valueType: "number", step: 0.0001 }, { path: "minValue", label: "最小值", control: "number", valueType: "number", step: 0.0001 }, { path: "maxValue", label: "最大值", control: "number", valueType: "number", step: 0.0001 }, { path: "priority", label: "优先级", control: "number", valueType: "integer", step: 1 }, { path: "cacheEnabled", label: "启用缓存", control: "select", valueType: "integer", options: enableOptions }, { path: "cacheDuration", label: "缓存时长(秒)", control: "number", valueType: "integer", step: 1 }, { path: "status", label: "启用状态", control: "select", valueType: "integer", options: enableOptions }]);
// 矩阵只选取既有字段定义，控件类型、选项及数值步长与完整详情一致。
const matrixPointFields = computed(() => primaryPointFields.value.filter((field) => ["pointName", "pointCode", "dataType", "address", "readWrite", "scalingFactor"].includes(field.path)));
const matrixIdentityFields = computed(() => matrixPointFields.value.filter((field) => field.path === "pointName" || field.path === "pointCode"));
const matrixValueFields = computed(() => matrixPointFields.value.filter((field) => field.path !== "pointName" && field.path !== "pointCode"));
const collectionPointFields = computed(() => primaryPointFields.value.filter((field) => !matrixPointFields.value.some((matrixField) => matrixField.path === field.path)));

const reportPointFields = computed<PointEditorField[]>(() => [{ path: "additionalConfig.reportEnabled", label: "参与设备上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.reportField", label: "云端属性编码" }, { path: "additionalConfig.changeThreshold", label: "变化阈值", control: "number", valueType: "number", step: 0.0001 }, { path: "additionalConfig.changeMinIntervalMs", label: "变化最小间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "additionalConfig.eventEnabled", label: "事件上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.eventMinIntervalMs", label: "事件最小间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "cacheEnabled", label: "启用缓存", control: "select", valueType: "integer", options: enableOptions }, { path: "cacheDuration", label: "缓存时长(秒)", control: "number", valueType: "integer", step: 1 }]);
const cloudReportFields = computed<PointEditorField[]>(() => [{ path: "additionalConfig.reportEnabled", label: "启用上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.reportField", label: "云端属性编码", description: "属性标识：reportField" }, { path: "additionalConfig.changeThreshold", label: "变化阈值", control: "number", valueType: "number", step: 0.0001 }, { path: "additionalConfig.changeMinIntervalMs", label: "最小变化间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "additionalConfig.eventEnabled", label: "事件上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.eventMinIntervalMs", label: "事件最小间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "additionalConfig.streamEnabled", label: "实时流", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.historyEnabled", label: "历史", control: "select", valueType: "boolean", options: booleanOptions }]);
const protocolPointFields = computed<PointEditorField[]>(() => pointFields.value.map((field) => ({ path: protocolPointFieldPath(field), label: field.label || field.name, required: field.required, control: field.type === "boolean" ? "switch" : field.options?.length ? "select" : (field.type === "number" || field.type === "integer") ? "number" : "text", valueType: field.type === "boolean" ? "boolean" : field.type === "number" ? "number" : field.type === "integer" ? "integer" : "string", options: field.options?.map((option) => ({ label: option, value: option })), description: displayProtocolFieldDescription(field.description), span: protocolPointFieldSpan(field) })));
const protocolPointTitle = computed(() => protocol.value === "MODBUS_TCP" || protocol.value === "MODBUS_RTU" ? "协议扩展（Modbus 的 dataType 会直接影响取值长度和解码）" : "协议扩展");
const protocolPointNotes = computed(() => buildProtocolPointNotes(protocol.value, protocolSchema.value?.pointAddressHints || [], pointFields.value.length));
// 规则是嵌在点位内的序列化数组。字段编辑不改变键，结构增删同步维护对应的键序列。
const alarmRuleRows = computed<AlarmRuleRow[]>(() => pointRows.value.flatMap(({ point, rowKey }) => {
  const keys = ruleKeys.get(rowKey) ?? [];
  ruleKeys.set(rowKey, keys);
  return alarmRules(point).map((rule, ruleIndex) => {
    const ruleKey = keys[ruleIndex] ??= `rule:${++ruleSequence}`;
    return { point, rowKey, rule, ruleKey, ruleIndex };
  });
}));
const filteredAlarmRows = computed(() => alarmRuleRows.value.filter((row) => (!alarmPointFilter.value || row.rowKey === alarmPointFilter.value) && (!alarmLevelFilter.value || row.rule.level === alarmLevelFilter.value) && (!alarmEnabledFilter.value || String(row.rule.enabled !== false) === alarmEnabledFilter.value)));
const enabledAlarmRuleCount = computed(() => alarmRuleRows.value.filter((row) => row.rule.enabled !== false).length);
const alarmLevelCounts = computed<Record<string, number>>(() => alarmRuleRows.value.reduce<Record<string, number>>((acc, row) => { const level = String(row.rule.level || "UNSET"); acc[level] = (acc[level] || 0) + 1; return acc; }, {}));
const selectedAlarm = computed(() => alarmRuleRows.value.find(row => row.rowKey === selectedKey.value && row.ruleKey === selectedRuleKey.value));
const currentAlarmRule = computed(() => selectedAlarm.value?.rule ?? null);
const alarmLogicParts = computed(() => {
  if (!currentAlarmRule.value || !selectedPoint.value) return ["未选择规则"];
  const unit = selectedPoint.value.unit ? String(selectedPoint.value.unit) : "";
  return [
    `${selectedPoint.value.pointName || selectedPoint.value.pointCode || "点位"} ${selectedPoint.value.pointCode || "-"}`,
    `${currentAlarmRule.value.operator || "?"} ${currentAlarmRule.value.threshold ?? "?"}${unit}`,
    `持续 ${currentAlarmRule.value.duration ?? 0} 秒`,
    `${alarmLevelLabel(currentAlarmRule.value.level)}告警`
  ];
});
const alarmTriggerHint = computed(() => alarmLogicParts.value.join(" · "));
const eventIntervalSummary = computed(() => minPointAdditionalNumber("eventMinIntervalMs"));
const reportStrategySummary = computed(() => ({ changeMinInterval: minPointAdditionalNumber("changeMinIntervalMs"), eventMinInterval: minPointAdditionalNumber("eventMinIntervalMs"), cache: `${points.value.filter((point) => Number(point.cacheEnabled ?? 0) !== 0).length}/${points.value.length}` }));
const eventMappingPreview = computed(() => points.value.filter((point) => point.alarmEnabled || point.additionalConfig?.eventEnabled).map((point) => `${point.pointName || point.pointCode}: ${point.alarmEnabled ? "告警事件" : "点位事件"} → ${point.additionalConfig?.reportField || point.pointCode || "未配置云端属性"}`));
const payloadPreview = computed(() => JSON.stringify(buildPayloadPreview(payloadPreviewMode.value), null, 2));
const jsonSections = computed(() => [
  { key: "connection" as const, label: "采集参数扩展", status: Object.keys(connectionModel.value).length ? "已配置" : "未配置" },
  { key: "report" as const, label: "上报扩展", status: totalReportFieldCount.value ? "已配置" : "未配置" },
  { key: "alarm" as const, label: "告警扩展", status: alarmRuleRows.value.length ? "已配置" : "未配置" },
  { key: "debug" as const, label: "调试开关", status: "未配置" },
  { key: "metadata" as const, label: "自定义元数据", status: changeDescription.value ? "有修改" : "未配置" }
]);
const issues = computed(() => localIssues({
  deviceId: deviceId.value, deviceName: deviceName.value, protocol: protocol.value, adaptive,
  connection: connectionModel.value, connectionFields: connectionFields.value, pointFields: pointFields.value,
  points: points.value, cloudTarget
}, rowKeyFor));
const jsonValidation = computed(() => {
  const warnings: string[] = [];
  if (!points.value.some(point => point.alarmEnabled)) warnings.push("尚未启用点位告警规则");
  if (!totalReportFieldCount.value) warnings.push("尚未配置上报属性");
  return { errors: issues.value, warnings };
});
const activeSchemaRows = computed<SchemaRow[]>(() => {
  if (schemaTab.value === "protocol") return connectionFields.value.map((field) => ({ field: field.name, type: field.type || "string", required: Boolean(field.required), description: displayProtocolFieldDescription(field.description || field.label || "ProtocolDescriptor 字段") }));
  if (schemaTab.value === "point") return ["pointName", "pointCode", "dataType", "address", "readWrite", "scalingFactor", "offset", "unit", "precision", "collectionMode", "cacheEnabled", "cacheDuration", "priority", "remark"].map((field) => ({ field, type: "DataPoint", required: ["pointName", "pointCode", "address"].includes(field), description: "来自 DataPoint 类型" }));
  if (schemaTab.value === "report") return ["cloudTarget.enabled", "cloudTarget.productKey", "cloudTarget.deviceName", "additionalConfig.reportField", "additionalConfig.reportEnabled", "additionalConfig.changeThreshold", "additionalConfig.changeMinIntervalMs", "additionalConfig.eventMinIntervalMs"].map((field) => ({ field, type: "上报配置", required: false, description: "设备身份或点位属性映射" }));
  if (schemaTab.value === "alarm") return ["alarmEnabled", "alarmRule", "ruleId", "ruleName", "operator", "threshold", "duration", "level", "enabled", "description"].map((field) => ({ field, type: "告警配置", required: false, description: "点位告警触发条件" }));
  return ["deviceId", "deviceName", "protocol", "adaptive", "connection", "points", "cloudTarget"].map((field) => ({ field, type: "设备配置", required: ["deviceId", "deviceName", "protocol", "points"].includes(field), description: "保存配置来源" }));
});
const connectionAddressSummary = computed(() => String(connectionModel.value.host || connectionModel.value.url || connectionModel.value.endpoint || connectionModel.value.plc4xConnectionString || "未配置"));

function normalizePointsForEditor(rawPoints: DataPoint[], currentDeviceId: string, currentProtocol: string): DataPoint[] { return normalizeInitialPoints(rawPoints, currentDeviceId, currentProtocol, { adaptive: { ...adaptive }, pointDataTypes: pointDataTypes.value }); }
function buildDefaultPoint(currentDeviceId: string, currentProtocol: string, overrides: Partial<DataPoint> = {}): DataPoint { return defaultPointTemplate(currentDeviceId, currentProtocol, overrides, { adaptive: { ...adaptive }, pointDataTypes: pointDataTypes.value }); }
function setActiveStep(index: number) {
  if (index > 1) advancedMode.value = true;
  showReceipt.value = false;
  completedSteps.value = new Set([...completedSteps.value, activeStep.value]);
  activeStep.value = index;
  if (index === 2 && alarmPointFilter.value && selectedKey.value !== alarmPointFilter.value) selectAlarmPointFilter();
  if (index === 4 && !jsonPending.value) syncJsonFromState();
  const session = editorSession;
  void nextTick(() => { if (session === editorSession && editorBody.value) editorBody.value.scrollTop = 0; });
}
async function requestStep(index: number) {
  if (editingLocked.value || pointDialog.value || index < 0 || index >= localEditorSteps.length) return;
  if (!showReceipt.value && index === activeStep.value) return;
  const session = editorSession;
  if (jsonPending.value && !(await resolveJson())) return;
  if (session === editorSession && !busy.value) setActiveStep(index);
}
function clearSession() {
  replacedSheet.value = false;
  editorSession++;
  draftVersion.value++;
  generateOpen.value = batchOpen.value = exchangeOpen.value = false;
  checkedPoints.value.clear();
  pointPage.value = 1;
  schemaGeneration++;
  targetGeneration++;
  answer("stay");
  clearDraft();
  resetKeys([]);
  ruleKeys.clear();
  points.value = [];
  selectedRuleKey.value = revealKey.value = "";
  deviceBase.value = connectionBase.value = {};
  connectionModel.value = {};
  connectionErrors.value = [];
  protocolDetails.value = {};
  deviceName.value = deviceId.value = editingDeviceId.value = savedName.value = "";
  Object.assign(cloudTarget, { enabled: false, deviceType: "SUB_DEVICE", productKey: "", deviceName: "", topologyEnabled: true });
  baseVersion.value = baseRevision.value = undefined;
  readback.value = receipt.value = review.value = undefined;
  submittedPoints.value = pointIssue.value = undefined;
  differences.value = [];
  checkingSaved.value = false;
  editError.value = loadError.value = readbackError.value = pointKeyword.value = changeDescription.value = "";
  showReceipt.value = saving.value = reading.value = showIssues.value = false;
  schemaReady.value = schemaLoading.value = protocolSwitching.value = startAfterSave.value = false;
}
function reset(bundle: LocalDeviceBundle | null = null) {
  replacedSheet.value = false;
  clearSession();
  boundId.value = requestedId.value;
  try { initializeDraft(bundle); }
  catch {
    clearSession();
    loadError.value = "无法核实本地配置的设备、点位或修订，请关闭并重新读取。";
  }
}
function initializeDraft(bundle: LocalDeviceBundle | null) {
  advancedMode.value = false;

  pointDetailTab.value = "base";
  alarmPointFilter.value = ""; alarmLevelFilter.value = ""; alarmEnabledFilter.value = "";
  activeStep.value = 0; completedSteps.value = new Set(); editError.value = ""; pointKeyword.value = ""; pointDataTypeFilter.value = ""; pointReadWriteFilter.value = ""; changeDescription.value = "";
  const device = bundle?.device || {}; const connection = bundle?.connection || {};
  deviceBase.value = cloneData(device);
  connectionBase.value = cloneData(connection);
  baseVersion.value = bundle?.configVersion;
  baseRevision.value = bundle?.persistedRevision;
  editingDeviceId.value = bundle ? resolveEditorDeviceId(bundle, "") : "";
  const id = editingDeviceId.value;
  if (bundle && (!id || id !== id.trim() || !bundle.device || !bundle.connection || !Array.isArray(bundle.points)
    || !validRevision(baseVersion.value) || !validRevision(baseRevision.value)
    || (device.configSource != null && device.configSource !== "local") || device.temporaryConfig === false
    || (connection.deviceId != null && connection.deviceId !== id))) throw new Error("本地设备归属或修订未确认");
  deviceId.value = id || createLocalDeviceId();

  deviceName.value = String(device.deviceName || "");
  protocol.value = bundle ? String(device.protocolType || connection.connectionType || "")
    : props.initialProtocol?.trim() || visibleProtocols.value.find(item => item.implemented !== false)?.protocol || "";
  acceptedProtocol.value = protocol.value;
  adaptive.baseCollectionInterval = Number(device.collectionInterval ?? DEFAULT_ADAPTIVE_CONFIG.baseCollectionInterval); adaptive.minCollectionInterval = Number(firstPointValue(bundle?.points, "minCollectionInterval") ?? DEFAULT_ADAPTIVE_CONFIG.minCollectionInterval); adaptive.maxCollectionInterval = Number(firstPointValue(bundle?.points, "maxCollectionInterval") ?? DEFAULT_ADAPTIVE_CONFIG.maxCollectionInterval); adaptive.pointChangeThreshold = Number(firstPointValue(bundle?.points, "pointChangeThreshold") ?? DEFAULT_ADAPTIVE_CONFIG.pointChangeThreshold);
  Object.assign(cloudTarget, { enabled: false, deviceType: "SUB_DEVICE", productKey: "", deviceName: "", topologyEnabled: true }, normalizeCloudTarget(bundle?.cloudTarget ?? device.cloudTarget));
  if (bundle?.points) {
    verifyPointIdentities(bundle.points, deviceId.value);
    if (bundle.points.some(row => row.additionalConfig != null && !isPlainObject(row.additionalConfig))) throw new Error("点位扩展结构无效");
  }
  resetKeys(bundle?.points || []);
  points.value = normalizePointsForEditor(bundle?.points || [], deviceId.value, protocol.value);
  if (!bundle) points.value.push(buildDefaultPoint(deviceId.value, protocol.value, { pointCode: "point", pointName: "点位 1" }));
  if (pointRows.value.length) selectPoint(pointRows.value[0].rowKey);
  connectionModel.value = extractProtocolModel(connectionFields.value, connectionBase.value);
  confirmBaseline();
  void ensureProtocolSchema(protocol.value);
}

async function onProtocolChanged() {
  const nextProtocol = protocol.value;
  protocol.value = acceptedProtocol.value;
  if (nextProtocol === acceptedProtocol.value || protocolSwitching.value || editingLocked.value) return;
  const session = editorSession;
  protocolSwitching.value = true;
  try {
    const choice = await ask({ title: "切换设备协议", message: "将重建连接参数。已有点位、地址、规则和扩展保留，请检查新协议的兼容性。", confirm: "确认切换" });
    if (choice !== "confirm" || !owns(session)) return;

    protocol.value = nextProtocol;
    acceptedProtocol.value = nextProtocol;

    connectionBase.value = {};
    connectionModel.value = {};
    await ensureProtocolSchema(nextProtocol);
  }
  finally { if (session === editorSession) protocolSwitching.value = false; }
}
async function ensureProtocolSchema(protocolCode: string) {
  const normalizedProtocol = protocolCode.trim();
  schemaReady.value = false;
  schemaLoading.value = Boolean(normalizedProtocol);
  if (!normalizedProtocol || visibleProtocols.value.filter(item => item.protocol === normalizedProtocol).length !== 1) {
    schemaLoading.value = false;
    editError.value = "协议字段不可用，请重新加载协议清单或手动选择已支持的协议。";
    return;
  }
  const session = editorSession;
  const generation = ++schemaGeneration;
  const draftAtStart = JSON.stringify(connectionModel.value);
  const canCommit = () => owns(session) && generation === schemaGeneration && protocol.value === normalizedProtocol;
  const applySchema = (detail: ProtocolSchema) => {
    if (!canCommit()) return;
    if (detail.protocol !== normalizedProtocol || !hasRenderableProtocolFields(detail)) throw new Error("协议字段无法核实");
    if (detail.implemented === false || detail.implementationState === "UNSUPPORTED") {
      editError.value = "该协议暂未支持，无法保存配置。";
      return;
    }
    const pristine = !dirty.value;
    protocolDetails.value = { ...protocolDetails.value, [normalizedProtocol]: detail };
    // Schema 迟到只补缺省字段，绝不重置已加载连接或用户修改后的草稿。
    if (JSON.stringify(connectionModel.value) === draftAtStart) {
      const loaded = extractProtocolModel(detail.connectionFields || [], connectionBase.value);
      connectionModel.value = { ...buildProtocolInitialModel(detail.connectionFields || []), ...loaded, ...connectionModel.value };
    }
    if (pristine) confirmBaseline();
    schemaReady.value = true;
    schemaLoading.value = false;
    editError.value = "";
    if (activeStep.value === 4 && !jsonPending.value) syncJsonFromState();
  };
  const existing = protocolDetails.value[normalizedProtocol] || props.protocols.find((item) => item.protocol === normalizedProtocol);
  if (existing?.implemented === false || existing?.implementationState === "UNSUPPORTED") {
    editError.value = "该协议暂未支持，无法保存配置。";
    schemaLoading.value = false;
    return;
  }
  try {
    applySchema(hasRenderableProtocolFields(existing) ? existing : await getProtocol(normalizedProtocol));
  } catch {
    if (canCommit()) editError.value = "协议字段加载失败，请返回基础连接重新读取。";
  } finally {
    if (session === editorSession && generation === schemaGeneration) schemaLoading.value = false;
  }
}

function hasRenderableProtocolFields(schema: ProtocolSchema | null | undefined): schema is ProtocolSchema {
  return Boolean(schema && Array.isArray(schema.connectionFields) && schema.connectionFields.length > 0);
}
function importRows(rows: DataPoint[], replaceAll: boolean) {
  if (!replaceDraftRows(rows)) return false;
  replacedSheet.value = replaceAll;
  return true;
}
function replaceDraftRows(rows: DataPoint[], focusId = selectedPoint.value?.pointId) {
  if (!owns(editorSession) || pointToolsLocked.value || activeStep.value !== 1) return false;
  try { verifyPointIdentities(rows, deviceId.value); }
  catch { editError.value = "点位身份无效，原草稿已保留。"; return false; }
  points.value = cloneData(rows);
  checkedPoints.value.clear();
  ruleKeys.clear();
  alarmPointFilter.value = selectedRuleKey.value = selectedKey.value = revealKey.value = "";
  const row = pointRows.value.find(item => item.point.pointId === focusId) ?? pointRows.value[0];
  if (row) {
    selectPoint(row.rowKey);
    revealKey.value = row.rowKey;
    pageFor(row.rowKey);
  }
  return true;
}
function generateRows(options: BuildIncrementalPointsOptions) {
  if (!generateOpen.value || pointToolsLocked.value || !options.plannedAddresses) return;
  try {
    const added = buildIncrementalPoints({ ...options, collectionMode: defaultCollectionMode(protocol.value) })
      .map(point => ({ ...point, deviceId: deviceId.value }));
    replaceDraftRows([...points.value, ...added], added[0]?.pointId);
  } catch { editError.value = "无法追加点位，请重新预览地址与编码。"; }
}
function applyBatchRows(payload: PointBatchEditPayload) {
  if (batchOpen.value && checkedPoints.value.size && !pointToolsLocked.value) {
    replaceDraftRows(applyPointBatchEdit(points.value, [...checkedPoints.value], payload));
  }
}
function debugLocate(target: { deviceId: string; draftId: string; pointId: string }) {
  if (pointToolsLocked.value || pointDialog.value || !owns(editorSession, target.deviceId) || target.draftId !== pointDraftKey.value) return;
  const row = pointRows.value.find(item => item.point.pointId === target.pointId);
  if (!row) return;
  void requestStep(1);
  selectPoint(row.rowKey);
  revealKey.value = row.rowKey;
  pageFor(row.rowKey);
}
function debugAdd(target: DebugAddition) {
  if (pointToolsLocked.value || pointDialog.value || !owns(editorSession, target.deviceId)
    || target.draftId !== pointDraftKey.value || protocol.value !== "OPC_UA") return;
  const point = buildDefaultPoint(target.deviceId, protocol.value, browsedPoint(target, points.value));
  points.value.push(point);
  void requestStep(1);
  selectPoint(rowKeyFor(point));
  revealKey.value = selectedKey.value;
}
function addPoint(address = "") {
  if (pointToolsLocked.value || pointDialog.value) return;
  const pointCode = createUniqueCode(points.value, "point");
  const point = buildDefaultPoint(deviceId.value, protocol.value, { pointCode, pointName: `点位 ${points.value.length + 1}`, address });
  points.value.push(point);
  selectPoint(rowKeyFor(point));
  revealKey.value = selectedKey.value;
}
function duplicatePoint(key = selectedKey.value) {
  if (editingLocked.value) return;
  const row = byKey.value.get(key);
  if (!row) return;
  const copy = copyPointDraft(row.point, points.value);
  points.value.splice(row.sourceIndex + 1, 0, copy);
  selectPoint(rowKeyFor(copy));
  revealKey.value = selectedKey.value;
}
async function removePoint(key: string) {
  if (editingLocked.value) return;
  const point = byKey.value.get(key)?.point;
  const session = editorSession;
  if (!point) return;
  const choice = await ask({ title: "删除点位", message: `确认删除点位 ${point.pointCode || point.pointName || "当前点位"} 及其规则和上报映射？`, confirm: "删除" });
  const row = byKey.value.get(key);
  if (choice !== "confirm" || !owns(session) || !row || row.point !== point || editingLocked.value) return;
  points.value.splice(row.sourceIndex, 1);
  if (point.pointId) checkedPoints.value.delete(point.pointId);
  ruleKeys.delete(key);
  if (selectedKey.value === key) selectedKey.value = selectedRuleKey.value = "";
  if (alarmPointFilter.value === key) alarmPointFilter.value = "";
  if (revealKey.value === key) revealKey.value = "";
}
function selectPoint(key: string) {
  if (!byKey.value.has(key)) return;
  selectedKey.value = key;
  selectedRuleKey.value = alarmRuleRows.value.find(row => row.rowKey === key)?.ruleKey ?? "";
}
async function openPointDetails(key: string) {
  const session = editorSession;
  selectPoint(key);
  await nextTick();
  if (!owns(session) || selectedKey.value !== key) return;
  pointDetails.value?.focus({ preventScroll: true });
  pointDetails.value?.scrollIntoView({ block: "nearest" });
}
// 详情与映射共用这一回调。切行或替换快照后，旧控件的延后事件不再有写入权。
const updatePointField = computed(() => {
  const key = selectedKey.value;
  const point = selectedPoint.value;
  return (field: PointEditorField, value: unknown) => {
    if (!point || key !== selectedKey.value || byKey.value.get(key)?.point !== point || editingLocked.value) return;
    updatePointPath(point, field.path, parseFieldValue(value, field.valueType));
  };
});
function updateRowPointField(key: string, field: PointEditorField, value: unknown) {
  const row = byKey.value.get(key);
  if (row && !editingLocked.value) updatePointPath(row.point, field.path, parseFieldValue(value, field.valueType));

}
function updateSelectedPath(path: string, value: unknown) {
  const point = selectedPoint.value;
  if (!point || editingLocked.value) return;
  updatePointPath(point, path, value);
}
// 行编辑与选中详情共用原来的路径写入及协议联动，不克隆或替换原点位对象。
function updatePointPath(point: DataPoint, path: string, value: unknown) {
  const previousPointCode = point.pointCode;
  const previousAddress = point.address;
  const previousTopic = getPathValue(point, "additionalConfig.topic");
  const previousNodeId = getPathValue(point, "additionalConfig.nodeId");
  const previousReportField = getPathValue(point, "additionalConfig.reportField");
  setPathValue(point as Record<string, unknown>, path, value);
  if (path === "pointCode" && hasValue(previousReportField) && String(previousReportField).trim() === String(previousPointCode || "").trim()) {
    setPathValue(point as Record<string, unknown>, "additionalConfig.reportField", value);
  }
  if (path === "address") {
    if (protocol.value === "MQTT" && (!hasValue(previousTopic) || String(previousTopic).trim() === String(previousAddress || "").trim())) setPathValue(point as Record<string, unknown>, "additionalConfig.topic", value);
    if (isOpcUaProtocol(protocol.value) && (!hasValue(previousNodeId) || String(previousNodeId).trim() === String(previousAddress || "").trim())) setPathValue(point as Record<string, unknown>, "additionalConfig.nodeId", value);
  }
  if (path === "additionalConfig.topic" && protocol.value === "MQTT" && (!hasValue(previousAddress) || String(previousAddress).trim() === String(previousTopic || "").trim())) point.address = String(value || "");
  if (path === "additionalConfig.nodeId" && isOpcUaProtocol(protocol.value) && (!hasValue(previousAddress) || String(previousAddress).trim() === String(previousNodeId || "").trim())) point.address = String(value || "");

}
function updateAlarmRule(field: string, value: unknown) {
  if (editingLocked.value) return;
  const row = selectedAlarm.value;
  if (!row || busy.value || !canEditAlarmRules(row.point)) return;
  const rules = alarmRules(row.point);
  const rule = rules[row.ruleIndex];
  if (!rule) return;
  if (value == null || value === "") delete rule[field];
  else rule[field] = value;
  if (!Object.keys(rule).length) { removeAlarmRule(row); return; }
  row.point.alarmRule = serializeAlarmRules(rules);
}
function addAlarmRuleForCurrent() {
  if (editingLocked.value) return;
  const point = selectedPoint.value;
  if (!point || !canEditAlarmRules(point)) return;
  const rules = alarmRules(point);
  const ruleId = createUniqueCode(rules.map(rule => ({ pointCode: String(rule.ruleId || "") })), "rule");
  rules.push({ ruleId, ruleName: "新告警规则", operator: ">=", enabled: true, level: "WARNING" });
  point.alarmEnabled = 1;
  point.alarmRule = serializeAlarmRules(rules);
  selectedRuleKey.value = ruleAt(selectedKey.value, rules.length - 1)?.ruleKey ?? "";
}
function ruleAt(rowKey: string, ruleIndex: number) {
  return alarmRuleRows.value.find(row => row.rowKey === rowKey && row.ruleIndex === ruleIndex);
}
function removeAlarmRule(target: AlarmRuleRow) {
  if (editingLocked.value) return;
  const row = alarmRuleRows.value.find(item => item.ruleKey === target.ruleKey && item.rowKey === target.rowKey);
  if (!row || !canEditAlarmRules(row.point)) return;
  const rules = alarmRules(row.point);
  rules.splice(row.ruleIndex, 1);
  ruleKeys.get(row.rowKey)?.splice(row.ruleIndex, 1);
  if (selectedRuleKey.value === row.ruleKey) selectedRuleKey.value = "";
  row.point.alarmRule = serializeAlarmRules(rules);
  if (!rules.length) row.point.alarmEnabled = 0;
}

function canEditAlarmRules(point: DataPoint): boolean {
  if (supportsAlarmRuleEditing(point)) return true;
  editError.value = "原规则保留：当前告警格式不支持结构化编辑，请使用 JSON 高级编辑。";
  return false;
}
function selectAlarmRow(row: AlarmRuleRow) {
  if (byKey.value.get(row.rowKey)?.point !== row.point) return;
  selectedKey.value = row.rowKey;
  selectedRuleKey.value = row.ruleKey;
}
// 点位筛选同时明确新规则的关联对象，避免新增到不可见的其他点位。
function selectAlarmPointFilter() {
  if (!alarmPointFilter.value) return;
  const point = byKey.value.get(alarmPointFilter.value)?.point;
  if (!point) {
    alarmPointFilter.value = "";
    return;
  }
  const firstRule = filteredAlarmRows.value.find((row) => row.point === point);
  if (firstRule) selectAlarmRow(firstRule);
  else selectPoint(alarmPointFilter.value);
}

function updateCloudTargetField(key: keyof CloudTargetConfig, value: unknown) {
  if (editingLocked.value) return;
  if (key === "enabled" || key === "topologyEnabled") {
    cloudTarget[key] = Boolean(value) as never;
  } else {
    cloudTarget[key] = String(value || "") as never;
  }
}

function syncAdaptiveToPoints() {
  if (editingLocked.value) return;
  for (const point of points.value) Object.assign(point, adaptive, { currentCollectionInterval: adaptive.baseCollectionInterval });
}
function syncJsonFromState() {
  try { syncJson(buildConfigSnapshot()); }
  catch { syncJson({}); editError.value = "请先修正基础连接中的参数格式，再恢复当前配置。"; }
}
// 在已解析的完整 JSON 内按层级寻找点位，跳过字符串里的括号、转义引号和同名扩展字段。
function pointFieldOffset(text: string, issue: PointJsonIssue) {
  let depth = 0;
  let inPoints = false;
  let row = -1;
  for (const token of text.matchAll(/"(?:[^"\\]|\\.)*"|[{}[\]]/g)) {
    const value = token[0];
    const offset = token.index ?? 0;
    if (value === "}" || value === "]") {
      if (inPoints && depth === 2) return -1;
      depth--;
    } else if (value === "{" || value === "[") {
      if (inPoints && depth === 2 && value === "{") row++;
      depth++;
    } else if (depth === 1 && value === '"points"' && /^\s*:\s*\[/.test(text.slice(offset + value.length))) {
      inPoints = true;
    } else if (inPoints && depth === 3 && row === issue.index && value === `"${issue.field}"` && /^\s*:/.test(text.slice(offset + value.length))) {
      return offset;
    }
  }
  return -1;
}
function focusJsonError(issue?: PointJsonIssue) {
  const session = editorSession;
  if (activeStep.value !== 4) setActiveStep(4);
  pointIssue.value = issue;
  void nextTick(() => {
    if (!owns(session) || activeStep.value !== 4) return;
    const input = editorBody.value?.querySelector<HTMLTextAreaElement>("#localPointsJson");
    if (!input) return;
    input.focus();
    if (!issue) return;
    // 只在当前原文中定位，不能为定位而格式化或重建用户输入。
    const offset = pointFieldOffset(input.value, issue);
    if (offset >= 0) input.setSelectionRange(offset, offset + issue.field.length + 2);
  });
}
function validatedSnapshot() {
  pointIssue.value = undefined;
  try {
    const raw: unknown = JSON.parse(configJson.value);
    const candidate = prepareSnapshot(raw);
    if (typeof candidate !== "string") return { raw, candidate };
    editError.value = candidate;
  } catch { editError.value = "JSON 语法或字段类型错误，原表单未修改。"; }
  focusJsonError(pointIssue.value);
}
function formatConfigJson() {
  if (editingLocked.value || !schemaReady.value || protocolSwitching.value) return;
  const result = validatedSnapshot();
  if (!result) return;
  configJson.value = JSON.stringify(result.raw, null, 2);
  editError.value = "";
}
async function restoreJson() {
  if (editingLocked.value) return;
  if (!jsonPending.value) { syncJsonFromState(); return; }
  await resolveJson();
}
function applyConfigJson(): boolean {
  if (editingLocked.value || protocolSwitching.value) return false;
  if (!schemaReady.value) { editError.value = "请先在基础连接中加载有效的协议定义。"; return false; }
  try {
    const result = validatedSnapshot();
    if (!result) return false;
    const { candidate } = result;
    const selected = selectedKey.value;
    deviceBase.value = candidate.device;
    deviceName.value = candidate.deviceName;
    Object.assign(adaptive, candidate.adaptive);
    Object.assign(cloudTarget, candidate.cloudTarget);
    connectionBase.value = candidate.connection;
    connectionModel.value = candidate.model;
    changeDescription.value = candidate.note;
    ruleKeys.clear();
    points.value = candidate.points;
    selectedRuleKey.value = "";
    if (!byKey.value.has(selected)) selectedKey.value = "";
    if (!byKey.value.has(alarmPointFilter.value)) alarmPointFilter.value = "";
    editError.value = "";
    syncJsonFromState();
    return true;
  } catch {
    editError.value = "JSON 格式或字段类型错误，原表单未修改。";
    return false;
  }
}

function buildConfigSnapshot() { return { device: { ...cloneData(deviceBase.value), connectionType: protocol.value, deviceId: deviceId.value, deviceName: deviceName.value, protocolType: protocol.value, collectionInterval: adaptive.baseCollectionInterval, cloudTarget: { ...cloneData(isPlainObject(deviceBase.value.cloudTarget) ? deviceBase.value.cloudTarget : {}), ...cloudTarget } }, adaptive: { ...adaptive }, connection: buildConnectionPayload(connectionFields.value, connectionModel.value, { ...connectionBase.value, deviceId: deviceId.value, connectionType: protocol.value }), points: cloneData(points.value), cloudTarget: { ...cloudTarget }, uiSession: { changeDescription: changeDescription.value || undefined } }; }
// 先校验完整候选快照，再一次性替换。此处不得写入响应式表单、修订或选中行。
function prepareSnapshot(value: unknown) {
  if (!isPlainObject(value) || !isPlainObject(value.device) || !isPlainObject(value.connection)
    || !isPlainObject(value.adaptive) || !isPlainObject(value.cloudTarget) || !Array.isArray(value.points)
    || !value.points.every(isPlainObject)) return "请提供完整的设备、连接、采集周期、云身份和点位数组。";
  const { device, connection, points: raw } = value;
  const checked = preparePointJson(raw, pointFields.value);
  if (!checked.ok) {
    pointIssue.value = checked.issue;
    return `${checked.issue.message}，原表单未修改。`;
  }
  const historical = new Map<unknown, string | undefined>(points.value.filter(point => point.id != null).map(point => [point.id, point.pointId]));
  if (raw.some(point => point.id != null && (!historical.has(point.id) || historical.get(point.id) !== point.pointId))) {
    return "历史点位的身份不能修改，请检查点位 ID。";
  }
  const id = deviceId.value;
  if (device.deviceId !== id || (device.id != null && device.id !== id) || (value.deviceId != null && value.deviceId !== id)
    || connection.deviceId !== id) return "设备或连接身份冲突，禁止修改当前设备 ID。";
  if ([value.protocol, device.protocolType, device.connectionType, connection.connectionType].some(code => code != null && code !== acceptedProtocol.value)) {
    return "请先在基础连接中确认切换协议，再应用 JSON。";
  }
  if (typeof device.deviceName !== "string" || (connection.extJson != null && !isPlainObject(connection.extJson))
    || raw.some(point => (point.additionalConfig != null && !isPlainObject(point.additionalConfig)) || "rowKey" in point || "sourceIndex" in point)) {
    return "设备名称、连接扩展或点位字段格式错误。";
  }
  const { baseCollectionInterval, minCollectionInterval, maxCollectionInterval, pointChangeThreshold } = value.adaptive;
  if (typeof baseCollectionInterval !== "number" || typeof minCollectionInterval !== "number" || typeof maxCollectionInterval !== "number"
    || typeof pointChangeThreshold !== "number") return "采集周期和变化阈值必须是数字。";
  const nextAdaptive = { baseCollectionInterval, minCollectionInterval, maxCollectionInterval, pointChangeThreshold };
  if (typeof value.cloudTarget.enabled !== "boolean" || typeof value.cloudTarget.topologyEnabled !== "boolean"
    || (value.cloudTarget.productKey != null && typeof value.cloudTarget.productKey !== "string")
    || (value.cloudTarget.deviceName != null && typeof value.cloudTarget.deviceName !== "string")) return "请检查云平台身份及开关类型。";
  const nextCloud = { ...cloudTarget, ...normalizeCloudTarget(value.cloudTarget) };
  const model = extractProtocolModel(connectionFields.value, connection);
  for (const field of connectionFields.value) {
    const rawValue = getPathValue(field.storage === "extJson" ? connection.extJson : connection, field.name);
    if (rawValue == null) continue;
    if (((field.type === "number" || field.type === "integer") && (!hasValue(rawValue) || model[field.name] == null))
      || (field.type === "boolean" && ![true, false, 0, 1, "true", "false", "0", "1"].includes(rawValue as string | number | boolean))) {
      return `基础连接 · ${field.label || field.name} 类型错误，原表单未修改。`;
    }
  }
  const problems = localIssues({ deviceId: id, deviceName: device.deviceName, protocol: protocol.value,
    adaptive: nextAdaptive, connection: model, connectionFields: connectionFields.value, pointFields: pointFields.value,
    cloudTarget: nextCloud, points: raw });
  if (problems.length) return `${localEditorSteps[problems[0].step].label} · ${problems[0].reason}，原表单未修改。`;
  const normalized = normalizeInitialPoints(raw, id, protocol.value, { adaptive: nextAdaptive, pointDataTypes: pointDataTypes.value });
  const nextConnection = buildConnectionPayload(connectionFields.value, model, connection);
  const note = isPlainObject(value.uiSession) && typeof value.uiSession.changeDescription === "string" ? value.uiSession.changeDescription : changeDescription.value;
  return { device, deviceName: device.deviceName, adaptive: nextAdaptive, connection: nextConnection, model, points: normalized, cloudTarget: nextCloud, note };
}

function buildPayload(requestedStart: boolean) {
  const connection = buildConnectionPayload(connectionFields.value, connectionModel.value,
    { ...connectionBase.value, deviceId: deviceId.value, connectionType: protocol.value });
  return buildLocalDevicePayload({ deviceBase: deviceBase.value, baseVersion: baseVersion.value, baseRevision: baseRevision.value,
    deviceId: deviceId.value, deviceName: deviceName.value, protocol: protocol.value, adaptive: { ...adaptive }, connection,
    points: points.value.map(sanitizePointForSave), cloudTarget: { ...cloudTarget }, overwrite: Boolean(editingDeviceId.value), startAfterSave: requestedStart });
}

async function save() {
  if (!canSave.value) return;
  const session = editorSession;
  const generation = targetGeneration;
  const id = deviceId.value;
  const editing = editingDeviceId.value;
  const auth = access.generation;
  const epoch = appStore.sessionEpoch;
  const current = () => owns(session, id) && generation === targetGeneration && epoch === appStore.sessionEpoch
    && writable.value && auth === access.generation;
  if (jsonPending.value && !(await resolveJson())) return;
  if (!current() || !canSave.value || (editing && editing !== id)) return;
  editError.value = "";
  showIssues.value = true;
  if (issues.value.length) { await locate(issues.value[0]); return; }
  const checked = preparePointJson(points.value, pointFields.value);
  if (!checked.ok) {
    editError.value = checked.issue.message;
    selectedKey.value = pointRows.value[checked.issue.index]?.rowKey ?? "";
    revealKey.value = selectedKey.value;
    focusJsonError(checked.issue);
    return;
  }
  const target = { deviceId: id, baseRevision: baseRevision.value, startRequested: startAfterSave.value,
    submittedAt: Date.now(), previousGeneration: deviceStore?.runtimeMap[id]?.generation };
  let payload: ReturnType<typeof buildPayload>;
  try {
    payload = cloneData(buildPayload(target.startRequested));
    // 本地保存端按设备名称更新每个点位的冗余名称，比较时使用同一提交快照。
    for (const point of payload.points) point.deviceName = String(payload.device.deviceName);
    verifyPointIdentities(payload.points, id);
    const prepared = preparePointJson(payload.points, pointFields.value);
    if (!prepared.ok) { editError.value = prepared.issue.message; focusJsonError(prepared.issue); return; }
  }
  catch { editError.value = "配置构建失败，请核对连接和点位身份。"; return; }
  if (!current() || !canSave.value || payload.device.deviceId !== id || editing !== editingDeviceId.value) return;
  const version = draftVersion.value;
  const snapshotCurrent = () => current() && version === draftVersion.value && target.startRequested === startAfterSave.value;
  saving.value = true;
  try {
    const response = await saveWithConfigImpact(id, payload, snapshotCurrent, replacedSheet.value, () => {
      submittedPoints.value = payload.points;
    });
    if (!response || !snapshotCurrent()) return;
    const result = resolveLocalSave(response, target);
    if (typeof result === "string") { review.value = result; return; }
    // 普通回执也必须回读。未核对前不切换创建/修改模式，不把新修订附到旧草稿。
    checkingSaved.value = true;
    const data = await getLocalDevice(id);
    if (!snapshotCurrent()) return;
    const bundle = verifiedPointBundle(data, id);
    if (bundle.configVersion !== result.configVersion || bundle.persistedRevision !== result.persistedRevision
      || response.pointCount !== payload.points.length || pointDifferences(payload.points, bundle.points ?? [], id).length) {
      review.value = "readback";
      return;
    }
    editingDeviceId.value = id;
    baseVersion.value = result.configVersion;
    baseRevision.value = result.persistedRevision;
    startAfterSave.value = false;
    showIssues.value = false;
    savedName.value = String(payload.device.deviceName);
    receipt.value = Object.freeze(result);
    submittedPoints.value = undefined;
    replacedSheet.value = false;
    confirmBaseline();
    displayReceipt();
    emit("saved", id, result);
  } catch (caught) {
    if (!snapshotCurrent()) return;
    if (!submittedPoints.value) {
      if (caught instanceof ConfigPreviewError && caught.conflict) review.value = "conflict";
      else editError.value = caught instanceof ConfigPreviewError ? caught.message : "影响预览失败，未提交。";
      return;
    }
    if (checkingSaved.value) { review.value = "readback"; return; }
    const failure = localSaveFailure(caught);
    if (failure === "rejected") {
      submittedPoints.value = undefined;
      editError.value = "保存请求被拒绝，请核对配置和操作权限。";
      editorBody.value?.scrollTo({ top: 0 });
    } else review.value = failure;
  } finally {
    if (session === editorSession) {
      if (submittedPoints.value && !review.value) review.value = checkingSaved.value ? "readback" : "unknown";
      checkingSaved.value = saving.value = false;
    }
  }
}
function ownsReceipt(id: string) {
  return showReceipt.value && receipt.value?.deviceId === id && owns(editorSession, id) && !review.value;
}
function displayReceipt() {
  if (!receipt.value || review.value || jsonPending.value) return;
  showReceipt.value = true;
  const session = editorSession;
  void nextTick(() => {
    if (owns(session) && showReceipt.value) editorBody.value?.querySelector<HTMLElement>(".local-receipt")?.focus();
  });
}
async function visitResult(path: "/diagnostic" | "/log") {
  const result = receipt.value;
  if (!router || !result || !owns(editorSession, result.deviceId) || busy.value || prompt.value) return;
  const session = editorSession;
  try {
    const failed = await router.push({ path, query: { deviceId: result.deviceId } });
    if (!failed && owns(session)) finishClose();
  } catch {
    if (owns(session)) { showReceipt.value = false; editError.value = "无法跳转，请稍后重试。"; }
  }
}
function verifiedPointBundle(result: Awaited<ReturnType<typeof getLocalDevice>>, id: string) {
  const bundle = verifiedLocalReadback(result, id);
  if (bundle.device?.configSource !== "local" || bundle.device.temporaryConfig !== true
    || !bundle.connection || (bundle.connection.deviceId != null && bundle.connection.deviceId !== id)
    || !Array.isArray(bundle.points) || bundle.points.some(row => row.additionalConfig != null && !isPlainObject(row.additionalConfig))) {
    throw new Error("回读配置来源或点位结构未确认");
  }
  return bundle;
}
async function readBack() {
  const session = editorSession;
  const generation = targetGeneration;
  const id = deviceId.value;
  if (!review.value || busy.value || !owns(session, id) || !writable.value || prompt.value) return;
  const auth = access.generation;
  const version = draftVersion.value;
  const current = () => owns(session, id) && generation === targetGeneration && writable.value
    && auth === access.generation && version === draftVersion.value;
  reading.value = true;
  readback.value = undefined;
  differences.value = [];
  readbackError.value = "";
  try {
    const result = await getLocalDevice(id);
    if (!current()) return;
    const bundle = verifiedPointBundle(result, id);
    differences.value = pointDifferences(submittedPoints.value ?? points.value, bundle.points ?? [], id);
    normalizePointsForEditor(bundle.points ?? [], id, String(bundle.device?.protocolType || protocol.value));
    readback.value = bundle;
  } catch {
    if (current()) readbackError.value = "回读未能核实配置，仍不能重提。";
  } finally { if (session === editorSession) reading.value = false; }
}
async function adoptReadback() {
  const session = editorSession;
  const snapshot = readback.value;
  const auth = access.generation;
  const version = draftVersion.value;
  if (!snapshot || !owns(session) || !writable.value || busy.value || prompt.value) return;
  if (!owns(session) || snapshot !== readback.value || busy.value) return;
  const choice = await ask({ title: "加载回读配置", message: `设备 ${deviceId.value} 当前持久修订为 ${snapshot.persistedRevision}。回读不证明原请求结果。替换将丢弃本次草稿，不会自动保存或启动。`, confirm: "放弃草稿并加载" });
  if (choice === "confirm" && owns(session) && snapshot === readback.value && !busy.value
    && writable.value && auth === access.generation && version === draftVersion.value) reset(snapshot);
}

function fieldComponent(field: PointEditorField) { if (field.control === "switch") return ElSwitch; if (field.control === "select") return ElSelect; if (field.control === "number") return ElInputNumber; return ElInput; }
function fieldProps(field: PointEditorField, point: DataPoint | null = selectedPoint.value) { const value = getPointFieldValue(field.path, point); if (field.control === "switch") return { modelValue: Boolean(value), disabled: editingLocked.value || field.disabled }; if (field.control === "select") return { modelValue: value ?? "", clearable: true, filterable: true, disabled: editingLocked.value || field.disabled }; if (field.control === "number") return { modelValue: toNumber(value), controlsPosition: "right", step: field.step || 1, disabled: editingLocked.value || field.disabled }; return { modelValue: value === undefined || value === null ? "" : String(value), disabled: editingLocked.value || field.disabled }; }
function getPointFieldValue(path: string, point: DataPoint | null = selectedPoint.value): unknown { return point ? getPathValue(point, path) : undefined; }

function protocolPointFieldSpan(field: ProtocolFieldConfig): number | undefined {
  if (field.type === "boolean" || field.type === "number" || field.type === "integer" || field.options?.length) {
    return undefined;
  }
  const marker = `${field.name} ${field.label || ""} ${field.description || ""}`.toLowerCase();
  return /url|topic|endpoint|path|script|expression|payload|template|正则|脚本|表达式|模板|报文/.test(marker) ? 2 : undefined;
}
function transformRuleText(point: DataPoint) { const scale = point.scalingFactor ?? 1; const offset = point.offset ?? 0; return Number(scale) !== 1 || Number(offset) !== 0 ? `value * ${scale} + ${offset}` : "原值"; }
function alarmThresholdText(row: AlarmRuleRow) { const unit = row.point.unit ? ` ${String(row.point.unit)}` : ""; const threshold = row.rule.threshold; return threshold === undefined || threshold === null || String(threshold).trim() === "" ? "-" : `${threshold}${unit}`; }
function alarmLevelLabel(level: unknown) { return alarmLevels.find((item) => item.value === String(level || ""))?.label || String(level || "未设置"); }
function alarmLevelClass(level: unknown) { const value = String(level || "").toUpperCase(); if (value === "CRITICAL") return "is-critical"; if (value === "ERROR" || value === "WARNING") return "is-warning"; if (value === "INFO") return "is-info"; return "is-unset"; }
function minPointAdditionalNumber(key: string) { const values = points.value.map((point) => Number(point.additionalConfig?.[key])).filter((value) => Number.isFinite(value) && value > 0); return values.length ? `${Math.min(...values)} ms` : "未配置"; }
function buildPayloadPreview(mode: "property" | "event" | "full") { const mapped = points.value.filter((point) => point.additionalConfig?.reportEnabled !== false && hasValue(point.additionalConfig?.reportField)); if (mode === "property") return { topic: cloudTopicPreview.value, productKey: cloudTarget.productKey, deviceName: cloudTarget.deviceName, properties: Object.fromEntries(mapped.map((point) => [String(point.additionalConfig?.reportField), point.lastValue ?? `<${point.pointCode || point.pointName}>`])) }; if (mode === "event") return { productKey: cloudTarget.productKey, deviceName: cloudTarget.deviceName, events: eventMappingPreview.value, minIntervalMs: eventIntervalSummary.value }; return { device: { deviceId: deviceId.value, deviceName: deviceName.value, protocol: protocol.value }, cloudTarget: { ...cloudTarget }, pointCount: points.value.length, reportFields: mapped.map((point) => point.additionalConfig?.reportField), alarmRules: alarmRuleRows.value.length }; }
function editorFocusableElements(): HTMLElement[] {
  const panel = editorPanel.value;
  if (!panel) return [];
  return Array.from(panel.querySelectorAll<HTMLElement>("a[href], button, input, select, textarea, summary, [tabindex]")).filter((element) => {
    if (element.tabIndex < 0 || element.matches(":disabled") || element.closest("[hidden], [inert]") || !element.getClientRects().length) return false;
    const style = getComputedStyle(element);
    if (style.visibility === "hidden" || style.visibility === "collapse" || !element.checkVisibility()) return false;
    // 闭合的任一层 details 仅允许其首个直接 summary 获焦。
    for (let ancestor = element.parentElement; ancestor && ancestor !== panel; ancestor = ancestor.parentElement) {
      if (ancestor instanceof HTMLDetailsElement && !ancestor.open) {
        const summary = Array.from(ancestor.children).find((child) => child.tagName === "SUMMARY");
        if (!summary?.contains(element)) return false;
      }
    }
    return true;
  });
}
const mappingDetails = ref<HTMLDetailsElement>();
async function openMapping(key: string) {
  const session = editorSession;
  if (!byKey.value.has(key)) return;
  selectPoint(key);
  await nextTick();
  if (session !== editorSession || selectedKey.value !== key || !mappingDetails.value) return;
  mappingDetails.value.open = true;
  focusControl(mappingDetails.value.querySelector('[data-point-field="additionalConfig.reportField"]'));
}
function focusControl(element: Element | null | undefined) {
  const control = element?.matches("input, select, textarea, button") ? element : element?.querySelector("input:not(:disabled), select, textarea, button");
  if (!(control instanceof HTMLElement)) return;
  control.focus({ preventScroll: true });
  control.scrollIntoView({ block: "center", inline: "nearest" });
}
const setupControls: Record<string, string> = {
  deviceId: "localDeviceId", deviceName: "localDeviceName", protocol: "localProtocolSelect", points: "addLocalPointBtn",
  baseCollectionInterval: "localCollectionInterval", minCollectionInterval: "localMinCollectionInterval",
  maxCollectionInterval: "localMaxCollectionInterval", pointChangeThreshold: "localPointChangeThreshold",
  productKey: "cloud-localCloudProductKey", cloudDeviceName: "cloud-localCloudDeviceName", pointId: "localPointsJson"
};
function issueKey(issue: LocalIssue) { return JSON.stringify([issue.step, issue.rowKey, issue.ruleIndex, issue.path, issue.reason]); }
async function locate(issue: LocalIssue) {
  const session = editorSession;
  if (busy.value || (jsonPending.value && !(await resolveJson())) || session !== editorSession) return;
  if (!issues.value.some(item => issueKey(item) === issueKey(issue))) return;
  const { rowKey, step, path } = issue;
  if (step > 1 || path.startsWith("additionalConfig.") || path.startsWith("cloudTarget")) advancedMode.value = true;
  if (rowKey) {
    if (!byKey.value.has(rowKey)) return;
    selectPoint(rowKey);
    if (step === 1) {
      revealKey.value = rowKey;
      pointDetailTab.value = path.startsWith("additionalConfig.") ? "protocol" : "base";
    } else if (step === 2 && issue.ruleIndex !== undefined) {
      const row = ruleAt(rowKey, issue.ruleIndex);
      if (!row) return;
      if (!filteredAlarmRows.value.includes(row)) {
        alarmPointFilter.value = alarmLevelFilter.value = alarmEnabledFilter.value = "";
        editError.value = "为定位规则，已清除告警筛选。";
      }
      selectAlarmRow(row);
    }
  }
  setActiveStep(step);
  await nextTick();
  if (session !== editorSession || step !== activeStep.value || (rowKey && selectedKey.value !== rowKey)) return;
  let selector = `#${setupControls[path]}`;
  if (path.startsWith("connection.")) selector = `[data-field="${CSS.escape(path.slice("connection.".length))}"]`;
  if (step === 1 && rowKey) selector = path.startsWith("additionalConfig.")
    ? `#localPointDetail-protocol [data-point-field="${CSS.escape(path)}"]`
    : `[data-row-key="${CSS.escape(rowKey)}"] [data-matrix-field="${CSS.escape(path)}"]`;
  if (step === 2) selector = `[data-rule-field="${CSS.escape(path)}"]`;
  focusControl(editorBody.value?.querySelector(selector));
}

interface DraftPrompt { title: string; message: string; confirm: string; json?: boolean }
type Answer = "confirm" | "discard" | "stay";
const prompt = shallowRef<DraftPrompt>();
const stayButton = ref<HTMLButtonElement>();
let resolvePrompt: ((value: Answer) => void) | undefined;
function ask(options: DraftPrompt): Promise<Answer> {
  if (prompt.value || busy.value || !opened.value) return Promise.resolve("stay");
  const previous = document.activeElement;
  const session = editorSession;
  prompt.value = options;
  void nextTick(() => stayButton.value?.focus());
  return new Promise<Answer>(resolve => {
    resolvePrompt = decision => {
      resolve(decision);
      void nextTick(() => {
        if (session === editorSession && !prompt.value && previous instanceof HTMLElement && previous.isConnected) previous.focus();
      });
    };
  });
}
function answer(decision: Answer) {
  const resolve = resolvePrompt;
  resolvePrompt = undefined;
  prompt.value = undefined;
  resolve?.(decision);
}
async function resolveJson() {
  if (!jsonPending.value) return true;
  const session = editorSession;
  const choice = await ask({ title: "有未应用的 JSON 修改", message: "放弃本次 JSON 只恢复当前表单，不会清除已编辑的配置。", confirm: "校验并应用", json: true });
  if (session !== editorSession || choice === "stay") return false;
  if (choice === "discard") { pointIssue.value = undefined; editError.value = ""; syncJsonFromState(); return true; }
  if (applyConfigJson()) return true;
  if (!pointIssue.value) editorBody.value?.scrollTo({ top: 0 });
  return false;
}
async function mayLeave() {
  if (!opened.value) return true;
  if (pointDialog.value) return false;
  const session = editorSession;
  if (busy.value || prompt.value || (!review.value && writable.value && !targetChanged.value && !(await resolveJson())) || session !== editorSession || busy.value) return false;
  if (!jsonPending.value && !dirty.value && !review.value) return true;
  const message = review.value ? `${reviewMessages[review.value]}请先回读核对，离开将丢弃本次草稿。` : "离开将丢弃尚未保存的配置。";
  const choice = await ask({ title: "确认离开编辑器？", message, confirm: "放弃草稿并离开" });
  return choice === "confirm" && session === editorSession && !busy.value;
}
function finishClose() {
  opened.value = false;
  clearSession();
  emit("update:modelValue", false);
}
async function requestClose() {
  if (!opened.value || busy.value || prompt.value) return;
  const session = editorSession;
  if (await mayLeave() && session === editorSession && !busy.value) finishClose();
}
async function switchTarget() {
  const generation = targetGeneration;
  if (targetChanged.value && await mayLeave() && generation === targetGeneration && targetChanged.value) reset(props.editingBundle ?? null);
}
function handleLocalEditorKeydown(event: KeyboardEvent) {
  if (!opened.value || event.defaultPrevented || pointDialog.value) return;
  if (!prompt.value && event.ctrlKey && event.key.toLowerCase() === "s") {
    event.preventDefault();
    if (!event.repeat && canSave.value) void save();
    return;
  }
  if (!prompt.value && activeStep.value === 1 && event.altKey && event.key.toLowerCase() === "n") {
    event.preventDefault();
    if (!event.repeat) addPoint();
    return;
  }
  if (event.key === "Escape") {
    event.preventDefault();
    if (prompt.value) answer("stay");
    else void requestClose();
    return;
  }

  if (event.key !== "Tab") return;
  const candidates = editorFocusableElements();
  const first = candidates[0];
  const last = candidates[candidates.length - 1];
  const active = document.activeElement;
  if (!first || !last) { event.preventDefault(); editorPanel.value?.focus(); return; }
  if (!candidates.includes(active as HTMLElement) || (event.shiftKey ? active === first : active === last)) {
    event.preventDefault();
    (event.shiftKey ? last : first).focus();
  }
}

// 焦点只跟随真正打开或关闭，不跟随父页同目标刷新。
watch(opened, async (visible) => {
  const generation = ++focusGeneration;
  if (visible) {
    editorReturnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    await nextTick();
    if (generation !== focusGeneration || !opened.value) return;
    const initial = editorPanel.value?.querySelector<HTMLElement>("#localDeviceName");
    (initial || editorFocusableElements()[0] || editorPanel.value)?.focus();
  } else {
    const target = editorReturnFocus;
    editorReturnFocus = null;
    await nextTick();
    if (generation === focusGeneration && !opened.value && target?.isConnected) target.focus();
  }
}, { immediate: true });
onBeforeUnmount(() => {
  focusGeneration += 1;
  const target = editorReturnFocus;
  editorReturnFocus = null;
  void nextTick(() => { if (target?.isConnected) target.focus(); });
});

// 文本、结构化字段和提交快照分属同一草稿版本；即使控件有迟到事件也不能把旧回执绑定给新输入。
watch([points, configJson, deviceId, deviceName, protocol, connectionModel, adaptive, cloudTarget, changeDescription], () => {
  draftVersion.value++;
}, { deep: true, flush: "sync" });
watch(configJson, () => { pointIssue.value = undefined; }, { flush: "sync" });
function preventDraftLoss(event: BeforeUnloadEvent) {
  if (!opened.value || !(busy.value || jsonPending.value || dirty.value || review.value)) return;
  event.preventDefault();
  event.returnValue = "";
}
watch(opened, (visible, _, cleanup) => {
  if (!visible) return;
  window.addEventListener("beforeunload", preventDraftLoss);
  cleanup(() => window.removeEventListener("beforeunload", preventDraftLoss));
});
watch(() => access.generation, () => {
  if (!opened.value) return;
  answer("stay");
  readback.value = undefined;
  if (saving.value) review.value = checkingSaved.value ? "readback" : "unknown";
}, { flush: "sync" });
let actor = "";
watch([opened, () => access.actorId], ([visible, current]) => {
  if (!visible) actor = "";
  else if (actor && current && actor !== current) finishClose();
  else if (current) actor = current;
}, { flush: "sync" });
watch(() => props.modelValue, visible => {
  if (visible && !opened.value) {
    opened.value = true;
    reset(props.editingBundle ?? null);
  } else if (!visible && opened.value) {
    if (!busy.value && !prompt.value && !jsonPending.value && !dirty.value && !review.value) {
      opened.value = false;
      clearSession();
      return;
    }
    // 父页请求关闭也必须先经过同一离开保护，不能靠隐藏弹窗丢弃草稿。
    emit("update:modelValue", true);
    if (saving.value) { targetGeneration++; review.value = checkingSaved.value ? "readback" : "unknown"; }
    void requestClose();
  }
}, { immediate: true, flush: "sync" });
watch(opened, visible => {
  document.body.classList.toggle("modal-active", visible);
  if (visible) document.addEventListener("keydown", handleLocalEditorKeydown);
  else document.removeEventListener("keydown", handleLocalEditorKeydown);
}, { immediate: true });
watch(requestedId, () => {
  if (!opened.value) return;
  if (!targetChanged.value) {
    if (requestedId.value && requestedId.value === editingDeviceId.value) boundId.value = requestedId.value;
    return;
  }
  targetGeneration++;
  answer("stay");
  readback.value = undefined;
  if (saving.value) review.value = checkingSaved.value ? "readback" : "unknown";
  if (!busy.value) void switchTarget();
}, { flush: "sync" });
watch([pointKeyword, pointDataTypeFilter, pointReadWriteFilter], () => { pointPage.value = 1; revealKey.value = ""; }, { flush: "sync" });
watch(revealKey, key => { if (key) pageFor(key); }, { flush: "sync" });
watch(() => matchedRows.value.length, size => { pointPage.value = Math.min(pointPage.value, Math.max(1, Math.ceil(size / pageSize))); });
watch([pointToolsLocked, activeStep, () => access.generation, protocol], () => {
  generateOpen.value = batchOpen.value = false;
  checkedPoints.value.clear();
}, { flush: "sync" });
watch([() => appStore.sessionEpoch, () => appStore.serverUrl, () => appStore.hasCredential, () => appStore.token], () => {
  if (opened.value) finishClose();
}, { flush: "sync" });
// 桌面端替换凭据时布尔值可能不变；在认证动作开始时即失效旧会话。
appStore.$onAction(({ name }) => {
  if (opened.value && (name === "logout" || name === "setToken" || name === "updateServerUrl")) finishClose();
});
if (inject(matchedRouteKey, null)) {
  onBeforeRouteLeave(mayLeave);
  onBeforeRouteUpdate(async (to, from) => {
    if (!opened.value) return true;
    if (busy.value) return false;
    if (to.query.deviceId === from.query.deviceId) return true;
    if (!(await mayLeave())) return false;
    finishClose();
    return true;
  });
}
onBeforeUnmount(() => {
  clearSession();
  document.body.classList.remove("modal-active");
  document.removeEventListener("keydown", handleLocalEditorKeydown);
});

</script>

<style scoped src="./local-device-editor.css"></style>
