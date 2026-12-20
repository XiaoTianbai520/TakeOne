<template>
  <el-dialog v-model="visible" class="settingsDialog" width="min(1080px, calc(100vw - 32px))" alignCenter appendToBody>
    <template #header>
      <div class="dialogTitle"><h2>设置</h2><span><icon-check :size="13" />更改会自动保存</span></div>
    </template>
    <div class="settings">
      <aside class="sidebar" aria-label="设置分类">
        <LayoutGroup id="settings-sidebar-nav">
          <template v-for="item in settingsPanels" :key="item.id">
            <button
              v-if="!item.adminOnly || isAdmin()"
              class="settingsItem"
              type="button"
              :aria-label="item.label"
              :aria-pressed="activePanel.id === item.id"
              @click="activePanel = item">
              <Motion
                v-if="activePanel.id === item.id"
                layoutId="settings-active-pill"
                class="activeBg"
                :transition="springBouncy" />
              <span class="panelIcon">
                <component :is="item.icon" :size="18" aria-hidden="true" />
              </span>
              <span class="panelLabel">{{ item.label }}</span>
            </button>
          </template>
        </LayoutGroup>
      </aside>
      <section class="content" :aria-label="activePanel.label" tabindex="0">
        <h2 class="panelTitle">{{ activePanel.label }}</h2>
        <div class="panelContent">
          <transition name="settingsPane" mode="out-in">
            <keep-alive include="personalization">
              <component
                :is="activePanel.component"
                v-bind="
                  ['pluginMarket', 'ffmpeg', 'languageModel', 'mediaModel', 'personalization'].includes(activePanel.id) ? { visible } : {}
                " />
            </keep-alive>
          </transition>
        </div>
      </section>
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { defineAsyncComponent, shallowRef, watch } from "vue";
import { LayoutGroup, Motion } from "motion-v";
import { IconPalette, IconSettings, IconPhotoVideo, IconBook, IconUserCog, IconSubtitlesAi, IconCheck, IconUser, IconShieldLock, IconMovie } from "@tabler/icons-vue";
import { isAdmin } from "@/stores/auth";
import { springBouncy } from "@/components/ui/motionTokens";

// 个人账号面板对全体登录用户开放；“用户与系统管理”仅系统管理员可见。
const settingsPanels = [
  { id: "account", label: "个人账号", icon: IconUser, component: defineAsyncComponent(() => import("./panels/account.vue")) },
  { id: "ui", label: "界面设置", icon: IconPalette, component: defineAsyncComponent(() => import("./panels/ui.vue")) },
  { id: "general", label: "常规与快捷键", icon: IconSettings, component: defineAsyncComponent(() => import("./panels/general/index.vue")) },
  { id: "languageModel", label: "文本模型供应商", icon: IconSubtitlesAi, component: defineAsyncComponent(() => import("./panels/languageModel/index.vue")) },
  { id: "mediaModel", label: "媒体模型供应商", icon: IconPhotoVideo, component: defineAsyncComponent(() => import("./panels/mediaModel/index.vue")) },
  { id: "pluginMarket", label: "技能管理", icon: IconBook, component: defineAsyncComponent(() => import("./panels/pluginMarket/index.vue")) },
  { id: "ffmpeg", label: "FFmpeg", icon: IconMovie, component: defineAsyncComponent(() => import("./panels/pluginMarket/ffmpeg.vue")) },
  { id: "personalization", label: "个性化", icon: IconUserCog, component: defineAsyncComponent(() => import("./panels/personalization.vue")) },
  { id: "admin", label: "用户与系统管理", icon: IconShieldLock, adminOnly: true, component: defineAsyncComponent(() => import("./panels/systemAdmin.vue")) },
];
const activePanel = shallowRef(settingsPanels[0]!);
const visible = defineModel<boolean>({ default: false });
// 允许外部直接打开指定面板（例如账号菜单里的“用户与系统管理”）。
const initialPanel = defineModel<string>("panel", { default: "" });
watch(visible, open => {
  if (!open) return;
  const target = settingsPanels.find(item => item.id === initialPanel.value && (!item.adminOnly || isAdmin()));
  if (target) activePanel.value = target;
  else if (activePanel.value.adminOnly && !isAdmin()) activePanel.value = settingsPanels[0]!;
  initialPanel.value = "";
});
watch(() => isAdmin(), admin => { if (!admin && activePanel.value.adminOnly) activePanel.value = settingsPanels[0]!; });
</script>

