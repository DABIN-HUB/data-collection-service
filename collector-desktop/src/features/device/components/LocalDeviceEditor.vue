<template>
  <Teleport to="body">
    <div v-if="modelValue" id="localEditorBackdrop" class="local-editor-backdrop" aria-hidden="true" @click="close(false)"></div>

    <div
      v-if="modelValue"
      id="localDevicePanel"
      ref="editorPanel"
      class="local-editor local-device-panel local-device-web-dialog"
      :class="{ 'is-modeling-editor': activeStep === 1 || activeStep === 2 }"
      tabindex="-1"
      role="dialog"
      aria-modal="true"
      :aria-label="editingDeviceId ? '编辑本地临时设备' : '新增本地临时设备'"
      @click.stop
    >
      <header class="local-editor-title">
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
          <button id="cancelLocalDeviceBtn" type="button" class="ghost-button" @click="close(false)">关闭 <LocalDeviceEditorIcon name="close" /></button>
        </div>
      </header>

      <div class="local-editor-workspace">
      <nav class="local-editor-tabs" role="tablist" aria-label="新增设备配置分区">
        <button
          v-for="(step, index) in localEditorSteps"
          :key="step.key"
          type="button"
          class="local-editor-tab"
          :data-local-editor-section="step.key"
          role="tab"
          :aria-selected="activeStep === index"
          :aria-controls="`localEditorPane-${step.key}`"
          :class="{ 'is-active': activeStep === index, 'is-complete': completedSteps.has(index) }"
          @click="setActiveStep(index)"
        >
          <LocalDeviceEditorIcon :name="step.key" />
          <span class="local-tab-copy"><strong>{{ step.label }}</strong><small>{{ step.desc }}</small></span>
          <span v-if="step.key === 'points'" class="local-tab-count">{{ points.length }}</span>
        </button>
      </nav>

      <main ref="editorBody" class="local-editor-body">
        <el-alert v-if="error" :title="error" type="warning" :closable="false" />

        <section v-show="activeStep === 0" id="localEditorPane-setup" role="tabpanel" class="local-editor-pane" data-local-editor-pane="setup">
          <div class="step-grid step-grid-setup">
            <div class="local-setup-stable-column">
              <section class="local-section-card local-setup-card">
                <div class="form-grid setup-identity-grid">
                  <label class="identity-id-field">设备 ID *<input id="localDeviceId" v-model="deviceId" type="text" readonly placeholder="自动生成 UUID" @change="syncDeviceIdToPoints"><small class="field-description">自动生成；本次编辑不可修改。</small></label>
                  <label class="identity-name-field">设备名称 *<input id="localDeviceName" v-model="deviceName" type="text" placeholder="本地测试设备"></label>
                  <label class="identity-protocol-field"><span class="protocol-label"><span id="localProtocolMetaHelp" class="protocol-meta-anchor"></span><span>协议 *</span></span><select id="localProtocolSelect" v-model="protocol" :disabled="saving || protocolSwitching" @change="onProtocolChanged"><option v-for="item in visibleProtocols" :key="item.protocol" :value="item.protocol">{{ item.title || item.protocol }} ({{ item.protocol }})</option></select></label>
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
              <EditorSectionHeader title="协议通信参数" :subtitle="`${currentProtocolDisplay} · 按协议字段组织`"><template #actions><span class="pill">{{ connectionFields.length }} 个字段</span></template></EditorSectionHeader>
              <div class="local-connection-body">
                <form id="localConnectionForm" class="dynamic-form" @submit.prevent>
                  <ProtocolDynamicForm v-model="connectionModel" :protocol="protocol" :fields="connectionFields" @validate="connectionErrors = $event" />
                </form>
              </div>
              </section>
              <details class="local-section-card local-cloud-target-card supplement-collapse">
                <summary>共享云平台身份 <span>与“云平台上报”为同一份配置</span></summary>
                <CloudTargetForm :cloud-target="cloudTarget" :topic-preview="cloudTopicPreview" @update-field="updateCloudTargetField" />
              </details>
            </div>
            <EditorProgressRail :validation-title="validationTitle" :items="localEditorChecklist" />
          </div>
        </section>

        <section v-show="activeStep === 1" id="localEditorPane-points" role="tabpanel" class="local-editor-pane" data-local-editor-pane="points">
          <div class="step-grid step-grid-points">
            <header class="modeling-heading"><h2>点位建模 <span>共 {{ points.length }} 个点位</span></h2><span>当前配置草稿 · 底部统一保存</span></header>
            <section class="local-section-card list-card point-list-card">
              <div class="inline-actions table-actions modeling-toolbar point-filter-actions">
                <input id="localPointSearch" v-model="pointKeyword" class="compact-select" type="search" aria-label="搜索点位" placeholder="搜索点位编码 / 名称 / 地址">
                <select v-model="pointDataTypeFilter" aria-label="筛选数据类型" class="compact-select"><option value="">全部类型</option><option v-for="item in pointDataTypes" :key="item" :value="item">{{ item }}</option></select>
                <select v-model="pointReadWriteFilter" aria-label="筛选读写类型" class="compact-select"><option value="">全部读写</option><option v-for="item in readWriteOptions" :key="String(item.value)" :value="String(item.value)">{{ item.label }}</option></select>
                <span class="modeling-filter-count">{{ filteredPoints.length }} / {{ points.length }}</span>
                <button id="addLocalPointBtn" type="button" class="primary-soft" @click="addPoint">＋ 新增点位</button>
              </div>
              <div class="table-wrap compact point-table-wrap">
                <table class="point-table editor-table modeling-table">
                  <colgroup><col class="point-index-column"><col class="point-identity-column"><col span="4" class="point-value-column"><col class="point-ops-column"></colgroup>
                  <thead><tr><th>#</th><th>点位名称 / 标识 *</th><th v-for="field in matrixValueFields" :key="field.path" :data-matrix-field="field.path">{{ field.label }}<span v-if="field.required" class="field-required"> *</span></th><th>操作</th></tr></thead>
                  <tbody id="localPointRows">
                    <tr v-for="row in filteredPoints" :key="points.indexOf(row)" :class="{ 'is-selected': points.indexOf(row) === selectedPointIndex }" @click="selectPoint(row)" @dblclick="selectPoint(row)">
                      <td class="point-index-cell">{{ points.indexOf(row) + 1 }}</td>
                      <td><div class="point-identity-cell"><component v-for="field in matrixIdentityFields" :is="fieldComponent(field)" :key="field.path" :data-matrix-field="field.path" v-bind="fieldProps(field, row)" :aria-label="`点位 ${points.indexOf(row) + 1} ${field.label}`" :title="String(getPointFieldValue(field.path, row) ?? '')" :placeholder="field.label" @update:model-value="updateRowPointField(row, field, $event)" /></div></td>
                      <td v-for="field in matrixValueFields" :key="field.path" :data-matrix-field="field.path">
                        <component :is="fieldComponent(field)" v-bind="fieldProps(field, row)" :aria-label="`点位 ${points.indexOf(row) + 1} ${field.label}`" :title="String(getPointFieldValue(field.path, row) ?? '')" @update:model-value="updateRowPointField(row, field, $event)">
                          <el-option v-for="option in field.options || []" :key="String(option.value)" :label="option.label" :value="option.value" />
                        </component>
                      </td>
                      <td class="action-cell"><div class="row-actions"><button type="button" class="text-action" :data-select-local-point="points.indexOf(row)" @click.stop="openPointDetails(row)">详情</button><button type="button" class="text-action" @click.stop="duplicatePoint(row)">复制</button><button type="button" class="text-action danger" @click.stop="removePoint(row)">删除</button></div></td>
                    </tr>
                    <tr v-if="filteredPoints.length === 0"><td colspan="7">{{ points.length ? '没有匹配的点位' : '暂无点位，请新增点位' }}</td></tr>
                  </tbody>
                </table>
              </div>
              <div class="modeling-list-footer">
                <div class="modeling-checks"><span>必填项 <strong :class="pointCompletenessText === '100%' ? 'check-ok' : 'check-warn'">{{ pointCompletenessText }}</strong></span><span :class="duplicatePointCode ? 'check-error' : 'check-ok'" :title="duplicatePointCode || undefined">{{ duplicatePointCode ? `编码重复：${duplicatePointCode}` : '编码无重复' }}</span><span :class="missingPointAddressCount ? 'check-warn' : 'check-ok'">{{ missingPointAddressCount ? `${missingPointAddressCount} 个地址待完善` : '地址已填写' }}</span></div>
                <span>{{ selectedPoint && !filteredPoints.includes(selectedPoint) ? '当前点位不在筛选结果中' : '选择点位后编辑下方参数' }}</span>
              </div>
            </section>
            <section ref="pointDetails" tabindex="-1" class="local-section-card editor-card point-detail-panel" aria-label="点位参数">
              <header v-if="selectedPoint" class="modeling-detail-heading"><h3>点位参数 <strong>{{ selectedPoint.pointCode || selectedPoint.pointName || '未命名点位' }}</strong></h3><span>{{ selectedPoint.dataType || '-' }} / {{ selectedPoint.address || '-' }} / {{ selectedPoint.readWrite || '-' }}</span></header>
              <div v-if="selectedPoint" class="point-detail-stack">
                <nav class="point-detail-tabs" role="tablist" aria-label="点位参数分组"><button v-for="tab in pointDetailTabs" :key="tab.key" type="button" role="tab" :aria-selected="pointDetailTab === tab.key" :aria-controls="`localPointDetail-${tab.key}`" :class="{ 'is-active': pointDetailTab === tab.key }" @click="pointDetailTab = tab.key">{{ tab.label }}</button></nav>
                <div v-show="pointDetailTab === 'base'" id="localPointDetail-base" class="modeling-fields" role="tabpanel">
                  <PointFieldGrid layout="four-column" :fields="collectionPointFields" :shared-paths="sharedPointPaths" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" />
                  <p class="modeling-note">名称、标识、地址、类型、读写及缩放系数在上方列表中编辑；未独立配置的云端属性随点位标识同步更新。</p>
                </div>
                <div v-show="pointDetailTab === 'data'" id="localPointDetail-data" class="modeling-fields" role="tabpanel"><PointFieldGrid layout="four-column" :fields="dataPointFields" :shared-paths="sharedPointPaths" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" /></div>
                <div v-show="pointDetailTab === 'report'" id="localPointDetail-report" class="modeling-fields" role="tabpanel"><PointFieldGrid layout="four-column" :fields="reportPointFields" :shared-paths="sharedPointPaths" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" /></div>
                <div v-show="pointDetailTab === 'protocol'" id="localPointDetail-protocol" class="modeling-fields" role="tabpanel">
                  <h3 class="modeling-subheading">{{ protocolPointTitle }}</h3>
                  <div class="protocol-point-note"><p v-if="protocolPointNotes.addressHints.length">当前协议地址示例：<code v-for="hint in protocolPointNotes.addressHints" :key="hint">{{ hint }}</code></p><p v-for="message in protocolPointNotes.messages" :key="message">{{ message }}</p></div>
                  <PointFieldGrid v-if="protocolPointFields.length" layout="four-column" :fields="protocolPointFields" :shared-paths="sharedPointPaths" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" />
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
            <header class="modeling-heading"><h2>告警规则 <span>{{ alarmRuleRows.length }} 条规则 · {{ enabledAlarmRuleCount }} 条已启用</span></h2><span>同一点位可配置多条规则</span></header>
            <section class="local-section-card list-card alarm-list-card" :class="{ 'is-empty': alarmRuleRows.length === 0 }">
              <div class="inline-actions table-actions modeling-toolbar alarm-filter-actions">
                <select v-model="alarmPointFilter" class="compact-select alarm-point-filter" aria-label="筛选关联点位" @change="selectAlarmPointFilter"><option value="">全部点位</option><option v-for="point in points" :key="point.pointId" :value="point.pointId">{{ point.pointName || point.pointCode }}（{{ point.pointCode }}）</option></select>
                <select v-model="alarmLevelFilter" aria-label="筛选告警级别" class="compact-select"><option value="">全部级别</option><option v-for="level in alarmLevels" :key="level.value" :value="level.value">{{ level.label }}</option></select>
                <select v-model="alarmEnabledFilter" aria-label="筛选规则状态" class="compact-select"><option value="">全部状态</option><option value="true">启用</option><option value="false">禁用</option></select>
                <span class="modeling-filter-count" :title="selectedPoint?.pointCode">新增至：{{ selectedPoint?.pointName || selectedPoint?.pointCode || (points.length ? '首个点位' : '暂无点位') }}</span><button type="button" class="primary-soft" :disabled="!points.length" @click="addAlarmRuleForCurrent">＋ 新增规则</button>
              </div>
              <div v-if="alarmRuleRows.length === 0" class="empty-state alarm-empty-state">
                <strong>暂无告警规则</strong>
                <span>选择关联点位后新增规则，即可配置触发条件与告警级别。</span>
                <button type="button" class="primary-soft" :disabled="!points.length" @click="addAlarmRuleForCurrent">新增规则</button>
              </div>
              <div v-else class="table-wrap compact alarm-table-wrap">
                <table class="point-table editor-table modeling-table">
                  <colgroup><col class="alarm-point-column"><col class="alarm-name-column"><col class="alarm-condition-column"><col class="alarm-level-column"><col class="alarm-state-column"><col class="alarm-ops-column"></colgroup>
                  <thead><tr><th>关联点位</th><th>规则名称</th><th>触发条件</th><th>告警级别</th><th>规则状态</th><th>操作</th></tr></thead>
                  <tbody>
                    <tr v-for="row in filteredAlarmRows" :key="`${row.pointIndex}-${row.ruleIndex}`" :class="{ 'is-selected': row.pointIndex === selectedPointIndex && row.ruleIndex === selectedAlarmRuleIndex }" @click="selectAlarmRow(row)">
                      <td><strong class="modeling-cell-title" :title="row.point.pointName || row.point.pointCode">{{ row.point.pointName || row.point.pointCode }}</strong><small class="modeling-cell-subtitle" :title="`${row.point.pointCode || '-'} / ${row.point.address || '-'}`">{{ row.point.dataType || '-' }} / {{ row.point.address || '-' }}</small></td>
                      <td><strong class="modeling-cell-title" :title="row.rule.ruleName || row.rule.ruleId || '未命名规则'">{{ row.rule.ruleName || row.rule.ruleId || '未命名规则' }}</strong><small class="modeling-cell-subtitle" :title="String(row.rule.ruleId || '-')">ID: {{ row.rule.ruleId || '-' }}</small></td>
                      <td><strong class="modeling-cell-title" :title="`${row.rule.operator || '-'} ${alarmThresholdText(row)}`">{{ row.rule.operator || '-' }} {{ alarmThresholdText(row) }}</strong><small class="modeling-cell-subtitle">持续 {{ row.rule.duration ?? '-' }} s</small></td>
                      <td><span class="level-badge" :class="alarmLevelClass(row.rule.level)">{{ alarmLevelLabel(row.rule.level) }}</span></td><td><span class="state-badge" :class="row.rule.enabled === false ? 'is-off' : 'is-on'">{{ row.rule.enabled === false ? '禁用' : '启用' }}</span></td><td class="action-cell"><div class="row-actions"><button type="button" class="text-action" @click.stop="selectAlarmRow(row)">编辑</button><button type="button" class="text-action danger" @click.stop="removeAlarmRuleAt(row.pointIndex, row.ruleIndex)">删除</button></div></td>
                    </tr>
                    <tr v-if="filteredAlarmRows.length === 0"><td colspan="6">没有匹配的告警规则</td></tr>
                  </tbody>
                </table>
              </div>
              <div class="modeling-list-footer"><span>显示 {{ filteredAlarmRows.length }} / {{ alarmRuleRows.length }} 条规则</span><span>严重 {{ alarmLevelCounts.CRITICAL || 0 }} · 警告/错误 {{ (alarmLevelCounts.ERROR || 0) + (alarmLevelCounts.WARNING || 0) }} · 事件最小间隔 {{ eventIntervalSummary }}</span></div>
            </section>
            <section v-if="alarmRuleRows.length" class="local-section-card editor-card alarm-editor-card">
              <header class="modeling-detail-heading"><h3>规则配置 <strong>{{ currentAlarmRule?.ruleName || currentAlarmRule?.ruleId || '未选择规则' }}</strong></h3><span>当前配置草稿</span></header>
              <div v-if="selectedPoint && currentAlarmRule" class="alarm-rule-form">
                <div class="alarm-point-scope">
                  <div><strong>关联点位</strong><small>{{ selectedPoint.pointName || selectedPoint.pointCode || '-' }} · {{ selectedPoint.pointCode || '-' }} / {{ selectedPoint.dataType || '-' }} / {{ selectedPoint.address || '-' }}</small></div>
                  <label class="alarm-scope-toggle"><span><strong>启用该点位告警</strong><small>作用于当前点位的告警规则</small></span><el-switch aria-label="启用该点位告警" :model-value="Boolean(selectedPoint.alarmEnabled)" @update:model-value="updateSelectedPath('alarmEnabled', $event ? 1 : 0)" /></label>
                </div>
                <h3 class="modeling-subheading">规则基本信息</h3>
                <div class="form-grid alarm-rule-grid">
                  <label class="alarm-identifier-field">规则 ID<el-input :model-value="String(currentAlarmRule.ruleId || '')" @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'ruleId', $event)" /></label>
                  <label class="alarm-name-field">规则名称<el-input :model-value="String(currentAlarmRule.ruleName || '')" @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'ruleName', $event)" /></label>
                  <label>告警级别<el-select :model-value="String(currentAlarmRule.level || '')" clearable @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'level', $event)"><el-option v-for="level in alarmLevels" :key="level.value" :label="level.label" :value="level.value" /></el-select></label>
                  <label>单条规则启用<el-select :model-value="currentAlarmRule.enabled === undefined ? '' : String(Boolean(currentAlarmRule.enabled))" clearable @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'enabled', parseBooleanOption($event))"><el-option label="是" value="true" /><el-option label="否" value="false" /></el-select></label>
                </div>
                <div class="form-grid alarm-rule-grid alarm-trigger-grid">
                  <label>运算符<el-select :model-value="String(currentAlarmRule.operator || '')" @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'operator', $event)"><el-option v-for="operator in alarmOperators" :key="operator" :label="operator" :value="operator" /></el-select></label>
                  <label>阈值<el-input-number :model-value="toNumber(currentAlarmRule.threshold)" controls-position="right" :step="0.0001" @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'threshold', $event)" /></label>
                  <label>持续时间(s)<el-input-number :model-value="toNumber(currentAlarmRule.duration)" controls-position="right" :step="1" @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'duration', $event)" /></label>
                  <label>描述<el-input :model-value="String(currentAlarmRule.description || '')" @update:model-value="updateAlarmRule(selectedAlarmRuleIndex, 'description', $event)" /></label>
                </div>
                <div class="alarm-condition-hint" :title="alarmTriggerHint"><span>触发预览</span><template v-for="(part, partIndex) in alarmLogicParts" :key="partIndex"><span v-if="partIndex" aria-hidden="true">›</span><strong :class="partIndex === alarmLogicParts.length - 1 ? alarmLevelClass(currentAlarmRule.level) : ''">{{ part }}</strong></template><small>仅描述条件，不执行告警</small></div>
                <p class="modeling-note">点位告警开关与单条规则状态分别显示；修改随设备完整配置统一保存。</p>
              </div>
              <div v-else class="empty-state"><strong>暂无可编辑规则</strong><span>选择已有规则，或点击“新增规则”。</span></div>
            </section>
          </div>
        </section>

        <section v-show="activeStep === 3" id="localEditorPane-cloud" role="tabpanel" class="local-editor-pane" data-local-editor-pane="cloud">
          <div class="step-grid step-grid-cloud">
            <div class="detail-stack cloud-main-column">
            <section class="local-section-card cloud-identity-card">
              <EditorSectionHeader title="云平台上报" subtitle="云端身份只用于上报边界，不覆盖本地设备 ID；与基础连接共享配置。" />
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
                <EditorSectionHeader title="云端属性映射" subtitle="本地标识保持不变，云端属性在上报边界映射。"><template #actions><span class="pill">{{ totalReportFieldCount }} 个上报属性</span></template></EditorSectionHeader>
                <div class="table-wrap compact mapping-table-wrap">
                  <table class="point-table editor-table cloud-point-table">
                    <thead><tr><th>序号</th><th>点位名称</th><th>本地标识</th><th>云端属性编码</th><th>上报类型</th><th>转换规则</th><th>单位</th><th>启用状态</th><th>操作</th></tr></thead>
                    <tbody id="localCloudRows">
                      <tr v-for="(row, index) in points" :key="row.pointCode || row.address || index" :class="{ 'is-selected': index === selectedPointIndex }" @click="selectPoint(row)">
                        <td>{{ index + 1 }}</td><td :title="row.pointName || row.pointCode || '-'">{{ row.pointName || row.pointCode || '-' }}</td><td :title="row.pointCode || '-'">{{ row.pointCode || '-' }}</td><td :title="String(row.additionalConfig?.reportField || '-')">{{ row.additionalConfig?.reportField || '-' }}</td><td>{{ row.additionalConfig?.eventEnabled ? '属性+事件' : '属性' }}</td><td :title="transformRuleText(row)">{{ transformRuleText(row) }}</td><td :title="row.unit || '-'">{{ row.unit || '-' }}</td><td :title="cloudPointStatus(row, cloudTarget)"><span class="state-badge" :class="cloudPointStatus(row, cloudTarget) === '可上报' ? 'is-on' : 'is-off'">{{ cloudPointStatus(row, cloudTarget) }}</span></td><td class="action-cell"><div class="row-actions"><button type="button" class="text-action" @click.stop="selectPoint(row)">编辑</button></div></td>
                      </tr>
                      <tr v-if="points.length === 0"><td colspan="9">暂无点位</td></tr>
                    </tbody>
                  </table>
                </div>
              </section>
                <details class="local-section-card editor-card cloud-mapping-details supplement-collapse" open>
                  <summary>当前点位映射详情<span>{{ selectedPoint?.pointName || selectedPoint?.pointCode || '未选择点位' }}</span></summary>
                  <PointEditorHeader :point="selectedPoint" title="属性映射编辑" />
                  <FieldGroup v-if="selectedPoint" title="云端属性映射"><PointFieldGrid layout="four-column" :fields="cloudReportFields" :field-component="fieldComponent" :field-props="fieldProps" :update-point-field="updatePointField" /></FieldGroup>
                  <FieldGroup title="事件预览"><ul class="hint-list"><li v-for="item in eventMappingPreview" :key="item">{{ item }}</li><li v-if="eventMappingPreview.length === 0">暂无事件上报配置</li></ul></FieldGroup>
                </details>
            </div>
                <section class="local-section-card payload-card">
                  <EditorSectionHeader title="Payload 预览" subtitle="由当前配置构造；占位值不代表真实采集值。">
                    <template #actions><select v-model="payloadPreviewMode" class="compact-select"><option value="property">属性上报</option><option value="event">事件上报</option><option value="full">完整配置摘要</option></select></template>
                  </EditorSectionHeader>
                  <pre class="json-preview">{{ payloadPreview }}</pre>
                </section>
          </div>
        </section>

        <section v-show="activeStep === 4" id="localEditorPane-json" role="tabpanel" class="local-editor-pane" data-local-editor-pane="json">
          <div class="step-grid step-grid-json">
            <details class="local-section-card json-sections supplement-collapse">
              <summary>配置章节<span>{{ jsonSections.find(item => item.key === jsonSection)?.label }}</span></summary>
              <button v-for="item in jsonSections" :key="item.key" type="button" class="json-nav-item" :class="{ 'is-active': jsonSection === item.key, 'is-modified': item.status === '有修改' }" @click="jsonSection = item.key"><span>{{ item.label }}</span><small>{{ item.status }}</small></button>
              <p class="json-nav-note">编辑器始终展示完整设备配置；章节仅用于标记关注范围。</p>
            </details>
            <section class="local-section-card json-editor-card">
              <EditorSectionHeader title="JSON 高级配置" subtitle="先编辑草稿，再校验并应用；保存不会自动应用未应用草稿。">
                <template #actions><div class="inline-actions table-actions"><button type="button" @click="formatConfigJson">格式化</button><button type="button" class="primary-soft" @click="applyConfigJson">校验并应用</button><button type="button" @click="syncJsonFromState">恢复当前配置</button></div></template>
              </EditorSectionHeader>
              <div class="json-editor-toolbar"><span>完整 JSON / {{ jsonSections.find(item => item.key === jsonSection)?.label }}</span><span>UTF-8</span></div>
              <textarea id="localPointsJson" aria-label="完整设备配置 JSON" v-model="configJson" class="point-json-textarea" spellcheck="false"></textarea>
              <label class="change-note-label">变更说明（仅用于本次编辑备注）<textarea v-model="changeDescription" class="change-note" placeholder="可选：记录本次配置调整目的"></textarea></label>
            </section>
            <aside class="local-section-card schema-card">
              <EditorSectionHeader title="协议字段参考" subtitle="参考来自当前协议元数据，保留完整字段与说明。" />
              <div class="schema-tabs"><button v-for="tab in schemaTabs" :key="tab.key" type="button" :class="{ 'is-active': schemaTab === tab.key }" @click="schemaTab = tab.key">{{ tab.label }}</button></div>
              <p class="schema-reference">{{ schemaTab === 'protocol' ? '协议字段类型与必填标记来自协议元数据。' : '字段参考：沿用现有界面的结构与必填说明，非完整 JSON Schema；保存仍按原规则校验。' }}</p>
              <div class="schema-table-wrap"><table class="schema-table"><thead><tr><th>字段 / 说明</th><th>{{ schemaTab === 'protocol' ? '类型' : '所属结构' }}</th><th>必填</th></tr></thead><tbody><tr v-for="row in activeSchemaRows" :key="row.field"><td>{{ row.field }}<small>{{ row.description }}</small></td><td>{{ row.type }}</td><td>{{ row.required ? '是' : '否' }}</td></tr></tbody></table></div>
              <details class="json-validation-details supplement-collapse">
              <summary>配置校验<span>{{ jsonValidation.errors.length }} 错误 · {{ jsonValidation.warnings.length }} 警告</span></summary>
              <EditorSectionHeader title="配置校验" subtitle="已应用结构化配置的校验，不代表设备连通。" />
              <div class="json-validation-metrics"><MetricItem label="错误" :value="String(jsonValidation.errors.length)" :tone="jsonValidation.errors.length ? 'error' : 'ok'" /><MetricItem label="警告" :value="String(jsonValidation.warnings.length)" :tone="jsonValidation.warnings.length ? 'warn' : 'ok'" /><MetricItem label="章节" :value="String(jsonSections.length)" /><MetricItem label="点位" :value="String(points.length)" /></div>
              <ul class="validation-list"><li v-for="item in jsonValidation.errors" :key="item" class="is-error">{{ item }}</li><li v-for="item in jsonValidation.warnings" :key="item" class="is-warn">{{ item }}</li><li v-if="!jsonValidation.errors.length && !jsonValidation.warnings.length" class="is-ok">已应用结构化配置校验通过</li></ul>
              <p class="json-validation-note">统计与提示只反映已应用状态，未应用的 JSON 草稿不计入。保存不会自动应用草稿；再次进入本页会从当前配置恢复内容。</p>
              </details>
              <details class="json-summary-details supplement-collapse">
              <summary>配置摘要<span>{{ currentProtocolDisplay }} · {{ points.length }} 个点位</span></summary>
              <FieldGroup title="配置摘要"><div class="metric-stack"><MetricItem label="协议类型" :value="protocol" /><MetricItem label="设备地址" :value="connectionAddressSummary" /><MetricItem label="上报平台" :value="cloudTargetSummary({} as DataPoint, cloudTarget)" /><MetricItem label="告警规则" :value="String(alarmRuleRows.length)" /><MetricItem label="编辑备注" :value="changeDescription ? '有说明' : '未填写'" /></div></FieldGroup>
              </details>
            </aside>
          </div>
        </section>
      </main>
      </div>

      <footer class="local-options local-editor-footer">
        <div class="local-footer-options"><label class="check-line"><input id="localOverwrite" v-model="overwrite" type="checkbox"> 覆盖已有本地临时设备</label>
        <label class="check-line"><input id="localStartAfterSave" v-model="startAfterSave" type="checkbox"> 保存后立即本地启动</label></div>
        <div class="local-step-actions">
          <button id="localEditorPrevBtn" type="button" :disabled="activeStep === 0" @click="moveStep(-1)">上一步</button>
          <button id="localEditorNextBtn" type="button" :disabled="saving || (activeStep === localEditorSteps.length - 1 && (saveBlocked || !schemaReady || protocolSwitching))" @click="activeStep === localEditorSteps.length - 1 ? save() : moveStep(1)">{{ activeStep === localEditorSteps.length - 1 ? "完成配置" : "下一步" }}</button>
          <button id="saveLocalDeviceBtn" type="button" class="primary" :disabled="saving || saveBlocked || !schemaReady || protocolSwitching" @click="save">{{ saving ? "保存中..." : "保存并测试" }}</button>
        </div>
        <p v-if="saveBlocked" id="localSaveBlockedHint" class="local-footer-note" role="status">草稿已保留，当前会话不可重复保存；请关闭编辑器并显式刷新权威配置，核对后重新打开编辑。</p>
        <p class="local-footer-note">“保存并测试”保存完整配置；仅勾选“保存后立即本地启动”才请求启动。启动受理不等于采集就绪，也不执行独立连接测试。</p>
      </footer>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, defineComponent, h, nextTick, onBeforeUnmount, reactive, ref, watch, type PropType } from "vue";
