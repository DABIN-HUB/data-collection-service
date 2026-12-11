<template>
  <el-button
    class="theme-toggle"
    :aria-label="actionLabel"
    :title="actionLabel"
    @click="toggleTheme"
  >
    <el-icon aria-hidden="true"><Sunny v-if="currentTheme === 'dark'" /><Moon v-else /></el-icon>
  </el-button>
</template>

<script setup lang="ts">
import { Moon, Sunny } from "@element-plus/icons-vue";
import { computed } from "vue";

import { currentTheme, toggleTheme } from "@/app/theme";

const actionLabel = computed(() => currentTheme.value === "dark" ? "切换为浅色主题" : "切换为深色主题");
</script>

<style scoped>
.theme-toggle {
  display: inline-flex;
  width: var(--app-control-height);
  height: var(--app-control-height);
  min-width: var(--app-control-height);
  padding: 0;
  flex: 0 0 var(--app-control-height);
  align-items: center;
  justify-content: center;
  font-size: 18px;
}
</style>
