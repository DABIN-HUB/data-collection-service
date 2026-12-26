import { spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { writeFileSync } from "node:fs";
import { buildMarkdownReport, classifyHttpResult, summarizeHealth } from "./backend-smoke-utils.mjs";

// 只和亲自启动的隔离助手交换请求。令牌由助手生成和注入，Node 不读取现役凭据。
export async function withField(mode, run) {
  if (process.platform !== "win32" || ["COLLECTOR_BASE_URL", "COLLECTOR_TOKEN", "COLLECTOR_SMOKE_DEVICE_ID",
    "COLLECTOR_EXTENDED_SMOKE_DEVICE_ID", "COLLECTOR_MODBUS_SMOKE_DEVICE_ID"].some((key) => Object.hasOwn(process.env, key))) {
    throw new Error("禁止指定已有服务、令牌或设备");
  }
  const env = {};
  for (const key of ["SystemRoot", "WINDIR", "JAVA_HOME", "LOCALAPPDATA", "TEMP", "TMP", "FIELD_SMOKE_JAR",
    "FIELD_SMOKE_JAR_SHA256", "FIELD_SMOKE_REDIS_EXE", "FIELD_SMOKE_REDIS_SHA256"]) {
    if (process.env[key]) env[key] = process.env[key];
  }
  const bridge = join(import.meta.dirname, "../../scripts/FieldSmokeIsolation.ps1");
  const child = spawn(join(env.SystemRoot, "System32/WindowsPowerShell/v1.0/powershell.exe"),
    ["-NoProfile", "-NonInteractive", "-File", bridge, "-FrontendBridge", mode], {
      env, stdio: ["pipe", "pipe", "inherit"], windowsHide: true
    });
  const exit = new Promise((done) => {
    child.once("error", () => done(-1));
    child.once("close", done);
  });
  child.stdin.on("error", () => { process.exitCode = 1; });
  const lines = createInterface({ input: child.stdout, crlfDelay: Infinity })[Symbol.asyncIterator]();
  async function receive() {
    const line = await lines.next();
    if (line.done) throw new Error("隔离通道已关闭");
    return JSON.parse(line.value);
  }
  async function request(name, method, path, body, options = {}) {
    child.stdin.write(`${JSON.stringify({ method, path, body: JSON.stringify(body) ?? null, authenticated: !options.anonymous })}\n`);
    const reply = await receive();
    const parsed = JSON.parse(reply.body);
    const ok = reply.status >= 200 && reply.status < 300 && parsed !== null && typeof parsed === "object" &&
      parsed.status !== "error" && (parsed.code == null || parsed.code === 200);
    return { name, method, path, status: reply.status, ok, body: parsed, message: `HTTP ${reply.status}`,
      expectedStatus: options.expectedStatus, allowBusinessError: Boolean(options.allowBusinessError) };
  }
  let exitCode;
  try {
    const context = await receive();
    if (!/^field_[0-9a-f]{32}$/.test(context.deviceId)) throw new Error("隔离标识无效");
    await run({ ...context, request });
  } finally {
    child.stdin.end();
    exitCode = await exit;
    if (exitCode !== 0) process.exitCode = 1;
  }
  if (exitCode !== 0) throw new Error("隔离环境或收尾失败");
}

export function saveFieldReport(root, name, report, markdown) {
  writeFileSync(join(root, `${name}.json`), JSON.stringify(report, null, 2), { flag: "wx" });
  writeFileSync(join(root, `${name}.md`), markdown, { flag: "wx" });
  console.log(markdown);
}

async function main({ baseUrl, outputDir, request }) {
  const results = [];
  const health = await request("health", "GET", "/health", undefined, { anonymous: true });
  health.message = `health=${summarizeHealth(health.body).status}`;
  results.push(health);
  results.push(await request("protocols-without-token", "GET", "/api/protocols", undefined, { anonymous: true, expectedStatus: 401 }));
  for (const [name, path] of [["protocols", "/api/protocols"], ["config-summary", "/api/config/summary"],
    ["devices", "/api/config/devices"], ["monitor-runtime", "/monitor/runtime"], ["monitor-report", "/monitor/report"]]) {
    results.push(await request(name, "GET", path));
  }
  for (const item of results) {
    item.classification = item.expectedStatus ? (item.status === item.expectedStatus ? "PASS" : "FAIL") : classifyHttpResult(item);
  }
  const report = { generatedAt: new Date().toISOString(), baseUrl, tokenProvided: true, authSkipped: false,
    results: results.map(toReportResult) };
  saveFieldReport(outputDir, "backend-smoke", report, buildMarkdownReport(report));
  if (results.some((item) => item.classification === "FAIL")) process.exitCode = 1;
}
function toReportResult(result) {
  return {
    name: result.name,
    path: result.path,
    status: result.status,
    ok: result.ok,
    expectedStatus: result.expectedStatus,
    message: result.message,
    classification: result.classification,
    summary: summarizeEndpoint(result.name, result.body)
  };
}

function summarizeEndpoint(name, body) {
  const payload = unwrapData(body);
  if (name === "health") {
    return summarizeHealth(payload || body);
  }
  if (name === "protocols") {
    const rows = extractRows(payload, ["protocols", "items", "rows"]);
    return {
      protocolCount: rows.length,
      protocols: rows.slice(0, 20).map((item) => String(item.protocol || item.code || item.name || "")),
      connectionFieldCount: rows.reduce((sum, item) => sum + (Array.isArray(item.connectionFields) ? item.connectionFields.length : 0), 0),
      pointFieldCount: rows.reduce((sum, item) => sum + (Array.isArray(item.pointFields) ? item.pointFields.length : 0), 0)
    };
  }
  if (name === "devices") {
    const rows = extractRows(payload, ["devices", "items", "rows"]);
    return {
      deviceCount: rows.length,
      protocols: [...new Set(rows.map((item) => String(item.protocolType || item.connectionType || item.protocol || "")).filter(Boolean))],
      sampleDeviceFields: rows[0] ? Object.keys(rows[0]).slice(0, 30) : []
    };
  }
  if (name === "config-summary") {
    const summary = readRecord(payload);
    const cacheStats = readRecord(summary.cacheStats);
    return {
      deviceCount: cacheStats.deviceCount ?? summary.deviceCount ?? null,
      pointCount: cacheStats.pointCount ?? summary.pointCount ?? null,
      connectionCount: cacheStats.connectionCount ?? summary.connectionCount ?? null,
      serviceId: summary.serviceId || "",
      listenerCount: summary.listenerCount ?? null
    };
  }
  if (name === "monitor-runtime") {
    const runtime = readRecord(payload);
    const components = Array.isArray(runtime.components) ? runtime.components : [];
    const devices = readRecord(runtime.devices);
    const system = readRecord(runtime.system);
    return {
      level: runtime.level || runtime.status || "UNKNOWN",
      componentCount: components.length,
      components: components.slice(0, 10).map((item) => ({
        code: item.code || "",
        name: item.name || "",
        level: item.level || item.status || "UNKNOWN",
      })),
      riskCount: Array.isArray(runtime.risks) ? runtime.risks.length : null,
      devices: {
        expectedConnections: devices.expectedConnections ?? null,
        totalConnections: devices.totalConnections ?? null,
        activeConnections: devices.activeConnections ?? null
      },
      system: {
        processCpuLoad: system.processCpuLoad,
        threadCount: system.threadCount,
        outboxPendingCount: system.outboxPendingCount,
        outboxIsolatedCount: system.outboxIsolatedCount
      }
    };
  }
  if (name === "monitor-report") {
    const report = readRecord(payload);
    const outbox = readRecord(report.outbox);
    const ackRuntime = readRecord(report.ackRuntime);
    const processors = Array.isArray(report.processors) ? report.processors : [];
    return {
      status: report.status || report.level || "UNKNOWN",
      outbox: {
        pendingCount: outbox.pendingCount ?? outbox.pending ?? null,
        isolatedCount: outbox.isolatedCount ?? null
      },
      ackRuntime: {
        pendingCount: ackRuntime.pendingCount ?? null,
        timeoutCount: ackRuntime.timeoutCount ?? null
      },
      processorCount: processors.length,
      processors: processors.slice(0, 10).map((item) => ({
        name: item.name || item.type || item.channel || "",
        status: item.status || item.enabled || ""
      }))
    };
  }
  return {};
}

function unwrapData(body) {
  if (body && typeof body === "object" && !Array.isArray(body) && Object.prototype.hasOwnProperty.call(body, "data")) {
    return body.data;
  }
  return body;
}

function extractRows(value, keys) {
  if (Array.isArray(value)) {
    return value;
  }
  if (value && typeof value === "object") {
    for (const key of keys) {
      if (Array.isArray(value[key])) {
        return value[key];
      }
    }
  }
  return [];
}

function readRecord(value) {
  return value && typeof value === "object" && !Array.isArray(value) ? value : {};
}

if (process.argv[1] && resolve(process.argv[1]).toLowerCase() === fileURLToPath(import.meta.url).toLowerCase()) {
  withField("backend", main).catch(() => { console.error("后端冒烟失败，未复用现役实例"); process.exitCode = 1; });
}