import { ElInput, ElInputNumber, ElSelect, ElSwitch, ElOption, ElMessage, ElMessageBox } from "element-plus";

import { classifyConfigCommitResponse, createLocalDevice, updateLocalDevice } from "@/api/config.api";
import { ApiRequestError } from "@/api/http";
import { getProtocol } from "@/api/protocol.api";
import ProtocolDynamicForm from "./LocalDeviceProtocolForm.vue";
import CloudTargetForm from "./LocalDeviceCloudTargetForm.vue";
import PointFieldGrid from "./LocalDevicePointFieldGrid.vue";
import LocalDeviceEditorIcon from "./LocalDeviceEditorIcon.vue";
import { buildConnectionPayload, buildProtocolInitialModel, extractProtocolModel, getPathValue, setPathValue, validateProtocolModel, type ConnectionPayload, type ProtocolFormModel } from "@/components/protocol/protocol-form-utils";
import { buildLocalDevicePayload, buildProtocolPointNotes, createLocalPointId, DEFAULT_ADAPTIVE_CONFIG, validateLocalDeviceDraft, type AdaptiveConfig, type CloudTargetConfig, type LocalDeviceBundle } from "@/features/device/utils/local-device-utils";
import { buildReadonlyItems, createUniqueCode, alarmRules, supportsAlarmRuleEditing, parseBooleanOption, parseFieldValue, parsePointsJson, serializeAlarmRules, statusLabel, toNumber, type AlarmRule, type FieldValueType } from "@/features/point/utils/point-draft-utils";
import { buildLocalEditorChecklist, createLocalDeviceId, resolveEditorDeviceId, buildPointModelingOverview, cloneData, cloudPointStatus, cloudTargetSummary, countReportFields, defaultPointTemplate, firstPointValue, hasValue, isOpcUaProtocol, isPlainObject, normalizeCloudTarget, normalizeInitialPoints, sanitizePointForSave } from "@/features/device/utils/local-device-editor-utils";
import type { DataPoint } from "@/types/point";
import type { ProtocolFieldConfig, ProtocolSchema } from "@/types/protocol";

