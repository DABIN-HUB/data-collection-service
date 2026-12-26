<template>
  <section class="acceptance" aria-label="持续接入验收">
    <div class="line">
      <strong>接入验收 · {{ deviceId }}</strong>
      <span>只读检查，不保存、不启停设备。离开面板将清除本次记录。</span>
      <el-button v-if="!writable" :loading="access.loading" @click="refresh">核对权限</el-button>
    </div>
    <p v-if="!writable" role="status">{{ notice }}</p>
    <template v-else>
      <p v-if="receipt">保存凭证：持久修订 {{ receipt.persistedRevision }} · 配置版本 {{ receipt.configVersion }} · {{ startLabels[receipt.startStatus] }}</p>
      <p v-if="operation">启动操作 {{ operation.operationId }} · {{ localTime(operation.acceptedAt) }} · 回执代次 {{ operation.runtime?.generation ?? '未知' }}</p>
      <p v-else-if="receipt?.startOperation">保存后启动 {{ receipt.startOperation.operationId }} · {{ localTime(receipt.startOperation.acceptedAt) }}</p>
      <p v-else>无新启动凭证，仅查阅当前状态，不认定本次接入通过。请核对原始启动回执，不要重复启动。</p>
      <div class="line">
        <label>稳定窗（秒） <el-input-number v-model="seconds" :min="5" :max="900" :disabled="watching || busy" /></label>
        <label>正常点下限（%） <el-input-number v-model="percent" :min="1" :max="100" :disabled="watching || busy" /></label>
        <el-checkbox v-model="manual" :disabled="watching || busy">关键点须人工确认</el-checkbox>
      </div>
      <div class="line">
        <el-button :loading="busy" :disabled="watching" @click="inspect()">{{ snapshot ? '重新检查' : '读取当前设备' }}</el-button>
        <el-button v-if="!watching" type="primary" :disabled="busy || !validSettings" @click="begin">开始只读观察</el-button>
        <el-button v-else @click="stop('已停止观察，未停止设备。')">结束观察</el-button>
        <span>每轮结束后等 5 秒 · 观察窗外最多再等 120 秒</span>
        <el-button link type="primary" @click="diagnose">运行诊断</el-button>
      </div>
      <p v-if="message" role="status">{{ message }}</p>
      <details v-if="expiredChecks.length" class="warning">
        <summary>上一轮有 {{ expiredChecks.length }} 项核对已失效，不计入本轮</summary>
        <p v-for="old in expiredChecks" :key="old.pointId">修订 {{ old.revision }} · {{ old.pointId }} · 原结论{{ old.passed ? '一致' : '不一致' }} · {{ old.actor }} · {{ localTime(old.confirmedAt) }}</p>
      </details>
      <p v-if="error || navigationError" role="alert" class="warning">{{ error || navigationError }}</p>
      <template v-if="snapshot && result">
        <div class="summary" role="status">
          <strong :class="{ warning: result.verdict !== '通过' }">{{ result.verdict }} · {{ result.reason }}</strong>
          <span>应采 {{ result.expected }} · 正常 {{ result.good }} · 失败 {{ result.failed }} · 等待事件 {{ result.waiting }} · 未评估 {{ result.unknown }}</span>
          <span>连续达线 {{ elapsed }} / {{ seconds }} 秒 · {{ rounds }} 轮 · 关键点 {{ critical.size }} · 已核 {{ checks.size }}</span>
        </div>
        <p>{{ snapshot.scope.path }} · {{ snapshot.protocol }} · 修订 {{ snapshot.revision }} / 版本 {{ snapshot.version }} / 代次 {{ snapshot.runtime.generation }} · 快照 {{ localTime(snapshot.at) }}</p>
        <p>连接 {{ snapshot.runtime.connected ? '已建立' : '未建立' }} · 协议 {{ protocolLabels[snapshot.runtime.protocol ?? ''] ?? '未知' }} · 本代首采 {{ localTime(snapshot.diagnostics?.evidence.first?.sampleAt) }} · 最近有效 {{ localTime(snapshot.diagnostics?.evidence.latest?.sampleAt) }}</p>
        <p v-if="snapshot.diagnostics?.evidence.first">首采点位 {{ snapshot.diagnostics.evidence.first.pointId }} · 流水线接收 {{ localTime(snapshot.diagnostics.evidence.first.pipelineReceivedAt) }} · 核心提交 {{ localTime(snapshot.diagnostics.evidence.first.committedAt) }}。{{ snapshot.diagnostics.evidence.first.timeNote }}</p>
        <p v-if="snapshot.diagnostics?.evidence.clockIssue" class="warning">采集时间异常：{{ snapshot.diagnostics.evidence.clockIssue }}，请核对时间来源和时钟。</p>
        <div class="line">
          <el-input v-model="filter" clearable maxlength="128" aria-label="查找点位或地址" placeholder="查找点位或地址" />
          <el-checkbox v-model="exceptions">仅看异常与待核关键点</el-checkbox>
          <span>匹配 {{ filtered.length }} / {{ snapshot.rows.length }}，不改变验收分母</span>
        </div>
        <FieldCheckForm v-if="sample" :key="sample.pointId" :sample="sample" :actor="access.actorId" :disabled="busy" @confirm="inspect" @close="sample = undefined" />
        <div class="scroll" role="region" aria-label="应采点明细" tabindex="0">
          <table>
            <thead><tr><th>关键</th><th>点位 / 地址</th><th>工程值 / 质量分</th><th>核验结果</th><th>人工核对</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="row in visible" :key="row.pointId">
                <td><el-checkbox :aria-label="`关键点 ${row.pointId}`" :model-value="critical.has(row.pointId)" :disabled="watching || busy || row.state === '不适用'" @change="toggle(row.pointId)" /></td>
                <td>{{ row.pointId }}<br />{{ row.address }}</td>
                <td>{{ row.engineering || '不可核验' }} {{ row.unit }} / {{ row.quality ?? '未知' }}<br />{{ localTime(row.sampleAt) }}</td>
                <td :class="{ warning: row.state === '失败' }">{{ row.state }} · {{ row.reason }}</td>
                <td>{{ checkLabel(row.pointId) }}</td>
                <td>
                  <el-button link type="primary" :disabled="!row.usable || busy || result.verdict === '受阻'" @click="sample = row">核对</el-button>
                  <el-button link type="primary" @click="locate(row.pointId)">实时定位</el-button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <el-pagination v-model:current-page="page" :page-size="20" :total="filtered.length" layout="prev, pager, next" :pager-count="5" />
      </template>
      <DeviceDelivery :key="deviceId" :device-id="deviceId" :snapshot="snapshot" :result="result" :requirements="requirements" :checks="checks" :busy="busy || watching"
        :current="current" :operation="operation" :receipt="receipt" :elapsed="elapsed" :rounds="rounds" :recovery="recovery" />
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { pointLocation } from "@/router/point-navigation";
import { localTime } from "./field-check";
import { useDeviceAcceptance, type AcceptanceTarget } from "./use-device-acceptance";
import FieldCheckForm from "./FieldCheckForm.vue";
import DeviceDelivery from "./DeviceDelivery.vue";

