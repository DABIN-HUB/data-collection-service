import { fingerprint } from "@/features/device/utils/useLocalDeviceDraft";
import type { DataPoint } from "@/types/point";

/** 不把运行时采样或服务端时间戳误作用户配置；扩展对象内部不剔除同名键。 */
const runtimeKeys = new Set(["currentCollectionInterval", "stableCount", "lastValue", "changeRate", "lastAdjustTime",
  "createTime", "updateTime", "actualValue", "reportFieldConflict"]);

export function verifyPointIdentities(points: DataPoint[], id: string) {
  const seen = new Set<string>();
  for (const row of points) {
    if (!row || typeof row.pointId !== "string" || !row.pointId.trim() || row.pointId !== row.pointId.trim()
      || seen.has(row.pointId) || (row.deviceId != null && row.deviceId !== id)) throw new Error("点位身份缺失、重复或设备归属不符");
    seen.add(row.pointId);
  }
}

function comparable(key: string, value: unknown) {
  if (key === "additionalConfig") return value ?? {};
  if (key !== "alarmRule") return value;
  const rules: unknown = typeof value === "string" ? JSON.parse(value.trim() || "[]") : value ?? [];
  if (!Array.isArray(rules)) throw new Error("回读告警规则不是数组");
  // Java 规则实体可能补回未填写的可空字段，不改变用户扩展对象中的 null。
  return rules.map((rule: unknown) => {
    if (!rule || typeof rule !== "object" || Array.isArray(rule)) throw new Error("告警规则无效");
    return Object.fromEntries(Object.entries(rule).filter(([, item]) => item != null));
  });
}

/** 逐点按稳定身份核实全部提交字段；只显示差异位置，不回显扩展值或连接密钥。 */
export function pointDifferences(expected: DataPoint[], actual: DataPoint[], deviceId: string): string[] {
  verifyPointIdentities(expected, deviceId);
  verifyPointIdentities(actual, deviceId);
  const remaining = new Map(actual.map(point => [point.pointId, point]));
  const differences: string[] = [];
  expected.forEach((point, index) => {
    const row = remaining.get(point.pointId);
    const label = `点位 ${index + 1}（${point.pointCode || point.pointId}）`;
    if (!row) { differences.push(`${label}：回读缺失`); return; }
    remaining.delete(point.pointId);
    const keys = new Set([...Object.keys(point), "additionalConfig", "alarmRule"]);
    for (const key of keys) {
      if (runtimeKeys.has(key)) continue;
      const before = comparable(key, point[key]);
      const after = comparable(key, row[key]);
      if (before == null && after == null) continue;
      if (fingerprint(before) !== fingerprint(after)) differences.push(`${label}：${key}`);
    }
  });
  for (const point of remaining.values()) differences.push(`回读新增点位：${point.pointCode || point.pointId}`);
  return differences;
}