type ChecklistState = "ok" | "warn" | "error";
type FieldControl = "text" | "number" | "select" | "switch";
type JsonSectionKey = "connection" | "report" | "alarm" | "debug" | "metadata";
type SchemaTabKey = "protocol" | "point" | "report" | "alarm" | "metadata";

interface SelectOption { label: string; value: string | number | boolean }
interface PointEditorField { path: string; label: string; control?: FieldControl; valueType?: FieldValueType; options?: SelectOption[]; required?: boolean; description?: string; fullWidth?: boolean; disabled?: boolean; step?: number; span?: number }
interface AlarmRuleRow { point: DataPoint; pointIndex: number; rule: AlarmRule; ruleIndex: number }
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

const props = defineProps<{ modelValue: boolean; editingBundle?: LocalDeviceBundle | null; protocols: ProtocolSchema[] }>();
const emit = defineEmits<{ "update:modelValue": [value: boolean]; saved: [deviceId: string] }>();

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
const completedSteps = ref(new Set<number>());
const saving = ref(false);
const saveBlocked = ref(false);
let editorSession = 0;
let schemaGeneration = 0;
let savedInSession = false;
const schemaReady = ref(false);
const schemaLoading = ref(false);
const protocolSwitching = ref(false);
const acceptedProtocol = ref("");
const deviceBase = ref<Record<string, unknown>>({});
const connectionBase = ref<ConnectionPayload>({});
const baseVersion = ref<number | undefined>();
const baseRevision = ref<number | undefined>();
const error = ref("");
const editingDeviceId = ref("");
const deviceId = ref("");
const deviceName = ref("");
const protocol = ref("MODBUS_TCP");
const overwrite = ref(false);
const startAfterSave = ref(false);
const connectionModel = ref<ProtocolFormModel>({});
const connectionErrors = ref<string[]>([]);
const protocolDetails = ref<Record<string, ProtocolSchema>>({});
const points = ref<DataPoint[]>([]);
const selectedPointIndex = ref(0);
const selectedAlarmRuleIndex = ref(0);
const pointKeyword = ref("");
const pointDataTypeFilter = ref("");
const pointReadWriteFilter = ref("");
const alarmPointFilter = ref("");
const alarmLevelFilter = ref("");
const alarmEnabledFilter = ref("");
const configJson = ref("{}");
const changeDescription = ref("");
const jsonSection = ref<JsonSectionKey>("connection");
const schemaTab = ref<SchemaTabKey>("protocol");
const payloadPreviewMode = ref<"property" | "event" | "full">("property");

