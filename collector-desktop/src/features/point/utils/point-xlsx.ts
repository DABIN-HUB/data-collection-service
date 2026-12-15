import { numberFormats, readRows, sharedStrings } from "./point-xlsx-cells";
import {
  check, checkSheetName, checkText, columnName, MAX_CELLS, MAX_COLUMNS, MAX_FILE_BYTES,
  MAX_ROWS, MAX_TEXT, WorkbookError
} from "./point-xlsx-common";
import { escapeText, MAIN, openWorkbook, saveWorkbook } from "./point-xlsx-xml";

interface PointWorkbook {
  sheets: { name: string; rows: string[][] }[];
}

/**
 * 按工作簿顺序返回全部可选工作表。rows[i] 对应物理行 i + 1；跳过的行用 []，行内空位用 ""。
 * 不跳表头、不裁剪文本、不推断点位身份或默认值。任一部件失败均拒绝整本，不发布部分结果。
 */
export async function readPointWorkbook(file: File): Promise<PointWorkbook> {
  try {
    const book = await openWorkbook(file);
    const strings = sharedStrings(book.strings);
    const styles = numberFormats(book.styles);
    const budget = { cells: 0, units: 0 };
    const sheets = book.entries.map(({ name, path }) => ({
      name, rows: readRows(book.worksheet(path, name), name, strings, styles, budget)
    }));
    // 引用过的字符串优先报告单元格坐标；剩余共享项也不能夹带公式型文本。
    strings.forEach((text, i) => checkText(text, `共享文本第 ${i + 1} 项`));
    return { sheets };
  } catch (error) {
    if (error instanceof WorkbookError) throw error;
    throw new WorkbookError("无法读取工作簿，请检查文件是否损坏或另存为标准 .xlsx 后重试");
  }
}

// 以文本格式预置点表列（含只有表头的模板），避免后续在表格软件中录入编号、地址时被转成数值。
const STYLES = `<styleSheet xmlns="${MAIN}">`
  + '<fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>'
  + '<fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>'
  + '<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>'
  + '<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>'
  + '<cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>'
  + '<xf numFmtId="49" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/></cellXfs>'
  + '<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>';

/** 仅生成单工作表 .xlsx，不触发下载。调用方负责列顺序、表头及业务字段序列化。 */
export function writePointWorkbook(sheetName: string, rows: string[][]): Blob {
  checkSheetName(sheetName);
  check(Array.isArray(rows) && rows.length <= MAX_ROWS, `工作表最多 ${MAX_ROWS} 行（含表头）`);
  const indexes = new Map<string, number>();
  const strings: string[] = [];
  const data: string[] = [];
  let width = 1;
  let cells = 0;
  let units = 0;
  let length = 0;
  for (let i = 0; i < rows.length; i++) {
    const row = rows[i];
    check(Array.isArray(row) && row.length <= MAX_COLUMNS, `第 ${i + 1} 行无效或超过 ${MAX_COLUMNS} 列`);
    width = Math.max(width, row.length);
    const line = [`<row r="${i + 1}">`];
    for (let j = 0; j < row.length; j++) {
      const ref = `${columnName(j)}${i + 1}`;
      const text = row[j];
      checkText(text, `${sheetName}!${ref}`);
      cells++;
      units += text.length;
      check(cells <= MAX_CELLS && units <= MAX_TEXT, "工作簿单元格或文本总量超限");
      let index = indexes.get(text);
      if (index === undefined) {
        index = strings.length;
        indexes.set(text, index);
        const preserve = /^\s|\s$/u.test(text) ? ' xml:space="preserve"' : "";
        const item = `<si><t${preserve}>${escapeText(text)}</t></si>`;
        strings.push(item);
        length += item.length;
      }
      line.push(`<c r="${ref}" t="s"><v>${index}</v></c>`);
    }
    const record = line.join("") + "</row>";
    data.push(record);
    length += record.length;
    // 先阻止过大的中间字符串，最终 ZIP 仍按实际 UTF-8 字节及目录开销校验。
    check(length <= MAX_FILE_BYTES, "工作簿超过 1 MB，请拆分点表");
  }
  const sheet = `<worksheet xmlns="${MAIN}"><cols><col min="1" max="${width}" width="18" style="1" customWidth="1"/>`
    + `</cols><sheetData>${data.join("")}</sheetData></worksheet>`;
  const shared = cells ? `<sst xmlns="${MAIN}" count="${cells}" uniqueCount="${strings.length}">${strings.join("")}</sst>`
    : undefined;
  return saveWorkbook(sheetName, sheet, STYLES, shared);
}
