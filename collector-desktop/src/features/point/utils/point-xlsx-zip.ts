import { check, MAX_FILE_BYTES, WorkbookError, XLSX_TYPE } from "./point-xlsx-common";

const LOCAL = 0x04034b50;
const CENTRAL = 0x02014b50;
const END = 0x06054b50;
const DESCRIPTOR = 0x08074b50;
const UTF8 = 0x0800;
const HAS_DESCRIPTOR = 8;
const DEFLATE = 8;
const MAX_PARTS = 40;
const MAX_PART_BYTES = 6 * MAX_FILE_BYTES;
const MAX_TOTAL_BYTES = 8 * MAX_FILE_BYTES;
const MAX_RATIO = 150;
const BAD_ZIP = "工作簿压缩包损坏或结构不受支持，请另存为标准 .xlsx 文件";
const TOO_LARGE = "工作簿超过 1 MB，请拆分点表";

interface Entry {
  name: string;
  offset: number;
  flags: number;
  method: number;
  crc: number;
  packed: number;
  size: number;
}

// ZIP 的 CRC-32 使用低位在前的多项式，校验的是解压后的原始字节。
const CRC_TABLE = Uint32Array.from({ length: 256 }, (_, index) => {
  let value = index;
  for (let i = 0; i < 8; i++) value = (value >>> 1) ^ ((value & 1) ? 0xedb88320 : 0);
  return value;
});

function crc32(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (const byte of bytes) crc = (crc >>> 8) ^ CRC_TABLE[(crc ^ byte) & 255];
  return (crc ^ 0xffffffff) >>> 0;
}

function readName(view: DataView, start: number, length: number, extra: number): string {
  const end = start + length + extra;
  check(length > 0 && length <= 128 && end <= view.byteLength, BAD_ZIP);
  const name = String.fromCharCode(...new Uint8Array(view.buffer, start, length));
  check(/^[A-Za-z0-9_.[\]/-]+$/u.test(name) && !name.startsWith("/") && !name.includes("//")
    && !name.split("/").some((part) => part === "." || part === ".."), "工作簿含不安全的部件路径");
  // 禁止 ZIP64、重定向文件名及加密扩展，避免另一套大小、路径或加密解释。
  for (let p = start + length; p < end;) {
    check(p + 4 <= end && ![1, 0x7075, 0x0017, 0x9901].includes(view.getUint16(p, true)), BAD_ZIP);
    p += 4 + view.getUint16(p + 2, true);
    check(p <= end, BAD_ZIP);
  }
  return name;
}

function directory(view: DataView, allowed: (name: string) => boolean): { entries: Entry[]; start: number } {
  // 只接受单卷、无注释的普通 ZIP。先检查全包目录和资源预算，再读取任何 XML。
  const end = view.byteLength - 22;
  check(end >= 0 && view.getUint32(end, true) === END && view.getUint32(end + 4, true) === 0
    && view.getUint16(end + 20, true) === 0, BAD_ZIP);
  const count = view.getUint16(end + 10, true);
  const start = view.getUint32(end + 16, true);
  check(count > 0 && count <= MAX_PARTS && count === view.getUint16(end + 8, true)
    && start + view.getUint32(end + 12, true) === end, BAD_ZIP);
  const entries: Entry[] = [];
  const names = new Set<string>();
  let total = 0;
  let p = start;
  for (let i = 0; i < count; i++) {
    check(p + 46 <= end && view.getUint32(p, true) === CENTRAL && !view.getUint16(p + 34, true), BAD_ZIP);
    const length = view.getUint16(p + 28, true);
    const extra = view.getUint16(p + 30, true);
    const name = readName(view, p + 46, length, extra);
    check(!names.has(name.toLowerCase()) && allowed(name), "工作簿含重复或不支持的部件，禁止宏、附件及外部链接");
    names.add(name.toLowerCase());
    const entry = {
      name, offset: view.getUint32(p + 42, true), flags: view.getUint16(p + 8, true),
      method: view.getUint16(p + 10, true), crc: view.getUint32(p + 16, true),
      packed: view.getUint32(p + 20, true), size: view.getUint32(p + 24, true)
    };
    const deflate = entry.method === DEFLATE;
    const kind = view.getUint16(p + 40, true) & 0xf000;
    check(!kind || kind === (name.endsWith("/") ? 0x4000 : 0x8000), BAD_ZIP);
    check((deflate || entry.method === 0) && !(entry.flags & ~(UTF8 | HAS_DESCRIPTOR | (deflate ? 6 : 0))),
      "不支持加密工作簿或该压缩方式");
    check((deflate || entry.packed === entry.size) && (name.endsWith("/") ? entry.size === 0 : entry.size > 0), BAD_ZIP);
    total += entry.size;
    check(entry.size <= MAX_PART_BYTES && total <= MAX_TOTAL_BYTES && entry.size <= entry.packed * MAX_RATIO,
      "工作簿解压大小或压缩比超限，请拆分点表");
    entries.push(entry);
    p += 46 + length + extra + view.getUint16(p + 32, true);
  }
  check(p === end, BAD_ZIP);
  return { entries: entries.sort((a, b) => a.offset - b.offset), start };
}