const adaptive = reactive<AdaptiveConfig>({ ...DEFAULT_ADAPTIVE_CONFIG });
const cloudTarget = reactive<CloudTargetConfig>({ enabled: false, deviceType: "SUB_DEVICE", topologyEnabled: true });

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
const selectedPoint = computed<DataPoint | null>(() => points.value[selectedPointIndex.value] || null);
const pointModelingOverview = computed(() => buildPointModelingOverview(points.value));
const duplicatePointCode = computed(() => pointModelingOverview.value.duplicatePointCode);
const missingPointAddressCount = computed(() => pointModelingOverview.value.missingPointAddressCount);
const pointCompletenessText = computed(() => pointModelingOverview.value.completenessText);
const filteredPoints = computed(() => {
  const keyword = pointKeyword.value.trim().toLowerCase();
  return points.value.filter((point) => {
    const keywordOk = !keyword || [point.pointCode, point.pointName, point.address].some((value) => String(value || "").toLowerCase().includes(keyword));
    const typeOk = !pointDataTypeFilter.value || point.dataType === pointDataTypeFilter.value;
    const rwOk = !pointReadWriteFilter.value || point.readWrite === pointReadWriteFilter.value;
    return keywordOk && typeOk && rwOk;
  });
});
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
  { path: "readWrite", label: "读写类型", control: "select", options: readWriteOptions },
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
const sharedPointPaths = computed(() => ["cacheEnabled", "cacheDuration", ...(protocolPointFields.value.some((field) => field.path === "additionalConfig.byteOrder") ? ["additionalConfig.byteOrder"] : [])]);
const reportPointFields = computed<PointEditorField[]>(() => [{ path: "additionalConfig.reportEnabled", label: "参与设备上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.reportField", label: "云端属性编码" }, { path: "additionalConfig.changeThreshold", label: "变化阈值", control: "number", valueType: "number", step: 0.0001 }, { path: "additionalConfig.changeMinIntervalMs", label: "变化最小间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "additionalConfig.eventEnabled", label: "事件上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.eventMinIntervalMs", label: "事件最小间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "cacheEnabled", label: "启用缓存", control: "select", valueType: "integer", options: enableOptions }, { path: "cacheDuration", label: "缓存时长(秒)", control: "number", valueType: "integer", step: 1 }]);
const cloudReportFields = computed<PointEditorField[]>(() => [{ path: "additionalConfig.reportEnabled", label: "启用上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.reportField", label: "云端属性编码", description: "属性标识：reportField" }, { path: "additionalConfig.changeThreshold", label: "变化阈值", control: "number", valueType: "number", step: 0.0001 }, { path: "additionalConfig.changeMinIntervalMs", label: "最小变化间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "additionalConfig.eventEnabled", label: "事件上报", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.eventMinIntervalMs", label: "事件最小间隔(ms)", control: "number", valueType: "integer", step: 1 }, { path: "additionalConfig.streamEnabled", label: "实时流", control: "select", valueType: "boolean", options: booleanOptions }, { path: "additionalConfig.historyEnabled", label: "历史", control: "select", valueType: "boolean", options: booleanOptions }]);
const protocolPointFields = computed<PointEditorField[]>(() => pointFields.value.map((field) => ({ path: protocolPointFieldPath(field), label: field.label || field.name, required: field.required, control: field.type === "boolean" ? "switch" : field.options?.length ? "select" : (field.type === "number" || field.type === "integer") ? "number" : "text", valueType: field.type === "boolean" ? "boolean" : field.type === "number" ? "number" : field.type === "integer" ? "integer" : "string", options: field.options?.map((option) => ({ label: option, value: option })), description: field.description, span: protocolPointFieldSpan(field) })));
const protocolPointTitle = computed(() => protocol.value === "MODBUS_TCP" || protocol.value === "MODBUS_RTU" ? "协议扩展（Modbus 的 dataType 会直接影响取值长度和解码）" : "协议扩展");
const protocolPointNotes = computed(() => buildProtocolPointNotes(protocol.value, protocolSchema.value?.pointAddressHints || [], pointFields.value.length));
const alarmRuleRows = computed<AlarmRuleRow[]>(() => points.value.flatMap((point, pointIndex) => alarmRules(point).map((rule, ruleIndex) => ({ point, pointIndex, rule, ruleIndex }))));
const filteredAlarmRows = computed(() => alarmRuleRows.value.filter((row) => (!alarmPointFilter.value || row.point.pointId === alarmPointFilter.value) && (!alarmLevelFilter.value || row.rule.level === alarmLevelFilter.value) && (!alarmEnabledFilter.value || String(row.rule.enabled !== false) === alarmEnabledFilter.value)));
const enabledAlarmRuleCount = computed(() => alarmRuleRows.value.filter((row) => row.rule.enabled !== false).length);
const alarmLevelCounts = computed<Record<string, number>>(() => alarmRuleRows.value.reduce<Record<string, number>>((acc, row) => { const level = String(row.rule.level || "UNSET"); acc[level] = (acc[level] || 0) + 1; return acc; }, {}));
const currentAlarmRule = computed(() => selectedPoint.value ? alarmRules(selectedPoint.value)[selectedAlarmRuleIndex.value] || null : null);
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
const jsonValidation = computed(() => validateConfigSnapshot(buildConfigSnapshot()));
const activeSchemaRows = computed<SchemaRow[]>(() => {
  if (schemaTab.value === "protocol") return connectionFields.value.map((field) => ({ field: field.name, type: field.type || "string", required: Boolean(field.required), description: field.description || field.label || "ProtocolDescriptor 字段" }));
  if (schemaTab.value === "point") return ["pointName", "pointCode", "dataType", "address", "readWrite", "scalingFactor", "offset", "unit", "precision", "collectionMode", "cacheEnabled", "cacheDuration", "priority", "remark"].map((field) => ({ field, type: "DataPoint", required: ["pointName", "pointCode", "address"].includes(field), description: "来自 DataPoint 类型" }));
  if (schemaTab.value === "report") return ["cloudTarget.enabled", "cloudTarget.productKey", "cloudTarget.deviceName", "additionalConfig.reportField", "additionalConfig.reportEnabled", "additionalConfig.changeThreshold", "additionalConfig.changeMinIntervalMs", "additionalConfig.eventMinIntervalMs"].map((field) => ({ field, type: "上报配置", required: false, description: "设备身份或点位属性映射" }));
  if (schemaTab.value === "alarm") return ["alarmEnabled", "alarmRule", "ruleId", "ruleName", "operator", "threshold", "duration", "level", "enabled", "description"].map((field) => ({ field, type: "告警配置", required: false, description: "点位告警触发条件" }));
  return ["deviceId", "deviceName", "protocol", "adaptive", "connection", "points", "cloudTarget"].map((field) => ({ field, type: "设备配置", required: ["deviceId", "deviceName", "protocol", "points"].includes(field), description: "保存配置来源" }));
});
const connectionAddressSummary = computed(() => String(connectionModel.value.host || connectionModel.value.url || connectionModel.value.endpoint || connectionModel.value.plc4xConnectionString || "未配置"));

