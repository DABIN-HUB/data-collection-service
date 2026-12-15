import { check, checkSheetName, MAX_SHEETS } from "./point-xlsx-common";
import { readPackage, writePackage } from "./point-xlsx-zip";

export const MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
const OPC = "http://schemas.openxmlformats.org/package/2006";
const REL = `${OPC}/relationships`;
const DOC_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
const TYPES = `${OPC}/content-types`;
const SHEET_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml";
const REL_TYPE = "application/vnd.openxmlformats-package.relationships+xml";
const MANIFEST = "[Content_Types].xml";
const ROOT_RELS = "_rels/.rels";
const BOOK_RELS = "xl/_rels/workbook.xml.rels";
const BOOK = "xl/workbook.xml";
const STRINGS = "xl/sharedStrings.xml";
const STYLES = "xl/styles.xml";
const FIRST_SHEET = "xl/worksheets/sheet1.xml";
const BAD_PART = "工作簿缺少必要部件或部件类型不匹配";
const BAD_LINK = "工作簿关系无效，禁止外部引用、重复引用或未声明部件";
const BAD_XML = "工作簿 XML 无效或包含不安全的声明";
const XML = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>';

interface Part {
  root: string;
  ns: string;
  type: string;
  rel: string;
}

// 只接受点表所需的普通工作簿关系图；文件名、内容类型、关系类型和根节点必须同时匹配。
const PARTS = new Map<string, Part>([
  [BOOK, { root: "workbook", ns: MAIN, type: `${SHEET_TYPE}.sheet.main+xml`, rel: `${DOC_REL}/officeDocument` }],
  [STRINGS, { root: "sst", ns: MAIN, type: `${SHEET_TYPE}.sharedStrings+xml`, rel: `${DOC_REL}/sharedStrings` }],
  [STYLES, { root: "styleSheet", ns: MAIN, type: `${SHEET_TYPE}.styles+xml`, rel: `${DOC_REL}/styles` }],
  ["xl/theme/theme1.xml", {
    root: "theme", ns: "http://schemas.openxmlformats.org/drawingml/2006/main",
    type: "application/vnd.openxmlformats-officedocument.theme+xml", rel: `${DOC_REL}/theme`
  }],
  ["docProps/core.xml", {
    root: "coreProperties", ns: `${OPC}/metadata/core-properties`,
    type: "application/vnd.openxmlformats-package.core-properties+xml", rel: `${REL}/metadata/core-properties`
  }],
  ["docProps/app.xml", {
    root: "Properties", ns: "http://schemas.openxmlformats.org/officeDocument/2006/extended-properties",
    type: "application/vnd.openxmlformats-officedocument.extended-properties+xml", rel: `${DOC_REL}/extended-properties`
  }]
]);
const SHEET: Part = { root: "worksheet", ns: MAIN, type: `${SHEET_TYPE}.worksheet+xml`, rel: `${DOC_REL}/worksheet` };
const FOLDERS = new Set(["_rels/", "docProps/", "xl/", "xl/_rels/", "xl/worksheets/", "xl/theme/"]);

function part(path: string): Part | undefined {
  return /^xl\/worksheets\/sheet[1-9]\d{0,7}\.xml$/.test(path) ? SHEET : PARTS.get(path);
}

function allowed(path: string): boolean {
  return path === MANIFEST || path === ROOT_RELS || path === BOOK_RELS || FOLDERS.has(path) || !!part(path);
}

// 解码只做一次，避免把字面量 _x005F_x003D_ 递归解释成等号。
export function decodeText(text: string): string {
  return text.replace(/_x([0-9a-fA-F]{4})_/g, (_, hex: string) => String.fromCharCode(parseInt(hex, 16)));
}

export function escapeText(text: string): string {
  return text.replace(/_(?=x[0-9a-fA-F]{4}_)/g, "_x005F_")
    .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;").replace(/\r/g, "&#13;");
}

// 在创建 DOM 前限制嵌套、节点及属性规模。只允许 UTF-8 和预定义实体，拒绝 DTD、处理指令等。
function boundedXml(bytes: Uint8Array): string {
  const xml = new TextDecoder("utf-8", { fatal: true }).decode(bytes).replace(
    /^<\?xml\s+version=(["'])1\.0\1(?:\s+encoding=(["'])UTF-8\2)?(?:\s+standalone=(["'])(?:yes|no)\3)?\s*\?>/i, "");
  check(!xml.includes("<!") && !xml.includes("<?"), BAD_XML);
  let nodes = 0;
  let attributes = 0;
  let depth = 0;
  for (let pos = xml.indexOf("<"); pos >= 0; pos = xml.indexOf("<", pos + 1)) {
    const start = pos;
    const closing = xml[pos + 1] === "/";
    let quote = "";
    while (++pos < xml.length) {
      const char = xml[pos];
      check(pos - start <= 8192 && char !== "<", BAD_XML);
      if (quote) {
        if (char === quote) quote = "";
      } else if (char === ">") break;
      else if (char === "=") attributes++;
      else if (char === '"' || char === "'") quote = char;
    }
    check(pos < xml.length, BAD_XML);
    if (!closing) nodes++;
    if (closing) depth--;
    else if (xml[pos - 1] !== "/") depth++;
    check(depth >= 0 && depth <= 48 && nodes <= 210000 && attributes <= 300000, "工作簿 XML 结构超限");
  }
  check(depth === 0, BAD_XML);
  return xml;
}

