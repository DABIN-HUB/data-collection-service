export interface ProtocolFieldConfig {
  name: string;
  type?: string;
  label?: string;
  required?: boolean;
  defaultValue?: string;
  description?: string;
  group?: string;
  requiredWhen?: string;
  storage?: string;
  options?: string[];
}

export interface ProtocolCapabilityMatrix {
  collector: string;
  driver: string;
  driverVersion: string;
  connectionType: string;
  addressingMode: string;
  batchPolicy?: {
    defaultBatchSize: number;
    maxBatchSize: number;
    maxMergedBatchSize: number;
    addressGapThreshold: number;
  };
  evidence: {
    level: string;
    brand?: string | null;
    model?: string | null;
    firmware?: string | null;
    simulation: string;
    hardware: string;
  };
  entries: Array<{
    key: string;
    label: string;
    state: "SUPPORTED" | "EXPERIMENTAL" | "RUNTIME_DEPENDENT" | "UNSUPPORTED";
    detail: string;
  }>;
}

export interface ProtocolSchema {
  protocol: string;
  defaultPort?: number | null;
  capabilityMatrix?: ProtocolCapabilityMatrix | null;
  title?: string;
  description?: string;
  implemented?: boolean;
  writable?: boolean;
  subscribable?: boolean;
  implementationState?: string;
  writeCapability?: string;
  subscriptionCapability?: string;
  browseCapability?: string;
  typeMode?: string;
  primaryTypeField?: string;
  platformDataTypeMode?: string;
  driverTypeEnabled?: boolean;
  driverTypeLabel?: string;
  driverTypeField?: string;
  aliases?: string[];
  connectionFields?: ProtocolFieldConfig[];
  pointAddressHints?: string[];
  dataTypes?: string[];
  driverDataTypes?: string[];
  pointFields?: ProtocolFieldConfig[];
}
