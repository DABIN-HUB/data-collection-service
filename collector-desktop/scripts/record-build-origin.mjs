import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { lstatSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";

// 只把脱敏摘要放入公开资源。完整文件名和用户工作区信息不进入浏览器。
const root = fileURLToPath(new URL("../../", import.meta.url));
const renderer = resolve(root, "collector-desktop/dist/renderer");
const originName = "build-origin.json";
const sha = (data) => createHash("sha256").update(data).digest("hex");
const git = (...args) => execFileSync("git", args, {
  cwd: root,
  encoding: "utf8",
  stdio: ["ignore", "pipe", "pipe"],
  maxBuffer: 16 * 1024 * 1024
});

function resourceList(folder, prefix = "") {
  return readdirSync(folder, { withFileTypes: true }).flatMap((entry) => {
    const name = prefix + entry.name;
    if (name === originName) return [];
    if (entry.isDirectory()) return resourceList(resolve(folder, entry.name), `${name}/`);
    if (!entry.isFile()) throw new Error("构建产物包含非普通文件");
    return [name];
  });
}

function inventory(base, names) {
  const hash = createHash("sha256");
  for (const name of [...new Set(names)].sort()) {
    const path = resolve(base, name);
    const stat = lstatSync(path, { throwIfNoEntry: false });
    if (stat && !stat.isFile()) throw new Error("构建来源包含非普通文件");
    hash.update(JSON.stringify([name, stat ? sha(readFileSync(path)) : null]) + "\n");
  }
  return hash.digest("hex");
}

function sourceOrigin() {
  let head;
  try {
    head = git("rev-parse", "--verify", "HEAD").trim();
  } catch {
    if (process.env.GITHUB_ACTIONS === "true") throw new Error("流水线缺少源码版本，拒绝生成候选清单");
    return { revision: null, modified: null, sourceSha256: null };
  }
  if (!/^(?:[a-f0-9]{40}|[a-f0-9]{64})$/.test(head)) throw new Error("源码版本格式异常");
  const names = git("ls-files", "--cached", "--others", "--exclude-standard", "-z").split("\0")
    .filter((name) => /^(?:collector-[\w-]+\/(?:src\/main\/|pom\.xml$)|collector-desktop\/(?:src\/|electron\/|scripts\/|(?:package(?:-lock)?\.json|index\.html|vite\.config\.ts|tsconfig.*\.json)$)|pom\.xml$|lombok\.config$)/.test(name))
    .filter((name) => /(?:\.(?:java|sql|xml|vue|ts|css|html|mjs|cjs|js|scss)|(?:^|\/)(?:package(?:-lock)?\.json|tsconfig[^/]*\.json|lombok\.config))$/.test(name))
    .filter((name) => !/\/static\/desktop\/|\.test\.|(?:^|\/)(?:secrets?|credentials?)(?:\/|\.)/i.test(name));
  const modified = git("status", "--porcelain=v1", "-z", "--untracked-files=normal").length > 0;
  if (!names.includes("collector-desktop/package.json") || !names.includes("pom.xml")) {
    throw new Error("源码根目录不完整，不能绑定提交");
  }
  return { revision: head, modified, sourceSha256: inventory(root, names) };
}

const before = sourceOrigin();
const verifyOnly = process.argv[2] === "--check";
if (process.argv[2] === "--build") {
  const { build } = await import("vite");
  await build({ root: resolve(root, "collector-desktop") });
} else if (!verifyOnly) {
  throw new Error("请指定 --build 或 --check");
}
const after = sourceOrigin();
if (JSON.stringify(before) !== JSON.stringify(after)) throw new Error("构建期间源码发生变化，请重新构建");
const assets = resourceList(renderer);
const manifest = resolve(renderer, originName);
const existing = verifyOnly ? JSON.parse(readFileSync(manifest, "utf8")) : null;
const origin = {
  format: 1,
  ...after,
  desktopVersion: JSON.parse(readFileSync(resolve(root, "collector-desktop/package.json"), "utf8")).version,
  node: process.versions.node,
  generatedAt: verifyOnly ? existing.generatedAt : new Date().toISOString(),
  lockSha256: sha(readFileSync(resolve(root, "collector-desktop/package-lock.json"))),
  entrySha256: sha(readFileSync(resolve(renderer, "index.html"))),
  webSha256: inventory(renderer, assets),
  webCount: assets.length
};
if (verifyOnly) {
  if (!after.revision || JSON.stringify(existing) !== JSON.stringify(origin)
      || new Date(existing.generatedAt).toISOString() !== existing.generatedAt) {
    throw new Error("候选来源或资源摘要不一致");
  }
} else {
  writeFileSync(manifest, JSON.stringify(origin, null, 2) + "\n", { flag: "wx" });
}
