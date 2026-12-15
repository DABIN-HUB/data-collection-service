<template>
  <section class="exact-page diagnostic-view">
    <div class="section-heading diagnostic-heading">
      <div class="diagnostic-heading-copy">
        <div class="heading-title-line">
          <h1>系统诊断</h1>
          <span class="diagnostic-sampling-label">{{ loading ? '诊断中' : !lastRefresh ? '尚未读取' : error ? '读取失败' : partialWarning ? '部分来源不可用' : '诊断快照' }}</span>
        </div>

      </div>
      <div class="heading-actions">
        <RouterLink v-if="route.query.from === 'dashboard'" class="diagnostic-link" :to="{ path: '/dashboard', query: riskViewQuery(route.query) }">返回概览</RouterLink>
        <span class="diagnostic-refresh-time">{{ lastRefreshText }}</span>
        <button type="button" class="primary" :disabled="!canRead || loading || packageBusy || deviceStore.loading" @click="runDiagnostic">{{ loading ? '诊断中' : '运行完整诊断' }}</button>
        <button type="button" :disabled="!canRead" @click="openTimeline">时间线与诊断包</button>
      </div>
    </div>

    <div class="exact-page-body diagnostic-body">
      <section v-if="explicitTarget && canRead" class="exact-surface diagnostic-target" aria-labelledby="target-title">
        <div class="diagnostic-target-heading">
          <h2 id="target-title">排查设备：{{ target.device?.displayName || requestedLabel }}</h2>
          <span v-if="target.device && target.device.displayName !== requestedLabel">本地 ID：{{ requestedLabel }}</span>
          <RouterLink class="diagnostic-link" to="/diagnostic">切换到全局诊断</RouterLink>
        </div>
        <template v-if="target.device">
          <dl v-if="targetRuntime" class="diagnostic-target-data">
            <div><dt>生命周期 / 期望</dt><dd>{{ targetRuntime.lifecycle }} / {{ targetRuntime.desired }}</dd></div>
            <div><dt>传输 / 协议</dt><dd>{{ targetRuntime.transportProtocol }}</dd></div>
            <div><dt>采集健康</dt><dd>{{ targetRuntime.health }}</dd></div>
            <div><dt>最近有效数据</dt><dd>{{ targetRuntime.lastValid }}</dd></div>
          </dl>
          <p v-else class="diagnostic-message is-error" role="alert">设备运行快照不可用，当前状态未知。<span v-if="target.device.runtimeStale && target.device.runtime?.generatedAt">上次快照：{{ stamp(target.device.runtime.generatedAt) }}</span></p>
          <p v-if="targetRuntime">{{ targetRuntime.points }}</p>
          <div class="diagnostic-target-actions">
            <button type="button" :disabled="checkingTarget" @click="checkTarget">{{ checkingTarget ? '正在核实…' : '查询单设备状态并检查是否运行' }}</button>
            <span role="status">{{ targetCheck }}</span>
            <RouterLink class="diagnostic-link" :to="{ path: '/log', query: { deviceId: target.device.normalizedId } }">打开日志</RouterLink>
            <RouterLink class="diagnostic-link" :to="{ path: '/realtime', query: { deviceId: target.device.normalizedId } }">实时数据</RouterLink>
            <RouterLink class="diagnostic-link" :to="{ path: '/device/workbench', query: { deviceId: target.device.normalizedId } }">设备工作台</RouterLink>
          </div>
          <details v-if="targetRuntime" class="exact-json-panel"><summary>单设备状态 JSON</summary><pre class="json-view" tabindex="0">{{ JSON.stringify(target.device.runtime, null, 2) }}</pre></details>
        </template>
        <p v-else class="diagnostic-message" :class="{ 'is-error': target.state !== 'loading' }" role="status">{{ targetNotice }}</p>
      </section>
      <AcquisitionDiagnosticsPanel v-if="canRead && (!explicitTarget || target.device)"
        :key="explicitTarget ? `device:${target.device?.normalizedId}` : 'all'"
        :device-id="explicitTarget ? target.device?.normalizedId : undefined" />
      <section id="diagnostic-evidence" class="exact-surface diagnostic-evidence" tabindex="-1" aria-label="调查与受控导出">
        <div v-if="!canRead" class="evidence-tools">
          <span role="status">{{ access.loading ? '正在核对权限…' : access.error || '核对查看权限后可读取诊断信息。' }}</span>
          <button type="button" :disabled="!appStore.initialized || access.loading || !!appStore.sessionChanges" @click="checkAccess">核对权限</button>
        </div>
        <template v-else>
          <details :open="timelineOpen" @toggle="toggleTimeline">
            <summary>设备故障时间线与脱敏诊断包
              <span v-if="timelineBusy || packageBusy"> · 处理中</span>
              <span v-else-if="timelineError" class="evidence-alert"> · 时间线不可用</span>
              <span v-else-if="preview"> · 待确认，{{ stamp(preview.expiresAt) }} 到期</span>
              <span v-else-if="timeline"> · {{ stamp(timeline.generatedAt) }} · {{ timeline.events.length }} 条</span>
            </summary>
            <div v-if="!explicitTarget" class="evidence-tools">
              <label>本地设备
                <select :value="selectedLocalId" :disabled="!localDevices.length" @change="chooseDevice">
                  <option disabled value="">选择排查目标</option>
                  <option v-for="device in localDevices" :key="device.normalizedId" :value="device.normalizedId">{{ device.displayName }} · {{ device.normalizedId }}</option>
                </select>
              </label>
              <RouterLink v-if="selectedLocalId" class="diagnostic-link" :to="{ path: '/diagnostic', query: { deviceId: selectedLocalId } }">排查此设备</RouterLink>
              <span v-else-if="!localDevices.length">{{ deviceStore.loading ? '正在读取设备…' : '暂无已核实的本地持久设备，请核对设备清单。' }}</span>
            </div>
            <p v-else-if="!evidenceId">{{ target.device ? '仅支持已核实的本地持久设备，不会替换为其他目标。' : targetNotice }}</p>
            <template v-else>
            <div class="evidence-tools">
              <strong>{{ evidenceId }}</strong>
              <label>时间窗 <select v-model.number="hours" :disabled="packageBusy"><option v-for="span in windows" :key="span" :value="span">{{ span }} 小时</option></select></label>
              <label>截止（本地时间）<el-date-picker v-model="endTime" type="datetime" :disabled="packageBusy" :editable="false" placeholder="现在" /></label>
              <button type="button" :disabled="timelineBusy || packageBusy" @click="loadTimeline()">{{ timelineBusy ? '读取中…' : '查询时间线' }}</button>
              <span v-if="!canExport">导出还需安全管理权限。</span>
              <span v-else-if="!canVerifyArchive" class="evidence-alert">当前环境无法校验归档，请使用安全连接或桌面端。</span>
              <button v-else type="button" :disabled="packageBusy || timelineBusy || !!preview" @click="prepare">{{ packageBusy ? '处理中…' : '预览脱敏诊断包' }}</button>
            </div>
            <p v-if="timelineError" class="diagnostic-message is-error" role="alert">{{ timelineError }}</p>
            <p v-if="packageMessage" class="diagnostic-message" role="status">{{ packageMessage }}</p>
            <section v-if="preview && canExport" class="package-preview" aria-label="导出前核对">
              <strong>{{ preview.deviceId }} · 修订 {{ preview.revision }} · {{ stamp(preview.fromMs) }} 至 {{ stamp(preview.toMs) }}</strong>
              <p>后端内部构建：{{ preview.backendVersion ?? '未知' }}（非发行版本） · 随包控制台：{{ preview.webVersion ?? '未知' }}</p>
              <p v-if="preview.configuration">
                持久配置：{{ preview.configuration.pointCount }} 个点位，启用 {{ preview.configuration.enabledCount }} 个（含只写点） ·
                {{ preview.configuration.connectionPresent ? '有连接配置' : '无连接配置' }}，不代表已连通。
              </p>
              <p v-else>该修订的配置统计未知。</p>
              <p>包含可用的协议能力、查询时质量及 {{ preview.events }} 条窗内证据。积压取查询时状态，不是历史回放。页面筛选不影响导出。设备和点位使用包内代号，不含地址、原值、报文或日志正文。</p>
              <details><summary>文件清单 · {{ amount(preview.bytes) }} · SHA-256</summary>
                <p v-for="file in preview.files" :key="file.name">{{ file.name }} · {{ amount(file.bytes) }} · {{ file.sha256 }}</p>
                <p>归档：{{ preview.sha256 }}</p>
              </details>
              <ul><li v-for="note in preview.notices" :key="note">{{ note }}</li></ul>
              <div class="evidence-tools">
                <label><input v-model="confirmed" type="checkbox" :disabled="packageBusy"> 已核对目标、范围和缺项，确认导出并记录审计</label>
                <button class="primary" type="button" :disabled="!confirmed || packageBusy" @click="download">确认下载 ZIP</button>
                <button type="button" :disabled="packageBusy" @click="revoke">取消</button>
                <span>一次有效 · {{ stamp(preview.expiresAt) }} 到期</span>
              </div>
            </section>
            <template v-if="timeline">
              <p>修订 {{ timeline.revision }} · {{ timeline.capability?.protocol || '协议未知' }} · {{ stamp(timeline.fromMs) }} 至 {{ stamp(timeline.toMs) }} · 当前实例可核实起点：{{ stamp(timeline.boundaryMs) }}</p>
              <p v-if="timeline.quality">质量快照 {{ stamp(timeline.quality.at) }} · 代次 {{ timeline.quality.generation }} · 运行版本 {{ timeline.quality.configVersion }} · 参与 {{ timeline.quality.participating }}，有效 {{ timeline.quality.good }}，失败 {{ timeline.quality.failed }}，过期 {{ timeline.quality.stale }}，等待 {{ timeline.quality.waiting }}</p>
              <p v-else>当前采集质量未知。</p>
              <details v-if="timeline.notices.length" open><summary>可查范围与缺项（{{ timeline.notices.length }}）</summary>
                <ul><li v-for="note in timeline.notices" :key="note">{{ note }}</li></ul>
              </details>
              <div class="evidence-tools">
                <label>来源 <select v-model="source"><option value="">全部</option><option v-for="(label, key) in evidenceSources" :key="key" :value="key">{{ label }}</option></select></label>
                <label><input v-model="unresolved" type="checkbox"> 仅看窗内未见恢复</label>
                <span>{{ rows.length }} 条 · {{ page }}/{{ pages }}</span>
                <button type="button" :disabled="page <= 1" @click="page--">上一页</button>
                <button type="button" :disabled="page >= pages" @click="page++">下一页</button>
              </div>
              <p v-if="positionNotice" role="status">{{ positionNotice }}</p>
              <p v-if="!rows.length">可查范围内没有匹配的记录，不能据此排除故障。</p>
              <p v-else>趋势和告警沿用本次时间窗。有配置管理权限时可定位关联修订，其他记录只定位调查时版本。返回时按原时间窗重新查询。</p>
              <article v-for="(row, index) in visible" :id="`proof-${index}`" :key="`${page}-${index}`" class="evidence-row" tabindex="-1">
                <div>{{ stamp(row.at) }}<br>{{ evidenceSources[row.source] }} · {{ basis[row.basis] }}</div>
                <div>
                  <strong>{{ row.kind }}</strong>
                  <span v-if="row.generation"> · 代次 {{ row.generation }}</span>
                  <span v-if="row.revision"> · 修订 {{ row.revision }}</span>
                  <span v-if="row.pointId"> · 点位 {{ row.pointId }}</span>
                  <span v-if="row.durationMs != null"> · {{ (row.durationMs / 1000).toLocaleString('zh-CN') }} 秒</span>
                  <strong v-if="row.unresolved" class="evidence-alert"> · 窗内未见恢复</strong>
                  <div v-if="row.requestId">{{ row.source === 'LOG' ? '日志请求' : '审计请求' }}：{{ row.requestId }}</div>
                </div>
                <div class="evidence-tools">
                  <button type="button" @click="follow(row, '/log')">日志</button>
                  <button type="button" @click="follow(row, '/device')">{{ access.can('CONFIG_MANAGE') ? '配置版本' : '设备清单' }}</button>
                  <button type="button" @click="follow(row, '/alarm')">告警</button>
                  <button v-if="row.pointId" type="button" @click="follow(row, '/realtime')">点位</button>
                  <button v-if="row.pointId" type="button" @click="follow(row, '/history')">趋势</button>
                </div>
              </article>
            </template>
            </template>
          </details>
          <details class="capacity-section">
            <summary>存储容量与保留策略 · 全局只读
              <span v-if="capacityBusy"> · 读取中</span>
              <span v-else-if="capacityError" class="evidence-alert"> · 风险未知</span>
              <span v-else-if="readings.length"> · {{ stamp(capacityAt) }}<span v-if="capacityAttention" class="evidence-alert"> · {{ capacityAttention }} 项需关注</span></span>
            </summary>
            <div class="evidence-tools">
              <button type="button" :disabled="capacityBusy" @click="loadCapacity">{{ capacityBusy ? '读取中…' : '读取容量' }}</button>
              <span>剩余 ≤15% 或预计 ≤7 天预警，≤5% 或 ≤1 天紧急。配置卷剩余 ≤512 MiB 也属紧急。</span>
            </div>
            <p>间隔 1 分钟至 24 小时再次读取，按同卷可用空间净减少或同一缓存用量净增加估算。同卷各项不能相加。仅预览本地策略影响，远端策略只查看。</p>
            <p v-if="readings.some(item => item.area === 'CONFIG' && item.level === 'CRITICAL')" class="evidence-alert" role="alert">
              配置卷空间紧张。请先核对可用空间和备份预检结果，避免在同卷生成大文件。不要手动删除主库、WAL 或安装凭据。
            </p>
            <p v-if="capacityError" class="diagnostic-message is-error" role="alert">{{ capacityError }}</p>
            <article v-for="item in readings" :key="item.area" class="evidence-row">
              <div><strong>{{ capacityNames[item.area] }} · <span :class="{ 'evidence-alert': !['NORMAL', 'DISABLED'].includes(item.level) }">{{ capacityLevels[item.level] }}</span></strong><br>{{ item.used == null ? '检查时间' : '采样时间' }} {{ stamp(item.at) }}</div>
              <div>{{ item.source }}
                <div v-if="item.used != null">已用 {{ amount(item.used, item.area === 'CACHE') }} / {{ amount(item.capacity, item.area === 'CACHE') }} · 可用 {{ amount(item.available, item.area === 'CACHE') }}</div>
                <div v-if="item.fileBytes != null">文件 {{ amount(item.fileBytes) }}</div>
                <div>{{ capacityTrend(item) }}</div>
              </div>
              <div>{{ item.policy }}<br>{{ item.advice }}
                <CapacityPolicyPreview v-if="item.localPolicy" :key="item.at" :row="item" />
              </div>
            </article>
            <RouterLink v-if="explicitTarget && access.can('CONFIG_RESTORE')" class="diagnostic-link" to="/diagnostic">前往全局诊断核对配置备份与隔离恢复</RouterLink>
            <button v-else-if="!explicitTarget && access.can('CONFIG_RESTORE')" type="button" @click="focusDiagnosticRow('diagnostic-archives')">定位配置备份与隔离恢复</button>
          </details>
          <HistoryBufferPanel />
          <CollectionPressurePanel />
          <details class="capacity-section" @toggle="toggleObservation">
            <summary>容量与稳定性观测 · 按项目或全局</summary>
            <p v-if="!access.can('CONFIG_MANAGE')">读取项目目录和记录观测还需配置管理权限。</p>
            <CapacityObservationPanel v-else-if="observationRequested" />
          </details>
        </template>
      </section>
      <p v-if="canRead && error" class="diagnostic-message is-error" role="alert">{{ error }}</p>
      <p v-else-if="canRead && partialWarning" class="diagnostic-message" role="status">{{ partialWarning }}</p>

      <section v-if="canRead && hasDiagnosticRun" class="exact-surface diagnostic-summary-surface">
        <div class="exact-surface-head diagnostic-panel-head"><h2>{{ explicitTarget ? '全局诊断上下文' : '诊断上下文' }}</h2><span>{{ diagnosticDeviceContextText }}</span></div>
        <div class="diagnostic-client-state"><strong title="仅表示本地初始化，不作为服务健康依据">{{ systemStatusText }}</strong></div>
        <div class="exact-diagnostic-cards diagnostic-summary-rail">
          <div v-for="item in diagnosticCards" :key="item.label" class="exact-diagnostic-card diagnostic-summary-item"><span>{{ item.label }}</span><strong>{{ item.value }}</strong><small v-if="item.sourceWarning" class="diagnostic-source-note">{{ item.sourceText }}</small><details v-else class="diagnostic-metric-source"><summary>来源</summary><small>{{ item.sourceText }}</small></details></div>
        </div>
        <details class="diagnostic-source-ledger">
          <summary>查看各来源读取状态与时间</summary>
          <OperationSourceStatus v-for="(source, key) in diagnosticSources" :key="key" :state="diagnosticSourceState(source, loading)" :source="source.label" :last-attempt-at="source.lastAttemptAt" :last-success-at="source.lastSuccessAt" :detail="diagnosticSourceDetail(source)" />
        </details>

      </section>

      <div class="diagnostic-workbench" :class="{ 'has-target': explicitTarget }">
      <div v-if="canRead && hasDiagnosticRun" class="diagnostic-primary">
      <section class="exact-surface diagnostic-risk-surface" aria-labelledby="diagnostic-risk-title">
        <div class="exact-surface-head diagnostic-panel-head"><h2 id="diagnostic-risk-title">优先关注</h2></div>
        <div class="diagnostic-risk-counts" aria-label="诊断项严重性分布">
          <span class="is-error">异常 <strong>{{ diagnosticRiskCounts.abnormal }}</strong> 项</span>
          <span class="is-warning">警告 <strong>{{ diagnosticRiskCounts.warning }}</strong> 项</span>
          <span class="is-unknown">未知 <strong>{{ diagnosticRiskCounts.unknown }}</strong> 项</span>
          <span>正常 / 未启用 <strong>{{ diagnosticRiskCounts.normal }}</strong> 项</span>
        </div>
        <div v-if="priorityRow" class="diagnostic-priority" :class="priorityRow.tone">
          <div class="diagnostic-priority-copy">
            <p><span class="status-badge" :class="priorityRow.tone">{{ priorityRow.status }}</span><span v-if="priorityRow.readFailed" class="status-badge is-error">来源读取失败</span><strong>{{ priorityRow.name }}</strong></p>
            <p>{{ priorityRow.readFailed ? '先恢复对应来源读取；未读取项不作健康判断。' : priorityRow.reason }}</p>
            <p v-if="priorityRow.readFailed" class="diagnostic-source-note">来源：{{ diagnosticRowSourceNames(priorityRow.sourceKeys) }}</p>
          </div>
          <div class="diagnostic-recovery-actions">
            <button type="button" @click="focusDiagnosticRow(priorityRow.id)">查看该项</button>
            <button type="button" :disabled="loading" @click="runDiagnostic">重试完整诊断</button>
          </div>
        </div>
        <p v-else class="diagnostic-summary-note">未发现已知异常，不代表全部业务健康。</p>
      </section>

      <section class="exact-table-card diagnostic-rows-table">
        <div class="exact-table-title diagnostic-panel-head"><h2 id="diagnostic-rows-title">诊断项与读取来源</h2><span>{{ diagnosticRows.length }} 项</span></div>
        <div class="diagnostic-table-scroll" tabindex="0" role="region" aria-labelledby="diagnostic-rows-title">
          <table class="diagnostic-check-table">
            <colgroup><col class="diagnostic-col-name"><col class="diagnostic-col-status"><col class="diagnostic-col-current"><col class="diagnostic-col-advice"></colgroup>
            <thead><tr><th scope="col">诊断项</th><th scope="col">状态</th><th scope="col">当前值</th><th scope="col">处理建议</th></tr></thead>
            <tbody>
              <tr v-for="row in diagnosticRows" :id="row.id" :key="row.id" tabindex="-1">
                <td>{{ row.name }}</td>
                <td><span v-if="row.readFailed" class="status-badge is-error">来源读取失败</span><span class="status-badge" :class="row.tone">{{ row.status }}</span><small v-if="row.retained" class="diagnostic-source-note">上次成功数据</small></td>
                <td>
                  {{ row.current }}
                  <details class="diagnostic-row-source">
                    <summary>读取时间与详情</summary>
                    <p class="diagnostic-row-reason">{{ row.reason }}</p>
                    <OperationSourceStatus v-for="key in row.sourceKeys" :key="key" :state="diagnosticSourceState(diagnosticSources[key], loading)" :source="diagnosticSources[key].label" :last-attempt-at="diagnosticSources[key].lastAttemptAt" :last-success-at="diagnosticSources[key].lastSuccessAt" :detail="diagnosticSourceDetail(diagnosticSources[key])" />
                  </details>
                </td>
                <td>{{ row.readFailed ? '查看来源详情，再重试完整诊断。' : row.suggestion }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>


      <DiagnosticDetailPanel
        :cache-metrics="cacheMetrics"
        :device-metrics="deviceConnectionMetrics"
        :performance-metrics="performanceDetail"
        :exception-stats="exceptionStats"
        :storage-metrics="storageMetrics"
        :pipeline-metrics="pipelineMetrics"
        :sources="diagnosticSources"
        :loading="loading"
        @retry="runDiagnostic"
      />

      <details class="exact-json-panel diagnostic-raw-panel">
        <summary>查看原始诊断 JSON</summary>
        <pre class="json-view" tabindex="0" aria-label="完整原始诊断 JSON">{{ prettyJson(diagnosticRaw) }}</pre>
      </details>
      </div>

      <aside v-if="!explicitTarget" class="diagnostic-aside" aria-label="运行与维护">
      <template v-if="canRead && hasDiagnosticRun">
      <section class="exact-surface diagnostic-device-context">
        <div class="exact-surface-head diagnostic-panel-head"><h2 id="diagnostic-device-title">所选设备运行态</h2></div>
        <p>{{ diagnosticDeviceContextText }}</p>

      </section>
      <OperationSourceStatus :compact="inventoryVerified && !deviceStore.error" :state="deviceStore.loading ? 'loading' : inventoryVerified ? 'ready' : 'error'" source="设备配置列表" :last-success-at="inventoryVerified ? deviceStore.lastUpdatedAt : null" :detail="deviceStore.error ? '设备上下文部分不可用；配置列表的成功时间不代表运行快照成功。' : '配置、运行快照与单设备状态独立读取。'">
        <button type="button" :disabled="loading" @click="runDiagnostic">重试完整诊断</button>
      </OperationSourceStatus>
      <button v-if="runtimeSelection === null" type="button" :disabled="loading || !inventoryVerified" @click="runtimeSelection = selectedLocalId">刷新并查看运行设备状态</button>
      <DeviceRuntimePanel v-else
        :devices="deviceStore.devices"
        :selected-device-id="runtimeSelection ?? ''"
        :inventory-count="inventoryVerified ? deviceStore.devices.length : null"
        @select-device="selectDevice"
      />
      </template>
      <BuildOriginPanel v-if="canRead" />
      <ConfigArchivePanel v-if="access.can('CONFIG_RESTORE') || access.loading" id="diagnostic-archives" tabindex="-1" />
      <p v-else-if="canRead">配置备份与隔离恢复需恢复权限。</p>
      </aside>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from "vue";
import { capacityLevels, capacityNames, evidenceSources } from "@/api/diagnostic.api";
import { amount, capacityTrend } from "@/features/diagnostic/utils/diagnostic-capacity";
import CapacityPolicyPreview from "@/features/diagnostic/components/CapacityPolicyPreview.vue";
import { diagnosticTime as stamp } from "@/features/diagnostic/utils/diagnostic-time";
import { useDiagnosticEvidence } from "@/features/diagnostic/utils/use-diagnostic-evidence";
import { useRoute } from "vue-router";

import { getConfigSummary } from "@/api/config.api";
import { isDeviceRunning } from "@/api/device.api";
import { riskViewQuery } from "@/features/dashboard/utils/device-risk-summary";
import { resolveOperationTarget, type DeviceCatalogState } from "@/features/device/utils/resolve-operation-target";
import { runtimePresentation } from "@/features/diagnostic/utils/device-runtime-utils";
import {
  getCacheMetrics,
  getCloudReportMetrics,
  getCollectorPerformance,
  getDeviceConnectionMetrics,
  getExceptionStats,
  getPerformanceDetail,
  getPipelineBackpressure,
  getRuntimeStatus,
  getStorageMetrics,
  getSystemResources
} from "@/api/monitor.api";
import DiagnosticDetailPanel from "@/features/diagnostic/components/DiagnosticDetailPanel.vue";
import BuildOriginPanel from "@/features/diagnostic/components/BuildOriginPanel.vue";
import ConfigArchivePanel from "@/features/diagnostic/components/ConfigArchivePanel.vue";
import DeviceRuntimePanel from "@/features/diagnostic/components/DeviceRuntimePanel.vue";
import HistoryBufferPanel from "@/features/diagnostic/components/HistoryBufferPanel.vue";
import CollectionPressurePanel from "@/features/diagnostic/components/CollectionPressurePanel.vue";
import AcquisitionDiagnosticsPanel from "@/features/collection/components/AcquisitionDiagnosticsPanel.vue";
import CapacityObservationPanel from "@/features/acceptance/CapacityObservationPanel.vue";
import OperationSourceStatus from "@/components/ui/OperationSourceStatus.vue";
import {
  buildDisplayDiagnosticRows, createDiagnosticSources, diagnosticField, diagnosticNumber, diagnosticRecord,
  diagnosticSourceDetail, diagnosticSourceStamp, diagnosticSourceState, hasDiagnosticNumber
} from "@/features/operations/diagnostic-presentation";
import type { DiagnosticSourceKey } from "@/features/operations/diagnostic-presentation";
import { knownInventoryPointCount } from "@/features/operations/inventory-presentation";
import {
  buildDiagnosticCards,
  buildDiagnosticPartialWarning,
  buildDiagnosticRaw,
  buildDiagnosticRows,
  buildResourceSummary,
  hasDiagnosticData
} from "@/features/diagnostic/utils/diagnostic-utils";
import { useAppStore } from "@/stores/app.store";
import { useDeviceStore } from "@/stores/device.store";

const appStore = useAppStore();
const deviceStore = useDeviceStore();
const route = useRoute();

// 指定目标与全局面板分开：后者会自动查询默认选中项，不能用于核实深链接。
const explicitTarget = computed(() => route.query.deviceId !== undefined || route.query.from === "dashboard");
const requestedLabel = computed(() => typeof route.query.deviceId === "string" && route.query.deviceId.trim() ? route.query.deviceId : "无效的本地 ID");
const catalogRead = ref<DeviceCatalogState>("loading");
const target = computed(() => resolveOperationTarget(
  route.query.deviceId, catalogRead.value === "ready" ? deviceStore.catalogState : catalogRead.value,
  deviceStore.devices, deviceStore.unverifiedDeviceIds, deviceStore.remoteUnavailable
));
const targetNotice = computed(() => {
  switch (target.value.state) {
    case "loading": return "正在核实指定设备…";
    case "unselected":
    case "invalid": return "设备链接无效，请指定唯一的本地设备 ID。";
    case "failed": return "设备清单读取失败或来源不完整，无法核实指定设备。请重试完整诊断。";
    case "empty": return "本次清单没有设备，未改选其他设备。";
    case "missing": return "指定设备已不在当前清单，未改选其他设备。";
    default: return "指定设备身份不唯一或尚未核实，请重试完整诊断。";
  }
});
const targetRuntime = computed(() => {
  const device = target.value.device;
  if (!device || device.runtimeStale || device.runtimeError || device.runtime?.deviceId !== device.normalizedId) return null;
  return runtimePresentation(device.runtime);
});
const evidenceId = computed(() => {
  const device = target.value.device;
  return device?.configSource === "local" && device.temporaryConfig === true ? device.normalizedId : "";
});
const { access, canRead, canExport, canVerifyArchive, checkAccess, windows, hours, endTime, timelineOpen,
  source, unresolved, rows, visible, page, pages, timeline, readings,
  preview, confirmed, timelineBusy, capacityBusy, packageBusy, timelineError, positionNotice, capacityError, packageMessage,
  loadTimeline, loadCapacity, prepare, download, revoke, follow } = useDiagnosticEvidence(evidenceId);
const basis = { EVENT: "事件", SNAPSHOT: "快照", INFERENCE: "推断" } as const;
const inventoryVerified = computed(() => canRead.value && catalogRead.value === "ready" && deviceStore.catalogState === "ready");
const localDevices = computed(() => {
  if (!inventoryVerified.value) return [];
  const unverified = new Set(deviceStore.unverifiedDeviceIds);
  return deviceStore.devices.filter(device => device.configSource === "local" && device.temporaryConfig === true
    && device.normalizedId === device.deviceId && !unverified.has(device.normalizedId));
});
const selectedLocalId = computed(() => localDevices.value.find(device => device.normalizedId === deviceStore.selectedDeviceId)?.normalizedId ?? "");
const capacityAt = computed(() => Math.max(...readings.value.map(item => item.at)));
const capacityAttention = computed(() => readings.value.filter(item => !["NORMAL", "DISABLED"].includes(item.level)).length);
// 运行面板挂载时会刷新清单，并自行处理查状态操作。仅显式挂载，初选不回送子组件的选择事件。
const runtimeSelection = ref<string | null>(null);
const observationRequested = ref(false);

function chooseDevice(event: Event) {
  const id = (event.target as HTMLSelectElement).value;
  if (localDevices.value.some(device => device.normalizedId === id)) selectDevice(id);
}

async function openTimeline() {
  if (!canRead.value) return;
  timelineOpen.value = true;
  await nextTick();
  focusDiagnosticRow("diagnostic-evidence");
}

function toggleTimeline(event: Event) {
  timelineOpen.value = (event.currentTarget as HTMLDetailsElement).open;
  if (!timelineOpen.value) confirmed.value = false;
}

function toggleObservation(event: Event) {
  // 观测组件挂载时复核授权；收起再展开保留起点和检查点，不再挂载。
  if ((event.currentTarget as HTMLDetailsElement).open && canRead.value && access.can("CONFIG_MANAGE")) {
    observationRequested.value = true;
  }
}
const checkingTarget = ref(false);
const targetCheck = ref("");
let contextVersion = 0;
let diagnosticVersion = 0;

const runtimeStatus = ref<unknown>({});
const systemResource = ref<unknown>({});
const reportMetrics = ref<unknown>({});
const configSummary = ref<unknown>({});
const cacheMetrics = ref<unknown>({});
const deviceConnectionMetrics = ref<unknown>({});
const collectorPerformance = ref<unknown>({});
const exceptionStats = ref<unknown>({});
const storageMetrics = ref<unknown>({});
const performanceDetail = ref<unknown>({});
const pipelineMetrics = ref<unknown>({});
const diagnosticRaw = ref<unknown>({});
const loading = ref(false);
const error = ref("");
const partialWarning = ref("");
const lastRefresh = ref<Date | null>(null);
const hasDiagnosticRun = computed(() => lastRefresh.value !== null);

type DiagnosticSnapshotKey = DiagnosticSourceKey;
const diagnosticSources = ref(createDiagnosticSources());

const systemStatusText = computed(() => appStore.initialized ? "客户端就绪" : "初始化中");
const resourceSummary = computed(() => buildResourceSummary({
  systemResource: systemResource.value,
  reportMetrics: reportMetrics.value,
  performanceDetail: performanceDetail.value
}));
const diagnosticCards = computed(() => {
  const cards = buildDiagnosticCards({
    systemResource: systemResource.value,
    configSummary: configSummary.value,
    deviceConnectionMetrics: deviceConnectionMetrics.value,
    cacheMetrics: cacheMetrics.value,
    runtimeStatus: runtimeStatus.value,
    exceptionStats: exceptionStats.value,
    pipelineMetrics: pipelineMetrics.value,
    devices: inventoryVerified.value ? deviceStore.devices : [],
    onlineCount: inventoryVerified.value ? deviceStore.onlineCount : 0,
    totalPointCount: inventoryVerified.value ? deviceStore.totalPointCount : 0
  });
  const unknownText = loading.value ? "加载中" : "未知";
  return cards.map((card) => {
    const stats = diagnosticRecord(diagnosticRecord(configSummary.value).cacheStats);
    let known: boolean;
    let valueText = card.value;
    let sourceText: string;
    let sourceWarning: boolean;
    if (card.label === "设备配置总数" || card.label === "点位总数") {
      const key = card.label === "设备配置总数" ? "deviceCount" : "pointCount";
      const fromSummary = Boolean(diagnosticSources.value.configSummary.lastSuccessAt) && hasDiagnosticNumber(stats, [key]);
      known = fromSummary || hasKnownInventoryCount(key);
      if (!fromSummary && known) valueText = key === "deviceCount" ? `${deviceStore.devices.length} 台` : `${deviceStore.totalPointCount} 个`;
      sourceText = fromSummary ? diagnosticSourceStamp(diagnosticSources.value.configSummary) : inventoryVerified.value ? `设备配置列表接口 · 最后成功 ${stamp(deviceStore.lastUpdatedAt)}${deviceStore.error ? " · 设备上下文部分不可用" : ""}` : "设备配置列表 / 配置摘要 · 本轮未核实";
      sourceWarning = fromSummary ? diagnosticSources.value.configSummary.failed : Boolean(deviceStore.error) || !inventoryVerified.value;
    } else {
      const cacheKeys = ["totalHitRate", "cacheHitRatio", "hitRatio", "cacheHitRate"];
      const cacheSource = diagnosticField(cacheMetrics.value, cacheKeys) !== undefined ? "cacheMetrics" : "runtimeStatus";
      const key = card.label === "系统运行时间" ? "systemResource" : card.label === "活跃连接" ? "deviceConnectionMetrics" : card.label === "异常统计" ? "exceptionStats" : cacheSource;
      const fields = card.label === "系统运行时间" ? ["uptimeMillis", "uptime"] : card.label === "活跃连接" ? ["activeConnections", "connectedCount", "onlineCount"] : card.label === "异常统计" ? ["totalExceptions", "totalCount", "exceptionCount", "errorCount"] : key === "runtimeStatus" ? ["cacheHitRatio", "hitRatio", "cacheHitRate"] : cacheKeys;
      const value = key === "systemResource" ? systemResource.value : key === "deviceConnectionMetrics" ? deviceConnectionMetrics.value : key === "exceptionStats" ? exceptionStats.value : key === "cacheMetrics" ? cacheMetrics.value : runtimeStatus.value;
      known = Boolean(diagnosticSources.value[key].lastSuccessAt) && hasDiagnosticNumber(value, fields);
      sourceText = diagnosticSourceStamp(diagnosticSources.value[key]);
      sourceWarning = diagnosticSources.value[key].failed || !diagnosticSources.value[key].lastSuccessAt;
    }
    return { ...card, value: known ? valueText : unknownText, sourceText, sourceWarning: sourceWarning || !known };
  });
});
const diagnosticBaseRows = computed(() => buildDiagnosticRows({
  appInitialized: appStore.initialized,
  systemStatusText: systemStatusText.value,
  resourceSummary: resourceSummary.value,
  runtimeStatus: runtimeStatus.value,
  cacheMetrics: cacheMetrics.value,
  deviceConnectionMetrics: deviceConnectionMetrics.value,
  performanceDetail: performanceDetail.value,
  storageMetrics: storageMetrics.value,
  exceptionStats: exceptionStats.value,
  reportMetrics: reportMetrics.value,
  pipelineMetrics: pipelineMetrics.value,
  devices: inventoryVerified.value ? deviceStore.devices : [],
  onlineCount: inventoryVerified.value ? deviceStore.onlineCount : 0
}));
const diagnosticRows = computed(() => buildDisplayDiagnosticRows({
  rows: diagnosticBaseRows.value,
  sources: diagnosticSources.value,
  resourceSummary: resourceSummary.value,
  values: {
    runtimeStatus: runtimeStatus.value, systemResource: systemResource.value, reportMetrics: reportMetrics.value,
    configSummary: configSummary.value, cacheMetrics: cacheMetrics.value, deviceConnectionMetrics: deviceConnectionMetrics.value,
    collectorPerformance: collectorPerformance.value, exceptionStats: exceptionStats.value, storageMetrics: storageMetrics.value,
    performanceDetail: performanceDetail.value, pipelineMetrics: pipelineMetrics.value
  }
}));
const diagnosticRiskCounts = computed(() => ({
  abnormal: diagnosticRows.value.filter((row) => row.status === "异常").length,
  warning: diagnosticRows.value.filter((row) => row.status === "警告").length,
  unknown: diagnosticRows.value.filter((row) => row.status === "未知").length,
  normal: diagnosticRows.value.filter((row) => row.status === "正常" || row.status === "未启用").length
}));
const priorityRow = computed(() => diagnosticRows.value.find((row) => row.status !== "正常" && row.status !== "未启用"));
function diagnosticRowSourceNames(keys: DiagnosticSourceKey[]): string {
  return keys.map((key) => diagnosticSources.value[key].label).join("、");
}
const lastRefreshText = computed(() => lastRefresh.value ? `${loading.value ? '上轮' : '本轮'}诊断结束 ${stamp(lastRefresh.value.getTime())}` : loading.value ? "本轮尚未结束" : "尚未运行");
const diagnosticDeviceContextText = computed(() => {
  if (inventoryVerified.value && deviceStore.lastUpdatedAt > 0) {
    const prefix = deviceStore.error ? "上次已加载：" : "设备上下文：";
    return `${prefix}${deviceStore.devices.length} 台设备，${hasKnownInventoryCount("pointCount") ? `${deviceStore.totalPointCount} 个点位` : "点位数量未知"}`;
  }
  return deviceStore.loading ? "设备上下文加载中" : "设备上下文未知";
});

function focusDiagnosticRow(id: string) {
  const row = document.getElementById(id);
  row?.scrollIntoView({ block: "nearest", inline: "nearest" });
  row?.focus({ preventScroll: true });
}

function hasKnownInventoryCount(key: "deviceCount" | "pointCount"): boolean {
  if (inventoryVerified.value && deviceStore.lastUpdatedAt > 0) {
    if (key === "deviceCount") return true;
    return knownInventoryPointCount(deviceStore.devices) !== null;
  }
  if (!diagnosticSources.value.configSummary.lastSuccessAt) return false;
  const summary = configSummary.value;
  if (!summary || typeof summary !== "object" || !("cacheStats" in summary)) return false;
  const stats = summary.cacheStats;
  if (!stats || typeof stats !== "object") return false;
  const value = key === "deviceCount" ? ("deviceCount" in stats ? stats.deviceCount : null) : ("pointCount" in stats ? stats.pointCount : null);
  return diagnosticNumber(value) !== null;
}

async function loadDiagnostic() {
  if (!canRead.value || loading.value || packageBusy.value) return;
  const version = ++diagnosticVersion;
  loading.value = true;
  // 完整诊断自带运行快照。清单刷新后不重挂载会自行查询的运行面板。
  runtimeSelection.value = null;
  catalogRead.value = "loading";
  error.value = "";
  partialWarning.value = "";
  const failures: string[] = [];
  try {
    const requests: Array<{ key: DiagnosticSnapshotKey; label: string; run: () => Promise<unknown> }> = [
      { key: "runtimeStatus", label: "运行状态", run: getRuntimeStatus },
      { key: "systemResource", label: "系统资源", run: getSystemResources },
      { key: "reportMetrics", label: "云端上报", run: getCloudReportMetrics },
      { key: "configSummary", label: "配置摘要", run: getConfigSummary },
      { key: "cacheMetrics", label: "缓存服务", run: getCacheMetrics },
      { key: "deviceConnectionMetrics", label: "设备连接", run: getDeviceConnectionMetrics },
      { key: "collectorPerformance", label: "采集性能", run: getCollectorPerformance },
      { key: "exceptionStats", label: "异常统计", run: getExceptionStats },
      { key: "storageMetrics", label: "历史存储", run: getStorageMetrics },
      { key: "performanceDetail", label: "性能详情", run: getPerformanceDetail },
      { key: "pipelineMetrics", label: "管线背压", run: getPipelineBackpressure }
    ];

    const catalog = deviceStore.refresh().then(() => {
      if (version === diagnosticVersion) catalogRead.value = "ready";
    }, (reason: unknown) => {
      if (version === diagnosticVersion) catalogRead.value = "failed";
      throw reason;
    });
    // 各来源独立记录接收时刻；统一核实本轮归属后再提交，不用最慢来源的结束时间替代。
    const metrics = requests.map(async request => {
      diagnosticSources.value[request.key].lastAttemptAt = Date.now();
      const snapshot = await request.run();
      return { snapshot, receivedAt: Date.now() };
    });
    const [deviceResult, ...metricResults] = await Promise.allSettled([catalog, ...metrics] as const);
    if (version !== diagnosticVersion) return;

    if (deviceResult.status === "rejected" || deviceStore.error) {
      failures.push("设备列表");
    }
    metricResults.forEach((result, index) => {
      const request = requests[index];
      if (result.status === "fulfilled") {
        applyDiagnosticValue(request.key, result.value.snapshot);
        diagnosticSources.value[request.key].lastSuccessAt = result.value.receivedAt;
        diagnosticSources.value[request.key].failed = false;
        return;
      }
      diagnosticSources.value[request.key].failed = true;
      failures.push(request.label);
    });
    diagnosticRaw.value = buildCurrentDiagnosticRaw();
    lastRefresh.value = new Date();
    if (failures.length) {
      partialWarning.value = buildDiagnosticPartialWarning(failures);
    }
    if (metricResults.every((result) => result.status === "rejected") && deviceStore.error) {
      error.value = "诊断读取失败，请检查接口访问权限或连接";
    }
  } finally {
    if (version === diagnosticVersion) loading.value = false;
  }
}

async function runDiagnostic() {
  await loadDiagnostic();
}

function buildCurrentDiagnosticRaw(): Record<string, unknown> {
  return buildDiagnosticRaw({
    runtimeStatus: runtimeStatus.value,
    systemResource: systemResource.value,
    deviceConnectionMetrics: deviceConnectionMetrics.value,
    cacheMetrics: cacheMetrics.value,
    collectorPerformance: collectorPerformance.value,
    performanceDetail: performanceDetail.value,
    exceptionStats: exceptionStats.value,
    storageMetrics: storageMetrics.value,
    reportMetrics: reportMetrics.value,
    pipelineMetrics: pipelineMetrics.value,
    configSummary: configSummary.value
  });
}

function applyDiagnosticValue(key: DiagnosticSnapshotKey, value: unknown) {
  const setters: Record<DiagnosticSnapshotKey, (nextValue: unknown) => void> = {
    runtimeStatus: (nextValue) => { runtimeStatus.value = nextValue; },
    systemResource: (nextValue) => { systemResource.value = nextValue; },
    reportMetrics: (nextValue) => { reportMetrics.value = nextValue; },
    configSummary: (nextValue) => { configSummary.value = nextValue; },
    cacheMetrics: (nextValue) => { cacheMetrics.value = nextValue; },
    deviceConnectionMetrics: (nextValue) => { deviceConnectionMetrics.value = nextValue; },
    collectorPerformance: (nextValue) => { collectorPerformance.value = nextValue; },
    exceptionStats: (nextValue) => { exceptionStats.value = nextValue; },
    storageMetrics: (nextValue) => { storageMetrics.value = nextValue; },
    performanceDetail: (nextValue) => { performanceDetail.value = nextValue; },
    pipelineMetrics: (nextValue) => { pipelineMetrics.value = nextValue; }
  };
  setters[key](value);
}

function selectDevice(deviceId: string) {
  if (deviceId) {
    deviceStore.selectDevice(deviceId);
  }
}

async function checkTarget() {
  const id = target.value.device?.normalizedId;
  if (!canRead.value || !id || checkingTarget.value) return;
  const version = contextVersion;
  checkingTarget.value = true;
  targetCheck.value = "";
  const [snapshot, flag] = await Promise.allSettled([deviceStore.refreshRuntime(id), isDeviceRunning(id)]);
  if (version !== contextVersion) return;
  const snapshotNote = snapshot.status === "rejected" || snapshot.value ? "运行快照读取失败；" : "";
  const flagNote = flag.status === "rejected" ? "运行标记读取失败，是否运行未知" : flag.value ? "正在运行" : "未运行";
  targetCheck.value = `${id}：${snapshotNote}${flagNote}`;
  checkingTarget.value = false;
}

function prettyJson(value: unknown): string {
  return JSON.stringify(hasDiagnosticData(value) ? value : buildCurrentDiagnosticRaw(), null, 2);
}

function invalidateTarget() {
  contextVersion++;
  checkingTarget.value = false;
  targetCheck.value = "";
}

watch([explicitTarget, () => route.query.deviceId, () => explicitTarget.value ? target.value.device?.normalizedId : deviceStore.selectedDeviceId], invalidateTarget, { flush: "sync" });
watch(explicitTarget, () => { runtimeSelection.value = null; }, { flush: "sync" });
// 子面板挂载会主动刷新清单；加载期间不能移除它，否则就绪后会重新挂载并反复请求。
watch(() => deviceStore.catalogState, state => {
  if (state === "failed") runtimeSelection.value = null;
}, { flush: "sync" });
watch([() => appStore.serverUrl, () => appStore.hasCredential, () => appStore.sessionEpoch, () => appStore.sessionChanges,
  () => access.generation], () => {
  if (!appStore.initialized) return;
  diagnosticVersion++;
  runtimeSelection.value = null;
  observationRequested.value = false;
  catalogRead.value = "failed";
  loading.value = false;
  diagnosticSources.value = createDiagnosticSources();
  for (const key of Object.keys(diagnosticSources.value) as DiagnosticSnapshotKey[]) applyDiagnosticValue(key, {});
  diagnosticRaw.value = {};
  lastRefresh.value = null;
  partialWarning.value = "";
  error.value = "授权或服务已变化，请重新运行诊断。";
  invalidateTarget();
}, { flush: "sync" });
onBeforeUnmount(() => {
  diagnosticVersion++;
  invalidateTarget();
});

// 仅首轮取得查看权限后自动诊断；备份预检或重新授权不自动重复拉取全部来源。
let initialRunPending = true;
watch(canRead, allowed => {
  if (!allowed || !initialRunPending) return;
  initialRunPending = false;
  void runDiagnostic();
}, { immediate: true });
</script>

<style scoped src="@/features/diagnostic/styles/diagnostic-view.css"></style>

<style scoped>
.diagnostic-evidence {
  padding: 14px 18px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}

.diagnostic-evidence summary {
  cursor: pointer;
  font-weight: 600;
}

.diagnostic-evidence > details > summary {
  line-height: 2;
}

.evidence-tools label,
.evidence-tools select {
  min-width: 0;
  max-width: 100%;
}

.evidence-tools select {
  min-height: var(--app-control-height);
  padding-inline: 8px;
  border: 1px solid var(--app-color-border);
  border-radius: var(--app-radius-md);
  background: var(--app-control-bg);
  color: var(--app-color-text-primary);
  font: inherit;
}

.evidence-tools,
.evidence-tools label {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.evidence-tools {
  margin-block: 8px;
}

.evidence-row,
.package-preview,
.capacity-section {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--app-color-border);
}

.evidence-row {
  display: grid;
  grid-template-columns: minmax(165px, 1fr) minmax(0, 2fr) minmax(0, 2fr);
  gap: 12px;
  align-items: center;
  font-variant-numeric: tabular-nums;
}

.evidence-alert {
  color: var(--app-color-danger);
}

@media (max-width: 1000px) {
  .evidence-row {
    grid-template-columns: minmax(0, 1fr);
    gap: 4px;
  }
}
</style>
