export const DEFAULT_DEVICE_ID = "desktop_smoke_p11";
export const DEFAULT_SMOKE_PORT = 65020;

export function buildDeviceSmokePayload(deviceId = DEFAULT_DEVICE_ID) {
  const pointId = `${deviceId}_temperature`;
  const pointCode = "p11_temperature";
  return {
    device: {
      id: deviceId,
      deviceId,
      deviceName: "桌面端 P11 联调测试设备",
      protocolType: "MODBUS_TCP",
      connectionType: "MODBUS_TCP",
      ipAddress: "127.0.0.1",
      port: DEFAULT_SMOKE_PORT,
      collectionInterval: 1000,
      configSource: "local",
      temporaryConfig: true,
      status: "OFFLINE",
      remark: "P11 device smoke temporary config"
    },
    connection: {
      deviceId,
      deviceName: "桌面端 P11 联调测试设备",
      connectionType: "MODBUS_TCP",
      host: "127.0.0.1",
      port: DEFAULT_SMOKE_PORT,
      connectTimeoutMs: 500,
      readTimeoutMs: 500,
      writeTimeoutMs: 500,
      timeout: 500,
      retries: 0,
      extJson: {
        configSource: "local",
        temporaryConfig: true,
        slaveId: 1,
        byteOrder: "BIG_ENDIAN",
        maxRegistersPerRequest: 1
      }
    },
    points: [
      {
        pointId,
        pointCode,
        pointName: "P11 温度测试点",
        deviceId,
        address: "40001",
        // 单寄存器读必须按 16 位解释，平台 INT 对应两个寄存器。
        dataType: "INT16",
        readWrite: "R",
        collectionMode: "POLLING",
        status: 1,
        cacheEnabled: 1,
        alarmEnabled: 0,
        baseCollectionInterval: 1000,
        currentCollectionInterval: 1000,
        minCollectionInterval: 500,
        maxCollectionInterval: 10000,
        pointChangeThreshold: 0.01,
        additionalConfig: {
          configSource: "local",
          temporaryConfig: true,
          registerType: "HOLDING_REGISTER",
          slaveId: 1,
          byteOrder: "BIG_ENDIAN",
          reportEnabled: false
        }
      }
    ],
    overwrite: false,
    startAfterSave: false
  };
}

export function classifyDeviceSmokeStep(result) {
  if (result.expectedStatus && result.status === result.expectedStatus) {
    return "PASS";
  }
  const apiStatus = typeof result.body?.status === "string" ? result.body.status.toLowerCase() : "";
  const code = typeof result.body?.code === "number" ? result.body.code : undefined;
  const businessError = apiStatus === "error" || (code !== undefined && code !== 200);
  if (result.allowBusinessError && businessError) {
    return "EXPECTED_FAIL";
  }
  if (result.ok && !businessError) {
    return "PASS";
  }
  return "FAIL";
}

export function summarizeDeviceSmokeResult(name, result) {
  const payload = unwrapData(result.body);
  if (name === "create-local" || name === "get-local" || name === "delete-local") {
    return {
      deviceId: payload?.deviceId || payload?.id || "",
      temporaryConfig: Boolean(payload?.temporaryConfig),
      configSource: payload?.configSource || ""
    };
  }
  if (name === "list-devices" || name === "list-devices-after-delete") {
    const rows = extractRows(payload);
    return { deviceCount: rows.length, containsSmokeDevice: rows.some((item) => hasSmokeDeviceId(item)) };
  }
  if (name === "get-points" || name === "update-points") {
    const points = Array.isArray(payload?.points) ? payload.points : Array.isArray(payload) ? payload : [];
    return { count: payload?.count ?? points.length, pointIds: points.slice(0, 10).map((point) => point.pointId || point.pointCode || "") };
  }
  if (name === "get-connection" || name === "update-connection") {
    const connection = payload?.connection || payload || {};
    return {
      deviceId: connection.deviceId || payload?.deviceId || "",
      connectionType: connection.connectionType || "",
      host: connection.host || "",
      port: connection.port || null
    };
  }
  if (name === "start-local" || name === "stop-device" || name === "get-status" || name === "is-running") {
    return sanitizeShallow(payload ?? result.body);
  }
  if (name === "get-diff") {
    return sanitizeShallow(payload ?? result.body);
  }
  return sanitizeShallow(payload ?? result.body);
}

export function buildMarkdownReport(report) {
  const lines = [
    "# Device Smoke Report",
    "",
    `- 生成时间：${report.generatedAt}`,
    `- 服务地址：${report.baseUrl}`,
    `- 测试设备：${report.deviceId}`,
    "",
    "| 步骤 | HTTP | 结果 | 说明 |",
    "|---|---:|---|---|"
  ];
  for (const step of report.steps || []) {
    lines.push(`| ${step.name} | ${step.status ?? "-"} | ${step.classification} | ${escapeMarkdown(step.message || "")} |`);
  }
  return lines.join("\n");
}

function unwrapData(body) {
  if (body && typeof body === "object" && !Array.isArray(body) && Object.prototype.hasOwnProperty.call(body, "data")) {
    return body.data;
  }
  return body;
}

function extractRows(value) {
  if (Array.isArray(value)) {
    return value;
  }
  if (value && typeof value === "object") {
    for (const key of ["devices", "items", "rows", "list"]) {
      if (Array.isArray(value[key])) {
        return value[key];
      }
    }
  }
  return [];
}

function hasSmokeDeviceId(item) {
  return [item?.deviceId, item?.id, item?.device?.deviceId, item?.device?.id].includes(DEFAULT_DEVICE_ID);
}

function sanitizeShallow(value) {
  if (!value || typeof value !== "object") {
    return value ?? null;
  }
  return Object.fromEntries(Object.entries(value).slice(0, 20).map(([key, item]) => [key, isSensitiveKey(key) ? "[REDACTED]" : summarizeValue(item)]));
}

function summarizeValue(value) {
  if (Array.isArray(value)) {
    return { count: value.length };
  }
  if (value && typeof value === "object") {
    return { fields: Object.keys(value).slice(0, 20) };
  }
  return value;
}

function isSensitiveKey(key) {
  return /(token|password|passwd|secret|credential|deviceSecret|accessKey|privateKey|cert|key)/i.test(key);
}

function escapeMarkdown(value) {
  return String(value).replace(/\|/g, "\\|").replace(/\n/g, " ");
}
