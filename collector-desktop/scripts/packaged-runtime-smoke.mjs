import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync, lstatSync, realpathSync } from "node:fs";
import { createServer } from "node:net";
import { once } from "node:events";
import { dirname, join, resolve } from "node:path";
import { execFileSync, spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const root = join(import.meta.dirname, "..");
const exePath = resolve(process.env.COLLECTOR_DESKTOP_EXE || join(root, "release", "win-unpacked", "数据采集工作台.exe"));
if (process.platform !== "win32" || !process.env.LOCALAPPDATA || process.env.NODE_USE_ENV_PROXY === "1") throw new Error("需要 Windows 隔离环境");
const userData = mkdtempSync(join(realpathSync(process.env.LOCALAPPDATA), "WangbinDesktopSmoke-"));
const reportPath = resolve(process.env.COLLECTOR_DESKTOP_SMOKE_REPORT || join(userData, "packaged-runtime-smoke.json"));
const configPath = join(userData, "collector-desktop-config.json");
const inactive = createServer((socket) => socket.destroy());
let port;
let serverUrl;
let creation;
const appArgs = ["--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0", `--user-data-dir=${userData}`];
const result = {
  exePath,
  userData,
  port,
  checks: {},
  errors: []
};
let first;
let second;
let cdp;

function delay(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function startApp(extraArgs = []) {
  // 不继承 Vite 调试目标、代理、Node 启动参数或现役凭据。
  const env = { TEMP: userData, TMP: userData, APPDATA: userData, LOCALAPPDATA: userData, USERPROFILE: userData };
  for (const key of ["SystemRoot", "WINDIR", "SystemDrive", "ComSpec"]) {
    if (process.env[key]) env[key] = process.env[key];
  }
  const child = spawn(exePath, [...appArgs, ...extraArgs], { env, cwd: userData, stdio: "ignore", windowsHide: true });
  child.on("error", () => { process.exitCode = 1; });
  assert(child.pid, "无法启动独立桌面进程");
  return child;
}

// 只读取本次启动的 PID；命令行只在检查进程内比较，不写到报告。
function verifyOwner(released = false) {
  const check = `
    $ErrorActionPreference = 'Stop'
    $rows = @(Get-CimInstance -Namespace root/StandardCimv2 -ClassName MSFT_NetTCPConnection -Filter "State=2 AND LocalPort=$env:FIELD_PORT")
    if ($env:FIELD_RELEASED -eq 'true') {
      if ($rows.Count -ne 0) { exit 1 }
      exit 0
    }
    $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$env:FIELD_PID"
    if ($proc.ParentProcessId -ne [int]$env:FIELD_PARENT -or $proc.ExecutablePath -ine $env:FIELD_EXE -or
        -not $proc.CommandLine.Contains("--user-data-dir=$env:FIELD_ROOT") -or
        $rows.Count -ne 1 -or $rows[0].LocalAddress -ne '127.0.0.1' -or $rows[0].OwningProcess -ne [int]$env:FIELD_PID) { exit 1 }
    $proc.CreationDate.ToUniversalTime().Ticks`;
  const ticks = execFileSync(join(process.env.SystemRoot, "System32/WindowsPowerShell/v1.0/powershell.exe"),
    ["-NoProfile", "-NonInteractive", "-Command", check], {
      env: { SystemRoot: process.env.SystemRoot, WINDIR: process.env.SystemRoot,
        FIELD_PID: String(first.pid), FIELD_PARENT: String(process.pid), FIELD_PORT: String(port),
        FIELD_EXE: exePath, FIELD_ROOT: userData, FIELD_RELEASED: String(released) },
      timeout: 10000, windowsHide: true, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"]
    }).trim();
  if (!released) {
    assert(isRunning(first) && /^\d+$/.test(ticks) && (!creation || creation === ticks), "CDP 进程身份变化");
    creation = ticks;
  }
}

function isRunning(child) {
  return child && child.exitCode === null && child.signalCode === null;
}

async function waitForExit(child, timeoutMs) {
  if (!child || !isRunning(child)) return child?.exitCode ?? null;
  return await new Promise((resolve) => {
    const timer = setTimeout(() => resolve(null), timeoutMs);
    child.once("exit", (code) => {
      clearTimeout(timer);
      resolve(code);
    });
  });
}

async function fetchJson(url, timeoutMs = 1000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch(url, { signal: controller.signal, redirect: "error" });
    if (!response.ok) {
      throw new Error(`HTTP ${response.status} for ${url}`);
    }
    return await response.json();
  } finally {
    clearTimeout(timer);
  }
}

async function waitForPage() {
  const deadline = Date.now() + 30000;
  let lastError;
  while (Date.now() < deadline) {
    assert(isRunning(first), "桌面主进程已退出");
    const marker = join(userData, "DevToolsActivePort");
    if (!existsSync(marker)) { await delay(250); continue; }
    assert(lstatSync(marker).isFile(), "非法 CDP 端口文件");
    const [value] = readFileSync(marker, "utf8").split(/\r?\n/);
    assert(/^\d+$/.test(value) && Number(value) >= 1024 && Number(value) <= 65535, "非法 CDP 端口");
    port = result.port = Number(value);
    verifyOwner();
    try {
      const pages = await fetchJson(`http://127.0.0.1:${port}/json/list`);
      const page = pages.find((item) => item.type === "page" && item.url.startsWith("file:") &&
        fileURLToPath(item.url) === join(dirname(exePath), "resources/app.asar/dist/renderer/index.html"));
      if (page) {
        assert(/^[-0-9a-zA-Z]+$/.test(page.id) && page.webSocketDebuggerUrl === `ws://127.0.0.1:${port}/devtools/page/${page.id}`, "CDP 地址不匹配");
        verifyOwner();
        return page;
      }
    } catch (error) {
      lastError = error;
    }
    await delay(250);
  }
  throw lastError || new Error("CDP page not available");
}

function connectCdp(webSocketDebuggerUrl) {
  if (typeof WebSocket !== "function") {
    throw new Error("Node WebSocket API is unavailable");
  }
  const socket = new WebSocket(webSocketDebuggerUrl);
  socket.binaryType = "arraybuffer";
  let id = 0;
  const pending = new Map();
  const decodeMessage = async (data) => {
    if (typeof data === "string") return data;
    if (data instanceof ArrayBuffer) return Buffer.from(data).toString("utf8");
    if (ArrayBuffer.isView(data)) return Buffer.from(data.buffer, data.byteOffset, data.byteLength).toString("utf8");
    if (data && typeof data.text === "function") return await data.text();
    return String(data);
  };
  const rejectPending = (error) => {
    for (const request of pending.values()) request.reject(error);
    pending.clear();
  };
  socket.addEventListener("message", async (event) => {
    const message = JSON.parse(await decodeMessage(event.data));
    if (message.id && pending.has(message.id)) {
      const { resolve, reject, timer } = pending.get(message.id);
      pending.delete(message.id);
      clearTimeout(timer);
      if (message.error) {
        reject(new Error(message.error.message || "CDP command failed"));
      } else {
        resolve(message.result);
      }
    }
  });
  return new Promise((resolve, reject) => {
    socket.addEventListener("open", () => {
      resolve({
        send(method, params = {}, timeoutMs = 10000) {
          const commandId = ++id;
          socket.send(JSON.stringify({ id: commandId, method, params }));
          return new Promise((commandResolve, commandReject) => {
            const timer = setTimeout(() => {
              pending.delete(commandId);
              commandReject(new Error(`CDP command timed out: ${method}`));
            }, timeoutMs);
            pending.set(commandId, { resolve: commandResolve, reject: commandReject, timer });
          });
        },
        close() {
          socket.close();
        }
      });
    });
    socket.addEventListener("error", () => reject(new Error("CDP websocket connection failed")), { once: true });
    socket.addEventListener("close", () => rejectPending(new Error("CDP websocket closed")));
  });
}

async function evaluate(expression, awaitPromise = false) {
  const response = await cdp.send("Runtime.evaluate", {
    expression,
    awaitPromise,
    returnByValue: true
  });
  if (response.exceptionDetails) {
    throw new Error(response.exceptionDetails.text || "Runtime.evaluate exception");
  }
  return response.result.value;
}

async function dispatchReloadShortcut() {
  await cdp.send("Input.dispatchKeyEvent", { type: "keyDown", key: "F5", code: "F5", windowsVirtualKeyCode: 116, nativeVirtualKeyCode: 116 });
  await cdp.send("Input.dispatchKeyEvent", { type: "keyUp", key: "F5", code: "F5", windowsVirtualKeyCode: 116, nativeVirtualKeyCode: 116 });
  await delay(750);
}

async function waitForRendererReady() {
  const deadline = Date.now() + 15000;
  let state = { readyState: "loading", hasBridge: false };
  while (Date.now() < deadline) {
    state = await evaluate("({ readyState: document.readyState, hasBridge: Boolean(window.collectorDesktop) })");
    if (["interactive", "complete"].includes(state.readyState) && state.hasBridge) {
      return state;
    }
    await delay(150);
  }
  return state;
}

function assert(condition, message) {
  if (!condition) {
    throw new Error(message);
  }
}

try {
  if (!existsSync(exePath)) {
    throw new Error(`packaged exe missing: ${exePath}`);
  }
  assert(!existsSync(reportPath), "禁止覆盖既有报告");
  inactive.listen({ host: "127.0.0.1", port: 0, exclusive: true });
  await once(inactive, "listening");
  serverUrl = `http://127.0.0.1:${inactive.address().port}/collector`;
  writeFileSync(configPath, JSON.stringify({ serverUrl }), { flag: "wx" });
  first = startApp();
  result.checks.firstStarted = Boolean(first.pid);
  const page = await waitForPage();
  cdp = await connectCdp(page.webSocketDebuggerUrl);
  await cdp.send("Runtime.enable");
  const rendererState = await waitForRendererReady();
  result.checks.rendererIndexLoaded = ["interactive", "complete"].includes(rendererState.readyState);
  assert(result.checks.rendererIndexLoaded, `unexpected readyState ${rendererState.readyState}`);

  const bridgeShape = await evaluate(`(() => ({
    hasBridge: Boolean(window.collectorDesktop),
    getAppInfo: typeof window.collectorDesktop?.getAppInfo,
    getCredentialStatus: typeof window.collectorDesktop?.getCredentialStatus,
    getServerConfig: typeof window.collectorDesktop?.getServerConfig
  }))()`);
  result.checks.preloadBridge = bridgeShape;
  assert(bridgeShape.hasBridge && bridgeShape.getAppInfo === "function", "preload bridge missing");

  const appInfo = await evaluate("window.collectorDesktop.getAppInfo()", true);
  const credentialStatus = await evaluate("window.collectorDesktop.getCredentialStatus()", true);
  const serverConfig = await evaluate("window.collectorDesktop.getServerConfig()", true);
  result.checks.appInfo = {
    name: appInfo.name,
    version: appInfo.version,
    backendManaged: appInfo.backendManaged,
    startupDiagnosticPath: appInfo.startupDiagnosticPath
  };
  result.checks.credentialStatusApi = typeof credentialStatus.hasCredential === "boolean" && typeof credentialStatus.remembered === "boolean";
  result.checks.serverConfigApi = serverConfig.serverUrl === serverUrl && appInfo.configPath === configPath;
  assert(!credentialStatus.hasCredential && !credentialStatus.remembered, "临时环境不应存在凭据");
  assert(appInfo.backendManaged === false, "backendManaged must remain false");
  assert(dirname(appInfo.startupDiagnosticPath) === join(userData, "logs"), "诊断目录不属于本轮");
  assert(result.checks.credentialStatusApi, "credential status API failed");
  assert(result.checks.serverConfigApi, "server config API failed");

  const diagnosticProbePath = join(userData, "logs", "startup-diagnostic-write-probe.txt");
  mkdirSync(join(userData, "logs"), { recursive: true });
  assert(realpathSync(join(userData, "logs")) === join(userData, "logs"), "诊断路径禁止重定向");
  writeFileSync(diagnosticProbePath, "ok\n", { flag: "wx" });
  result.checks.startupDiagnosticPathWritable = existsSync(diagnosticProbePath);
  assert(result.checks.startupDiagnosticPathWritable, "startup diagnostic logs path is not writable");

  await evaluate("window.__collectorReloadSmoke = 'still-here'");
  await dispatchReloadShortcut();
  result.checks.productionReloadShortcutBlocked = await evaluate("window.__collectorReloadSmoke === 'still-here'");
  assert(result.checks.productionReloadShortcutBlocked, "production reload shortcut was not blocked");

  second = startApp(["--second-instance-smoke"]);
  const secondExitCode = await waitForExit(second, 5000);
  result.checks.secondInstanceExited = secondExitCode === 0;
  result.checks.firstInstanceStillRunning = isRunning(first);
  assert(result.checks.secondInstanceExited, "second top-level process did not exit promptly");
  assert(result.checks.firstInstanceStillRunning, "first instance exited unexpectedly");

  verifyOwner();
  await evaluate("setTimeout(() => window.close(), 100); true");
  assert(await waitForExit(first, 10000) === 0, "桌面进程未正常关闭");
  verifyOwner(true);
  result.ok = true;
} catch {
  result.ok = false;
  result.errors.push("桌面隔离、运行检查或收尾失败，请核对本次私有目录");
  process.exitCode = 1;
} finally {
  cdp?.close();
  for (const child of [second, first]) {
    if (!isRunning(child)) continue;
    // 仅使用 spawn 持有的原进程句柄，不以端口、名称或重新查找的 PID 结束进程。
    child.kill();
    await waitForExit(child, 5000);
    result.ok = false;
    result.errors.push(isRunning(child) ? "子进程未退出" : "子进程需要强制收尾");
    process.exitCode = 1;
  }
  if (inactive.listening) await new Promise((resolveClose) => inactive.close(resolveClose));
  // 不递归删除无法逐项证明来源的 Chromium 目录。
  writeFileSync(reportPath, `${JSON.stringify(result, null, 2)}\n`, { encoding: "utf8", flag: "wx" });
  console.log(JSON.stringify({ ok: result.ok, reportPath, checks: result.checks, errors: result.errors }, null, 2));
}
