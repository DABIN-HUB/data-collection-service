import { initialMapping, MAX_POINT_IMPORT_ROWS, MAX_POINT_IMPORT_SIZE_BYTES, pointColumns,
  protectCell, readCsvSheet, readImportCells } from "./point-import-cells";
import type { DataPoint } from "@/types/point";

export { MAX_POINT_IMPORT_SIZE_BYTES, MAX_POINT_IMPORT_ROWS };

export function pointSheetRows(points: DataPoint[], deviceId?: string): string[][] {
  return [Object.keys(pointColumns), ...points.map(point => Object.values(pointColumns).map(field =>
    protectCell(field === "deviceId" ? point.deviceId || deviceId : point[field])))];
}

export interface PointImportParseOptions {
  maxRows?: number;
}

export interface PointImportFileLike {
  name: string;
  size: number;
}

export function serializePointCsv(points: DataPoint[], deviceId?: string): string {
  return pointSheetRows(points, deviceId).map(row => row.map(csvCell).join(",")).join(String.fromCharCode(13, 10));
}

export function parsePointCsv(content: string, options: PointImportParseOptions = {}): DataPoint[] {
  const sheet = readCsvSheet(content);
  if (!sheet.rows.length) return [];
  const { records, issues } = readImportCells(sheet, initialMapping(sheet.rows[0]), options.maxRows);
  if (issues.length) throw new Error(`第 ${issues[0].line} 行第 ${issues[0].column} 列：${issues[0].reason}`);
  return records.map(({ cells }) => {
    const point: DataPoint = {};
    for (const cell of cells) {
      if (cell.state === "clear") throw new Error("显式清空需要在差异预览中确认");
      if (cell.state === "value") point[cell.field] = cell.value as never;
    }
    return point;
  });
}

export function validatePointImportFile(file: PointImportFileLike): void {
  const name = String(file.name || "").toLowerCase();
  if (!name.endsWith(".csv")) {
    throw new Error("仅支持 CSV 点位文件，请先另存为 .csv 后导入");
  }
  if (file.size > MAX_POINT_IMPORT_SIZE_BYTES) {
    throw new Error(`点位导入文件过大，最大允许 ${Math.floor(MAX_POINT_IMPORT_SIZE_BYTES / 1024)} KB`);
  }
}

export function downloadPointCsv(points: DataPoint[], filename: string, deviceId?: string): void {
  const content = `\uFEFF${serializePointCsv(points, deviceId)}`;
  const blob = new Blob([content], { type: "text/csv;charset=utf-8" });
  downloadPointBlob(blob, filename);
}

export function downloadPointBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = filename;
  try { anchor.click(); }
  finally { window.setTimeout(() => URL.revokeObjectURL(url), 1000); }
}

function csvCell(value: unknown): string {
  const text = value === undefined || value === null ? "" : String(value);
  return /[",\x0d\x0a]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}