function normalizePointsForEditor(rawPoints: DataPoint[], currentDeviceId: string, currentProtocol: string): DataPoint[] { return normalizeInitialPoints(rawPoints, currentDeviceId, currentProtocol, { adaptive: { ...adaptive }, pointDataTypes: pointDataTypes.value }); }
function buildDefaultPoint(currentDeviceId: string, currentProtocol: string, overrides: Partial<DataPoint> = {}): DataPoint { return defaultPointTemplate(currentDeviceId, currentProtocol, overrides, { adaptive: { ...adaptive }, pointDataTypes: pointDataTypes.value }); }
function setActiveStep(index: number) {
  completedSteps.value = new Set([...completedSteps.value, activeStep.value]);
  activeStep.value = Math.max(0, Math.min(localEditorSteps.length - 1, index));
  if (activeStep.value === 2 && alarmPointFilter.value && selectedPoint.value?.pointId !== alarmPointFilter.value) selectAlarmPointFilter();
  if (activeStep.value === 4) syncJsonFromState();
  void nextTick(() => {
    if (editorBody.value) {
      editorBody.value.scrollTop = 0;
    }
  });
}
function moveStep(delta: number) { setActiveStep(activeStep.value + delta); }
function reset(bundle: LocalDeviceBundle | null = null) {
  editorSession += 1;
  schemaGeneration += 1;
  saving.value = false;
  saveBlocked.value = false;
  savedInSession = false;
  protocolChanged.value = false;
  pointDetailTab.value = "base";
  alarmPointFilter.value = ""; alarmLevelFilter.value = ""; alarmEnabledFilter.value = "";
  activeStep.value = 0; completedSteps.value = new Set(); error.value = ""; pointKeyword.value = ""; pointDataTypeFilter.value = ""; pointReadWriteFilter.value = ""; changeDescription.value = "";
  const device = bundle?.device || {}; const connection = bundle?.connection || {};
  deviceBase.value = cloneData(device);
  connectionBase.value = cloneData(connection);
  baseVersion.value = bundle?.configVersion;
  baseRevision.value = bundle?.persistedRevision;
  editingDeviceId.value = bundle ? resolveEditorDeviceId(bundle, "") : "";
  deviceId.value = editingDeviceId.value || createLocalDeviceId();
  deviceName.value = String(device.deviceName || ""); protocol.value = String(device.protocolType || connection.connectionType || visibleProtocols.value[0]?.protocol || "MODBUS_TCP"); overwrite.value = Boolean(editingDeviceId.value); startAfterSave.value = false;
  acceptedProtocol.value = protocol.value;
  adaptive.baseCollectionInterval = Number(device.collectionInterval ?? DEFAULT_ADAPTIVE_CONFIG.baseCollectionInterval); adaptive.minCollectionInterval = Number(firstPointValue(bundle?.points, "minCollectionInterval") ?? DEFAULT_ADAPTIVE_CONFIG.minCollectionInterval); adaptive.maxCollectionInterval = Number(firstPointValue(bundle?.points, "maxCollectionInterval") ?? DEFAULT_ADAPTIVE_CONFIG.maxCollectionInterval); adaptive.pointChangeThreshold = Number(firstPointValue(bundle?.points, "pointChangeThreshold") ?? DEFAULT_ADAPTIVE_CONFIG.pointChangeThreshold);
  Object.assign(cloudTarget, { enabled: false, deviceType: "SUB_DEVICE", productKey: "", deviceName: "", topologyEnabled: true }, normalizeCloudTarget(bundle?.cloudTarget ?? device.cloudTarget));
  points.value = normalizePointsForEditor(bundle?.points || [], deviceId.value || "local-device", protocol.value); if (points.value.length === 0) addPoint(); selectedPointIndex.value = points.value.length ? 0 : -1; selectedAlarmRuleIndex.value = 0;
  connectionModel.value = connectionFields.value.length ? extractProtocolModel(connectionFields.value, connection as ConnectionPayload) : buildProtocolInitialModel(connectionFields.value); syncJsonFromState(); void ensureProtocolSchema(protocol.value);
}
const protocolChanged = ref(false);
async function onProtocolChanged() {
  const nextProtocol = protocol.value;
  protocol.value = acceptedProtocol.value;
  if (nextProtocol === acceptedProtocol.value || protocolSwitching.value || saving.value) return;
  const session = editorSession;
  protocolSwitching.value = true;
  try {
    await ElMessageBox.confirm("切换协议将重建连接参数。点位身份、地址、告警、通用参数和已有扩展均保留，请按新协议检查地址、类型及扩展的兼容性。", "切换设备协议", { confirmButtonText: "确认切换", cancelButtonText: "取消", type: "warning" });
    if (!props.modelValue || session !== editorSession) return;
    protocol.value = nextProtocol;
    acceptedProtocol.value = nextProtocol;
    protocolChanged.value = true;
    connectionBase.value = {};
    connectionModel.value = {};
    await ensureProtocolSchema(nextProtocol);
  } catch { /* 取消切换时维持原协议与完整草稿。 */ }
  finally { if (session === editorSession) protocolSwitching.value = false; }
}
async function ensureProtocolSchema(protocolCode: string) {
  const normalizedProtocol = protocolCode.trim();
  schemaReady.value = false;
  schemaLoading.value = Boolean(normalizedProtocol);
  if (!normalizedProtocol) return;
  const session = editorSession;
  const generation = ++schemaGeneration;
  const draftAtStart = JSON.stringify(connectionModel.value);
  const canCommit = () => props.modelValue && session === editorSession && generation === schemaGeneration && protocol.value === normalizedProtocol;
  const applySchema = (detail: ProtocolSchema) => {
    if (!canCommit()) return;
    protocolDetails.value = { ...protocolDetails.value, [normalizedProtocol]: detail };
    // Schema 迟到只补缺省字段，绝不重置已加载连接或用户修改后的草稿。
    if (JSON.stringify(connectionModel.value) === draftAtStart) {
      const loaded = extractProtocolModel(detail.connectionFields || [], connectionBase.value);
      connectionModel.value = { ...buildProtocolInitialModel(detail.connectionFields || []), ...loaded, ...connectionModel.value };
    }
    protocolChanged.value = false;
    schemaReady.value = true;
    schemaLoading.value = false;
    syncJsonFromState();
  };
  const existing = protocolDetails.value[normalizedProtocol] || props.protocols.find((item) => item.protocol === normalizedProtocol);
  if (hasRenderableProtocolFields(existing)) {
    applySchema(existing);
    return;
  }
  try {
    const detail = await getProtocol(normalizedProtocol);
    applySchema(detail);
  } catch (caught) {
    if (canCommit()) { schemaLoading.value = false; error.value = caught instanceof Error ? `协议字段加载失败：${caught.message}` : "协议字段加载失败"; }
  }
}
function hasRenderableProtocolFields(schema: ProtocolSchema | null | undefined): schema is ProtocolSchema { return Boolean(schema && Array.isArray(schema.connectionFields)); }
function addPoint() { const pointCode = createUniqueCode(points.value, "point"); const point = buildDefaultPoint(deviceId.value || "local-device", protocol.value, { pointCode, pointName: `点位 ${points.value.length + 1}` }); points.value = [...points.value, point]; selectedPointIndex.value = points.value.length - 1; syncJsonFromState(); }
function duplicatePoint(row?: DataPoint) { const source = row || selectedPoint.value; const sourceIndex = row ? points.value.indexOf(row) : selectedPointIndex.value; if (!source) return; const clone = cloneData(source); delete clone.id; clone.pointId = createLocalPointId(); delete clone.createTime; delete clone.updateTime; delete clone.stableCount; delete clone.lastValue; delete clone.changeRate; delete clone.lastAdjustTime; delete clone.reportFieldConflict; clone.pointCode = createUniqueCode(points.value, `${source.pointCode || "point"}_copy`); clone.pointName = `${source.pointName || source.pointCode || "点位"} 副本`; if (isPlainObject(clone.additionalConfig) && hasValue(clone.additionalConfig.reportField)) clone.additionalConfig.reportField = `${clone.additionalConfig.reportField}_copy`; points.value.splice(Math.max(0, sourceIndex) + 1, 0, clone); selectedPointIndex.value = Math.max(0, sourceIndex) + 1; syncJsonFromState(); }
async function removePoint(row?: DataPoint) { const index = row ? points.value.indexOf(row) : selectedPointIndex.value; const point = points.value[index]; if (!point || index < 0) return; try { await ElMessageBox.confirm(`确认删除点位 ${point.pointCode || point.pointName || "当前点位"} 吗？`, "删除点位", { confirmButtonText: "删除", cancelButtonText: "取消", type: "warning" }); } catch { return; } points.value.splice(index, 1); selectedPointIndex.value = points.value.length ? Math.min(index, points.value.length - 1) : -1; selectedAlarmRuleIndex.value = 0; syncJsonFromState(); }
function selectPoint(row: DataPoint) { selectedPointIndex.value = points.value.indexOf(row); selectedAlarmRuleIndex.value = 0; }
async function openPointDetails(row: DataPoint) {
  selectPoint(row);
  await nextTick();
  pointDetails.value?.focus({ preventScroll: true });
  pointDetails.value?.scrollIntoView({ block: "nearest" });
}
function updatePointField(field: PointEditorField, value: unknown) { updateSelectedPath(field.path, parseFieldValue(value, field.valueType)); }
function updateRowPointField(point: DataPoint, field: PointEditorField, value: unknown) {
  if (!points.value.includes(point)) return;
  updatePointPath(point, field.path, parseFieldValue(value, field.valueType));
}
function updateSelectedPath(path: string, value: unknown) {
  const point = selectedPoint.value;
  if (!point) return;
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
  syncJsonFromState();
}
function updateAlarmRule(index: number, field: string, value: unknown) { const point = selectedPoint.value; if (!point || index < 0 || !canEditAlarmRules(point)) return; const rules = alarmRules(point); while (rules.length <= index) rules.push({}); if (value === undefined || value === null || value === "") delete rules[index][field]; else rules[index][field] = value; point.alarmEnabled = rules.length ? 1 : 0; point.alarmRule = serializeAlarmRules(rules); syncJsonFromState(); }
function addAlarmRuleForCurrent() { if (!selectedPoint.value && points.value.length) selectedPointIndex.value = 0; const point = selectedPoint.value; if (!point || !canEditAlarmRules(point)) return; const rules = alarmRules(point); rules.push({ ruleId: createUniqueCode(rules.map((rule) => ({ pointCode: String(rule.ruleId || "") } as DataPoint)), "rule"), ruleName: "新告警规则", operator: ">=", enabled: true, level: "WARNING" }); point.alarmEnabled = 1; point.alarmRule = serializeAlarmRules(rules); selectedAlarmRuleIndex.value = rules.length - 1; syncJsonFromState(); }
function removeAlarmRuleAt(pointIndex: number, ruleIndex: number) { const point = points.value[pointIndex]; if (!point || !canEditAlarmRules(point)) return; const rules = alarmRules(point); rules.splice(ruleIndex, 1); point.alarmRule = serializeAlarmRules(rules); point.alarmEnabled = rules.length ? 1 : 0; selectedPointIndex.value = pointIndex; selectedAlarmRuleIndex.value = Math.max(0, Math.min(ruleIndex, rules.length - 1)); syncJsonFromState(); }
function canEditAlarmRules(point: DataPoint): boolean {
  if (supportsAlarmRuleEditing(point)) return true;
  error.value = "原规则保留：当前告警格式不支持结构化编辑，请使用 JSON 高级编辑。";
  return false;
}
function selectAlarmRow(row: AlarmRuleRow) { selectedPointIndex.value = row.pointIndex; selectedAlarmRuleIndex.value = row.ruleIndex; }
// 点位筛选同时明确新规则的关联对象，避免新增到不可见的其他点位。
function selectAlarmPointFilter() {
  if (!alarmPointFilter.value) return;
  const point = points.value.find((item) => item.pointId === alarmPointFilter.value);
  if (!point) {
    alarmPointFilter.value = "";
    return;
  }
  const firstRule = filteredAlarmRows.value.find((row) => row.point === point);
  if (firstRule) selectAlarmRow(firstRule);
  else selectPoint(point);
}

