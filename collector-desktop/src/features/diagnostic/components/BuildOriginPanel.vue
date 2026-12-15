<template>
  <details class="origin" @toggle="toggle">
    <summary>服务端随包版本</summary>
    <p v-if="loading" role="status">正在核对控制台入口…</p>
    <p v-else-if="error" class="failure" role="alert">{{ error }}</p>
    <template v-else-if="origin">
      <dl>
        <div v-for="[name, value] in fields" :key="name">
          <dt>{{ name }}</dt><dd>{{ value }}</dd>
        </div>
      </dl>
      <p>仅核对服务端网页入口，不代表当前客户端或整包已验收。回退前请核对交付清单、数据库版本与停写备份。</p>
    </template>
    <button type="button" :disabled="loading" @click="load">重新读取</button>
    <button v-if="origin" type="button" @click="copy">复制版本摘要</button>
    <p v-if="feedback" role="status">{{ feedback }}</p>
  </details>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { getBuildOrigin, type BuildOrigin } from "@/api/build-origin.api";
import { useAppStore } from "@/stores/app.store";

const app = useAppStore();
const loading = ref(false);
const error = ref("");
const feedback = ref("");
const origin = ref<BuildOrigin | null>(null);
let request = 0;
const fields = computed(() => {
  const build = origin.value;
  if (!build) return [];
  return [
    ["网页版本", build.desktopVersion],
    ["构建时间", new Date(build.generatedAt).toLocaleString("zh-CN")],
    ["代码状态", build.modified === true ? "有未提交改动，非正式版" : build.modified === false ? "构建时工作区干净" : "未绑定源码"],
    ["源码提交", build.revision ?? "-"],
    ["生产源码摘要", build.sourceSha256 ?? "-"],
    ["网页资源数", String(build.webCount)],
    ["入口摘要", build.entrySha256],
    ["资源集摘要", build.webSha256],
    ["依赖锁摘要", build.lockSha256],
    ["构建 Node.js", build.node]
  ];
});

function clear() {
  request++;
  origin.value = null;
  loading.value = false;
  error.value = "";
  feedback.value = "";
}

async function load() {
  clear();
  const ticket = request;
  loading.value = true;
  try {
    const result = await getBuildOrigin();
    if (ticket !== request) return;
    if (result.status === "ENTRY_MATCHED" && result.origin) origin.value = result.origin;
    else if (result.status === "ABSENT") error.value = "当前服务未附带网页构建清单。";
    else if (result.status === "MISMATCH") error.value = "网页入口与随包清单不一致，请核对部署包。";
    else error.value = "随包清单无法核实。";
  } catch {
    if (ticket === request) error.value = "版本读取失败，请检查服务连接与查看权限。";
  } finally {
    if (ticket === request) loading.value = false;
  }
}

async function copy() {
  if (!origin.value) return;
  const ticket = request;
  try {
    await navigator.clipboard.writeText(fields.value.map(row => row.join("：")).join("\n"));
    if (ticket === request) feedback.value = "已复制服务端版本摘要";
  } catch {
    if (ticket === request) feedback.value = "无法访问剪贴板，请选中摘要手动复制。";
  }
}

function toggle(event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open) void load();
  else clear();
}

watch(() => [app.sessionEpoch, app.serverUrl, app.hasCredential, app.initialized], clear, { flush: "sync" });
onBeforeUnmount(clear);
</script>

<style scoped>
.origin {
  min-width: 0;
  padding: 12px 0;
  border-top: 1px solid var(--app-color-border);
  color: var(--app-color-text-primary);
}

summary {
  cursor: pointer;
  font-weight: 600;
}

dt, p {
  color: var(--app-color-text-muted);
}

dd {
  margin: 2px 0 8px;
  overflow-wrap: anywhere;
  user-select: text;
}

button {
  margin: 8px 8px 0 0;
}

.failure {
  color: var(--app-color-danger);
}
</style>
