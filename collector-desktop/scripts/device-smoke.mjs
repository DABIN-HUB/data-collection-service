import { createServer } from "node:net";
import { once } from "node:events";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { withField, saveFieldReport } from "./backend-smoke.mjs";
import { buildDeviceSmokePayload, buildMarkdownReport, classifyDeviceSmokeStep } from "./device-smoke-utils.mjs";

function requireTrue(value) {
  if (!value) throw new Error("设备归属、操作回执或回读未通过");
}

export async function exerciseDevice(context, payload, exercise, summarize = () => ({})) {
  const { request, deviceId, baseUrl, outputDir } = context;
  const steps = [];
  const report = { generatedAt: new Date().toISOString(), baseUrl, deviceId, steps, created: false, stopped: false, deleted: false };
  const local = `/api/config/local/device/${deviceId}`;
  const runtime = `/api/device/${deviceId}`;
  let revision;
  let startAttempted = false;

  async function step(name, method, path, body, options = {}) {
    const result = await request(name, method, path, body, options);
    result.classification = classifyDeviceSmokeStep(result);
    if (result.status !== 200 || result.body?.machineCode || (method !== "GET" && result.classification === "EXPECTED_FAIL" &&
      !(name === "start-local" && result.body?.data?.accepted === false))) result.classification = "FAIL";
    steps.push({ name, path, method, status: result.status, message: result.message,
      classification: result.classification, summary: summarize(name, result) });
    requireTrue(result.classification !== "FAIL");
    return result;
  }
  function own(data) {
    requireTrue(data?.deviceId === deviceId && data.configSource === "local" && data.temporaryConfig === true);
  }
  function dataOf(result) {
    requireTrue(result.body?.code === 200 && result.body.status === "success" && result.body.data?.deviceId === deviceId);
    return result.body.data;
  }
  async function detail(expected) {
    const data = dataOf(await step("get-local", "GET", local));
    own(data);
    own(data.bundle?.device);
    const { connection, points } = data.bundle;
    requireTrue(connection?.deviceId === deviceId && connection.host === "127.0.0.1" && connection.port === payload.connection.port &&
      points?.length === 1 && points[0].deviceId === deviceId && points[0].pointId === payload.points[0].pointId);
    requireTrue(Number.isSafeInteger(data.persistedRevision) && data.persistedRevision >= 0 &&
      (expected === undefined || expected === data.persistedRevision));
    return data;
  }
  async function update(field, body) {
    const current = await detail(revision);
    // 专项 PUT 的回执没有修订。提交中断不再清理；成功后从同一独立实例定向回读。
    revision = undefined;
    dataOf(await step(`update-${field}`, "PUT", `/api/config/device/${deviceId}/${field}?baseRevision=${current.persistedRevision}`, body));
    const updated = await detail();
    requireTrue(updated.persistedRevision >= current.persistedRevision);
    revision = updated.persistedRevision;
  }
  async function start(allowBusinessError = false) {
    await detail(revision);
    startAttempted = true;
    const beforeStart = revision;
    revision = undefined;
    const result = await step("start-local", "POST", `${runtime}/start-local`, undefined, { allowBusinessError });
    requireTrue(result.body.data?.deviceId === deviceId && (result.body.data.accepted === true || result.classification === "EXPECTED_FAIL"));
    revision = beforeStart;
  }
  async function cleanup() {
    if (revision === undefined) return;
    if (startAttempted) {
      await detail(revision);
      const stopped = dataOf(await step("stop-device", "POST", `${runtime}/stop`));
      requireTrue(stopped.accepted === true);
      const running = await step("is-running-after-stop", "GET", `${runtime}/running`);
      requireTrue(running.body.deviceId === deviceId && running.body.running === false);
      report.stopped = true;
    }
    const current = await detail(revision);
    revision = undefined;
    own(dataOf(await step("delete-local", "DELETE", `${local}?baseRevision=${current.persistedRevision}`)));
    const list = (await step("list-devices-after-delete", "GET", "/api/config/devices")).body;
    requireTrue(list.code === 200 && list.data?.count === 0 && Array.isArray(list.data.devices) && list.data.devices.length === 0);
    report.deleted = true;
  }
  try {
    payload.overwrite = false;
    payload.startAfterSave = false;
    payload.baseRevision = 0;
    const receipt = dataOf(await step("create-local", "POST", "/api/config/local/devices", payload));
    own(receipt);
    requireTrue(receipt.saved === true && receipt.started === false && receipt.startRequested === false && Number.isSafeInteger(receipt.persistedRevision));
    revision = (await detail(receipt.persistedRevision)).persistedRevision;
    report.created = true;
    await exercise({ step, update, start, detail: () => detail(revision), report });
  } catch {
    steps.push({ name: "exercise", classification: "FAIL", message: "运行或回执未通过，不重放变更" });
    process.exitCode = 1;
  } finally {
    try { await cleanup(); } catch {
      steps.push({ name: "cleanup", classification: "FAIL", message: "未确认收尾，保留现场，不重删" });
      process.exitCode = 1;
    }
    saveFieldReport(outputDir, "device-smoke", report, buildMarkdownReport(report));
  }
}

async function main(context) {
  // 本入口只验证设备操作，不把固定端口上碰巧存在的服务当作模拟器。
  const endpoint = createServer((socket) => socket.destroy());
  endpoint.listen({ host: "127.0.0.1", port: 0, exclusive: true });
  await once(endpoint, "listening");
  try {
    const { deviceId } = context;
    const payload = buildDeviceSmokePayload(deviceId);
    payload.device.port = payload.connection.port = endpoint.address().port;
    await exerciseDevice(context, payload, async ({ step, update, start }) => {
      const config = `/api/config/device/${deviceId}`;
      await step("get-device", "GET", config);
      await step("get-connection", "GET", `${config}/connection`);
      await step("get-points", "GET", `${config}/points?includeAdaptive=true`);
      await update("connection", payload.connection);
      await update("points", payload.points);
      await step("get-diff", "GET", `${config}/diff`);
      await start(true);
      await step("get-status", "GET", `/api/device/${deviceId}/status`);
      await step("is-running", "GET", `/api/device/${deviceId}/running`);
    });
  } finally { await new Promise((done) => endpoint.close(done)); }
}

if (process.argv[1] && resolve(process.argv[1]).toLowerCase() === fileURLToPath(import.meta.url).toLowerCase()) {
  withField("device", main).catch(() => { console.error("设备冒烟或收尾失败"); process.exitCode = 1; });
}
