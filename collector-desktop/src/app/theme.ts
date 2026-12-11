import { readonly, ref } from "vue";

type Theme = "dark" | "light";
const THEME_KEY = "collector-desktop.theme";
const theme = ref<Theme>("dark");
export const currentTheme = readonly(theme);

export function initializeTheme() {
  try {
    theme.value = localStorage.getItem(THEME_KEY) === "light" ? "light" : "dark";
  } catch {
    theme.value = "dark";
  }
  document.documentElement.dataset.theme = theme.value;
}

export function toggleTheme() {
  theme.value = theme.value === "dark" ? "light" : "dark";
  document.documentElement.dataset.theme = theme.value;
  try {
    localStorage.setItem(THEME_KEY, theme.value);
  } catch {
    // 本地存储不可用时仍允许当前会话切换主题。
  }
}
