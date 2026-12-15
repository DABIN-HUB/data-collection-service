import { requestApiData } from "@/api/http";

export interface BackupEntry {
  id: string;
  createdAt: string;
  schema: number;
  revision: string;
  bytes: number;
  sha256: string;
}

export interface ArchiveOverview {
  schema: number;
  revision: string;
  requiredBytes: number;
  freeBytes: number;
  availableSlots: number;
  backups: BackupEntry[];
  incomplete: number;
}

export interface ArchiveInspection {
  backup: BackupEntry;
  currentRevision: string;
  sameRevision: boolean;
  sufficientSpace: boolean;
  compatible: boolean;
  isolatedCopy?: string | null;
}

const url = "/api/ops/config-archives";
const timeout = 60000;

export const configArchives = {
  list: () => requestApiData<ArchiveOverview>({ url, method: "GET" }),
  create: (revision: string) => requestApiData<BackupEntry>({
    url, method: "POST", timeout, data: { revision, pauseWrites: true }
  }),
  inspect: (id: string) => requestApiData<ArchiveInspection>({
    url: `${url}/inspect`, method: "POST", timeout, data: { id }
  }),
  rehearse: (inspection: ArchiveInspection) => requestApiData<ArchiveInspection>({
    url: `${url}/rehearse`, method: "POST", timeout,
    data: { id: inspection.backup.id, revision: inspection.currentRevision, sha256: inspection.backup.sha256, isolationOnly: true }
  })
};
