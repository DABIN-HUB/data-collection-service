import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { appendFileSync, copyFileSync, lstatSync, mkdirSync, readFileSync, readdirSync, renameSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { basename, join, normalize, resolve } from "node:path";

const desktop = resolve(import.meta.dirname, "..");
const root = resolve(desktop, "..");
const output = join(desktop, "release/windows-candidate");
const unpacked = join(output, "win-unpacked");
const delivery = join(output, "delivery");
const require = createRequire(import.meta.url);
const env = process.env;
const variant = env.CANDIDATE_VARIANT;
const withBackend = variant === "with-backend";
const policyPin = env.SERVICE_POLICY_SHA256 || null;
const serviceScript = "collector-desktop/windows/Backend-Service.ps1";
const json = (path) => JSON.parse(readFileSync(path, "utf8"));
const save = (path, value) => writeFileSync(path, JSON.stringify(value, null, 2) + "\n", { flag: "wx" });
const hash = (bytes) => createHash("sha256").update(bytes).digest("hex");
const run = (command, args, extra = {}) => execFileSync(command, args, { cwd: root, stdio: "inherit", ...extra });

function check(condition, message) {
  if (!condition) throw new Error(message);
}

function digest(path) {
  const stat = lstatSync(path);
  check(stat.isFile() && stat.nlink === 1 && stat.size > 0, "拒绝缺失、空文件或链接构件");
  return hash(readFileSync(path));
}

function inventory(folder, prefix = "") {
  check(lstatSync(folder).isDirectory(), "清单目录不能是链接");
  const files = [];
  for (const name of readdirSync(folder).sort()) {
    const path = join(folder, name);
    const relative = prefix + name;
    check(!name.startsWith(".") && !/^(?:elevate|javaw?|winsw.*|redis-.*)\.exe$|\.(?:jar|pfx|p12|pem|key|db|aof|rdb|map)$/i.test(name),
      `客户端目录存在未授权条目：${relative}`);
    const stat = lstatSync(path);
    if (stat.isDirectory()) files.push(...inventory(path, relative + "/"));
    else files.push({ path: relative, sha256: digest(path) });
  }
  return files;
}

function verifyAsar(path) {
  run(process.execPath, ["collector-desktop/scripts/package-asar-audit.mjs"], {
    env: { ...env, COLLECTOR_DESKTOP_ASAR: path }
  });
  const asar = require("@electron/asar");
  const expected = new Set(inventory(join(desktop, "dist/renderer")).map(({ path }) => `dist/renderer/${path}`));
  for (const file of inventory(join(desktop, "dist/electron"))) {
    if (/\.c?js$/.test(file.path)) expected.add(`dist/electron/${file.path}`);
  }
  check(expected.has("dist/electron/main/main.js") && expected.has("dist/electron/preload/index.cjs"), "缺少主进程或预加载入口");
  for (const raw of asar.listPackage(path)) {
    const name = raw.replaceAll("\\", "/").replace(/^\//, "");
    check(!/^(?:.*\/)?(?:elevate|javaw?|winsw.*|redis-.*)\.exe$|\.(?:jar|db|aof|rdb)$/i.test(name), "ASAR 含未授权的服务端文件");
    if (!name.startsWith("dist/renderer/") && !name.startsWith("dist/electron/")) continue;
    // 当前锁定的 ASAR 按宿主 path.sep 拆分目录，清单则统一使用斜杠。
    const nativeName = normalize(name);
    const entry = asar.statFile(path, nativeName, false);
    if (entry.files) continue;
    check(!entry.link && !entry.unpacked && expected.delete(name)
      && hash(asar.extractFile(path, nativeName)) === digest(join(desktop, name)), `ASAR 内容或来源不符：${name}`);
  }
  check(expected.size === 0, "ASAR 缺少本轮构建条目");
}

function checkSource() {
  const git = (...args) => run("git", args, { stdio: "pipe", encoding: "utf8" }).trim();
  check(git("rev-parse", "HEAD") === env.GITHUB_SHA && !git("status", "--porcelain", "-uall"), "提交或工作树发生变化");
  run(process.execPath, ["collector-desktop/scripts/record-build-origin.mjs", "--check"]);
}

async function packageWindows(target, installerName) {
  const { build, Platform, Arch } = require("electron-builder");
  await build({
    projectDir: desktop,
    targets: Platform.WINDOWS.createTarget(target, Arch.x64),
    publish: "never",
    ...(target === "nsis" ? { prepackaged: unpacked } : {}),
    config: {
      directories: { output },
      files: ["dist/**/*", "!**/*.map", "!**/*.tsbuildinfo", "!**/*.d.ts", "!**/*.d.cts", "package.json"],
      win: { signExecutable: false, artifactName: installerName },
      nsis: {
        script: "windows/candidate.nsi",
        // 仅禁止 UI 提权仍会在 packArch 时追加 elevate.exe，破坏已冻结的目录清单。
        packElevateHelper: false, useZip: false,
        oneClick: false, perMachine: false, allowElevation: false, runAfterFinish: false,
        deleteAppDataOnUninstall: false, differentialPackage: false, preCompressedFileExtensions: null,
        installerLanguages: ["zh_CN"]
      }
    }
  });
}

async function main() {
  check(process.platform === "win32" && process.arch === "x64" && env.GITHUB_ACTIONS === "true"
    && env.GITHUB_REPOSITORY?.toLowerCase() === "dabin-hub/data-collection-service"
    && env.GITHUB_EVENT_NAME === "workflow_dispatch" && env.GITHUB_REF === "refs/heads/master"
    && (variant === "desktop-only" || withBackend) && env.GITHUB_OUTPUT && env.VERIFIED_ATTEMPT === env.GITHUB_RUN_ATTEMPT
    && /^[1-9]\d*:[1-9]\d*$/.test(env.VERIFIED_CI_RUN) && /^[1-9]\d*$/.test(env.GITHUB_RUN_ID)
    && /^[1-9]\d*$/.test(env.GITHUB_RUN_ATTEMPT)
    && env.GITHUB_WORKFLOW_REF === `${env.GITHUB_REPOSITORY}/.github/workflows/windows-candidate.yml@refs/heads/master`
    && env.CSC_IDENTITY_AUTO_DISCOVERY === "false" && /^[a-f0-9]{40}$/.test(env.GITHUB_SHA),
    "仅允许专用手动工作流在 Windows x64 上构建未签名候选");
  // 手动输入只选择已审核策略。不能据此批准现场构件、提升权限或操作服务。
  check(!policyPin || (withBackend && /^[a-f0-9]{64}$/.test(policyPin) && policyPin === env.TRUSTED_POLICY_SHA256),
    "服务策略须匹配独立审核记录，不能由本次输入自行授权");
  checkSource();
  const origin = json(join(desktop, "dist/renderer/build-origin.json"));
  check(origin.modified === false && origin.revision === env.GITHUB_SHA && /^\d+\.\d+\.\d+$/.test(origin.desktopVersion),
    "桌面版本或来源无效");
  let jar;
  if (withBackend) {
    const target = join(root, "collector-boot/target");
    const jars = readdirSync(target).filter((name) => /^data-collection-service-[\w.-]+\.jar$/.test(name));
    check(jars.length === 1, "无法确定唯一 Boot JAR");
    jar = join(target, jars[0]);
    const jarEntries = run(join(env.JAVA_HOME, "bin/jar.exe"), ["tf", jar], { stdio: "pipe", encoding: "utf8", maxBuffer: 16 * 1024 * 1024 });
    check(/^BOOT-INF\/classes\/com\/wangbin\/collector\/Application\.class$/m.test(jarEntries), "缺少应用主类");
    run("python", [".github/verify-web-jar.py", jar]);
  }
  // 独占新输出；不得清空旧候选或将旧清单当作本次证据。
  mkdirSync(join(desktop, "release"));
  mkdirSync(output);
  mkdirSync(delivery);
  const server = join(delivery, "collector.jar");
  const installerName = `collector-${origin.desktopVersion}-${origin.revision.slice(0, 12)}-x64-${variant}-candidate.exe`;
  copyFileSync(join(desktop, "windows/README.md"), join(delivery, "README.md"));
  await packageWindows("dir", installerName);
  const asar = join(unpacked, "resources/app.asar");
  const exe = join(unpacked, "数据采集工作台.exe");
  verifyAsar(asar);
  const clientFiles = inventory(unpacked, "client/");
  for (const required of ["数据采集工作台.exe", "resources/app.asar", "LICENSE.electron.txt", "LICENSES.chromium.html"]) {
    check(clientFiles.some((file) => file.path === `client/${required}`), `客户端缺少必要构件：${required}`);
  }
  const files = [...clientFiles];
  for (const name of ["LICENSE", "THIRD-PARTY-NOTICES.md"]) {
    copyFileSync(join(root, name), join(delivery, name));
    files.push({ path: name, sha256: digest(join(root, name)) });
  }
  const manifest = join(delivery, "payload.json");
  const lock = json(join(desktop, "package-lock.json")).packages;
  const components = ["electron", "electron-builder", "app-builder-lib", "@electron/asar"].map((name) => {
    const { version, integrity, license } = lock[`node_modules/${name}`];
    check(integrity && license && version === json(join(desktop, "node_modules", name, "package.json")).version, "工具链或许可标识不匹配");
    return { name, version, integrity, license };
  });
  const sources = [".github/workflows/windows-candidate.yml",
    "collector-desktop/windows/candidate.mjs", "collector-desktop/windows/candidate.nsi", "collector-desktop/windows/Manage-Candidate.ps1",
    "collector-desktop/windows/README.md", "collector-desktop/package.json",
    "collector-desktop/electron/main/main.ts", "collector-desktop/electron/preload/index.cts", "collector-desktop/tsconfig.node.json",
    "collector-desktop/scripts/record-build-origin.mjs", "collector-desktop/scripts/package-asar-audit.mjs"];
  const backendInstaller = join(delivery, "Install-Backend.ps1");
  const serviceInstaller = join(delivery, basename(serviceScript));
  if (withBackend) {
    sources.push(".github/record-candidate.py", ".github/verify-web-jar.py", "collector-desktop/windows/Install-Backend.ps1");
    copyFileSync(jar, server);
    copyFileSync(join(desktop, "windows/Install-Backend.ps1"), backendInstaller);
    if (policyPin) {
      sources.push(serviceScript);
      copyFileSync(join(root, serviceScript), serviceInstaller);
    }
  }
  const payload = {
    format: 1, product: "com.wangbin.collector.desktop", status: "CANDIDATE", origin,
    platform: "win32-x64", components, signature: null,
    serviceActivation: policyPin ? "APPROVAL_REQUIRED" : "BLOCKED", servicePolicySha256: policyPin,
    run: { repository: env.GITHUB_REPOSITORY, id: env.GITHUB_RUN_ID, attempt: env.GITHUB_RUN_ATTEMPT, ci: env.VERIFIED_CI_RUN },
    buildInputs: Object.fromEntries(sources.map((name) => [name, digest(join(root, name))])),
    variant, files, server: withBackend ? { path: "server/collector.jar", sha256: digest(server) } : null
  };
  check(files.length <= 8192 && new Set(files.map((file) => file.path.toLowerCase())).size === files.length,
    "安装成员数量或 Windows 路径冲突");
  save(manifest, payload);
  const id = digest(manifest);
  check(lstatSync(manifest).size <= 4 * 1024 * 1024, "安装清单超过维护入口限制");
  const identity = `!define PAYLOAD_SHA256 "${id}"\n!define SLOT "${id.slice(0, 20)}"\n`;
  writeFileSync(join(output, "identity.nsh"), identity + (withBackend ? "!define WITH_BACKEND\n" : "")
    + (policyPin ? "!define SERVICE_REQUEST\n" : ""), { flag: "wx" });
  await packageWindows("nsis", installerName);
  checkSource();
  const installer = join(delivery, installerName);
  renameSync(join(output, installerName), installer);
  check(digest(manifest) === id && (!withBackend || (payload.server.sha256 === digest(jar) && digest(server) === digest(jar)))
    && JSON.stringify(inventory(unpacked, "client/")) === JSON.stringify(clientFiles)
    && files.filter((f) => !f.path.startsWith("client/")).every((f) => digest(join(delivery, f.path)) === f.sha256)
    && Object.entries(payload.buildInputs).every(([name, sha]) => digest(join(root, name)) === sha), "打包期间输入发生漂移");
  const report = join(delivery, "candidate.json");
  const artifacts = [installer, exe, asar, manifest, join(delivery, "README.md"), join(delivery, "LICENSE"), join(delivery, "THIRD-PARTY-NOTICES.md")];
  if (withBackend) {
    artifacts.push(server, backendInstaller);
    if (policyPin) artifacts.push(serviceInstaller);
    run("python", [".github/record-candidate.py", jar, report, "--recipe", "windows", "--clean-source",
      ...artifacts.flatMap((path) => ["--artifact", path])]);
  } else {
    // 纯客户端没有 JAR 或数据库结构，不借用普通 CI 的后端摘要充当本次产物。
    const resources = inventory(join(desktop, "dist/renderer")).filter((file) => file.path !== "build-origin.json");
    const npm = /^npm\/(\d+\.\d+\.\d+)\s/.exec(env.npm_config_user_agent ?? "")?.[1];
    check(npm && resources.length === origin.webCount, "缺少 npm 版本或客户端资源数不符");
    save(report, {
      format: 1, status: "CANDIDATE", origin, signature: null, variant, jarSha256: null, schema: null, image: null,
      tools: { node: origin.node, npm, host: payload.platform },
      recipe: "npm ci --prefix collector-desktop && npm --prefix collector-desktop run build:renderer && npm --prefix collector-desktop run build:electron",
      resources: Object.fromEntries(resources.map((file) => [file.path, file.sha256])),
      artifacts: Object.fromEntries(artifacts.map((file) => [basename(file), digest(file)]))
    });
  }
  const evidence = json(report);
  check(evidence.format === 1 && evidence.status === "CANDIDATE" && evidence.signature === null
    && (!policyPin || evidence.artifacts[basename(serviceScript)] === payload.buildInputs[serviceScript])
    && evidence.origin.revision === origin.revision && evidence.origin.modified === false
    && (withBackend ? evidence.jarSha256 === payload.server.sha256 && evidence.schema === 3
      && evidence.artifacts["Install-Backend.ps1"] === payload.buildInputs["collector-desktop/windows/Install-Backend.ps1"]
      : evidence.jarSha256 === null && evidence.schema === null && evidence.variant === variant)
    && artifacts.every((file) => evidence.artifacts[basename(file)] === digest(file))
    && evidence.artifacts["README.md"] === payload.buildInputs["collector-desktop/windows/README.md"]
    && evidence.artifacts[installerName] === digest(installer) && evidence.artifacts["payload.json"] === id,
    "P45 交付清单不一致");
  const reportSha256 = digest(report);
  renameSync(unpacked, join(delivery, "client"));
  appendFileSync(env.GITHUB_OUTPUT, `report_sha256=${reportSha256}\n`);
  console.log(`未签名候选 ${installerName} SHA-256：${digest(installer)}；未安装、未发布`);
}

await main();
