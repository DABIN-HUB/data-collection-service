import { writePointWorkbook } from "@/features/point/utils/point-xlsx";
import { iso, type Report } from "./evidence";
import { isDelivery } from "./project-report";

/** 仅接受报告投影，禁止透传设备、连接、报文、日志或异常。原生工作簿仍执行自身公式、字节和行列上限。 */
export function output(report: Report, filtered: string[][], label: string, validity: string, action: "xlsx" | "print" | "list", part: number) {
  const delivery = isDelivery(report);
  const evidence = delivery ? report.devices.flatMap((device, i) => device.facts.map(([key, value]) => [`设备 ${i + 1} · ${key}`, value])) : [];
  const facts = [["报告", report.title], ["验收人", report.actor], ["冻结时间", iso(report.generatedAt)],
    ["适用性", validity], ...report.facts, ["明细筛选", label || "全部"], ["匹配 / 全量", `${filtered.length} / ${report.rows.length}`], ...evidence];
  if (action === "print") {
    printSnapshot(facts, report.headers, filtered, delivery);
    return;
  }
  const from = (part - 1) * PART_SIZE;
  const details = filtered.slice(from, from + PART_SIZE);
  const block = ["本卷明细", details.length ? `${from + 1} 至 ${from + details.length}，共 ${filtered.length} 条` : "无匹配行"];
  const blob = action === "list" ? new Blob([JSON.stringify({ summary: Object.fromEntries(facts),
    items: filtered.map(row => delivery ? { deviceId: row[0], pointId: row[1], state: row[2], requirement: row[4],
      confirmation: row[5], revision: row[6], version: row[7], generation: row[8], observedAt: row[9] } : row[0]) }, null, 2)],
    { type: "application/json;charset=utf-8" }) : writePointWorkbook("验收明细", [...facts, block, [], report.headers, ...details]);
  const anchor = document.createElement("a");
  const url = URL.createObjectURL(blob);
  try {
    anchor.href = url;
    anchor.download = `${report.title}-${report.generatedAt}-${action === "list" ? "清单.json" : `${part}.xlsx`}`;
    anchor.click();
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}

export const PART_SIZE = 200;

/** 独立打印文档仅包含已授权的冻结投影；所有文字按纯文本插入，不打印宿主页。 */
function printSnapshot(facts: string[][], headers: string[], rows: string[][], delivery: boolean) {
  const frame = document.createElement("iframe");
  frame.setAttribute("aria-hidden", "true");
  frame.style.cssText = "position:fixed;width:1px;height:1px;left:-10px;top:0;border:0";
  document.body.appendChild(frame);
  try {
    const doc = frame.contentDocument;
    const view = frame.contentWindow;
    if (!doc || !view) throw new Error();
    const style = doc.createElement("style");
    style.textContent = "@page {size:landscape;margin:12mm} body{font:11pt sans-serif;overflow-wrap:anywhere} table{width:100%;border-collapse:collapse} td,th{padding:5px;border-bottom:1px solid #999;text-align:left}tr{break-inside:avoid}";
    doc.head.appendChild(style);
    for (const [key, value] of facts) {
      const line = doc.createElement("p");
      line.textContent = `${key}：${value}`;
      doc.body.appendChild(line);
    }
    const table = doc.createElement("table");
    const head = table.createTHead().insertRow();
    // 项目明细列多，按点换行以免横向裁切；和工作簿使用同一份完整投影。
    for (const key of delivery ? [headers[0], headers[1], "冻结明细"] : headers) head.insertCell().textContent = key;
    const body = table.createTBody();
    for (const row of rows) {
      const line = body.insertRow();
      const cells = delivery ? [row[0], row[1], row.slice(2).map((value, i) => `${headers[i + 2]}：${value}`).join("；")] : row;
      for (const value of cells) line.insertCell().textContent = value;
    }
    doc.body.appendChild(table);
    view.focus();
    view.print();
  } finally {
    frame.remove();
  }
}