function updateCloudTargetField(key: keyof CloudTargetConfig, value: unknown) {
  if (key === "enabled" || key === "topologyEnabled") {
    cloudTarget[key] = Boolean(value) as never;
  } else {
    cloudTarget[key] = String(value || "") as never;
  }
  syncJsonFromState();
}

function syncDeviceIdToPoints() { points.value = points.value.map((point) => ({ ...point, deviceId: deviceId.value || "local-device" })); syncJsonFromState(); }
function syncAdaptiveToPoints() { points.value = points.value.map((point) => ({ ...point, baseCollectionInterval: adaptive.baseCollectionInterval, currentCollectionInterval: adaptive.baseCollectionInterval, minCollectionInterval: adaptive.minCollectionInterval, maxCollectionInterval: adaptive.maxCollectionInterval, pointChangeThreshold: adaptive.pointChangeThreshold })); syncJsonFromState(); }
function syncJsonFromState() { try { configJson.value = JSON.stringify(buildConfigSnapshot(), null, 2); } catch (caught) { error.value = caught instanceof Error ? caught.message : "连接参数格式错误"; } }
function formatConfigJson() { try { configJson.value = JSON.stringify(JSON.parse(configJson.value || "{}"), null, 2); error.value = ""; } catch (caught) { error.value = caught instanceof Error ? `JSON 格式错误：${caught.message}` : "JSON 格式错误"; } }
function applyConfigJson() { try { const parsed = JSON.parse(configJson.value || "{}"); applyConfigSnapshot(parsed); error.value = ""; syncJsonFromState(); } catch (caught) { error.value = caught instanceof Error ? `JSON 格式错误：${caught.message}` : "JSON 格式错误"; } }
function buildConfigSnapshot() { return { device: { ...cloneData(deviceBase.value), deviceId: deviceId.value, deviceName: deviceName.value, protocolType: protocol.value, collectionInterval: adaptive.baseCollectionInterval, cloudTarget: { ...cloneData(isPlainObject(deviceBase.value.cloudTarget) ? deviceBase.value.cloudTarget : {}), ...cloudTarget } }, adaptive: { ...adaptive }, connection: buildConnectionPayload(connectionFields.value, connectionModel.value, { ...connectionBase.value, deviceId: deviceId.value, connectionType: protocol.value }), points: cloneData(points.value), cloudTarget: { ...cloudTarget }, uiSession: { changeDescription: changeDescription.value || undefined } }; }
function applyConfigSnapshot(value: unknown) {
  if (!isPlainObject(value)) throw new Error("配置必须是 JSON 对象");
  const device = isPlainObject(value.device) ? value.device : {};
  const adaptiveValue = isPlainObject(value.adaptive) ? value.adaptive : {};
  const identity = resolveEditorDeviceId(value, deviceId.value);
  const nextProtocol = String(value.protocol || device.protocolType || protocol.value || "MODBUS_TCP");
  if (nextProtocol !== acceptedProtocol.value) throw new Error("请先在基础连接中确认切换协议，再应用 JSON");
  deviceBase.value = { ...deviceBase.value, ...cloneData(device) };
  deviceId.value = identity;
  deviceName.value = String(value.deviceName || device.deviceName || deviceName.value || "");
  protocol.value = String(value.protocol || device.protocolType || protocol.value || "MODBUS_TCP");
  adaptive.baseCollectionInterval = Number(adaptiveValue.baseCollectionInterval || device.collectionInterval || adaptive.baseCollectionInterval);
  adaptive.minCollectionInterval = Number(adaptiveValue.minCollectionInterval || adaptive.minCollectionInterval);
  adaptive.maxCollectionInterval = Number(adaptiveValue.maxCollectionInterval || adaptive.maxCollectionInterval);
  adaptive.pointChangeThreshold = Number(adaptiveValue.pointChangeThreshold ?? adaptive.pointChangeThreshold);
  if (isPlainObject(value.cloudTarget) || isPlainObject(device.cloudTarget)) {
    Object.assign(cloudTarget, { enabled: false, deviceType: "SUB_DEVICE", productKey: "", deviceName: "", topologyEnabled: true }, normalizeCloudTarget(isPlainObject(value.cloudTarget) ? value.cloudTarget : device.cloudTarget));
  }
  if (isPlainObject(value.connection)) {
    connectionBase.value = cloneData(value.connection);
    connectionModel.value = extractProtocolModel(connectionFields.value, connectionBase.value);
  }
  if (Array.isArray(value.points)) {
    const currentCode = selectedPoint.value?.pointCode || null;
    const normalized = normalizePointsForEditor(parsePointsJson(JSON.stringify(value.points)), identity, protocol.value);
    points.value = normalized;
    const nextIndex = currentCode ? normalized.findIndex((item) => item.pointCode === currentCode) : -1;
    selectedPointIndex.value = nextIndex >= 0 ? nextIndex : (normalized.length ? 0 : -1);
  }
  if (isPlainObject(value.uiSession) && hasValue(value.uiSession.changeDescription)) {
    changeDescription.value = String(value.uiSession.changeDescription);
  }
  void ensureProtocolSchema(protocol.value);
}

