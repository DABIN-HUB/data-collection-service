import { buildActionExecutionTarget, summarizePayload, type ActionExecutionTarget } from "@/features/action/utils/action-result-context";
import type {
  BatchPointWriteFieldResponse, ControlOutcome, ControlPreview, ControlResultResponse, DeviceCommandRequest,
  PointWriteRequest, PointWriteResultResponse
} from "@/types/control";

export type ControlDataType = "NUMBER" | "BOOLEAN";
export type ControlActionKind = "single-write" | "batch-write" | "command";

export interface ControlJsonParseResult<T = unknown> {
  payload: T;
}

export function parseControlValue(rawValue: string, dataType: string): unknown {
  const text = rawValue.trim();
  if (dataType === "BOOLEAN") {
    if (text === "true" || text === "1" || text === "是") return true;
    if (text === "false" || text === "0" || text === "否") return false;
    throw new Error("布尔值请填写 true 或 false");
  }
  if (!text || text.length > 64) throw new Error("请填写有效数值");
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    throw new Error("请填写有效数值");
  }
  if (typeof value !== "number" || !Number.isFinite(value) || (Number.isInteger(value) && !Number.isSafeInteger(value))
    || decimalKey(text) !== decimalKey(String(value))) throw new Error("数值超出安全范围或存在精度损失");
  return value;
}

// 比较十进制有效数字和小数位移，防止浏览器将过小的输入改写为 0 或舍入到另一目标值。
function decimalKey(text: string): string {
  const [mantissa, exponent] = text.toLowerCase().split("e");
  const [whole, fraction = ""] = mantissa.replace(/^-/, "").split(".");
  const digits = (whole + fraction).replace(/^0+/, "");
  if (!digits) return "0";
  const trimmed = digits.replace(/0+$/, "");
  const power = Number(exponent ?? 0) - fraction.length + digits.length - trimmed.length;
  return `${text.startsWith("-") ? "-" : ""}${trimmed}e${power}`;
}

export function buildSinglePointControlPayload(rawValue: string, dataType: string): PointWriteRequest {
  return {
    value: parseControlValue(rawValue, dataType)
  };
}

export function buildControlActionTarget(input: {
  deviceId: string;
  action: ControlActionKind;
  pointRef?: string;
  payload?: unknown;
  submittedAt?: number;
}): ActionExecutionTarget {
  return buildActionExecutionTarget({
    target: input.deviceId,
    deviceId: input.deviceId,
    action: input.action,
    pointRef: input.pointRef,
    payloadSummary: input.payload === undefined ? undefined : summarizePayload(input.payload),
    submittedAt: input.submittedAt
  });
}

export function buildBatchControlTemplate(): PointWriteRequest {
  return {
    values: {}
  };
}

export function buildCommandTemplate(): DeviceCommandRequest {
  return {
    command: "DIAGNOSTIC",
    params: {}
  };
}

export function parseControlJson<T = unknown>(text: string, label: string): T {
  if (!text.trim() || text.length > 16384) throw new Error(`${label} 不能为空或超过 16 KB`);
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new Error(`${label} 格式错误`);
  }
}

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** 只允许一个扁平映射；避免 JSON.parse 静默覆盖重复点位，格式化也走相同校验。 */
export function parseBatchControl(text: string): PointWriteRequest {
  const body = parseControlJson(text, "批量写入内容");
  if (!record(body) || Object.keys(body).length !== 1 || !record(body.values)) throw new Error("请仅提供 values 点位映射");
  const entries = Object.entries(body.values);
  if (!entries.length || entries.length > 16) throw new Error("请填写 1 至 16 个点位 ID");
  const keys = text.match(/"(?:[^"\\]|\\.)*"\s*:/g);
  const tokens = text.replace(/"(?:[^"\\]|\\.)*"/g, "");
  for (const number of tokens.match(/-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g) ?? []) {
    parseControlValue(number, "NUMBER");
  }
  if (keys?.length !== entries.length + 1) throw new Error("不能重复填写同一字段或点位 ID");
  for (const [id, value] of entries) {
    if (!id || id.trim() !== id || id.length > 128) throw new Error("请填写准确的点位 ID");
    if (typeof value !== "boolean" && (typeof value !== "number" || !Number.isFinite(value)
      || (Number.isInteger(value) && !Number.isSafeInteger(value)))) throw new Error("写入值必须是安全数值或布尔值");
  }
  return { values: body.values };
}

