import { fileURLToPath, URL } from "node:url";

import vue from "@vitejs/plugin-vue";
import { defineConfig } from "vite";

export default defineConfig({
  base: "./",
  plugins: [vue()],
  resolve: {
    alias: {
      "@": fileURLToPath(new URL("./src", import.meta.url))
    }
  },
  server: {
    host: "127.0.0.1",
    port: 5173,
    strictPort: true
  },
  build: {
    outDir: "dist/renderer",
    emptyOutDir: true,
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (/node_modules\/(@vue|vue|pinia|vue-router)\//.test(id)) return "vendor-vue";
          if (id.includes("/node_modules/lodash-es/")) return "vendor-utils";
          if (id.includes("/node_modules/@floating-ui/") || id.includes("/node_modules/@popperjs/")) return "vendor-position";
          // 只指定成组使用的控件，公共依赖由构建器归并，避免整库分组引入双向依赖。
          const component = id.split("/element-plus/es/components/")[1]?.split("/")[0];
          if (component && ["table", "date-picker", "select", "form", "dialog", "pagination", "drawer", "input-number", "tabs"].includes(component)) {
            return "vendor-controls";
          }
        }
      }
    }
  }
});
