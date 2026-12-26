import { computed, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from "vue";
import type { LocalSaveOutcome } from "@/features/device/utils/local-save-outcome";
import { usePointAccess } from "@/features/point/utils/use-point-access";
import type { DeviceOperationResponse } from "@/types/device";
import { assess, observe, operationStatus, type Observation, type PointResult } from "./device-observation";
import { compareField, type FieldCheck } from "./field-check";
import { validId, verifyActor } from "./evidence";
import { reportCandidate } from "./report-scope";

export interface AcceptanceTarget {
  deviceId: string;
  isCurrent?: (id: string) => boolean;
  receipt?: LocalSaveOutcome | null;
  operation?: DeviceOperationResponse | null;
}

const intervalMs = 5000;
const maxGapMs = 15000;

export function useDeviceAcceptance(props: AcceptanceTarget) {
  const target = computed(() => validId(props.deviceId) && (!props.isCurrent || props.isCurrent(props.deviceId)));
  const { access, writable, refresh, notice } = usePointAccess(() => target.value);
  const snapshot = shallowRef<Observation>();
  const sample = shallowRef<PointResult>();
  const checks = shallowRef(new Map<string, FieldCheck>());
  // 变更后只留上一轮核对摘要，不携带手填值，不能再参与当前判定。
  const expiredChecks = shallowRef<Array<{ pointId: string; revision: number; actor: string; confirmedAt: number; passed: boolean }>>([]);
  const critical = ref(new Set<string>());
  const manual = ref(true);
  const seconds = ref(60);
  const percent = ref(100);
  const error = ref("");
  const message = ref("");
  const busy = ref(false);
  const watching = ref(false);
  const elapsed = ref(0);
  const waitingUpdate = ref(false);
  const rounds = ref(0);
  const recovery = ref<number>();
  let failureAt: number | undefined;
  let startedAt = 0;
  let baseline: Map<string, number> | undefined;
  let latestSamples: Map<string, number> | undefined;
  let stableSince: number | undefined;
  let lastTick: number | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let epoch = 0;
  const receipt = shallowRef<Readonly<LocalSaveOutcome>>();
  const operation = shallowRef<DeviceOperationResponse>();
  const requirements = computed(() => ({ seconds: seconds.value, percent: percent.value, manual: manual.value, critical: critical.value }));
  const validSettings = computed(() => Number.isInteger(seconds.value) && seconds.value >= 5 && seconds.value <= 900
    && Number.isInteger(percent.value) && percent.value >= 1 && percent.value <= 100);
  function issueFor(next: Observation) {
    if (!validSettings.value) return "请核对观察要求";
    if ((props.operation && !operation.value) || (props.receipt && !receipt.value)) return "回执设备与当前目标不一致";
    if (receipt.value && (receipt.value.persistedRevision !== next.revision || receipt.value.configVersion !== next.version)) return "保存凭证已被替代或待生效";
    return operationStatus(next, operation.value, receipt.value?.startOperation);
  }
  const result = computed(() => snapshot.value && assess(snapshot.value, requirements.value, checks.value,
    elapsed.value, issueFor(snapshot.value), waitingUpdate.value));
  const current = (id: string) => writable.value && props.deviceId === id && target.value;
  function stop(reason = "") {
    clearTimeout(timer);
    watching.value = false;
    busy.value = false;
    epoch++;
    if (reason) message.value = reason;
  }
  function resetWindow() {
    baseline = latestSamples = undefined;
    waitingUpdate.value = false;
    stableSince = lastTick = failureAt = undefined;
    recovery.value = undefined;
    elapsed.value = rounds.value = 0;
  }
  function reset() {
    stop();
    resetWindow();
    snapshot.value = sample.value = undefined;
    expiredChecks.value = [];
    checks.value = new Map();
    critical.value = new Set();
    message.value = error.value = "";
  }
  watch([() => props.deviceId, () => props.receipt, () => props.operation, () => access.generation, writable], () => {
    reset();
    operation.value = undefined;
    receipt.value = undefined;
    if (!writable.value) return;
    if (props.receipt?.deviceId === props.deviceId) receipt.value = Object.freeze({ ...props.receipt,
      startOperation: props.receipt.startOperation && Object.freeze({ ...props.receipt.startOperation }) });
    if (props.operation?.deviceId === props.deviceId) operation.value = Object.freeze({ ...props.operation,
      runtime: props.operation.runtime && { ...props.operation.runtime } });
  }, { immediate: true, deep: true, flush: "sync" });
  watch([seconds, percent, manual, critical], () => {
    if (watching.value) stop("观察条件变化，请重新开始。");
    resetWindow();
  }, { deep: true, flush: "sync" });
  onBeforeUnmount(reset);
  onDeactivated(reset);

  function measure(next: Observation) {
    const now = performance.now();
    const state = assess(next, requirements.value, checks.value, elapsed.value, issueFor(next));
    if (lastTick != null && now - lastTick > maxGapMs) {
      stableSince = failureAt = undefined;
      message.value = "两次观测间隔过长，稳定时间已重计。";
    }
    lastTick = now;
    rounds.value++;
    if (!state.eligible) {
      stableSince = undefined;
      baseline = latestSamples = undefined;
    } else {
      const polling = next.rows.filter(row => !row.event && row.state === "正常");
      const previous = latestSamples;
      latestSamples = new Map(polling.map(row => [row.pointId, row.sampleAt ?? 0]));
      // 达标比例可以低于 100%。轮询点轮换、恢复或时间回退后不能沿用另一批点的稳定时长。
      if (stableSince == null || !previous || previous.size !== polling.length
        || polling.some(row => !previous.has(row.pointId) || (row.sampleAt ?? 0) < (previous.get(row.pointId) ?? 0))) {
        stableSince = now;
        baseline = latestSamples;
      }
    }
    elapsed.value = stableSince == null ? 0 : Math.floor((now - stableSince) / 1000);
    // 两次看到同一条轮询缓存不证明持续接入。事件点无变化则无需制造新样本。
    waitingUpdate.value = !!baseline && elapsed.value >= seconds.value && next.rows.some(row => !row.event && row.state === "正常"
      && (row.sampleAt ?? 0) <= (baseline?.get(row.pointId) ?? 0));
    if (state.failed || next.runtime.reconnecting || next.runtime.connected === false) failureAt ??= now;
    else if (failureAt != null && state.good > 0 && state.good === state.expected) {
      recovery.value = Math.round(now - failureAt);
      failureAt = undefined;
    }
    if (!waitingUpdate.value && elapsed.value >= seconds.value) stop("已达到设定观察窗。仅代表采样时刻，不证明全程无中断。");
    else if (now - startedAt >= (seconds.value + 120) * 1000) stop("观察超时，可继续只读检查，不会重发启动或保存。");
    else timer = setTimeout(() => { void inspect(); }, intervalMs);
  }

  async function inspect(check?: FieldCheck) {
    const id = props.deviceId;
    if (!current(id) || busy.value) return;
    clearTimeout(timer);
    const turn = ++epoch;
    const owns = () => turn === epoch && current(id);
    const previous = snapshot.value;
    const actor = access.actorId;
    busy.value = true;
    error.value = "";
    try {
      if (check) await verifyActor(actor, owns);
      const candidateBuild = await reportCandidate();
      if (!owns()) return;
      const next = { ...await observe(id, owns), candidateBuild };
      if (!owns()) return;
      const replaced = previous && (previous.binding !== next.binding || previous.candidateBuild !== next.candidateBuild);
      if (replaced) {
        if (checks.value.size) expiredChecks.value = Array.from(checks.value, ([pointId, item]) => ({
          pointId, revision: previous.revision, actor: item.actor, confirmedAt: item.confirmedAt, passed: item.passed
        }));
        checks.value = new Map();
        sample.value = undefined;
        critical.value = new Set();
        resetWindow();
        stop("项目、候选、配置、进程或运行代次已变化，原观察及现场确认失效。请重新选择关键点。");
      } else if (check) {
        const row = next.rows.find(row => row.pointId === check.sample.pointId);
        const owner = check.sample.owner;
        if (!owner || owner.deviceId !== id || owner.revision !== next.revision || owner.version !== next.version
          || owner.runtimeId !== next.runtimeId || owner.generation !== next.runtime.generation
          || !row?.sampleAt || !check.sample.sampleAt || row.sampleAt < check.sample.sampleAt
          || (row.sampleAt === check.sample.sampleAt && (row.engineering !== check.sample.engineering
            || row.raw !== check.sample.raw || row.quality !== check.sample.quality))) throw new Error();
        if (check.sample !== sample.value || check.actor !== actor || !row?.usable || issueFor(next)
          || compareField(check.sample, check).passed !== check.passed) throw new Error();
        checks.value = new Map(checks.value).set(row.pointId, check);
        sample.value = undefined;
        stableSince = undefined;
        baseline = latestSamples = undefined;
        waitingUpdate.value = false;
        elapsed.value = 0;
      }
      snapshot.value = next;
      if (!watching.value) {
        if (!replaced && !check) resetWindow();
        return;
      }
      if (next.status === "已停止" || (!next.status && issueFor(next))) stop("已停止跟踪原操作，请核对运行状态及保存凭证。");
      else measure(next);
    } catch {
      if (!owns()) return;
      reset();
      error.value = "核验受阻：请检查本地项目归属、权限、配置和运行代次后重新检查。原确认已撤销。";
    } finally {
      if (epoch === turn) busy.value = false;
    }
  }
  function begin() {
    if (!current(props.deviceId) || !validSettings.value || watching.value || busy.value) return;
    message.value = "";
    resetWindow();
    startedAt = performance.now();
    watching.value = true;
    void inspect();
  }
  function toggle(id: string) {
    if (critical.value.has(id)) critical.value.delete(id);
    else critical.value.add(id);
  }
  return { access, writable, refresh, notice, receipt, operation, snapshot, checks, expiredChecks, sample, manual, seconds, percent,
    critical, validSettings, requirements, current, result, error, message, watching, busy, elapsed, rounds, recovery,
    begin, stop, inspect, toggle };
}
