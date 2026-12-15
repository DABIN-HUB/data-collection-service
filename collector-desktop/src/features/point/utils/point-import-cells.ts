import type { DataPoint } from "@/types/point";

/** 仅交换配置的明确白名单，不导出运行状态、凭据、云端标识或任意扩展。 */
export const pointColumns = {
  设备ID: "deviceId", 点位ID: "pointId", 点位编码: "pointCode", 点位名称: "pointName", 地址: "address",
  数据类型: "dataType", 读写: "readWrite", 采集模式: "collectionMode", 单位: "unit", 报警启用: "alarmEnabled",
  采集周期ms: "baseCollectionInterval", 缩放系数: "scalingFactor", 偏移量: "offset", 备注: "remark",
  启用: "status", 精度: "precision", 下限: "minValue", 上限: "maxValue", 死区: "deadband"
} as const satisfies Record<string, keyof DataPoint>;

export type PointField = typeof pointColumns[keyof typeof pointColumns];
export type Mapping = PointField | "" | "ignore";
export type CellState = "blank" | "clear" | "value" | "invalid";
export interface ImportCell {
  column: number;
  field: PointField;
  raw: string;
  state: CellState;
  value?: number | string;
}
export interface ImportRecord { line: number; cells: ImportCell[] }
export interface ImportIssue { line: number; column: number; reason: string }
export interface PointSheet { name: string; rows: string[][]; lineNumbers?: number[] }
export const MAX_POINT_IMPORT_ROWS = 2000;
export const MAX_POINT_IMPORT_SIZE_BYTES = 1024 * 1024;
const numeric = new Set<PointField>(["baseCollectionInterval", "scalingFactor", "offset", "precision", "minValue", "maxValue", "deadband"]);
const clearable = new Set<PointField>(["unit", "remark", "precision", "minValue", "maxValue", "deadband", "offset", "scalingFactor", "baseCollectionInterval"]);
const decimal = /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/;
const formula = /^[\s\p{Cf}]*[=+@\-＝＋＠－]/u;
const CLEAR = "[清空]";

/** 防止电子表格把文本当成表达式；真实负数仍按数值交换。 */
export function protectCell(value: unknown): string {
  const text = value == null ? "" : String(value);
  if (text.startsWith("'") || text === CLEAR || (formula.test(text) && !decimal.test(text))) return `'${text}`;
  return text;
}

/** CSV 的引号内可以跨行，记录起始物理行号；文件过界或非法引号整份拒绝。 */
export function readCsvSheet(content: string): PointSheet {
  if (content.length > MAX_POINT_IMPORT_SIZE_BYTES || new TextEncoder().encode(content).byteLength > MAX_POINT_IMPORT_SIZE_BYTES) {
    throw new Error("点位导入文件过大，最大允许 1024 KB");
  }
  const input = content.replace(/^\uFEFF/, "");
  if (input.includes("\u0000") || input.includes("\uFFFD")) throw new Error("文件不是有效的 UTF-8 点表");
  const rows: string[][] = [];
  const lineNumbers: number[] = [];
  let line = 1;
  let start = 1;
  let row: string[] = [];
  let state: "plain" | "quoted" | "closed" = "plain";
  let value = "";
  function flushCell() {
    if (row.length >= 64 || value.length > 32767) throw new Error(`第 ${start} 行列数或单元格长度超限`);
    row.push(value);
    value = "";
    state = "plain";
  }
  function flushRow() {
    flushCell();
    if (row.some(cell => cell.trim())) {
      if (rows.length > MAX_POINT_IMPORT_ROWS) throw new Error(`最多允许导入 ${MAX_POINT_IMPORT_ROWS} 行点位`);
      rows.push(row);
      lineNumbers.push(start);
    }
    row = [];
    start = ++line;
  }
  for (let i = 0; i < input.length; ++i) {
    const ch = input[i];
    if (state === "quoted") {
      if (ch === '"' && input[i + 1] === '"') { value += '"'; ++i; }
      else if (ch === '"') state = "closed";
      else {
        if (ch === "\n" || (ch === "\r" && input[i + 1] !== "\n")) ++line;
        value += ch;
      }
    } else if (ch === ",") flushCell();
    else if (ch === "\r" || ch === "\n") {
      if (ch === "\r" && input[i + 1] === "\n") ++i;
      flushRow();
    } else if (state === "closed" || (ch === '"' && value !== "")) {
      throw new Error(`第 ${line} 行第 ${row.length + 1} 列引号位置错误`);
    } else if (ch === '"') state = "quoted";
    else value += ch;
  }
  if (state === "quoted") throw new Error(`第 ${start} 行引号未闭合`);
  if (value || row.length || state === "closed") flushRow();
  return { name: "CSV", rows, lineNumbers };
}

export function initialMapping(headers: string[]): Mapping[] {
  const known = new Map<string, PointField>();
  for (const [title, field] of Object.entries(pointColumns)) {
    known.set(title, field);
    known.set(field, field);
  }
  return Array.from(headers, value => known.get(value?.trim()) ?? "");
}

function exactDecimal(input: string) {
  const [mantissa, exponent = "0"] = input.toLowerCase().replace(/^[+-]/, "").split("e");
  const [whole, fraction = ""] = mantissa.split(".");
  const digits = (whole + fraction).replace(/^0+/, "");
  if (!digits) return "0";
  return `${input.startsWith("-") ? "-" : ""}${digits.replace(/0+$/, "")}e${Number(exponent) - fraction.length + digits.length}`;
}

