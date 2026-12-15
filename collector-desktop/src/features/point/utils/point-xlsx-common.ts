// 文件与数据行上限与现有点表一致；另限物理坐标和解引用后的总量，不能仅靠压缩包大小。
export const MAX_FILE_BYTES = 1024 * 1024;
export const MAX_ROWS = 2000 + 1;
export const MAX_COLUMNS = 64;
export const MAX_SHEETS = 8;
export const MAX_CELLS = 65536;
export const MAX_TEXT = 4 * 1024 * 1024;
export const XLSX_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

export class WorkbookError extends Error {}

export function check(ok: unknown, message: string): asserts ok {
  if (!ok) throw new WorkbookError(message);
}

export function checkSheetName(name: string): void {
  check(typeof name === "string" && name.length <= 31 && name.trim() && !/^'|'$|[\\/:*?[\]]/u.test(name)
    && !/[\p{Cc}\p{Cs}\uFFFE\uFFFF]/u.test(name), "工作表名称无效，请使用不超过 31 个字符的合法名称");
}

export function checkText(text: string, at: string): void {
  check(typeof text === "string" && text.length <= 32767, `${at}：请提供不超过 32767 个字符的文本`);
  check(!/[\p{Cs}\uFFFE\uFFFF]/u.test(text) && !/\p{Cc}/u.test(text.replace(/[\r\n\t]/g, "")),
    `${at}：文本含无效字符`);
  // 按完整文本判断，包括富文本拼接、字符实体及表格转义解码后的前缀。允许带符号的纯数值。
  const value = text.replace(/^[\s\p{Cf}]+/u, "");
  check(!/^[=+@＝＋－＠-]/u.test(value) || /^[+-](?:\d+(?:\.\d*)?|\.\d+)(?:[Ee][+-]?\d+)?$/.test(value.trimEnd()),
    `${at}：不支持公式型文本，请改为普通文本或纯数值`);
}

export function columnName(index: number): string {
  let name = "";
  for (let n = index + 1; n > 0; n = Math.floor((n - 1) / 26)) {
    name = String.fromCharCode(65 + (n - 1) % 26) + name;
  }
  return name;
}
