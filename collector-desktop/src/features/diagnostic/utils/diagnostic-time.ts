/** 各诊断来源分别标注服务端采样时间，不用页面刷新时间代替。 */
export function diagnosticTime(value?: number | null) {
  if (value == null || !Number.isSafeInteger(value) || value <= 0) return "未知";
  const date = new Date(value);
  return Number.isFinite(date.getTime()) ? date.toLocaleString("zh-CN", { hour12: false }) : "未知";
}