function parseCell(field: PointField, raw: string): number | string {
  const text = raw.trim();
  if (field === "alarmEnabled" || field === "status") {
    if (/^(?:1|true)$/i.test(text)) return 1;
    if (/^(?:0|false)$/i.test(text)) return 0;
    throw new Error("只能填写 0、1、true 或 false");
  }
  if (numeric.has(field)) {
    if (!decimal.test(text) || text.length > 80) throw new Error("不是有效十进制数");
    const value = Number(text);
    if (!Number.isFinite(value) || (Number.isInteger(value) && !Number.isSafeInteger(value))
      || exactDecimal(text) !== exactDecimal(String(value))) throw new Error("数值超限或会损失精度");
    if (field === "baseCollectionInterval" && (!Number.isInteger(value) || value <= 0)) throw new Error("采集周期必须是正整数毫秒");
    // 后端精度计算使用 10 的幂，超过 308 时即使能装入 Integer 也会得到无穷大。
    if (field === "precision" && (!Number.isInteger(value) || value < 0 || value > 308)) {
      throw new Error("精度必须是 0 至 308 之间的整数");
    }
    if (field === "deadband" && value < 0) throw new Error("死区不能为负数");
    return value;
  }
  if (field === "readWrite" && !["R", "W", "RW"].includes(raw)) throw new Error("读写类型必须为 R、W 或 RW");
  if (field === "collectionMode" && !["POLLING", "SUBSCRIPTION", "EVENT", "MANUAL"].includes(raw)) throw new Error("采集模式无效");
  const escaped = raw.startsWith("'") && (raw.startsWith("''") || raw.slice(1) === CLEAR || formula.test(raw.slice(1)));
  if (!escaped && formula.test(raw) && !decimal.test(raw)) throw new Error("公式型文本须使用单引号转义");
  const value = escaped ? raw.slice(1) : raw;
  if (["pointId", "deviceId", "pointCode"].includes(field) && (value !== value.trim() || /\p{Cc}/u.test(value))) {
    throw new Error("身份或编码不能带首尾空白或控制字符");
  }
  return value;
}

/** 只解析原始单元格，不生成 ID、编码、协议模式；缺列不会出现在 cells 中。 */
export function readImportCells(sheet: PointSheet, mapping: Mapping[], maxRows = MAX_POINT_IMPORT_ROWS) {
  const records: ImportRecord[] = [];
  const issues: ImportIssue[] = [];
  const header = sheet.rows.findIndex(row => row.some(cell => cell?.trim()));
  if (header < 0) throw new Error("工作表为空，未找到表头");
  const headers = sheet.rows[header];
  if (!headers.length || headers.length > 64 || headers.length !== mapping.length) throw new Error("表头宽度或映射无效");
  const fields = new Set<PointField>();
  const titles = new Set<string>();
  const number = (index: number) => sheet.lineNumbers?.[index] ?? index + 1;
  mapping.forEach((field, index) => {
    const title = headers[index]?.trim();
    let reason = "";
    if (!title) reason = "表头不能为空";
    else if (titles.has(title)) reason = "表头重复";
    else if (!field) reason = "未知列，请指定映射或明确忽略";
    else if (field !== "ignore") {
      if (!Object.values(pointColumns).includes(field) || fields.has(field)) reason = "映射字段无效或重复";
      fields.add(field);
    }
    if (reason) issues.push({ line: number(header), column: index + 1, reason });
    titles.add(title);
  });
  if (!fields.size) issues.push({ line: number(header), column: 1, reason: "未选择任何点位字段" });
  if (issues.length) return { records, issues };
  for (let i = header + 1; i < sheet.rows.length; ++i) {
    const row = sheet.rows[i];
    if (!row?.some(cell => cell?.trim())) continue;
    if (records.length >= Math.min(MAX_POINT_IMPORT_ROWS, maxRows)) throw new Error(`最多允许导入 ${Math.min(MAX_POINT_IMPORT_ROWS, maxRows)} 行点位`);
    const line = number(i);
    if (row.length > headers.length || (sheet.lineNumbers && row.length !== headers.length)) {
      issues.push({ line, column: 1, reason: "数据列数与表头不符" });
      continue;
    }
    const cells: ImportCell[] = [];
    mapping.forEach((field, index) => {
      if (!field || field === "ignore") return;
      const raw = row[index] ?? "";
      const column = index + 1;
      const cell: ImportCell = { raw, column, field, state: "blank" };
      cells.push(cell);
      if (!raw.trim()) return;
      try {
        if (raw === CLEAR) {
          if (!clearable.has(field)) throw new Error("此字段不允许清空");
          cell.state = "clear";
        } else {
          cell.value = parseCell(field, raw);
          cell.state = "value";
        }
      } catch (reason) {
        cell.state = "invalid";
        issues.push({ line, column, reason: reason instanceof Error ? reason.message : "字段不合法" });
      }
    });
    if (!cells.some(cell => cell.state !== "blank")) issues.push({ line, column: 1, reason: "当前行没有可导入字段" });
    records.push({ line, cells });
  }
  if (!records.length && !issues.length) issues.push({ line: number(header), column: 1, reason: "没有可导入的点位" });
  return { records, issues };
}
