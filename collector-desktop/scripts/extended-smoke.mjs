import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { withField } from "./backend-smoke.mjs";
import { exerciseDevice } from "./device-smoke.mjs";
import { buildDeviceSmokePayload } from "./device-smoke-utils.mjs";
import { startModbusTcpSimulator } from "./modbus-simulator-utils.mjs";

async function main(context, simulator, extended) {
  const { deviceId } = context;
  const pointId = `${deviceId}_temperature`;
  const alarmId = `${deviceId}_synthetic_alarm`;
  if (simulator.host !== "127.0.0.1" || !Number.isInteger(simulator.port) || simulator.port < 1024) throw new Error("非本轮回环模拟端");
  const payload = extended ? buildExtendedPayload(deviceId) : buildDeviceSmokePayload(deviceId);
  payload.device.collectionInterval = 1;
  payload.device.port = payload.connection.port = simulator.port;
  await exerciseDevice(context, payload, async ({ step: runStep, start, detail, report }) => {
    await start();
    await waitForRealtimeValue(runStep, deviceId, pointId, simulator);
    report.modbusRequestCount = simulator.requests.length;
    if (!extended) {
      await runStep("get-status-final", "GET", `/api/device/${deviceId}/status`);
      const final = await runStep("get-realtime-final", "GET", `/api/data/device/${deviceId}`);
      if (!matchesSample(final.body, deviceId, pointId)) throw new Error("末次点值未确认");
      return;
    }
    const now = Date.now();
    await runStep("history-point", "GET", `/api/data/history/device/${encodeURIComponent(deviceId)}/point/${encodeURIComponent(pointId)}?startTs=${now - 60000}&endTs=${now + 60000}&limit=20`);
    await runStep("history-alarms-device", "GET", `/api/data/history/device/${encodeURIComponent(deviceId)}/alarms?pointId=${encodeURIComponent(pointId)}&limit=20`);
    await runStep("ack-alarm", "POST", `/api/ops/alarms/${encodeURIComponent(alarmId)}/acknowledge`, {
      note: "P13 扩展 smoke 合成告警确认",
      idempotencyKey: `${alarmId}-idem`
    });
    await runStep("query-ack", "POST", "/api/ops/alarms/acknowledgements/query", { alarmIds: [alarmId] });

    await runStep("shadow-before", "GET", `/api/shadow/${encodeURIComponent(deviceId)}`, undefined);
    await detail();
    const desired = await runStep("shadow-desired", "POST", `/api/shadow/${encodeURIComponent(deviceId)}/desired`, {
      source: "p13-smoke",
      desired: {
        targetTemperature: 321,
        mode: "AUTO"
      }
    });
    if (!desired.ok) throw new Error("影子写入未确认，禁止清除");
    await runStep("shadow-delta", "GET", `/api/shadow/${encodeURIComponent(deviceId)}/delta`, undefined);
    await runStep("shadow-history", "GET", `/api/shadow/${encodeURIComponent(deviceId)}/history?limit=10`);
    await detail();
    await runStep("shadow-clear-desired", "DELETE", `/api/shadow/${encodeURIComponent(deviceId)}/desired`, undefined);

    const probe = await runStep("network-tcp", "POST", "/api/ops/network/diagnose", {
      type: "TCP",
      deviceId,
      target: "127.0.0.1",
      port: simulator.port,
      timeoutMs: 1000
    });
    if (unwrapMaybeApiResult(probe.body)?.reachable !== true) throw new Error("回环探测未成功");
  }, summarizeExtendedResult);
}

function buildExtendedPayload(deviceId) {
  const payload = buildDeviceSmokePayload(deviceId);
  payload.device.deviceName = "桌面端 P13 扩展闭环测试设备";
  payload.device.cloudTarget = { enabled: false, deviceType: "SUB_DEVICE", topologyEnabled: true };
  payload.points = payload.points.map((point) => ({
    ...point,
    alarmEnabled: 1,
    alarmRule: JSON.stringify([{ ruleId: "p13_high", ruleName: "P13 高值测试", operator: ">", threshold: 1, duration: 0, level: "WARNING", enabled: true }]),
    baseCollectionInterval: 1000,
    currentCollectionInterval: 1000,
    additionalConfig: {
      ...point.additionalConfig,
      reportEnabled: false,
      eventEnabled: false,
      historyEnabled: true
    }
  }));
  return payload;
}

function matchesSample(body, deviceId, pointId) {
  return body?.status === "success" && body.deviceId === deviceId && summarizeRealtime(body).values.some((item) =>
    item.pointId === pointId && (item.value === 321 || item.value === "321"));
}

