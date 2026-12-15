import type { DataPoint } from "@/types/point";
import type { ProtocolFieldConfig } from "@/types/protocol";
import { previewAlarmRules } from "@/features/alarm/utils/alarm-rule-preview";
import { getPointExtraValue, parseJsonTextarea } from "./point-editor-utils";

export type PointJsonField = "additionalConfig" | "alarmRule";
export interface PointJsonText {
  pointId: string;
  additionalConfig: string;
  alarmRule: string;
}
export interface PointJsonIssue {
  index: number;
  field: PointJsonField;
  message: string;
}

function object(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** 原文不得经过容错解析再呈现，特别是服务端已有的非法规则。 */
export function pointJsonText(point: DataPoint): PointJsonText {
  const rule: unknown = point.alarmRule;
  return {
    pointId: point.pointId ?? "",
    additionalConfig: JSON.stringify(point.additionalConfig ?? {}, null, 2),
    alarmRule: typeof rule === "string" ? rule : JSON.stringify(rule ?? [], null, 2)
  };
}

function checkNumbers(value: unknown) {
  if (typeof value === "number" && (!Number.isFinite(value) || (Number.isInteger(value) && !Number.isSafeInteger(value)))) {
    throw new Error("数值超出安全范围");
  }
  if (value && typeof value === "object") Object.values(value).forEach(checkNumbers);
}

function validateExtra(value: unknown, fields: ProtocolFieldConfig[]): asserts value is Record<string, unknown> {
  if (!object(value)) throw new Error("应为 JSON 对象");
  checkNumbers(value);
  for (const key of ["reportEnabled", "eventEnabled", "streamEnabled", "historyEnabled"]) {
    if (value[key] != null && typeof value[key] !== "boolean") throw new Error(`${key} 应为布尔值`);
  }
  if (value.reportField != null && typeof value.reportField !== "string") throw new Error("上报字段应为文本");
  if (value.changeThreshold != null && (!Number.isFinite(value.changeThreshold) || Number(value.changeThreshold) < 0)) {
    throw new Error("变化阈值应为非负数");
  }
  for (const key of ["changeMinIntervalMs", "eventMinIntervalMs"]) {
    if (value[key] != null && (!Number.isSafeInteger(value[key]) || Number(value[key]) < 0)) throw new Error(`${key} 应为非负整数`);
  }
  for (const field of fields) {
    const name = field.name.replace(/^additionalConfig\./, "");
    const label = field.label || name;
    const item = getPointExtraValue({ additionalConfig: value }, name);
    if (item == null || (typeof item === "string" && !item.trim())) {
      if (field.required && !field.defaultValue?.trim()) throw new Error(`${label} 不能为空`);
      continue;
    }
    if ((field.type === "integer" && !Number.isSafeInteger(item)) || (field.type === "number" && !Number.isFinite(item))
      || (field.type === "boolean" && typeof item !== "boolean") || (field.type === "object" && !object(item))
      || (["string", "text", "textarea"].includes(field.type ?? "") && typeof item !== "string")) {
      throw new Error(`${label} 类型错误`);
    }
    if (field.options?.length && !field.options.includes(String(item))) throw new Error(`${label} 不在允许的选项中`);
  }
}

/** 读取端 DataPoint.getAlarmRule 按数组解析，空白代表无规则，不能用空对象代替。 */
function rulesOf(value: unknown): unknown {
  return typeof value === "string" ? parseJsonTextarea<unknown>(value, []) : value ?? [];
}

function validateRules(value: unknown, enabled: boolean): asserts value is Record<string, unknown>[] {
  if (!Array.isArray(value)) throw new Error("应为告警规则对象数组");
  checkNumbers(value);
  const preview = previewAlarmRules(value, enabled);
  if (!preview.valid) throw new Error(preview.errors[0]);
  value.forEach((rule: unknown, index) => {
    const label = `第 ${index + 1} 条规则`;
    if (!object(rule) || !Object.keys(rule).length) throw new Error(`${label} 应为非空对象`);
    for (const key of ["ruleId", "ruleName", "description"]) {
      if (rule[key] != null && typeof rule[key] !== "string") throw new Error(`${label} ${key} 应为文本`);
    }
    if (rule.enabled != null && typeof rule.enabled !== "boolean") throw new Error(`${label} 启用状态应为布尔值`);
    if (rule.additionalConfig != null && !object(rule.additionalConfig)) throw new Error(`${label} 扩展应为对象`);
    if (rule.level != null && (typeof rule.level !== "string" || !["INFO", "WARNING", "ERROR", "CRITICAL"].includes(rule.level))) {
      throw new Error(`${label} 告警级别无效`);
    }
    const required = enabled && rule.enabled !== false;
    if ((required || rule.operator != null) && (typeof rule.operator !== "string" || ![">", ">=", "<", "<=", "==", "!="].includes(rule.operator))) {
      throw new Error(`${label} 运算符缺失或无效`);
    }
    if ((required || rule.threshold != null) && !Number.isFinite(rule.threshold)) throw new Error(`${label} 阈值应为数字`);
    if (rule.duration != null && (!Number.isSafeInteger(rule.duration) || Number(rule.duration) < 0 || Number(rule.duration) > 2147483647)) {
      throw new Error(`${label} 持续时间应为非负整数秒`);
    }
  });
}

/** 只构造候选值；任何一行失败，调用方都不得提交前面已解析的部分。 */
export function preparePointJson(rows: DataPoint[], fields: ProtocolFieldConfig[], pending?: ReadonlyMap<string, PointJsonText>) {
  let index = 0;
  let field: PointJsonField = "additionalConfig";
  try {
    const seen = new Set<string>();
    const points = rows.map((row, i) => {
      index = i;
      field = "additionalConfig";
      const raw = pending?.get(row.pointId ?? "");
      if (raw) {
        if (!raw.pointId || raw.pointId !== row.pointId || seen.has(raw.pointId)) throw new Error("无法唯一定位未应用的点位");
        seen.add(raw.pointId);
      }
      const extra: unknown = raw ? parseJsonTextarea<unknown>(raw.additionalConfig, {}) : row.additionalConfig ?? {};
      validateExtra(extra, fields);
      field = "alarmRule";
      const rules = rulesOf(raw ? raw.alarmRule : row.alarmRule);
      validateRules(rules, !!row.alarmEnabled);
      return raw ? { ...row, additionalConfig: extra, alarmRule: JSON.stringify(rules, null, 2) } : row;
    });
    if (pending && seen.size !== pending.size) throw new Error("存在无法定位的未应用点位，已停止操作");
    return { ok: true as const, points };
  } catch (error) {
    const reason = error instanceof SyntaxError ? "JSON 语法错误，请检查括号、引号和逗号" : error instanceof Error ? error.message : "内容无效";
    const label = field === "additionalConfig" ? "协议扩展" : "告警规则";
    const issue: PointJsonIssue = { index, field, message: `点位 ${index + 1} · ${label}：${reason}` };
    return { ok: false as const, issue };
  }
}