function payload(view: DataView, entry: Entry, end: number): Uint8Array {
  // 本地头、可选数据描述符和中央目录必须一致；各记录严密相接，不允许重叠或隐藏记录。
  const p = entry.offset;
  check(p + 30 <= end && view.getUint32(p, true) === LOCAL && view.getUint16(p + 6, true) === entry.flags
    && view.getUint16(p + 8, true) === entry.method, BAD_ZIP);
  const length = view.getUint16(p + 26, true);
  const extra = view.getUint16(p + 28, true);
  check(readName(view, p + 30, length, extra) === entry.name, BAD_ZIP);
  const start = p + 30 + length + extra;
  const after = start + entry.packed;
  const descriptor = (entry.flags & HAS_DESCRIPTOR) !== 0;
  check(after <= end, BAD_ZIP);
  let values = after;
  if (descriptor && end - after === 16) {
    check(view.getUint32(after, true) === DESCRIPTOR, BAD_ZIP);
    values += 4;
  }
  check(values + (descriptor ? 12 : 0) === end, BAD_ZIP);
  [entry.crc, entry.packed, entry.size].forEach((expected, i) => {
    const header = view.getUint32(p + 14 + i * 4, true);
    check(header === expected || (descriptor && !header), BAD_ZIP);
    if (descriptor) check(view.getUint32(values + i * 4, true) === expected, BAD_ZIP);
  });
  return new Uint8Array(view.buffer, start, entry.packed);
}

async function inflate(input: Uint8Array, size: number): Promise<Uint8Array> {
  let decoder: DecompressionStream;
  try {
    decoder = new DecompressionStream("deflate-raw");
  } catch {
    throw new WorkbookError("当前环境不支持工作簿原始压缩流解码，请升级浏览器或客户端");
  }
  // 防止伪造解压长度：按需小块喂入，逐块核对实际产出，不先整体解压再检查。
  let pos = 0;
  const stream = new ReadableStream<BufferSource>({
    pull(controller) {
      const next = Math.min(pos + 1024, input.length);
      if (next > pos) controller.enqueue(input.slice(pos, next));
      pos = next;
      if (pos === input.length) controller.close();
    }
  });
  const reader = stream.pipeThrough(decoder).getReader();
  const out = new Uint8Array(size);
  let written = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (written + value.length > size) {
        await reader.cancel();
        throw new WorkbookError("工作簿实际解压大小超过声明值");
      }
      out.set(value, written);
      written += value.length;
    }
  } finally {
    reader.releaseLock();
  }
  check(written === size, BAD_ZIP);
  return out;
}

export async function readPackage(file: File, allowed: (name: string) => boolean): Promise<Map<string, Uint8Array>> {
  check(/\.xlsx$/i.test(file.name), "仅支持 .xlsx 工作簿");
  check(file.size > 0 && file.size <= MAX_FILE_BYTES, file.size ? TOO_LARGE : "工作簿为空");
  const view = new DataView(await file.arrayBuffer());
  check(view.byteLength === file.size, BAD_ZIP);
  const { entries, start } = directory(view, allowed);
  check(entries[0].offset === 0, BAD_ZIP);
  const inputs = entries.map((entry, i) => payload(view, entry, entries[i + 1]?.offset ?? start));
  const parts = new Map<string, Uint8Array>();
  for (const [i, entry] of entries.entries()) {
    const bytes = entry.method === DEFLATE ? await inflate(inputs[i], entry.size) : inputs[i];
    check(crc32(bytes) === entry.crc, "工作簿部件校验失败，请重新导出");
    if (!entry.name.endsWith("/")) parts.set(entry.name, bytes);
  }
  return parts;
}

/** 同步导出使用 ZIP 存储模式。写入固定日期和 UTF-8 标记，不依赖宿主时区或异步压缩器。 */
export function writePackage(parts: Map<string, string>): Blob {
  const encoder = new TextEncoder();
  const records: BlobPart[] = [];
  const directoryRecords: BlobPart[] = [];
  let offset = 0;
  let directorySize = 0;
  for (const [path, xml] of parts) {
    const name = encoder.encode(path);
    const bytes = encoder.encode(xml);
    const local = new DataView(new ArrayBuffer(30));
    local.setUint32(0, LOCAL, true);
    local.setUint16(4, 20, true);
    local.setUint16(6, UTF8, true);
    local.setUint16(12, 33, true);
    local.setUint32(14, crc32(bytes), true);
    local.setUint32(18, bytes.length, true);
    local.setUint32(22, bytes.length, true);
    local.setUint16(26, name.length, true);
    const central = new DataView(new ArrayBuffer(46));
    central.setUint32(0, CENTRAL, true);
    central.setUint16(4, 20, true);
    new Uint8Array(central.buffer).set(new Uint8Array(local.buffer, 4), 6);
    central.setUint32(42, offset, true);
    records.push(local.buffer, name, bytes);
    directoryRecords.push(central.buffer, name);
    offset += 30 + name.length + bytes.length;
    directorySize += 46 + name.length;
    check(offset + directorySize + 22 <= MAX_FILE_BYTES, TOO_LARGE);
  }
  const end = new DataView(new ArrayBuffer(22));
  end.setUint32(0, END, true);
  end.setUint16(8, parts.size, true);
  end.setUint16(10, parts.size, true);
  end.setUint32(12, directorySize, true);
  end.setUint32(16, offset, true);
  return new Blob([...records, ...directoryRecords, end.buffer], { type: XLSX_TYPE });
}
