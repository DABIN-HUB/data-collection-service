import { check, checkText, columnName, MAX_CELLS, MAX_COLUMNS, MAX_ROWS, MAX_TEXT } from "./point-xlsx-common";
import { children, decodeText, MAIN, optional, required } from "./point-xlsx-xml";

const BAD_STYLE = "工作簿样式索引或数值格式无效";
const BAD_STRING = "工作簿共享字符串表无效";
const MAX_STYLES = 4096;

function integer(text: string | null, limit: number, message: string): number {
  check(text && /^(?:0|[1-9]\d{0,8})$/.test(text) && Number(text) <= limit, message);
  return Number(text);
}

function plain(node: Element, at: string): string {
  check(!node.childElementCount, `${at}：不是纯文本单元格`);
  return node.textContent ?? "";
}

function richText(container: Element, at: string): string {
  const text = optional(container, "t");
  const runs = children(container, "r");
  check(text ? container.childElementCount === 1 : container.childElementCount === runs.length,
    `${at}：不支持此文本结构，请粘贴为纯文本`);
  if (text) return decodeText(plain(text, at));
  return runs.map((run) => {
    const properties = optional(run, "rPr");
    check(run.childElementCount === (properties ? 2 : 1), `${at}：富文本分段无效`);
    return decodeText(plain(required(run, "t"), at));
  }).join("");
}

export function sharedStrings(root?: Element): string[] {
  if (!root) return [];
  const items = children(root, "si");
  check(items.length === root.childElementCount && items.length <= MAX_CELLS, BAD_STRING);
  if (root.hasAttribute("uniqueCount")) {
    check(integer(root.getAttribute("uniqueCount"), MAX_CELLS, BAD_STRING) === items.length, BAD_STRING);
  }
  return items.map((item, i) => {
    const at = `共享文本第 ${i + 1} 项`;
    const value = richText(item, at);
    check(value.length <= 32767, `${at}：文本超长`);
    return value;
  });
}

/** 仅解释不会引入本地化或四舍五入歧义的格式；未知格式在实际遇到数值时给出坐标。 */
export function numberFormats(root?: Element): string[] {
  if (!root) return ["General"];
  const formats = new Map<number, string>([[0, "General"], [1, "0"], [49, "@"]]);
  const custom = optional(root, "numFmts");
  if (custom) {
    check(custom.childElementCount <= MAX_STYLES, BAD_STYLE);
    for (const format of children(custom, "numFmt")) {
      const id = integer(format.getAttribute("numFmtId"), 65535, BAD_STYLE);
      const code = format.getAttribute("formatCode");
      check(id >= 164 && !formats.has(id) && code && code.length <= 512, BAD_STYLE);
      formats.set(id, code);
    }
  }
  const styles = required(root, "cellXfs");
  const xfs = children(styles, "xf");
  check(xfs.length && xfs.length <= MAX_STYLES && xfs.length === styles.childElementCount, BAD_STYLE);
  return xfs.map((xf) => {
    const id = integer(xf.getAttribute("numFmtId") ?? "0", 65535, BAD_STYLE);
    return formats.get(id) ?? "";
  });
}

function numericText(value: string, format: string, at: string): string {
  // 不经浮点转换。表格软件可能已经截断长数值，不能冒充可恢复的点位标识。
  check(value.length <= 128 && /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d{1,3})?$/.test(value),
    `${at}：非法数值`);
  const digits = value.split(/[eE]/)[0].replace(/^[+-]/, "").replace(".", "").replace(/^0+/, "");
  check(digits.length <= 15, `${at}：长数值可能已丢失精度，请按文本填写`);
  if (format === "General" || format === "@") return value;
  check(/^0{1,64}$/.test(format) && /^-?\d+$/.test(value),
    `${at}：不支持该数值格式，请改为文本或常规数值`);
  const sign = value.startsWith("-") ? "-" : "";
  return sign + value.slice(sign.length).padStart(format.length, "0");
}

