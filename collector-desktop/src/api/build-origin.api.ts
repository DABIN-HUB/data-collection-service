import { requestApiData } from "./http";

export interface BuildOrigin {
  revision: string | null;
  modified: boolean | null;
  sourceSha256: string | null;
  desktopVersion: string;
  node: string;
  generatedAt: string;
  entrySha256: string;
  lockSha256: string;
  webSha256: string;
  webCount: number;
}

export function getBuildOrigin() {
  return requestApiData<{
    status: "ENTRY_MATCHED" | "MISMATCH" | "INVALID" | "UNAVAILABLE" | "ABSENT";
    origin: BuildOrigin | null;
  }>({ url: "/api/ops/build-origin", method: "GET" });
}
