<template>
  <el-header class="pageHeader">
    <div class="brand"><img :src="logoBadgeUrl" alt="TakeOne" width="34" height="34" />TakeOne</div>
    <nav aria-label="项目台导航">
      <router-link to="/home">项目台</router-link>
      <router-link to="/assets">资产库</router-link>
    </nav>
    <div class="headerActions">
      <el-button class="headerButton" round :icon="IconBrandGithub" tag="a" href="https://github.com/XiaoTianbai520/TakeOne" target="_blank" rel="noopener noreferrer">GitHub</el-button>
      <el-button class="headerButton" round :icon="IconSettings" @click="openSettings()">设置</el-button>
      <accountMenu @logout="router.replace('/login')" @openAdmin="openSettings('admin')" />
    </div>
    <settings v-model="settingsVisible" v-model:panel="settingsPanel" />
  </el-header>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { useRouter } from "vue-router";
import { IconBrandGithub, IconSettings } from "@tabler/icons-vue";
import logoBadgeUrl from "@toonflow/assets/logoBadge.svg";
import accountMenu from "@/components/accountMenu.vue";
import settings from "@/components/settings/index.vue";

const router = useRouter();
const settingsVisible = ref(false);
const settingsPanel = ref("");

function openSettings(panel = "") {
  settingsPanel.value = panel;
  settingsVisible.value = true;
}
</script>

<style scoped lang="scss">
.pageHeader {
  display: flex;
  align-items: center;
  flex: none;
  height: 64px;
  padding: 0 40px;
  border-bottom: 1px solid var(--tf-line-soft);
  background: var(--tf-chrome);
  .brand { display: flex; align-items: center; gap: 11px; font-size: 19px; font-weight: 600; letter-spacing: -.3px; }
  nav {
    display: flex;
    align-items: center;
    gap: 32px;
    height: 100%;
    margin-left: 32px;
    &::before { content: ""; width: 1px; height: 20px; background: var(--tf-line-strong); }
    a {
      display: grid;
      align-items: center;
      height: 100%;
      padding-top: 2px;
      border-bottom: 2px solid transparent;
      text-decoration: none;
      color: var(--tf-text-2);
      font-size: 14px;
      &:hover { color: var(--tf-text); }
      &[aria-current="page"] { color: var(--tf-text); font-weight: 600; border-color: var(--tf-accent); }
      &:focus-visible { outline: 2px solid var(--tf-accent); }
    }
  }
  .headerActions {
    display: flex;
    align-items: center;
    gap: 10px;
    margin-left: auto;
    .headerButton {
      height: 34px;
      margin: 0;
      padding: 0 15px;
      border-color: var(--tf-line);
      background: var(--tf-panel);
      color: var(--tf-text-2);
      font-size: 12.5px;
      text-decoration: none;
      &:hover { border-color: var(--tf-line-strong); background: var(--tf-panel-2); color: var(--tf-text); }
    }
  }
}
</style>
