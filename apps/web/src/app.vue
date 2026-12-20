<template>
  <el-config-provider :locale="zhCn">
    <config-provider :globalConfig="tdesignLocale">
      <MotionConfig reducedMotion="user">
        <router-view v-slot="{ Component: currentComponent }">
          <transition name="el-fade-in">
            <component :is="currentComponent" />
          </transition>
        </router-view>
      </MotionConfig>
    </config-provider>
  </el-config-provider>
</template>

<script setup lang="ts">
import { onBeforeUnmount, ref, watchEffect } from "vue";
import { useRoute } from "vue-router";
import { MotionConfig } from "motion-v";
import { useZIndex } from "element-plus";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import { ConfigProvider, type GlobalConfigProvider } from "tdesign-vue-next";
import tdesignZhCn from "tdesign-vue-next/es/locale/zh_CN";
import { uiSettings } from "@/stores/settings";
import "element-plus/theme-chalk/dark/css-vars.css";

// ACT: 首发版本只服务简体中文，Element Plus 与 TDesign 直接使用官方中文语言包。
const chatLocale = {
  placeholder: "请输入消息...", stopBtnText: "中止", refreshTipText: "重新生成",
  copyTipText: "复制", likeTipText: "点赞", dislikeTipText: "点踩",
  copyCodeBtnText: "复制代码", copyCodeSuccessText: "已复制", clearHistoryBtnText: "清空历史记录",
  copyTextSuccess: "已成功复制到剪贴板", copyTextFail: "复制到剪贴板失败",
  confirmClearHistory: "确定要清空所有的消息吗？", loadingText: "思考中...", loadingEndText: "已深度思考",
  uploadImageText: "上传图片", uploadAttachmentText: "上传附件", shareTipText: "分享",
};
// ACT: TDesign 自带语言包声明为 readonly，而 ConfigProvider 的只读使用接口声明为可写。
const tdesignLocale = { ...tdesignZhCn, chat: chatLocale } as unknown as GlobalConfigProvider;

const route = useRoute();
function preventPageZoom(event: WheelEvent) {
  if (route.path === "/workspace" && (event.ctrlKey || event.metaKey)) event.preventDefault();
}
function preventPageZoomShortcut(event: KeyboardEvent) {
  if (route.path === "/workspace" && (event.ctrlKey || event.metaKey) && !event.altKey && ["+", "=", "-", "0"].includes(event.key)) event.preventDefault();
}
// 工作台把缩放手势留给画布，其他页面允许浏览器缩放。
window.addEventListener("wheel", preventPageZoom, { capture: true, passive: false });
// 画布在捕获阶段先处理自己的快捷键，再在冒泡阶段取消浏览器缩放。
window.addEventListener("keydown", preventPageZoomShortcut);
onBeforeUnmount(() => {
  window.removeEventListener("wheel", preventPageZoom, true);
  window.removeEventListener("keydown", preventPageZoomShortcut);
});

const { currentZIndex } = useZIndex();
watchEffect(() => document.documentElement.style.setProperty("--markdown-tooltip-z-index", String(currentZIndex.value + 1)));

const systemTheme = window.matchMedia("(prefers-color-scheme: dark)");
const systemDark = ref(systemTheme.matches);
function updateSystemTheme(event: MediaQueryListEvent) {
  systemDark.value = event.matches;
}
systemTheme.addEventListener("change", updateSystemTheme);
onBeforeUnmount(() => systemTheme.removeEventListener("change", updateSystemTheme));

watchEffect(() => {
  const { theme, primaryColor, fontScale, radius } = uiSettings.value;
  const dark = theme === "system" ? systemDark.value : theme === "dark";
  const root = document.documentElement;
  root.classList.toggle("dark", dark);
  root.setAttribute("theme-mode", dark ? "dark" : "light");
  root.style.colorScheme = dark ? "dark" : "light";
  root.style.fontSize = `${(16 * fontScale) / 100}px`;
  root.style.setProperty("--ui-radius", `${radius}px`);
  const accent = !dark && primaryColor.toLowerCase() === "#0a84ff" ? "#007aff" : primaryColor;
  root.style.setProperty("--tf-accent", accent);
  root.style.setProperty("--tf-accent-hover", `color-mix(in srgb, ${accent} ${dark ? 86 : 88}%, ${dark ? "#fff" : "#000"})`);
  root.style.setProperty("--tf-accent-soft", `color-mix(in srgb, ${accent} ${dark ? 16 : 12}%, transparent)`);
  root.style.setProperty("--tf-accent-ring", `color-mix(in srgb, ${accent} ${dark ? 34 : 28}%, transparent)`);
  root.style.setProperty("--tf-accent-glow", `color-mix(in srgb, ${accent} ${dark ? 38 : 28}%, transparent)`);
  root.style.setProperty("--tf-cta", accent);
  root.style.setProperty("--tf-cta-text", "#ffffff");
  root.style.setProperty("--el-color-primary", accent);
  for (let level = 1; level <= 9; level++) {
    root.style.setProperty(
      `--el-color-primary-light-${level}`,
      `color-mix(in srgb, ${accent} ${100 - level * 10}%, ${dark ? "#14151a" : "#fff"})`
    );
  }
  root.style.setProperty("--el-color-primary-dark-2", `color-mix(in srgb, ${accent} 80%, ${dark ? "#fff" : "#000"})`);
});
</script>

<style lang="scss">
html {
  background-color: var(--tf-bg);
  color: var(--tf-text);
}

/* Element Plus 的暗色变量在本文件导入，因此在这里完成最终的 token 桥接。 */
html.dark {
  --el-bg-color: var(--tf-panel);
  --el-bg-color-page: var(--tf-bg);
  --el-bg-color-overlay: var(--tf-panel);
  --el-text-color-primary: var(--tf-text);
  --el-text-color-regular: var(--tf-message-text);
  --el-text-color-secondary: var(--tf-text-2);
  --el-text-color-placeholder: var(--tf-text-3);
  --el-border-color: var(--tf-line);
  --el-border-color-light: var(--tf-line);
  --el-border-color-lighter: var(--tf-line-soft);
  --el-border-color-extra-light: var(--tf-line-soft);
  --el-fill-color: var(--tf-panel-3);
  --el-fill-color-light: var(--tf-panel-2);
  --el-fill-color-lighter: var(--tf-panel-2);
  --el-fill-color-extra-light: var(--tf-inset);
  --el-fill-color-dark: var(--tf-panel-3);
  --el-box-shadow: var(--tf-shadow-float);
  --el-box-shadow-light: var(--tf-shadow-node);
  --el-box-shadow-lighter: var(--tf-shadow-node);
}

// 主题切换圆形扩散动效，坐标由触发点写入 --themeX/--themeY/--themeR。
::view-transition-old(root),
::view-transition-new(root) {
  animation: none;
  mix-blend-mode: normal;
}

::view-transition-new(root) {
  animation: themeReveal 0.4s ease-in forwards;
}

@keyframes themeReveal {
  from {
    clip-path: circle(0 at var(--themeX) var(--themeY));
  }
  to {
    clip-path: circle(var(--themeR) at var(--themeX) var(--themeY));
  }
}

.vue-flow {
  --vf-node-bg: var(--el-bg-color-overlay);
  --vf-node-text: var(--el-text-color-primary);
  --vf-node-color: var(--el-border-color-darker);
  --vf-connection-path: var(--el-text-color-secondary);
  --vf-handle: var(--el-text-color-secondary);

  .vue-flow__minimap {
    background-color: var(--el-bg-color);
  }
}
</style>
