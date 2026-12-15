import type { CapacityReading } from "@/api/diagnostic.api";

export function amount(value?: number, entries = false) {
  if (value == null || !Number.isFinite(value)) return "未知";
  if (entries) return `${value.toLocaleString("zh-CN", { maximumFractionDigits: 2 })} 条`;
  const unit = Math.min(4, Math.floor(Math.log2(Math.max(1, Math.abs(value))) / 10));
  const number = (value / 1024 ** unit).toLocaleString("zh-CN", { maximumFractionDigits: 2 });
  return `${number} ${["B", "KiB", "MiB", "GiB", "TiB"][unit]}`;
}

export function capacityTrend(row: CapacityReading) {
  if (row.level === "DISABLED") return "未启用，不估算";
  if (row.used == null) return "无用量依据，无法评估增长和剩余时间";
  if (row.trendSupported === false) return "无可比来源，不估算增长和剩余时间";
  if (row.windowMs == null || row.growthPerDay == null) return "需间隔至少 60 秒再次读取";
  const sample = `采样 ${Math.round(row.windowMs / 1000)} 秒`;
  if (row.growthPerDay === 0) return `${sample} · 无净增长，不外推`;
  const daily = Math.abs(row.growthPerDay);
  const change = daily < 0.01 ? `不足 0.01 ${row.area === "CACHE" ? "条" : "B"}` : amount(daily, row.area === "CACHE");
  if (row.growthPerDay < 0) return `${sample} · 净减少 ${change}/天，不外推`;
  if (row.capacity == null) return `${sample} · 增长 ${change}/天 · 上限未知，不估算剩余时间`;
  const threshold = row.area === "CONFIG" ? "512 MiB 紧急线" : "上限";
  if (row.daysLeft === 0) return `${sample} · 增长 ${change}/天 · 已达到或超过${threshold}`;
  const left = row.daysLeft == null ? "未知" : row.daysLeft < 1 ? "不足一天" : `约 ${row.daysLeft.toFixed(1)} 天`;
  return `${sample} · 增长 ${change}/天 · 距${threshold}${left}`;
}
