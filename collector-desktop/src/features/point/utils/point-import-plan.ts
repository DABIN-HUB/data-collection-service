import { createLocalPointId } from "@/features/device/utils/local-device-utils";
import type { DataPoint } from "@/types/point";
import type { ProtocolSchema } from "@/types/protocol";
import { defaultCollectionMode } from "./point-editor-utils";
import type { ImportIssue, ImportRecord, PointField } from "./point-import-cells";

export const importModes = { append: "仅追加", update: "仅更新", merge: "合并", replace: "完整替换" } as const;
export type ImportMode = keyof typeof importModes;
export interface ImportTarget {
  deviceId: string;
  protocol: string;
  schema?: ProtocolSchema | null;
  points: DataPoint[];
  intervalBounds?: { minCollectionInterval: number; maxCollectionInterval: number };
}
export interface PointChange {
  line?: number;
  code: string;
  change: "新增" | "修改" | "保留" | "删除";
  fields: string[];
  rule: boolean;
  addressHint: boolean;
}
export interface ImportPlan { rows: DataPoint[]; changes: PointChange[]; issues: ImportIssue[] }

/** 只以当前设备内稳定身份匹配。地址相同只能提示，不合并；文件不得指定新点的持久身份。 */
export function planPointImport(target: ImportTarget, records: ImportRecord[], mode: ImportMode, matchCodes: boolean): ImportPlan {
  if (!target.deviceId.trim() || !target.protocol.trim()) throw new Error("请先确定目标设备和协议");
  if (target.schema && target.schema.protocol !== target.protocol) throw new Error("协议定义已变化，请重新选择设备");
  if (!Object.prototype.hasOwnProperty.call(importModes, mode)) throw new Error("请选择有效的导入方式");
  if (!records.length) throw new Error("没有可应用的点位");
  const byId = new Map<string, DataPoint>();
  const byCode = new Map<string, DataPoint>();
  const byAddress = new Map<string, number>();
  const usedCodes = new Set<string>();
  const changes: PointChange[] = [];
  const issues: ImportIssue[] = [];
  const seen = new Set<string>();
  const replacements = new Map<string, DataPoint>();
  const created: DataPoint[] = [];
  const ordered: DataPoint[] = [];
  for (const point of target.points) {
    if (point.deviceId && point.deviceId !== target.deviceId) throw new Error("当前草稿中存在其他设备的点位，已停止导入");
    if (!point.pointId?.trim() || byId.has(point.pointId)) throw new Error("目标草稿存在缺失或重复的点位 ID，请先修复");
    byId.set(point.pointId, point);
    const code = point.pointCode?.trim();
    if (code) {
      if (byCode.has(code)) throw new Error("目标草稿编码重复，无法确定匹配关系");
      byCode.set(code, point);
      usedCodes.add(code);
    }
    if (point.address) byAddress.set(point.address, (byAddress.get(point.address) ?? 0) + 1);
  }
  for (const record of records) {
    const code = record.cells.find(cell => cell.field === "pointCode")?.value;
    if (typeof code === "string") usedCodes.add(code);
  }
  let serial = 0;
  function nextCode() {
    let code: string;
    do { code = `point_${String(++serial).padStart(3, "0")}`; } while (usedCodes.has(code));
    usedCodes.add(code);
    return code;
  }
  for (const { line, cells } of records) {
    const cell = (field: PointField) => cells.find(item => item.field === field);
    const problem = (field: PointField, reason: string) => issues.push({ line, column: cell(field)?.column ?? 0, reason });
    if (cells.some(item => item.state === "invalid")) {
      issues.push({ line, column: 0, reason: "存在无效字段，不能应用" });
      continue;
    }
    const owner = cell("deviceId")?.value;
    const pointId = String(cell("pointId")?.value ?? "");
    const code = String(cell("pointCode")?.value ?? "");
    if (owner && owner !== target.deviceId) {
      problem("deviceId", "设备归属不匹配；跨设备复制须先移除原设备及点位 ID");
      continue;
    }
    let original: DataPoint | undefined;
    if (pointId) {
      original = byId.get(pointId);
      if (!original) {
        problem("pointId", "此 ID 不属于当前草稿；新增点应留空，由系统生成身份");
        continue;
      }
      if (code && byCode.has(code) && byCode.get(code) !== original) {
        problem("pointCode", "点位 ID 与编码指向不同记录");
        continue;
      }
    } else if (code && byCode.has(code)) {
      if (!matchCodes) {
        problem("pointCode", "编码已存在但缺少 ID；核对后可显式允许按唯一编码匹配");
        continue;
      }
      original = byCode.get(code);
    }
    if (original && mode === "append") {
      problem("pointId", "仅追加不允许覆盖已有点位");
      continue;
    }
    if (!original && mode === "update") {
      problem("pointId", "仅更新需要已存在的点位身份或已确认的唯一编码");
      continue;
    }
    const id = original?.pointId ?? createLocalPointId();
    if (seen.has(id) || (!original && byId.has(id))) {
      problem("pointId", "同一身份被多次导入");
      continue;
    }
    seen.add(id);
    const point: DataPoint = original ? { ...original } : {
      pointId: id, deviceId: target.deviceId, pointCode: code || nextCode(), readWrite: "R",
      collectionMode: defaultCollectionMode(target.protocol), status: 1, alarmEnabled: 0
    };
    const fields: string[] = [];
    for (const item of cells) {
      if (item.field === "deviceId" || item.field === "pointId" || item.state === "blank") continue;
      const before = point[item.field];
      if (item.state === "clear") delete point[item.field];
      else if (item.state === "value") point[item.field] = item.value as never;
      if (!Object.is(before, point[item.field])) fields.push(item.field);
    }
    if (fields.includes("baseCollectionInterval") && point.baseCollectionInterval != null) {
      const min = point.minCollectionInterval ?? target.intervalBounds?.minCollectionInterval;
      const max = point.maxCollectionInterval ?? target.intervalBounds?.maxCollectionInterval;
      if ((min != null && point.baseCollectionInterval < min) || (max != null && point.baseCollectionInterval > max)) {
        problem("baseCollectionInterval", `采集周期超出目标范围（${min ?? "未指定"} 至 ${max ?? "未指定"} 毫秒），请先调整周期`);
      }
    }
    if (fields.includes("address")) {
      // 仅同步原本随地址变化的别名；显式独立寻址必须在协议参数中核对，不能让预览与采集指向不同位置。
      const aliases = target.protocol === "MQTT" ? ["topic"]
        : target.protocol.startsWith("OPC_UA") ? ["nodeId", "id"] : [];
      for (const key of aliases) {
        const previous = original?.additionalConfig?.[key];
        if (previous == null || previous === "" || previous === point.address) continue;
        if (previous !== original?.address) {
          problem("address", `原点位有独立的 ${key}，请在协议扩展中核对后再修改地址`);
          continue;
        }
        point.additionalConfig = { ...point.additionalConfig, [key]: point.address };
        fields.push(`additionalConfig.${key}`);
      }
    }
    if (!point.pointCode?.trim()) problem("pointCode", "缺少点位编码");
    if (!point.pointName?.trim()) problem("pointName", "缺少点位名称");
    if (!point.address?.trim()) problem("address", "缺少地址，不能作为空地址导入");
    if (!point.dataType?.trim()) problem("dataType", "缺少数据类型");
    else if (target.schema?.dataTypes?.length && !target.schema.dataTypes.includes(point.dataType)
      && (!original || fields.includes("dataType"))) problem("dataType", "数据类型不在当前协议可用范围");
    if (point.minValue != null && point.maxValue != null && point.minValue > point.maxValue) problem("maxValue", "上限小于下限");
    if (point.readWrite !== "R" && target.schema?.writable === false && (!original || fields.includes("readWrite"))) {
      problem("readWrite", "当前协议未声明可写能力");
    }
    const addressHint = !!point.address && (byAddress.get(point.address) ?? 0) > (original?.address === point.address ? 1 : 0);
    if (point.address && point.address !== original?.address) byAddress.set(point.address, (byAddress.get(point.address) ?? 0) + 1);
    const change = !original ? "新增" : fields.length ? "修改" : "保留";
    changes.push({ line, code: point.pointCode ?? "", change, fields, addressHint,
      rule: change !== "保留" && !!(original?.alarmRule || original?.alarmEnabled || point.alarmEnabled) });
    if (original) replacements.set(id, point);
    else created.push(point);
    ordered.push(point);
  }
  const retained: DataPoint[] = [];
  for (const [id, point] of byId) {
    const replacement = replacements.get(id);
    if (replacement) retained.push(replacement);
    else {
      const remove = mode === "replace";
      if (!remove) retained.push(point);
      changes.push({ code: point.pointCode ?? "", change: remove ? "删除" : "保留", fields: [],
        rule: remove && !!(point.alarmRule || point.alarmEnabled), addressHint: false });
    }
  }
  const rows = mode === "replace" ? ordered : [...retained, ...created];
  const codes = new Set<string>();
  for (const point of rows) {
    const code = point.pointCode?.trim();
    if (!code || codes.has(code)) {
      const hit = changes.find(change => change.code === code && change.line);
      issues.push({ line: hit?.line ?? 0, column: 0, reason: "应用后编码重复或缺失" });
    }
    if (code) codes.add(code);
  }
  return { rows: issues.length ? [] : rows, issues, changes };
}