export function parseControlCommand(text: string): DeviceCommandRequest {
  const body = parseControlJson(text, "命令");
  if (!record(body) || body.command !== "DIAGNOSTIC" || !record(body.params) || Object.keys(body.params).length
    || Object.keys(body).length !== 2 || text.match(/"(?:[^"\\]|\\.)*"\s*:/g)?.length !== 2) {
    throw new Error("仅支持无自定义参数的连接诊断，请使用命令模板");
  }
  return buildCommandTemplate();
}

export function formatControlJson(value: unknown): string {
  return JSON.stringify(value, null, 2);
}

type PreviewPoint = ControlPreview["points"][number];

function matchesReadback(point: PreviewPoint, actual: unknown): boolean {
  const expected = point.requestedValue;
  if (typeof expected === "boolean") return actual === expected || actual === Number(expected);
  if (typeof actual !== "number") return false;
  return point.dataType === "FLOAT" || point.dataType === "FLOAT32"
    ? Math.fround(actual) === Math.fround(expected) : actual === expected;
}

function matchesField(field: BatchPointWriteFieldResponse | PointWriteResultResponse, point: PreviewPoint): boolean {
  if (!field || field.pointId !== point.pointId || field.value !== point.requestedValue
    || typeof field.readbackAttempted !== "boolean") return false;
  const { outcome, readbackAttempted, readbackValue } = field;
  const ok = outcome === "MATCHED" || outcome === "ACKNOWLEDGED";
  if (field.success !== ok || (ok && field.error != null)) return false;
  switch (outcome) {
    case "MATCHED":
    case "MISMATCH":
      return point.readback && readbackAttempted && (Number.isFinite(readbackValue) || typeof readbackValue === "boolean")
        && matchesReadback(point, readbackValue) === (outcome === "MATCHED");
    case "READBACK_UNKNOWN": return point.readback && readbackValue == null;
    case "ACKNOWLEDGED": return !point.readback && !readbackAttempted && readbackValue == null;
    case "UNKNOWN":
    case "REJECTED":
    case "FAILED": return !readbackAttempted && readbackValue == null;
    default: return false;
  }
}

/** 汇总不能覆盖逐项证据，也不能把不同动作的合法状态混用。 */
export function matchesReceipt(result: ControlResultResponse, preview: ControlPreview): boolean {
  if (result?.deviceId !== preview.deviceId || result.operationId !== preview.operationId) return false;
  const { outcome } = result;
  if (preview.action === "COMMAND") {
    return "command" in result && result.command === preview.command && result.params?.slaveId === preview.unitId
      && ["COMPLETED", "FAILED", "UNKNOWN", "REJECTED"].includes(outcome);
  }
  if (preview.action === "SINGLE") {
    const point = preview.points[0];
    return "pointId" in result && result.requestedValue === point.requestedValue && matchesField(result, point)
      && result.accepted === (outcome !== "REJECTED")
      && (outcome === "UNKNOWN" ? result.writeSuccess == null : result.writeSuccess === !["REJECTED", "FAILED"].includes(outcome))
      && (outcome === "MATCHED" || outcome === "MISMATCH" ? result.readbackSuccess === (outcome === "MATCHED")
        : result.readbackSuccess == null);
  }
  if (!("fields" in result) || !record(result.fields) || result.total !== preview.points.length
    || result.mapped !== result.total || Object.keys(result.fields).length !== result.total) return false;
  const states = new Set<ControlOutcome>();
  let successful = 0;
  let stopped = false;
  for (const point of preview.points) {
    const field = result.fields[point.pointId];
    if (!Object.hasOwn(result.fields, point.pointId) || field?.mapped !== true || !matchesField(field, point)
      || (stopped && field.outcome !== "REJECTED")) return false;
    states.add(field.outcome);
    if (field.success) successful++;
    stopped = !field.success && field.outcome !== "FAILED";
  }
  if (result.success !== successful) return false;
  if (states.has("UNKNOWN")) return outcome === "UNKNOWN";
  if (states.has("READBACK_UNKNOWN")) return outcome === "READBACK_UNKNOWN";
  if (states.size === 1) return states.has(outcome);
  return outcome === (successful === result.total ? "ACKNOWLEDGED" : "PARTIAL");
}