function cellText(cell: Element, strings: string[], format: string, at: string): string {
  const type = cell.getAttribute("t") ?? "n";
  const inline = optional(cell, "is");
  const value = optional(cell, "v");
  check(cell.childElementCount === Number(!!inline) + Number(!!value) && !(inline && value),
    `${at}：单元格结构无效`);
  if (type === "inlineStr") {
    check(!value, `${at}：内联文本无效`);
    return inline ? richText(inline, at) : "";
  }
  check(!inline && (type === "s" || type === "b" || type === "n"),
    `${at}：不支持错误值、日期、公式缓存或未知单元格类型`);
  const raw = value ? plain(value, at) : "";
  if (type === "s") return strings[integer(raw, strings.length - 1, `${at}：共享文本索引无效`)];
  if (type === "b") {
    check(raw === "0" || raw === "1", `${at}：布尔值无效`);
    return raw === "1" ? "true" : "false";
  }
  return raw === "" ? "" : numericText(raw, format, at);
}

function position(ref: string, label: string): { row: number; column: number } {
  const match = /^([A-Z]{1,3})([1-9]\d{0,6})$/.exec(ref);
  check(match, `${label}：单元格坐标无效，请核对行列范围`);
  let column = 0;
  for (const letter of match[1]) column = column * 26 + letter.charCodeAt(0) - 64;
  const row = Number(match[2]);
  check(column <= MAX_COLUMNS && row <= MAX_ROWS, `${label}!${ref}：超出 ${MAX_ROWS} 行或 ${MAX_COLUMNS} 列`);
  return { row, column: column - 1 };
}

function columnStyles(root: Element, styles: string[], name: string): number[] {
  const indexes: number[] = [];
  const columns = optional(root, "cols");
  if (!columns) return indexes;
  let last = 0;
  for (const col of children(columns, "col")) {
    const min = integer(col.getAttribute("min"), 16384, BAD_STYLE);
    const max = integer(col.getAttribute("max"), 16384, BAD_STYLE);
    check(min > last && min <= max && !isHidden(col), `${name}：不支持隐藏或重叠列`);
    const style = integer(col.getAttribute("style") ?? "0", styles.length - 1, BAD_STYLE);
    for (let i = min - 1; i < Math.min(MAX_COLUMNS, max); i++) indexes[i] = style;
    last = max;
  }
  return indexes;
}

function isHidden(node: Element): boolean {
  const hidden = node.getAttribute("hidden");
  return hidden !== null && hidden !== "0" && hidden !== "false";
}

export interface WorkbookBudget {
  cells: number;
  units: number;
}

export function readRows(root: Element, name: string, strings: string[], styles: string[], budget: WorkbookBudget): string[][] {
  const dimension = optional(root, "dimension");
  if (dimension) {
    const refs = (dimension.getAttribute("ref") ?? "").split(":");
    check(refs.length <= 2, `${name}：工作表范围无效`);
    refs.forEach((ref) => position(ref, name));
  }
  const columns = columnStyles(root, styles, name);
  const data = required(root, "sheetData");
  const rows: string[][] = [];
  for (let row = data.firstElementChild; row; row = row.nextElementSibling) {
    check(row.namespaceURI === MAIN && row.localName === "row" && !isHidden(row), `${name}：不支持隐藏行或无效行`);
    const number = integer(row.getAttribute("r") ?? String(rows.length + 1), MAX_ROWS, `${name}：行号无效或超过 ${MAX_ROWS} 行`);
    check(number > rows.length, `${name}：第 ${number} 行重复或乱序`);
    const rowStyle = row.hasAttribute("s") ? integer(row.getAttribute("s"), styles.length - 1, BAD_STYLE) : undefined;
    while (rows.length < number - 1) rows.push([]);
    const cells: string[] = [];
    for (let cell = row.firstElementChild; cell; cell = cell.nextElementSibling) {
      check(cell.namespaceURI === MAIN && cell.localName === "c", `${name}：第 ${number} 行结构无效`);
      const ref = cell.getAttribute("r") ?? `${columnName(cells.length)}${number}`;
      const location = position(ref, name);
      const at = `${name}!${ref}`;
      check(location.row === number && location.column >= cells.length, `${at}：单元格重复、乱序或行号不匹配`);
      const style = cell.hasAttribute("s") ? integer(cell.getAttribute("s"), styles.length - 1, `${at}：样式索引无效`)
        : rowStyle ?? columns[location.column] ?? 0;
      const text = cellText(cell, strings, styles[style], at);
      budget.units += text.length;
      budget.cells += location.column + 1 - cells.length;
      check(budget.cells <= MAX_CELLS && budget.units <= MAX_TEXT, `${at}：工作簿单元格或展开文本总量超限`);
      checkText(text, at);
      while (cells.length < location.column) cells.push("");
      cells.push(text);
    }
    rows.push(cells);
  }
  return rows;
}
