export const DEFAULT_BASE_URL = "http://127.0.0.1:9090/collector";

export function normalizeBaseUrl(baseUrl = DEFAULT_BASE_URL) {
  const trimmed = String(baseUrl || "").trim().replace(/\/+$/, "");
  if (!trimmed) {
    return DEFAULT_BASE_URL;
  }
  try {
    const parsed = new URL(trimmed);
    if (parsed.port === "9090" && (parsed.pathname === "" || parsed.pathname === "/")) {
      parsed.pathname = "/collector";
      return parsed.toString().replace(/\/+$/, "");
    }
  } catch {
    return DEFAULT_BASE_URL;
  }
  return trimmed;
}

export function buildHeaders(token = "") {
  const headers = { Accept: "application/json" };
  const trimmed = String(token || "").trim();
  if (trimmed) {
    headers["X-Collector-Token"] = trimmed;
  }
  return headers;
}

export function redactSecrets(text, secrets = []) {
  return secrets.filter(Boolean).reduce((current, secret) => current.split(secret).join("[REDACTED]"), String(text));
}

export function sanitizeForReport(value, options = {}) {
  const arrayLimit = options.arrayLimit ?? 5;
  const depthLimit = options.depthLimit ?? 5;
  return sanitizeValue(value, { arrayLimit, depthLimit, depth: 0 });
}

export function summarizeHealth(body) {
  const components = {};
  const rawComponents = isRecord(body?.components) ? body.components : {};
  for (const [name, value] of Object.entries(rawComponents)) {
    components[name] = isRecord(value) && value.status ? String(value.status) : "UNKNOWN";
  }
  return {
    status: body?.status ? String(body.status) : "UNKNOWN",
    components
  };
}

export function classifyHttpResult(result) {
  if (result.expectedStatus && result.status === result.expectedStatus) {
    return "PASS";
  }
  if (result.ok && result.status >= 200 && result.status < 300) {
    return "PASS";
  }
  return "FAIL";
}

export function buildMarkdownReport(report, secrets = []) {
  const lines = [
    "# Backend Smoke Report",
    "",
    `- 生成时间：${report.generatedAt}`,
    `- 服务地址：${report.baseUrl}`,
    `- Token provided：${report.tokenProvided ? "yes" : "no"}`,
    "",
    "| 检查项 | HTTP | 结果 | 说明 |",
    "|---|---:|---|---|"
  ];
  for (const result of report.results || []) {
    lines.push(`| ${result.name} | ${result.status ?? "-"} | ${result.classification || classifyHttpResult(result)} | ${escapeMarkdown(result.message || "")} |`);
  }
  if (report.authSkipped) {
    lines.push("", "> 未提供 `COLLECTOR_TOKEN`，已跳过需要鉴权的管理接口，只验证 public health 与 401 鉴权拒绝行为。");
  }
  return redactSecrets(lines.join("\n"), secrets);
}

function escapeMarkdown(value) {
  return String(value).replace(/\|/g, "\\|").replace(/\n/g, " ");
}

function sanitizeValue(value, context) {
  if (context.depth > context.depthLimit) {
    return "[TRUNCATED]";
  }
  if (Array.isArray(value)) {
    const kept = value.slice(0, context.arrayLimit).map((item) => sanitizeValue(item, { ...context, depth: context.depth + 1 }));
    if (value.length > context.arrayLimit) {
      kept.push({ truncated: value.length - context.arrayLimit });
    }
    return kept;
  }
  if (isRecord(value)) {
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [
      key,
      isSensitiveKey(key) ? "[REDACTED]" : sanitizeValue(item, { ...context, depth: context.depth + 1 })
    ]));
  }
  if (typeof value === "string" && value.length > 300) {
    return `${value.slice(0, 300)}...[TRUNCATED]`;
  }
  return value;
}

function isSensitiveKey(key) {
  return /(token|password|passwd|secret|credential|deviceSecret|accessKey|privateKey|cert|key)$/i.test(key)
    || /(token|password|passwd|secret|credential|deviceSecret|accessKey|privateKey|cert)/i.test(key);
}

function isRecord(value) {
  return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}