const BLOCKED = /^(?:parsererror|f|formula\d*|definedName|external.*|dde.*|ole.*|hyperlink.*|connection.*|webPublish.*|control.*|macro.*|script|object|embed|iframe|include|AlternateContent|dataValidation.*|conditionalFormatting|mergeCells?|legacyDrawing.*|drawing|picture|tableParts?|pivot.*|smartTags?)$/i;
const DATA_PARENTS = new Map([
  ["sheets", "workbook"], ["sheet", "sheets"], ["sheetData", "worksheet"], ["row", "sheetData"],
  ["c", "row"], ["si", "sst"], ["v", "c"], ["is", "c"]
]);

function inspectXml(root: Element, label: string): void {
  const walker = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_ELEMENT);
  do {
    const node = walker.currentNode as Element;
    if (BLOCKED.test(node.localName)) {
      const ref = node.parentElement?.getAttribute("r") ?? "";
      const where = /^[A-Z]{1,3}\d{1,7}$/.test(ref) ? `!${ref}` : "";
      check(false, `${label}${where}：工作簿结构无效或含公式、外链、合并单元格等不支持的内容`);
    }
    // 防止错误嵌套的行、单元格或字符串被当成空白跳过。
    if (node.namespaceURI === MAIN) {
      const parent = DATA_PARENTS.get(node.localName);
      if (parent) {
        check(node.parentElement?.namespaceURI === MAIN && node.parentElement.localName === parent, BAD_PART);
        for (let child = node.firstChild; child; child = child.nextSibling) {
          check(node.localName === "v" || child.nodeType === Node.ELEMENT_NODE || !child.textContent?.trim(), BAD_PART);
        }
      }
    }
    for (const attr of Array.from(node.attributes)) {
      check(!/^(?:base|href|src|url|macro|on[a-z]+|formula\d*)$/i.test(attr.localName)
        && !(attr.localName === "TargetMode" && attr.value !== "Internal"), BAD_LINK);
    }
  } while (walker.nextNode());
}

function parseXml(files: Map<string, Uint8Array>, path: string, label = "工作簿"): Element {
  const bytes = files.get(path);
  check(bytes, BAD_PART);
  const descriptor = path === MANIFEST ? { root: "Types", ns: TYPES }
    : path === ROOT_RELS || path === BOOK_RELS ? { root: "Relationships", ns: REL } : part(path);
  check(descriptor, BAD_PART);
  const root = new DOMParser().parseFromString(boundedXml(bytes), "application/xml").documentElement;
  check(root && root.localName === descriptor.root && root.namespaceURI === descriptor.ns, BAD_XML);
  inspectXml(root, label);
  return root;
}

/** 只沿直接子节点解析，不能从扩展节点、其它命名空间或重复容器误取值。 */
export function children(parent: Element, name: string): Element[] {
  const result: Element[] = [];
  for (let node = parent.firstElementChild; node; node = node.nextElementSibling) {
    if (node.localName !== name) continue;
    check(node.namespaceURI === MAIN, BAD_PART);
    result.push(node);
  }
  return result;
}

export function optional(parent: Element, name: string): Element | undefined {
  const nodes = children(parent, name);
  check(nodes.length <= 1, BAD_PART);
  return nodes[0];
}

export function required(parent: Element, name: string): Element {
  const node = optional(parent, name);
  check(node, BAD_PART);
  return node;
}

function validateTypes(files: Map<string, Uint8Array>): void {
  const defaults = new Set<string>();
  const overrides = new Set<string>();
  for (const item of Array.from(parseXml(files, MANIFEST).children)) {
    check(item.namespaceURI === TYPES && !item.childElementCount, BAD_PART);
    const type = item.getAttribute("ContentType");
    if (item.localName === "Default") {
      const ext = item.getAttribute("Extension");
      check(ext && !defaults.has(ext) && ((ext === "xml" && type === "application/xml")
        || (ext === "rels" && type === REL_TYPE)), BAD_PART);
      defaults.add(ext);
    } else {
      const name = item.getAttribute("PartName");
      check(item.localName === "Override" && name && name.startsWith("/"), BAD_PART);
      const path = name.slice(1);
      check(files.has(path) && !overrides.has(path) && part(path)?.type === type, BAD_PART);
      overrides.add(path);
    }
  }
  check(defaults.has("rels") && overrides.size === files.size - 3, BAD_PART);
}