function validateConfigSnapshot(value: ReturnType<typeof buildConfigSnapshot>) { const warnings: string[] = []; const errors = [...validateLocalDeviceDraft({ deviceId: value.device.deviceId, deviceName: value.device.deviceName, protocol: value.device.protocolType, points: value.points, cloudTarget: value.cloudTarget }), ...validateProtocolModel(connectionFields.value, value.connection as ProtocolFormModel)]; if (!value.points.some((point) => point.alarmEnabled)) warnings.push("尚未启用点位告警规则"); if (!totalReportFieldCount.value) warnings.push("尚未配置 reportField 上报属性"); return { errors, warnings }; }
async function save() {
  if (saving.value) return;
  if (saveBlocked.value) return;
  if (!schemaReady.value || protocolSwitching.value) { error.value = schemaLoading.value ? "协议字段正在加载，请稍后保存" : "协议字段未就绪，请重新打开编辑器后保存"; return; }
  const session = editorSession;
  const targetId = editingDeviceId.value || deviceId.value;
  const targetEditingId = editingDeviceId.value;
  const requestedStart = startAfterSave.value;
  const canCommit = () => props.modelValue && session === editorSession && deviceId.value === targetId;
  error.value = "";
  const mergedConnectionModel = { ...buildProtocolInitialModel(connectionFields.value), ...connectionModel.value };
  const normalizedPoints = normalizePointsForEditor(points.value, targetId, protocol.value).map(sanitizePointForSave);
  const errors = [...validateLocalDeviceDraft({ deviceId: targetId, deviceName: deviceName.value, protocol: protocol.value, points: normalizedPoints, cloudTarget: { ...cloudTarget } }), ...validateProtocolModel(connectionFields.value, mergedConnectionModel)];
  if (deviceId.value !== targetId) errors.push("禁止修改编辑中的设备身份");
  if (errors.length > 0) { error.value = errors.join("；"); return; }
  const connection = buildConnectionPayload(connectionFields.value, mergedConnectionModel, { ...connectionBase.value, deviceId: targetId, connectionType: protocol.value });
  const payload = buildLocalDevicePayload({ deviceBase: deviceBase.value, baseVersion: baseVersion.value, baseRevision: baseRevision.value, deviceId: targetId, deviceName: deviceName.value, protocol: protocol.value, adaptive: { ...adaptive }, connection, points: normalizedPoints, cloudTarget: { ...cloudTarget }, overwrite: overwrite.value || Boolean(targetEditingId) || savedInSession, startAfterSave: requestedStart });
  saving.value = true;
  try {
    const response = targetEditingId ? await updateLocalDevice(targetEditingId, payload) : await createLocalDevice(payload);
    if (!canCommit()) return;
    let outcome: ReturnType<typeof classifyConfigCommitResponse>;
    try { outcome = classifyConfigCommitResponse(response, targetId); }
    catch (invalid) { saveBlocked.value = true; throw invalid; }
    if (outcome !== "normal") {
      saveBlocked.value = true;
      error.value = outcome === "reconciled"
        ? `设备 ${targetId} 配置已提交，已完成权威对账；草稿已保留，请关闭并显式刷新配置后核对，勿重复提交`
        : `设备 ${targetId} 配置已提交，运行态待恢复；草稿已保留，请关闭并显式刷新配置、检查恢复状态，勿重复提交`;
      ElMessage.warning(error.value);
      return;
    }
    const responseId = targetId;
    savedInSession = true;
    if (response.configVersion !== undefined) baseVersion.value = response.configVersion;
    if (response.persistedRevision !== undefined) baseRevision.value = response.persistedRevision;
    startAfterSave.value = false;
    if (response.reloadRequired === true || response.reconciled === false) {
      error.value = `设备 ${responseId} 配置已持久化，但运行态尚未确认应用；草稿已保留，请刷新配置并检查服务恢复状态，避免重复提交`;
      ElMessage.warning(error.value);
      return;
    }
    if (response.committed === true && response.reconciled === true) {
      ElMessage.info(`设备 ${responseId} 配置已持久化并完成恢复对齐，请刷新查看运行状态`);
    } else {
      ElMessage.success(`设备 ${responseId} 配置已保存${response.changed === false ? "（配置未变化）" : ""}`);
    }
    emit("saved", responseId);
    if (requestedStart && response.startStatus === "RESTART_PENDING") {
      ElMessage.success("配置重启待完成，沿用已有启动意图，等待新一代有效数据");
      close(false);
      return;
    }
    if (requestedStart && response.startStatus === "STOP_SUPERSEDED") {
      ElMessage.info("配置已保存，已遵循停止请求，设备保持停止");
      close(false);
      return;
    }
    if (requestedStart && !response.started) {
      error.value = `设备 ${responseId} 配置已保存，但启动失败：${response.startError || "请检查运行状态"}`;
      ElMessage.warning(error.value);
      return;
    }
    if (requestedStart) {
      ElMessage.success(response.runtime?.ready ? "设备已就绪" : response.startStatus === "ALREADY_RUNNING" ? "设备已在运行，无需重复启动" : "启动请求已接受，等待首批有效数据");
    }
    close(false);
  } catch (caught) {
    if (canCommit()) {
      const conflict = caught instanceof ApiRequestError && (caught.httpStatus === 409 || caught.machineCode === "CONFIG_VERSION_CONFLICT" || caught.machineCode === "CONFIG_PERSISTENCE_CONFLICT");
      const uncertain = caught instanceof ApiRequestError && caught.machineCode === "CONFIG_COMMIT_UNCONFIRMED";
      if (conflict || uncertain) saveBlocked.value = true;
      error.value = conflict ? "设备持久配置已变化，草稿已保留；请显式重新加载配置，核对修改后再保存"
        : uncertain ? "数据库提交结果待核对，草稿已保留；请勿重复提交，显式刷新配置后核对"
          : caught instanceof Error ? caught.message : "本地设备保存失败";
    }
  } finally {
    if (session === editorSession) saving.value = false;
  }
}
function close(value: boolean) {
  if (!value) { editorSession += 1; schemaGeneration += 1; saving.value = false; }
  emit("update:modelValue", value);
}
function fieldComponent(field: PointEditorField) { if (field.control === "switch") return ElSwitch; if (field.control === "select") return ElSelect; if (field.control === "number") return ElInputNumber; return ElInput; }
function fieldProps(field: PointEditorField, point: DataPoint | null = selectedPoint.value) { const value = getPointFieldValue(field.path, point); if (field.control === "switch") return { modelValue: Boolean(value), disabled: field.disabled }; if (field.control === "select") return { modelValue: value ?? "", clearable: true, filterable: true, disabled: field.disabled }; if (field.control === "number") return { modelValue: toNumber(value), controlsPosition: "right", step: field.step || 1, disabled: field.disabled }; return { modelValue: value === undefined || value === null ? "" : String(value), disabled: field.disabled }; }
function getPointFieldValue(path: string, point: DataPoint | null = selectedPoint.value): unknown { return point ? getPathValue(point, path) : undefined; }
function protocolPointFieldPath(field: ProtocolFieldConfig): string { return field.name.startsWith("additionalConfig.") ? field.name : `additionalConfig.${field.name}`; }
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
function handleLocalEditorKeydown(event: KeyboardEvent) {
  if (!props.modelValue || event.defaultPrevented) return;
  // 确认弹层自行处理键盘，避免关闭编辑器或抢走删除确认的焦点。
  if (Array.from(document.querySelectorAll<HTMLElement>(".el-message-box")).some((element) => element.getClientRects().length > 0)) return;
  if (event.key === "Escape") { close(false); return; }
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

// 独立的 UI 焦点归属；不改既有草稿 reset、请求会话与 Schema 生命周期监听。
watch(() => props.modelValue, async (visible) => {
  const generation = ++focusGeneration;
  if (visible) {
    editorReturnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    await nextTick();
    if (generation !== focusGeneration || !props.modelValue) return;
    const initial = editorPanel.value?.querySelector<HTMLElement>("#localDeviceName");
    (initial || editorFocusableElements()[0] || editorPanel.value)?.focus();
  } else {
    const target = editorReturnFocus;
    editorReturnFocus = null;
    await nextTick();
    if (generation === focusGeneration && !props.modelValue && target?.isConnected) target.focus();
  }
}, { immediate: true });
onBeforeUnmount(() => {
  focusGeneration += 1;
  const target = editorReturnFocus;
  editorReturnFocus = null;
  void nextTick(() => { if (target?.isConnected) target.focus(); });
});

watch(() => props.modelValue, (visible) => { document.body.classList.toggle("modal-active", visible); if (visible) { reset(props.editingBundle || null); document.addEventListener("keydown", handleLocalEditorKeydown); } else { editorSession += 1; schemaGeneration += 1; saving.value = false; document.removeEventListener("keydown", handleLocalEditorKeydown); } }, { immediate: true });
watch(() => props.editingBundle, (bundle) => { if (props.modelValue) reset(bundle || null); });
watch(connectionFields, (fields) => { if (props.modelValue && Object.keys(connectionModel.value).length === 0) connectionModel.value = buildProtocolInitialModel(fields); });
watch([deviceId, deviceName, protocol, () => ({ ...adaptive }), () => ({ ...cloudTarget }), connectionModel, points], () => { if (activeStep.value === 4) syncJsonFromState(); }, { deep: true });
onBeforeUnmount(() => { editorSession += 1; schemaGeneration += 1; document.body.classList.remove("modal-active"); document.removeEventListener("keydown", handleLocalEditorKeydown); });
</script>

<style scoped src="./local-device-editor.css"></style>
