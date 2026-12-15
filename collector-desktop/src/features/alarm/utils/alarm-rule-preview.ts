/** 只读规则草稿。数值约束与服务端告警策略一致，不替代设备保存流程。 */
export interface AlarmRulePreviewResult {
  valid: boolean;
  errors: string[];
  rows: { title: string; trigger: string; recovery: string; gap: number; enabled: boolean }[];
}

function object(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === "object" && !Array.isArray(value);
}

function option(config: Record<string, unknown>, name: string, fallback: number): number {
  if (!Object.hasOwn(config, name)) return fallback;
  const value = config[name];
  if (typeof value === "number") return value;
  if (typeof value !== "string" || value.length > 64 || !/^[+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?$/i.test(value.trim())) return NaN;
  return Number(value);
}

function whole(value: unknown, min: number, max: number): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= min && value <= max;
}

export function previewAlarmRules(source: unknown, enabled = true): AlarmRulePreviewResult {
  const errors: string[] = [];
  const rows: AlarmRulePreviewResult["rows"] = [];
  let rules: unknown;
  try {
    rules = typeof source === "string" ? JSON.parse(source.trim() || "[]") : source ?? [];
  } catch {
    return { valid: false, errors: ["规则 JSON 不完整，请检查引号、逗号和括号。"], rows };
  }
  if (!Array.isArray(rules)) return { valid: false, errors: ["告警规则必须为数组。"], rows };
  const identities = new Set<string>();
  rules.forEach((rule: unknown, index) => {
    const label = `第 ${index + 1} 条`;
    if (!object(rule) || !Object.keys(rule).length) {
      errors.push(`${label}：应填写规则对象。`);
      return;
    }
    const start = errors.length;
    const name = typeof rule.ruleName === "string" ? rule.ruleName.trim() : "";
    const id = typeof rule.ruleId === "string" ? rule.ruleId : "";
    const title = name || id || label;
    const active = enabled && rule.enabled !== false;
    const config = object(rule.additionalConfig) ? rule.additionalConfig : {};
    if (rule.additionalConfig != null && !object(rule.additionalConfig)) errors.push(`${label}：扩展配置必须为对象。`);
    if (rule.enabled != null && typeof rule.enabled !== "boolean") errors.push(`${label}：启用状态应为布尔值。`);
    if ([rule.ruleId, rule.ruleName, rule.description].some(v => v != null && typeof v !== "string")) {
      errors.push(`${label}：规则标识、名称和说明应为文本。`);
    }
    if (rule.level != null && (typeof rule.level !== "string" || !["INFO", "WARNING", "ERROR", "CRITICAL"].includes(rule.level))) {
      errors.push(`${label}：告警级别不支持。`);
    }
    const op = rule.operator;
    const limit = rule.threshold;
    const delay = rule.duration ?? 0;
    const band = option(config, "hysteresis", 0);
    const recovery = option(config, "recoveryDuration", 0);
    const gap = option(config, "maxGapSeconds", 60);
    const triggerCount = option(config, "triggerCount", 1);
    const recoveryCount = option(config, "recoveryCount", 1);
    if (!whole(delay, 0, 2147483647) || !whole(recovery, 0, 2147483647)) errors.push(`${label}：延迟须为 0 至 2147483647 的整数秒。`);
    if (!whole(gap, 1, 86400)) errors.push(`${label}：最大间隔须为 1 至 86400 的整数秒。`);
    if (!whole(triggerCount, 1, 10000) || !whole(recoveryCount, 1, 10000)) errors.push(`${label}：连续次数须为 1 至 10000 的整数。`);
    if (!Number.isFinite(band) || band < 0 || (band > 0 && (op === "==" || op === "!="))) {
      errors.push(`${label}：回差须为非负数，等于或不等于规则只允许零回差。`);
    }
    if (!active && op == null && limit == null) {
      rows.push({ title, trigger: "未设置", recovery: "未设置", gap, enabled: false });
      return;
    }
    if (typeof op !== "string" || ![">", ">=", "<", "<=", "==", "!="].includes(op)
      || typeof limit !== "number" || !Number.isFinite(limit)) {
      errors.push(`${label}：请填写有效的比较符和有限数值阈值。`);
      return;
    }
    const key = id.trim() ? id : `${op}:${limit}`;
    if (active && identities.has(key)) errors.push(`${label}：规则身份重复，请指定唯一规则标识。`);
    if (active) identities.add(key);
    const high = op.startsWith(">");
    const reset = high ? limit - band : limit + band;
    if (!Number.isFinite(reset)) errors.push(`${label}：回差后的恢复阈值超出范围。`);
    if (errors.length !== start) return;
    const resetOp = op === "==" ? "!=" : op === "!=" ? "=="
      : high ? (op === ">=" && reset === limit ? "<" : "<=") : (op === "<=" && reset === limit ? ">" : ">=");
    rows.push({ title, enabled: active, gap,
      trigger: `值 ${op} ${limit}，持续 ${delay} 秒且连续 ${triggerCount} 次`,
      recovery: `值 ${resetOp} ${reset}，持续 ${recovery} 秒且连续 ${recoveryCount} 次` });
  });
  return { valid: errors.length === 0, errors, rows };
}
