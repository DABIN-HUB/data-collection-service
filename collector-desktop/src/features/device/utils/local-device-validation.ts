import { getPathValue, validateProtocolModel, type ProtocolFormModel } from "@/components/protocol/protocol-form-utils";
import { alarmRules, supportsAlarmRuleEditing } from "@/features/point/utils/point-draft-utils";
import type { DataPoint } from "@/types/point";
import type { ProtocolFieldConfig } from "@/types/protocol";
import type { AdaptiveConfig, CloudTargetConfig } from "./local-device-utils";
import { hasValue } from "./local-device-editor-utils";

export interface LocalIssue {
  step: 0 | 1 | 2 | 3 | 4;
  path: string;
  reason: string;
  rowKey?: string;
  ruleIndex?: number;
}

interface LocalValidationInput {
  deviceId: string;
  deviceName: string;
  protocol: string;
  adaptive: AdaptiveConfig;
  connection: ProtocolFormModel;
  connectionFields: ProtocolFieldConfig[];
  pointFields: ProtocolFieldConfig[];
  points: DataPoint[];
  cloudTarget: CloudTargetConfig;
}

export function protocolPointFieldPath(field: ProtocolFieldConfig): string {
  return field.name.startsWith("additionalConfig.") ? field.name : `additionalConfig.${field.name}`;
}

export function localIssues(input: LocalValidationInput, keyFor?: (point: DataPoint) => string): LocalIssue[] {
  const issues: LocalIssue[] = [];
  const { deviceId, deviceName, protocol, connection, adaptive, cloudTarget, points } = input;
  if (!deviceId || deviceId !== deviceId.trim()) issues.push({ step: 0, path: "deviceId", reason: "设备身份无效，请重新读取" });
  if (!deviceName.trim()) issues.push({ step: 0, path: "deviceName", reason: "设备名称不能为空" });
  if (!protocol.trim()) issues.push({ step: 0, path: "protocol", reason: "请选择协议" });
  const { baseCollectionInterval: base, minCollectionInterval: min, maxCollectionInterval: max, pointChangeThreshold } = adaptive;
  for (const [path, value, label] of [["baseCollectionInterval", base, "基础"], ["minCollectionInterval", min, "最小"], ["maxCollectionInterval", max, "最大"]] as const) {
    if (!Number.isSafeInteger(value) || value < 100) issues.push({ step: 0, path, reason: `${label}采集周期必须是至少 100 毫秒的整数` });
  }
  if (min > base || base > max) issues.push({ step: 0, path: "baseCollectionInterval", reason: "基础采集周期应在最小与最大周期之间" });
  if (!Number.isFinite(pointChangeThreshold) || pointChangeThreshold < 0) issues.push({ step: 0, path: "pointChangeThreshold", reason: "点位变化阈值必须是非负数" });
  for (const field of input.connectionFields) {
    for (const message of validateProtocolModel([field], connection)) {
      const reason = field.type === "object" ? `${field.label || field.name} 需要有效的 JSON 对象` : message;
      issues.push({ step: 0, path: `connection.${field.name}`, reason });
    }
  }
  if (!points.length) issues.push({ step: 1, path: "points", reason: "至少需要配置 1 个点位" });
  const codes = new Set<string>();
  const ids = new Set<string>();
  points.forEach((point, index) => {
    const rowKey = keyFor?.(point);
    function add(step: LocalIssue["step"], path: string, reason: string, ruleIndex?: number) {
      issues.push({ step, rowKey, ruleIndex, path, reason: `点位 ${index + 1} · ${reason}` });
    }
    if ((point.deviceId != null && point.deviceId !== deviceId) || (point.id != null && !point.pointId)
      || (point.pointId != null && (typeof point.pointId !== "string" || !point.pointId.trim() || point.pointId !== point.pointId.trim() || ids.has(point.pointId)))) {
      add(4, "pointId", "身份重复、缺失或设备归属不符");
    }
    if (point.pointId) ids.add(point.pointId);
    for (const [path, label] of [["pointName", "名称"], ["pointCode", "标识"], ["address", "地址"]] as const) {
      if (typeof point[path] !== "string" || !hasValue(point[path])) add(1, path, `${label}不能为空`);
    }
    const code = String(point.pointCode ?? "").trim();
    if (code && codes.has(code)) add(1, "pointCode", "点位标识重复");
    codes.add(code);
    for (const field of input.pointFields) {
      const path = protocolPointFieldPath(field);
      const value = getPathValue(point, path) ?? field.defaultValue;
      if (field.required && !hasValue(value)) add(1, path, `${field.label || field.name}不能为空`);
    }
    if (supportsAlarmRuleEditing(point)) {
      alarmRules(point).forEach((rule, ruleIndex) => {
        if (!point.alarmEnabled || rule.enabled === false) return;
        const label = `规则 ${ruleIndex + 1}`;
        if (!hasValue(rule.operator)) add(2, "operator", `${label} 缺少运算符`, ruleIndex);
        if (hasValue(rule.operator) && [">", ">=", "<", "<=", "==", "!="].includes(String(rule.operator)) && !hasValue(rule.threshold)) {
          add(2, "threshold", `${label} 缺少阈值`, ruleIndex);
        }
        if (rule.duration != null && (!Number.isFinite(Number(rule.duration)) || Number(rule.duration) < 0)) add(2, "duration", `${label} 持续时间无效`, ruleIndex);
      });
    }
  });
  if (cloudTarget.enabled && !cloudTarget.productKey?.trim()) issues.push({ step: 3, path: "productKey", reason: "启用云上报时需填写产品标识" });
  if (cloudTarget.enabled && !cloudTarget.deviceName?.trim()) issues.push({ step: 3, path: "cloudDeviceName", reason: "启用云上报时需填写云端设备名称" });
  return issues;
}