const props = defineProps<AcceptanceTarget>();
const startLabels = { NOT_REQUESTED: "仅保存，未请求启动", ALREADY_RUNNING: "已经运行", ACCEPTED: "启动已受理",
  RESTART_PENDING: "待重启生效", STOP_SUPERSEDED: "已被停止操作替代", FAILED: "启动失败", UNKNOWN: "启动未确认" };
const protocolLabels: Record<string, string> = { STOPPED: "已停止", NEGOTIATING: "协商中", READY: "已就绪", ERROR: "异常" };
const { access, writable, refresh, notice, receipt, operation, snapshot, checks, expiredChecks, sample, manual, seconds, percent,
  critical, validSettings, requirements, current, result, error, message, watching, busy, elapsed, rounds, recovery,
  begin, stop, inspect, toggle } = useDeviceAcceptance(props);
const router = useRouter();
const page = ref(1);
const filter = ref("");
const exceptions = ref(false);
const navigationError = ref("");
const filtered = computed(() => (snapshot.value?.rows ?? []).filter(row => (!exceptions.value || row.state === "失败"
  || row.state === "未评估" || row.state === "等待事件" || checks.value.get(row.pointId)?.passed === false
  || (critical.value.has(row.pointId) && manual.value && !checks.value.get(row.pointId)?.passed))
  && `${row.pointId} ${row.address}`.toLowerCase().includes(filter.value.toLowerCase().trim())));
const visible = computed(() => filtered.value.slice((page.value - 1) * 20, page.value * 20));
watch([filter, exceptions], () => { page.value = 1; });
watch([() => props.deviceId, () => access.generation], () => {
  page.value = 1;
  filter.value = navigationError.value = "";
  exceptions.value = false;
});
function checkLabel(id: string) {
  const check = checks.value.get(id);
  return check ? `${check.passed ? "一致" : "不一致"} · ${check.actor} · ${localTime(check.confirmedAt)}` : "未核对";
}
function navigate(target: Parameters<typeof router.push>[0]) {
  const id = props.deviceId;
  if (!current(id)) return;
  void router.push(target).catch(() => { if (current(id)) navigationError.value = "打开页面失败，请重新定位。"; });
}
function locate(pointId: string) {
  const target = pointLocation("/realtime", { deviceId: props.deviceId, pointId });
  if (target) navigate(target);
}
function diagnose() { navigate({ path: "/diagnostic", query: { deviceId: props.deviceId } }); }
</script>

<style scoped src="./acceptance.css"></style>
