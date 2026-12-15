export interface FieldSample {
  pointId: string;
  address: string;
  dataType: string;
  byteOrder: string;
  precision?: number;
  quality?: number;
  owner?: Readonly<{ deviceId: string; revision: number; version: number; runtimeId: string; generation: number }>;
  scale?: number;
  offset?: number;
  unit: string;
  raw: string;
  engineering: string;
  sampleAt?: number;
  usable: boolean;
}

export interface FieldInput {
  reference: string;
  unit: string;
  tolerance: string;
  relative: boolean;
}

export interface FieldCheck extends FieldInput {
  sample: Readonly<FieldSample>;
  passed: boolean;
  actor: string;
  confirmedAt: number;
}

/** 只对服务端工程值做十进制比较，不重新转换、反推原值或让界面舍入影响容差边界。 */
function decimal(text: string) {
  const match = /^([+-]?)(\d+)(?:\.(\d+))?(?:e([+-]?\d{1,3}))?$/i.exec(text.trim());
  if (!match || text.length > 64) return null;
  const fraction = match[3] ?? "";
  const shift = Number(match[4] ?? 0) - fraction.length;
  if (Math.abs(shift) > 350) return null;
  return { coefficient: BigInt(match[1] + match[2] + fraction), shift };
}

export function compareField(sample: FieldSample, input: FieldInput): { passed?: boolean; reason: string } {
  if (!sample.usable) return { reason: "质量、时效或采样归属未通过，不能确认。" };
  const actual = decimal(sample.engineering);
  if (!actual) return { reason: "工程值不是可核验的十进制数。" };
  const reference = decimal(input.reference);
  if (!reference) return { reason: "请填写有效的现场参考值。" };
  if (!sample.unit.trim() || input.unit.trim() !== sample.unit.trim()) return { reason: "单位缺失或不一致，请核对现场单位。" };
  const tolerance = decimal(input.tolerance);
  if (!tolerance || tolerance.coefficient < 0n) return { reason: "请明确填写非负容差。" };
  if (input.relative && reference.coefficient === 0n) return { reason: "零基准不能计算相对误差，请改用绝对容差。" };
  const shift = Math.min(0, actual.shift, reference.shift, tolerance.shift);
  const align = (value: NonNullable<ReturnType<typeof decimal>>) => value.coefficient * 10n ** BigInt(value.shift - shift);
  const abs = (value: bigint) => value < 0n ? -value : value;
  const gap = abs(align(actual) - align(reference));
  const passed = input.relative ? gap * 100n * 10n ** BigInt(-shift) <= abs(align(reference)) * align(tolerance)
    : gap <= align(tolerance);
  return { passed, reason: passed ? "在容差内" : "超出容差" };
}

/** 原生数值超出安全整数范围时，不能拿可能已被 JSON 舍入的数字签认。 */
export function scalar(value: unknown): string {
  if (typeof value === "number" && Number.isFinite(value) && (!Number.isInteger(value) || Number.isSafeInteger(value))) return String(value);
  if (typeof value === "boolean") return String(value);
  if (typeof value === "string" && value.length <= 64 && decimal(value)) return value;
  return "";
}

export function localTime(epoch?: number | null) {
  return epoch && epoch > 0 && Number.isSafeInteger(epoch) && epoch <= 8640000000000000
    ? new Date(epoch).toLocaleString("zh-CN", { hour12: false, timeZoneName: "short" }) : "未提供";
}
