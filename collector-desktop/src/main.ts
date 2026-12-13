import "element-plus/dist/index.css";
import "@/styles/tokens.css";
import "@/styles/global.css";
import "@/styles/base.css";
import "@/styles/element-plus.css";
import "@/styles/utilities.css";

import {
  ElAlert, ElButton, ElCheckbox, ElDatePicker, ElDialog, ElDrawer, ElEmpty, ElForm, ElIcon,
  ElInput, ElInputNumber, ElLoading, ElPagination, ElSelect, ElSwitch, ElTable, ElTabs, ElTag,
  makeInstaller
} from "element-plus";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import { createPinia } from "pinia";
import { createApp } from "vue";

import App from "./App.vue";
import { router } from "./router";
import { initializeTheme } from "@/app/theme";

initializeTheme();
const app = createApp(App);

// 仅安装模板使用的组件。表格列、表单项、选项等由父组件注册，图标在使用处按需导入。
const ElementPlus = makeInstaller([
  ElAlert, ElButton, ElCheckbox, ElDatePicker, ElDialog, ElDrawer, ElEmpty, ElForm, ElIcon,
  ElInput, ElInputNumber, ElLoading, ElPagination, ElSelect, ElSwitch, ElTable, ElTabs, ElTag
]);

app.use(createPinia());
app.use(router);
app.use(ElementPlus, { locale: zhCn });
app.mount("#app");