function relationships(files: Map<string, Uint8Array>, source: string): Map<string, string> {
  const book = source === BOOK_RELS;
  const result = new Map<string, string>();
  const targets = new Set<string>();
  for (const item of Array.from(parseXml(files, source).children)) {
    const id = item.getAttribute("Id");
    const target = item.getAttribute("Target");
    check(item.namespaceURI === REL && item.localName === "Relationship" && !item.childElementCount
      && id && /^[a-zA-Z_][\w.-]{0,127}$/.test(id) && !result.has(id) && target, BAD_LINK);
    // 仅按包内根路径或工作簿所在目录拼接；不解析 URL、转义路径和上级目录。
    const path = target.startsWith("/") ? target.slice(1) : (book ? "xl/" : "") + target;
    check(files.has(path) && !targets.has(path) && part(path)?.rel === item.getAttribute("Type")
      && book === (path.startsWith("xl/") && path !== BOOK), BAD_LINK);
    result.set(id, path);
    targets.add(path);
  }
  return result;
}

export async function openWorkbook(file: File) {
  const files = await readPackage(file, allowed);
  validateTypes(files);
  const rootLinks = relationships(files, ROOT_RELS);
  const links = relationships(files, BOOK_RELS);
  check(rootLinks.size + links.size === files.size - 3, BAD_LINK);
  const book = parseXml(files, BOOK);
  const list = required(book, "sheets");
  const sheets = children(list, "sheet");
  const paths = new Set(Array.from(links.values()).filter((path) => part(path) === SHEET));
  check(sheets.length > 0 && sheets.length <= MAX_SHEETS && list.childElementCount === sheets.length
    && sheets.length === paths.size, `工作表结构无效或超过 ${MAX_SHEETS} 张`);
  const names = new Set<string>();
  const ids = new Set<string>();
  const entries = sheets.map((sheet) => {
    const path = links.get(sheet.getAttributeNS(DOC_REL, "id") ?? "");
    const id = sheet.getAttribute("sheetId");
    const name = decodeText(sheet.getAttribute("name") ?? "");
    checkSheetName(name);
    check(path && paths.delete(path) && id && /^[1-9]\d{0,8}$/.test(id) && !ids.has(id)
      && !names.has(name.toUpperCase()), "工作表名称、标识或引用重复或无效");
    check((sheet.getAttribute("state") ?? "visible") === "visible", "请移除或取消隐藏工作表后再导入");
    names.add(name.toUpperCase());
    ids.add(id);
    return { name, path };
  });
  // 扫描所有可选部件，不因它们不参与点表映射而放过危险内容。各表按需逐一建树、释放。
  for (const path of files.keys()) {
    if (path.startsWith("docProps/") || path.startsWith("xl/theme/")) parseXml(files, path);
  }
  return {
    entries,
    styles: files.has(STYLES) ? parseXml(files, STYLES) : undefined,
    strings: files.has(STRINGS) ? parseXml(files, STRINGS) : undefined,
    worksheet: (path: string, name: string) => parseXml(files, path, name)
  };
}

function relXml(paths: string[]): string {
  return XML + `<Relationships xmlns="${REL}">` + paths.map((path, i) =>
    `<Relationship Id="rId${i + 1}" Type="${part(path)?.rel}" Target="/${path}"/>`).join("") + "</Relationships>";
}

export function saveWorkbook(name: string, worksheet: string, styles: string, strings?: string): Blob {
  const bookParts = [FIRST_SHEET, STYLES];
  if (strings) bookParts.push(STRINGS);
  const types = `<Types xmlns="${TYPES}"><Default Extension="rels" ContentType="${REL_TYPE}"/>`
    + '<Default Extension="xml" ContentType="application/xml"/>'
    + [BOOK, ...bookParts].map((path) => `<Override PartName="/${path}" ContentType="${part(path)?.type}"/>`).join("")
    + "</Types>";
  const workbook = `<workbook xmlns="${MAIN}" xmlns:r="${DOC_REL}"><sheets>`
    + `<sheet name="${escapeText(name)}" sheetId="1" r:id="rId1"/></sheets></workbook>`;
  const parts = new Map([
    [MANIFEST, XML + types], [ROOT_RELS, relXml([BOOK])], [BOOK, XML + workbook],
    [BOOK_RELS, relXml(bookParts)], [STYLES, XML + styles], [FIRST_SHEET, XML + worksheet]
  ]);
  if (strings) parts.set(STRINGS, XML + strings);
  return writePackage(parts);
}
