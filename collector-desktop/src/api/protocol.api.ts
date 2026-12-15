import { request } from "./http";
import type { ProtocolFieldConfig, ProtocolSchema } from "@/types/protocol";

export function listProtocols(): Promise<ProtocolSchema[]> {
  return request<ProtocolSchema[]>({ url: "/api/protocols", method: "GET" });
}

export function getProtocol(protocol: string): Promise<ProtocolSchema> {
  return request<ProtocolSchema>({ url: `/api/protocols/${encodeURIComponent(protocol)}`, method: "GET" });
}

export function getProtocolFields(protocol: string): Promise<ProtocolFieldConfig[]> {
  return request<ProtocolFieldConfig[]>({ url: `/api/protocols/${encodeURIComponent(protocol)}/fields`, method: "GET" });
}

export interface AddressPlanPoint {
  address: string;
  dataType: string;
  pointCode?: string;
  selector?: string;
  addressMode?: string;
  registerType?: string;
  driverDataType?: string;
  dimensions?: { stringLength?: string; s7StringLength?: string; arraySize?: string; s7ArraySize?: string;
    topic?: string; nodeId?: string; id?: string };
}

export interface AddressPlanInput extends Omit<AddressPlanPoint, "pointCode" | "dimensions" | "driverDataType"> {
  count: number;
  step?: number;
  existing: AddressPlanPoint[];
  pointCodes?: string[];
}

export interface AddressPlanResult {
  addresses: string[];
  recommendedStep: number;
  conflicts: string[];
}

/** 只返回预览；任何冲突都应阻止调用方追加，不得回退到复制原地址。 */
export async function planPointAddresses(protocol: string, input: AddressPlanInput): Promise<AddressPlanResult> {
  const count = input.count;
  const result = await request<AddressPlanResult>({
    url: `/api/protocols/${encodeURIComponent(protocol)}/address-plan`,
    method: "POST",
    data: input
  });
  if (!Array.isArray(result?.addresses) || result.addresses.length !== count
    || result.addresses.some((value) => typeof value !== "string" || !value.trim())
    || new Set(result.addresses).size !== count
    || !Number.isSafeInteger(result.recommendedStep) || result.recommendedStep <= 0
    || !Array.isArray(result.conflicts) || result.conflicts.some((value) => typeof value !== "string")) {
    throw new Error("地址规划返回不完整，请重新预览");
  }
  return result;
}