<style lang="scss">
.el-dialog.settingsDialog {
  overflow: hidden;
  border: 1px solid var(--tf-line-strong);
  border-radius: var(--tf-r-dialog);
  background: var(--tf-glass-elevated);
  backdrop-filter: var(--tf-blur-popover);
  -webkit-backdrop-filter: var(--tf-blur-popover);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-modal);

  .el-dialog__header {
    margin: 0;
    padding: 16px 24px;
    border-bottom: 1px solid var(--tf-line-soft);
    background: var(--tf-glass-bar);
  }
  .el-dialog__headerbtn {
    top: 14px;
    right: 16px;
    width: 32px;
    height: 32px;
    .el-dialog__close { color: var(--tf-text-2); }
  }
  .el-dialog__body { padding: 0; color: var(--tf-text); }
  .dialogTitle {
    display: flex;
    align-items: center;
    gap: 12px;
    h2 { margin: 0; color: var(--tf-text); font-size: 16px; font-weight: 600; letter-spacing: -0.01em; }
    span {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 2px 9px;
      border: 1px solid var(--tf-line-soft);
      border-radius: var(--tf-r-pill);
      background: var(--tf-glass-pill-track);
      color: var(--tf-text-3);
      font-size: 11.5px;
      font-weight: 400;
    }
  }
}
</style>

<style lang="scss" scoped>
.settings {
  display: grid;
  grid-template-columns: 212px minmax(0, 1fr);
  height: min(680px, calc(100dvh - 150px));
  overflow: hidden;

  .sidebar {
    min-height: 0;
    overflow-y: auto;
    padding: 14px 10px;
    border-right: 1px solid var(--tf-line-soft);
    background: var(--tf-glass-bar);

    .settingsItem {
      position: relative;
      display: flex;
      align-items: center;
      gap: 10px;
      width: 100%;
      padding: 9px 12px;
      margin-bottom: 3px;
      border: 0;
      border-radius: var(--tf-r-control);
      background: transparent;
      color: var(--tf-text-2);
      font: inherit;
      font-size: 13px;
      font-weight: 500;
      text-align: start;
      cursor: pointer;
      transition:
        background-color var(--tf-dur-fast) ease,
        color var(--tf-dur-fast) ease,
        transform var(--tf-dur-spring) var(--tf-ease-bouncy);

      .activeBg {
        position: absolute;
        inset: 0;
        border: 1px solid var(--tf-accent-ring);
        border-radius: var(--tf-r-control);
        background: var(--tf-accent-soft);
        box-shadow: inset 0 1px 0 var(--tf-specular-ring);
        pointer-events: none;
      }

      .panelIcon,
      .panelLabel {
        position: relative;
        z-index: 1;
      }

      .panelIcon {
        display: inline-flex;
        flex-shrink: 0;
      }

      .panelLabel {
        min-width: 0;
        overflow-wrap: anywhere;
      }

      &:hover:not([aria-pressed="true"]) {
        background: var(--tf-glass-pill-track);
        color: var(--tf-text);
      }

      &:active {
        transform: scale(0.98);
        transition-duration: 90ms;
      }

      &[aria-pressed="true"] {
        color: var(--tf-accent);
      }

      &:focus-visible {
        outline: 2px solid var(--tf-accent);
        outline-offset: -2px;
      }
    }
  }

  .content {
    display: flex;
    flex-direction: column;
    min-height: 0;
    padding: 22px 28px 0;
    overflow: hidden;

    .panelTitle {
      flex-shrink: 0;
      margin: 0 0 18px;
      color: var(--tf-text);
      font-size: 16px;
      font-weight: 600;
      letter-spacing: -0.01em;
    }

    .panelContent {
      flex: 1;
      min-height: 0;
      overflow-x: hidden;
      overflow-y: auto;
      overscroll-behavior: contain;
      padding-left: 5px;
      padding-right: 5px;
      padding-bottom: 50px;

      > :deep(.settingsPane-enter-active),
      > :deep(.settingsPane-leave-active) {
        transition: opacity 150ms ease, transform 220ms var(--tf-ease-standard);
      }

      > :deep(.settingsPane-enter-from) {
        opacity: 0;
        transform: translateY(6px);
      }

      > :deep(.settingsPane-leave-to) {
        opacity: 0;
        transform: translateY(-4px);
      }
    }
  }
}
</style>