async function waitForRealtimeValue(runStep, deviceId, pointId, simulator) {
  const deadline = Date.now() + 15000;
  let index = 0;
  while (Date.now() < deadline) {
    index += 1;
    const running = await runStep(`poll-running-${index}`, "GET", `/api/device/${encodeURIComponent(deviceId)}/running`);
    const realtime = await runStep(`poll-realtime-${index}`, "GET", `/api/data/device/${encodeURIComponent(deviceId)}`);
    const requested = simulator.requests.some((item) => item.functionCode === 3 && item.unitId === 1 && item.quantity === 1 && item.startAddress === 0);
    if (running.body.deviceId === deviceId && running.body.running === true && requested && matchesSample(realtime.body, deviceId, pointId)) return;
    await delay(1000);
  }
  throw new Error("本轮实时数据或模拟端请求未确认");
}

function summarizeExtendedResult(name, result) {
  if (name.includes("realtime")) {
    return summarizeRealtime(result.body);
  }
  if (name.startsWith("history-point")) {
    const payload = unwrapMaybeApiResult(result.body);
    return { status: payload?.status || "", count: payload?.count ?? 0 };
  }
  if (name.startsWith("history-alarms")) {
    const payload = unwrapMaybeApiResult(result.body);
    return { status: payload?.status || "", count: payload?.count ?? 0, total: payload?.total ?? 0 };
  }
  if (name === "ack-alarm") {
    const payload = unwrapMaybeApiResult(result.body);
    return { alarmId: payload?.alarmId || "", acknowledgedAt: payload?.acknowledgedAt || payload?.timestamp || null, hasNote: Boolean(payload?.note) };
  }
  if (name === "query-ack") {
    const payload = unwrapMaybeApiResult(result.body);
    return { acknowledgementCount: payload && typeof payload === "object" ? Object.keys(payload).length : 0, alarmIds: payload && typeof payload === "object" ? Object.keys(payload).slice(0, 10) : [] };
  }
  if (name.startsWith("shadow-")) {
    const payload = unwrapMaybeApiResult(result.body);
    return { fields: Object.keys(payload ?? {}) };
  }
  if (name === "network-tcp") {
    const payload = unwrapMaybeApiResult(result.body);
    return { reachable: Boolean(payload?.reachable), target: payload?.target || "", port: payload?.port || null, durationMs: payload?.durationMs || 0 };
  }
  return {};
}

function summarizeRealtime(body) {
  const payload = body && typeof body === "object" && Object.prototype.hasOwnProperty.call(body, "dataCount") ? body : unwrapMaybeApiResult(body);
  const points = extractPointRows(payload);
  return {
    pointCount: points.length,
    pointIds: points.slice(0, 10).map((point) => point.pointId || point.pointCode || ""),
    values: points.slice(0, 5).map((point) => ({
      pointId: point.pointId || point.pointCode || "",
      value: point.value ?? point.currentValue ?? point.rawValue ?? null,
      quality: point.quality || point.qualityCode || point.status || ""
    }))
  };
}

function extractPointRows(value) {
  if (Array.isArray(value)) {
    return value;
  }
  if (value && typeof value === "object") {
    if (value.data && typeof value.data === "object" && !Array.isArray(value.data)) {
      return Object.entries(value.data).map(([pointKey, payload]) => ({ pointId: pointKey, ...(payload && typeof payload === "object" ? payload : { value: payload }) }));
    }
    for (const key of ["points", "items", "rows", "values"]) {
      if (Array.isArray(value[key])) {
        return value[key];
      }
    }
  }
  return [];
}

function unwrapMaybeApiResult(body) {
  if (body && typeof body === "object" && !Array.isArray(body) && Object.prototype.hasOwnProperty.call(body, "data") && !Object.prototype.hasOwnProperty.call(body, "dataCount")) {
    return body.data;
  }
  return body;
}

function delay(ms) {
  return new Promise((done) => setTimeout(done, ms));
}

export async function runModbusSmoke(extended) {
  let simulator;
  try {
    await withField(extended ? "extended" : "device", async context => {
      simulator = await startModbusTcpSimulator({ host: "127.0.0.1", port: 0, registerValue: 321 });
      await main(context, simulator, extended);
    });
  } catch {
    console.error("模拟采集或后端收尾失败");
    process.exitCode = 1;
  } finally {
    if (simulator) {
      try { await simulator.close(); } catch { console.error("本轮模拟端未确认关闭"); process.exitCode = 1; }
    }
  }
}

if (resolve(process.argv[1]).toLowerCase() === fileURLToPath(import.meta.url).toLowerCase()) {
  await runModbusSmoke(true);
}
