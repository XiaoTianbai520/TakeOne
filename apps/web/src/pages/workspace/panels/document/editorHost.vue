<template>
  <dockview-vue class="editorHost" :theme="theme" defaultTabComponent="editorTab" defaultRenderer="always" watermarkComponent="editorEmpty" @ready="params.params.ready" />
</template>

<script setup lang="ts">
import { DockviewVue, type DockviewReadyEvent, type IDockviewPanelProps } from "dockview-vue";
import editorTab from "./components/editorTab.vue";
import extView from "./components/extView.vue";
import editorEmpty from "./components/editorEmpty.vue";
import { theme } from "./theme";

defineOptions({ components: { editorTab, extView, editorEmpty } });
defineProps<{ params: IDockviewPanelProps<{ ready: (event: DockviewReadyEvent) => void }> }>();
</script>

<style scoped lang="scss">
.editorHost {
  box-sizing: border-box;
  width: calc(100% - 12px);
  height: 100%;
  min-width: 0;
  min-height: 0;
  margin-left: 12px;
  overflow: hidden;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-panel);
  background: var(--tf-glass-card);
  backdrop-filter: var(--tf-blur-card);
  -webkit-backdrop-filter: var(--tf-blur-card);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-card);
}
</style>
