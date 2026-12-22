<template>
  <main class="workspacePage" :class="{ agentLayoutAnimating }" :style="{ '--agentWidth': `${agentVisible ? agentWidth : 0}px` }">
    <div class="ambientBackdrop" aria-hidden="true">
      <div class="ambientOrb orb1" />
      <div class="ambientOrb orb2" />
      <div class="ambientOrb orb3" />
    </div>

    <nav v-if="!demoAssets" class="workspaceRail" aria-label="工作区导航">
      <span class="railLogo" aria-hidden="true"><img :src="logoUrl" alt="" /></span>
      <LayoutGroup id="workspace-rail-nav">
        <div class="railGroup">
          <button
            class="railItem"
            :class="{ active: assetsVisible }"
            type="button"
            title="素材库"
            aria-label="素材库"
            :aria-expanded="assetsVisible"
            aria-controls="workspaceAssets"
            @click="toggleAssets">
            <Motion v-if="assetsVisible" layoutId="workspace-rail-indicator" class="railIndicator" :transition="springBouncy" />
            <icon-photo :size="20" />
          </button>
          <button
            class="railItem"
            :class="{ active: activePanel === 'document' }"
            type="button"
            title="文档"
            aria-label="文档"
            @click="switchPanel('document')">
            <Motion v-if="!assetsVisible && activePanel === 'document'" layoutId="workspace-rail-indicator" class="railIndicator" :transition="springBouncy" />
            <icon-file-text :size="20" />
          </button>
          <button class="railItem" type="button" title="技能与模型" aria-label="技能与模型" @click="settingsVisible = true">
            <icon-book :size="20" />
          </button>
        </div>
      </LayoutGroup>
      <span class="railDivider" />
      <button class="railItem" type="button" title="快速打开" aria-label="快速打开" @click="openDocumentSearch"><icon-search :size="20" /></button>
      <workspaceMenu class="workspaceMenu" @openSettings="settingsVisible = true" @openAdmin="openAdminSettings" />
    </nav>

    <section class="workspaceMain">
      <header class="workspaceTopbar">
        <span v-if="demoAssets" class="railLogo" aria-hidden="true"><img :src="logoUrl" alt="" /></span>
        <input v-if="demoAssets" class="demoProjectName" aria-label="项目名称" :title="workspaceStore.project?.name"
          :value="workspaceStore.project?.name" @change="renameDemoProject" @keydown.stop
          @keydown.enter="finishProjectName" @keydown.esc="finishProjectName">
        <div v-else class="crumbs">
          <span class="projectName">{{ workspaceStore.project?.name || "未命名项目" }}</span>
          <span class="separator">/</span>
          <span class="fileName">{{ currentFileName }}<icon-chevron-down :size="13" /></span>
        </div>
        <div class="panelSwitcherSlot panelSwitcher">
          <springSegmented
            :modelValue="activePanel"
            :options="panelOptions"
            :iconSize="14"
            ariaLabel="切换面板"
            @update:modelValue="switchPanel" />
        </div>
        <div v-if="demoAssets" class="demoControls">
          <workspaceMenu @openSettings="settingsVisible = true" @openAdmin="openAdminSettings" />
        </div>
      </header>

      <div class="workspaceBody">
        <section class="workspaceStage">
          <canvasPanel
            :key="workspaceStore.project?.directory"
            v-model:selectedTool="selectedTool"
            ref="canvasPanelRef"
            class="canvasPanel"
            :class="{ backgroundPanel: activePanel !== 'canvas' }"
            :inert="activePanel !== 'canvas'"
            :aria-hidden="activePanel !== 'canvas'"
            :active="activePanel === 'canvas'"
            :settingsVisible="settingsVisible" />
          <assetPrototype
            v-if="assetPrototype"
            ref="demoRef"
            v-model:visible="assetsVisible"
            :projectName="workspaceStore.project?.name || '未命名项目'"
            :ready="!!canvasPanelRef?.canvasReady"
            :activateCanvas="() => switchPanel('canvas')" />
          <div v-else id="workspaceAssets" class="workspaceAssets">
            <assetLibrary ref="assetLibraryRef" :key="workspaceStore.project?.directory" v-model="assetsVisible" :directory="workspaceStore.project?.directory" />
          </div>
          <keep-alive :max="1">
            <documentPanel
              v-if="activePanel === 'document'"
              :key="workspaceStore.project?.directory"
              :ref="setDocumentPanel"
              class="documentPanelHost"
              :readNode="readDocumentNode"
              :readNodes="readDocumentNodes"
              :focusNode="focusDocumentNode"
              :mountNode="mountDocumentNode"
              :resolveNodeFile="resolveDocumentNodeFile"
              :observeNode="observeDocumentNode"
              :flushNodes="flushDocumentNodes"
              :fileAction="performFileAction"
              :saveNode="saveDocumentNode" />
          </keep-alive>
          <div class="workspaceTools">
            <div class="bottomTools" :class="{ demoTools: demoAssets }">
              <div v-if="demoAssets && activePanel === 'document'" class="libraryButtonSlot">
                <liquidButton class="libraryButton" :class="{ expanded: assetsVisible }"
                  aria-label="素材库" :aria-expanded="assetsVisible" aria-controls="workspaceAssets" aria-haspopup="dialog"
                  @click="assetsVisible = !assetsVisible">
                  <template #icon><icon-photo :size="18" /></template>素材库
                </liquidButton>
              </div>
              <div v-if="activePanel === 'canvas'" class="toolMenu" role="toolbar" aria-label="画布工具">
                <el-tooltip content="添加节点" placement="top" :showArrow="false" :hideAfter="0" :enterable="false" :triggerKeys="[]">
                  <liquidButton
                    class="toolButton addNodeButton"
                    variant="primary"
                    iconMotion="rotate"
                    :disabled="!canvasPanelRef?.canvasReady || settingsVisible"
                    aria-label="添加节点"
                    aria-haspopup="menu"
                    @click="canvasPanelRef?.addNodeAtPointer()">
                    <template #icon><icon-plus :size="18" /></template>
                  </liquidButton>
                </el-tooltip>
                <el-tooltip :content="selectedTool === 'move' ? '移动工具，点击切换为抓手' : '抓手工具，点击切换为移动'" placement="top" :showArrow="false" :hideAfter="0" :enterable="false" :triggerKeys="[]">
                  <liquidButton
                    class="toolButton"
                    :class="{ activeTool: selectedTool === 'hand' }"
                    variant="subtle"
                    :aria-pressed="selectedTool === 'hand'"
                    aria-label="切换抓手/移动工具"
                    @click="selectedTool = selectedTool === 'move' ? 'hand' : 'move'">
                    <template #icon><component :is="selectedTool === 'move' ? IconPointer : IconHandStop" :size="17" /></template>
                  </liquidButton>
                </el-tooltip>
                <el-tooltip v-if="demoAssets" content="快速打开文件或节点" placement="top" :showArrow="false" :hideAfter="0">
                  <liquidButton class="toolButton" variant="subtle" aria-label="快速打开" aria-haspopup="dialog" @click="openDocumentSearch">
                    <template #icon><icon-search :size="17" /></template>
                  </liquidButton>
                </el-tooltip>
                <span class="toolSeparator" />
                <el-tooltip content="使用手册" placement="top" :showArrow="false" :hideAfter="0">
                  <liquidButton class="toolButton" variant="subtle" aria-label="使用手册" @click="manualVisible = true">
                    <template #icon><icon-help :size="17" /></template>
                  </liquidButton>
                </el-tooltip>
              </div>
              <liquidButton v-else-if="demoAssets" class="filesButton" @click="documentPanelRef?.openDemoFiles()">
                <template #icon><icon-file-text :size="18" /></template>工作区文件
              </liquidButton>
              <AnimatePresence>
                <Motion
                  v-if="!agentVisible"
                  key="agent-launch"
                  class="agentButtonWrap"
                  :class="{ standalone: activePanel !== 'canvas' }"
                  :initial="{ opacity: 0, scale: 0.72, y: 6 }"
                  :animate="{ opacity: 1, scale: 1, y: 0 }"
                  :exit="{ opacity: 0, scale: 0.78, y: 4, transition: { duration: 0.16, ease: [0.4, 0, 0.2, 1] } }"
                  :transition="springSnappy">
                  <el-tooltip content="TakeOne Agent" placement="top" :showArrow="false" :hideAfter="0">
                    <liquidButton
                      class="agentButton"
                      variant="primary"
                      shape="circle"
                      iconMotion="spark"
                      aria-label="TakeOne Agent"
                      aria-controls="agentPanel"
                      @click="agentVisible = true">
                      <template #icon><icon-sparkles :size="19" /></template>
                    </liquidButton>
                  </el-tooltip>
                </Motion>
              </AnimatePresence>
            </div>
          </div>
        </section>
      </div>
    </section>
    <floatingAgent v-model="agentVisible" :floatingOnly="!!demoAssets" :topOffset="56" @resize="agentWidth = $event" @layoutAnimating="agentLayoutAnimating = $event" />
    <settings v-model="settingsVisible" v-model:panel="settingsPanel" />
    <el-dialog v-model="manualVisible" title="使用手册" width="min(860px, calc(100vw - 48px))" alignCenter appendToBody destroyOnClose>
      <div class="manualContent"><messageMarkdown :content="userManual" /></div>
    </el-dialog>
  </main>
</template>

<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onMounted, provide, ref, shallowRef, watch, type ComponentPublicInstance } from "vue";
import { onBeforeRouteLeave } from "vue-router";
import axios from "axios";
import { AnimatePresence, LayoutGroup, Motion } from "motion-v";
import { IconVector, IconFileText, IconPointer, IconHandStop, IconPlus, IconHelp, IconPhoto, IconSearch, IconChevronDown, IconSparkles } from "@tabler/icons-vue";
import { ElMessage, ElMessageBox } from "element-plus";
import liquidButton from "@/components/ui/liquidButton.vue";
import springSegmented, { type SpringSegmentOption } from "@/components/ui/springSegmented.vue";
import { springBouncy, springSnappy } from "@/components/ui/motionTokens";
import settings from "@/components/settings/index.vue";
import { useWorkspaceStore } from "@/stores/workspace";
import userManual from "../../../../../docs/userManual.md?raw";
import logoUrl from "@toonflow/assets/logo.svg";
import canvasPanel from "./panels/canvas/canvasHost.vue";
import assetLibrary from "./panels/canvas/components/assetLibrary.vue";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import type { DocumentNodeOptions } from "./panels/canvas/canvasFiles";
import workspaceMenu from "./components/workspaceMenu.vue";
import floatingAgent from "./components/floatingAgent.vue";

const messageMarkdown = defineAsyncComponent(() => import("@/components/messageMarkdown.vue"));
const documentPanel = defineAsyncComponent(() => import("./panels/document/index.vue"));

const demoAssets = import.meta.env.DEV && import.meta.env.assetPrototype;
const assetPrototype = demoAssets ? defineAsyncComponent(() => import("./panels/assetPrototype/index.vue")) : null;
const demoRef = ref<InstanceType<NonNullable<typeof assetPrototype>>>();
type Panel = "canvas" | "document";
const activePanel = ref<Panel>("canvas");
const selectedTool = ref<"move" | "hand">("move");
const workspaceStore = useWorkspaceStore();
if (demoAssets) {
  workspaceStore.project = { id: 1, directory: "/demo/summer", path: "summer", name: "潮汐盛夏", role: "owner",
    ownerUserId: 1, ownerNickname: "创作者", ownerUsername: "demo", memberCount: 1, lastOpenedAt: Date.now(), createdAt: Date.now() };
}
const panelOptions: SpringSegmentOption<Panel>[] = [
  { label: "画布", value: "canvas", icon: IconVector },
  { label: "文档", value: "document", icon: IconFileText },
];
const agentVisible = ref(!demoAssets);
const agentWidth = ref(0);
const agentLayoutAnimating = ref(false);
const assetsVisible = ref(Boolean(demoAssets && /[?&](variant|scope)=/.test(location.hash)));
if (demoAssets) {
  provide("demoLibraryVisible", assetsVisible);
  watch(assetsVisible, visible => { if (visible) agentVisible.value = false; });
  watch(agentVisible, visible => { if (visible) assetsVisible.value = false; });
}
function renameDemoProject(event: Event) {
  const input = event.target as HTMLInputElement;
  const project = workspaceStore.project;
  if (!project) return;
  project.name = input.value.trim() || project.name;
  input.value = project.name;
}
function finishProjectName(event: KeyboardEvent) {
  if (event.isComposing) return;
  const input = event.target as HTMLInputElement;
  if (event.key === "Escape") input.value = workspaceStore.project?.name ?? "";
  input.blur();
}
const assetLibraryRef = ref<InstanceType<typeof assetLibrary>>();
const settingsVisible = ref(false);
const settingsPanel = ref("");
function openAdminSettings() { settingsPanel.value = "admin"; settingsVisible.value = true; }
const manualVisible = ref(false);
const canvasPanelRef = ref<InstanceType<typeof canvasPanel>>();
const currentFileName = computed(() => activePanel.value === "canvas" ? canvasPanelRef.value?.canvasId || "画布" : "文档工作区");
async function toggleAssets() {
  if (assetsVisible.value) {
    assetsVisible.value = false;
    return;
  }
  if (activePanel.value !== "canvas" && !await switchPanel("canvas")) return;
  assetsVisible.value = true;
}
let pendingDemoSearch = false;
async function openDocumentSearch() {
  if (await switchPanel("document")) {
    await nextTick();
    if (demoAssets && !documentPanelRef.value) pendingDemoSearch = true;
    else documentPanelRef.value?.openQuickOpen();
  }
}
const documentPanelCache = shallowRef<{ directory: string; instance: InstanceType<typeof documentPanel> }>();
const documentPanelRef = computed(() => documentPanelCache.value?.directory === workspaceStore.project?.directory ? documentPanelCache.value?.instance : undefined);
watch(() => workspaceStore.project?.directory, () => { documentPanelCache.value = undefined; }, { flush: "sync" });
function setDocumentPanel(value: Element | ComponentPublicInstance | null) {
  const directory = workspaceStore.project?.directory;
  // KeepAlive 失活会清空模板 ref，保留同一工作区实例以协调后台文档保存和文件操作。
  if (!value || !directory) return;
  documentPanelCache.value = { directory, instance: value as InstanceType<typeof documentPanel> };
  if (pendingDemoSearch) {
    pendingDemoSearch = false;
    void nextTick(() => documentPanelRef.value?.openQuickOpen());
  }
}
provide("canvas", () => canvasPanelRef.value?.getCanvasContext());
provide("saveNodeToAssets", (label: string, outputs: { label: string; output: NodeOutput }[]) =>
  demoAssets ? demoRef.value?.openSave(label, outputs) : assetLibraryRef.value?.openSave(label, outputs));
provide("mentionCanvas", () => canvasPanelRef.value?.mentionSource);
provide("activateCanvasPanel", () => switchPanel("canvas"));
provide("performWorkspaceFileAction", (directory: string, action: "copy" | "rename" | "move" | "delete", path: string, target?: string, entryType: "canvas" | "directory" = "canvas") =>
  documentPanelRef.value ? documentPanelRef.value.performFileAction(directory, action, path, target, entryType) : performFileAction(directory, action, path, target));

async function flushSave() {
  await documentPanelRef.value?.flushSave();
  await canvasPanelRef.value?.flushSave();
}

onBeforeRouteLeave(async () => {
  if (canvasPanelRef.value?.saveBusy) {
    ElMessage.warning("画布操作尚未完成，请稍后退出");
    return false;
  }
  try {
    await flushSave();
    return true;
  } catch (error) {
    const message = axios.isAxiosError<{ message?: string }>(error)
      ? error.response?.data?.message || error.message
      : error instanceof Error
      ? error.message
      : "项目保存失败";
    const leave = await ElMessageBox.confirm(`无法保存项目：${message}。文件或目录可能已被移动或删除。仍然退出将丢弃尚未保存的修改。`, "项目未保存", {
      type: "warning",
      confirmButtonText: "仍然退出",
      cancelButtonText: "留在项目",
      closeOnClickModal: false,
    }).then(
      () => true,
      () => false
    );
    if (leave) {
      documentPanelRef.value?.cancelSave();
      canvasPanelRef.value?.cancelSave();
    }
    return leave;
  }
});

async function switchPanel(value: string | number | boolean) {
  if (value !== "canvas" && value !== "document") return false;
  try {
    if (activePanel.value === "document") await documentPanelRef.value?.flushSave();
    if (demoAssets ? activePanel.value !== value : value === "document") assetsVisible.value = false;
    if (value === "canvas") pendingDemoSearch = false;
    activePanel.value = value;
    await nextTick();
    return true;
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : "文本保存失败");
    return false;
  }
}

function readDocumentNode(directory: string, canvasPath: string, nodeId: string) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.readDocumentNode(directory, canvasPath, nodeId);
}

function readDocumentNodes(directory: string, options?: DocumentNodeOptions) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.readDocumentNodes(directory, options);
}

async function focusDocumentNode(directory: string, canvasPath: string, nodeId: string) {
  if (!directory || workspaceStore.project?.directory !== directory) throw new Error("工作目录已切换，请重新选择节点");
  if (!await switchPanel("canvas")) throw new Error("画布面板无法打开");
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  await canvasPanelRef.value.focusDocumentNode(directory, canvasPath, nodeId);
}

function mountDocumentNode(directory: string, canvasPath: string, nodeId: string, target: HTMLElement) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.mountDocumentNode(directory, canvasPath, nodeId, target);
}

function resolveDocumentNodeFile(directory: string, path: string) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.resolveDocumentNodeFile(directory, path);
}

function observeDocumentNode(directory: string, canvasPath: string, nodeId: string, onState: (state: { dirty: boolean; error: string; deleted: boolean }) => void) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.observeDocumentNode(directory, canvasPath, nodeId, onState);
}

async function flushDocumentNodes() {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  await canvasPanelRef.value.flushSave();
}

function performFileAction(directory: string, action: "copy" | "rename" | "move" | "delete", path: string, target?: string, nodeId?: string) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.performFileAction(directory, action, path, target, nodeId);
}

function saveDocumentNode(directory: string, canvasPath: string, nodeId: string, handleId: string, text: string, expectedText?: string) {
  if (!canvasPanelRef.value) throw new Error("画布尚未就绪");
  return canvasPanelRef.value.saveDocumentNode(directory, canvasPath, nodeId, handleId, text, expectedText);
}
</script>

<style scoped lang="scss">
.workspacePage {
  position: relative;
  display: flex;
  width: 100%;
  height: 100dvh;
  overflow: hidden;
  background: var(--tf-bg);
  color: var(--tf-text);

  .ambientBackdrop {
    position: fixed;
    inset: 0;
    z-index: 0;
    overflow: hidden;
    pointer-events: none;

    .ambientOrb {
      position: absolute;
      border-radius: 50%;
      filter: blur(110px);
      opacity: 1;
    }
    .orb1 { top: -160px; left: 10%; width: 680px; height: 560px; background: var(--tf-ambient-1); }
    .orb2 { right: 14%; bottom: -180px; width: 600px; height: 520px; background: var(--tf-ambient-3); }
    .orb3 { top: 34%; left: 46%; width: 460px; height: 460px; background: var(--tf-ambient-2); }
  }

  .workspaceRail {
    position: relative;
    z-index: 60;
    display: flex;
    flex: 0 0 64px;
    flex-direction: column;
    align-items: center;
    min-width: 0;
    padding: 11px 0 14px;
    border-right: 1px solid var(--tf-line-soft);
    background: var(--tf-glass-bar);
    backdrop-filter: var(--tf-blur-bar);
    -webkit-backdrop-filter: var(--tf-blur-bar);
    box-shadow: inset -1px 0 0 var(--tf-specular-ring);
  }
  .railLogo {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    margin-bottom: 18px;
    border: 1px solid rgba(255, 255, 255, 0.14);
    border-radius: calc(var(--tf-r-control) + 1px);
    background: var(--tf-brand-gradient);
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.22), 0 6px 16px rgba(10, 20, 45, 0.28);
    transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy);
    &:hover { transform: scale(1.06) rotate(-3deg); }
    img { width: 21px; height: 21px; }
  }
  .railGroup {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
    width: 100%;
  }
  .railItem {
    position: relative;
    display: grid;
    place-items: center;
    width: 40px;
    height: 40px;
    margin: 0;
    padding: 0;
    border: 1px solid transparent;
    border-radius: var(--tf-r-control);
    background: transparent;
    color: var(--tf-text-3);
    cursor: pointer;
    transition:
      transform var(--tf-dur-spring) var(--tf-ease-bouncy),
      background-color var(--tf-dur-fast) ease,
      border-color var(--tf-dur-fast) ease,
      color var(--tf-dur-fast) ease,
      box-shadow var(--tf-dur-base) ease;
    &:hover {
      border-color: var(--tf-line-soft);
      background: var(--tf-glass-pill-active);
      color: var(--tf-text);
      transform: scale(1.05);
    }
    &:active {
      transform: scale(0.93);
      transition-duration: 90ms;
    }
    &.active {
      border-color: var(--tf-accent-ring);
      background: var(--tf-accent-soft);
      color: var(--tf-accent);
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.14);
    }
    .railIndicator {
      position: absolute;
      top: 9px;
      bottom: 9px;
      left: -13px;
      width: 3px;
      border-radius: 0 3px 3px 0;
      background: var(--tf-accent);
      box-shadow: 0 0 12px var(--tf-accent-glow);
      pointer-events: none;
    }
    &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }
  }
  .railDivider { width: 24px; height: 1px; margin: 12px 0; background: var(--tf-line); }
  .workspaceMenu { margin-top: auto; }

  .workspaceMain {
    position: relative;
    z-index: 1;
    display: flex;
    flex: 1;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
  }
  .workspaceTopbar {
    position: relative;
    z-index: 55;
    display: flex;
    flex: 0 0 56px;
    align-items: center;
    gap: 16px;
    padding: 0 18px;
    border-bottom: 1px solid var(--tf-line-soft);
    background: var(--tf-glass-bar);
    backdrop-filter: var(--tf-blur-bar);
    -webkit-backdrop-filter: var(--tf-blur-bar);
    box-shadow: inset 0 -1px 0 var(--tf-specular-ring);
  }
  .crumbs {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
    font-size: 13px;
    .projectName { overflow: hidden; max-width: 180px; color: var(--tf-text-2); font-weight: 500; text-overflow: ellipsis; white-space: nowrap; }
    .separator { color: var(--tf-text-3); }
    .fileName { display: flex; align-items: center; gap: 6px; font-weight: 500; white-space: nowrap; }
  }
  .panelSwitcherSlot {
    position: absolute;
    top: 50%;
    left: 50%;
    z-index: 2;
    transform: translate(-50%, -50%);
  }
  .workspaceBody { display: flex; flex: 1; min-height: 0; }

  .workspaceStage { position: relative; flex: 1; min-width: 0; min-height: 0; overflow: hidden; }
  .workspaceAssets { position: absolute; top: 63px; left: 15px; z-index: 6; }
  .canvasPanel,
  .documentPanelHost {
    position: absolute;
    inset: 0;
    width: calc(100% - var(--agentWidth, 0px));
    container: canvasWorkspace / inline-size;
  }
  .canvasPanel.backgroundPanel { opacity: 0; visibility: hidden; pointer-events: none; }
  .workspaceTopbar .railLogo { flex: none; margin: 0; width: 32px; height: 32px; }
  .demoProjectName {
    width: auto;
    field-sizing: content;
    min-width: 5em;
    max-width: 24vw;
    margin-left: -10px;
    padding: 6px 8px;
    background: transparent;
    border: 1px solid transparent;
    border-radius: var(--tf-r-control);
    color: var(--tf-text);
    font: inherit;
    font-size: 14px;
    font-weight: 500;
    text-overflow: ellipsis;
    &:hover { background: var(--tf-glass-pill-track); }
    &:focus { background: var(--tf-glass-inset); border-color: var(--tf-accent); outline: none; }
  }
  .demoControls {
    display: flex;
    margin-left: auto;
    align-items: center;
    .workspaceMenu { margin: 0; }
    :deep(.menuContent) { flex-direction: row; gap: 2px; }
  }
  .bottomTools.demoTools {
    min-width: 134px;
    .filesButton, .libraryButton {
      height: 44px;
      padding: 0 16px;
      background: var(--tf-glass-elevated);
      border: 1px solid var(--tf-line);
      border-radius: calc(var(--tf-r-card) + 2px);
      box-shadow: var(--tf-shadow-float);
      backdrop-filter: var(--tf-blur-popover);
      white-space: nowrap;
      &.expanded { color: var(--tf-accent); border-color: var(--tf-accent-ring); }
    }
    .libraryButtonSlot { position: absolute; display: flex; right: calc(100% + 10px); }
    .filesButton { width: 100%; }
    .agentButtonWrap.standalone { position: absolute; left: calc(100% + 10px); }
    min-height: 46px;
  }
  .workspaceTools {
    position: absolute;
    inset: 0;
    width: calc(100% - var(--agentWidth, 0px));
    container: workspaceTools / inline-size;
    pointer-events: none;
  }
  &.agentLayoutAnimating {
    .canvasPanel,
    .documentPanelHost,
    .workspaceTools {
      transition: width var(--tf-dur-layout) var(--tf-ease-layout);
    }
  }
  .bottomTools {
    position: absolute;
    bottom: 22px;
    left: 50%;
    z-index: 5;
    display: flex;
    align-items: center;
    gap: 8px;
    transform: translateX(-50%);
    pointer-events: auto;
  }
  .toolMenu {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    flex-shrink: 0;
    padding: 5px;
    border: 1px solid var(--tf-line);
    border-radius: calc(var(--tf-r-card) + 2px);
    background: var(--tf-glass-elevated);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
    backdrop-filter: var(--tf-blur-popover);
    -webkit-backdrop-filter: var(--tf-blur-popover);

    .toolButton {
      width: 34px;
      height: 34px;
      margin: 0;
      padding: 0;
      border-radius: var(--tf-r-control);
      color: var(--tf-text-2);

      &.addNodeButton {
        margin-right: 2px;
        color: var(--tf-cta-text);
      }

      &.activeTool {
        border-color: var(--tf-accent-ring);
        background: var(--tf-accent-soft);
        color: var(--tf-accent);
      }
    }
    .toolSeparator { width: 1px; height: 18px; margin: 0 3px; background: var(--tf-line); }
  }
  .agentButtonWrap {
    position: absolute;
    left: calc(100% + 10px);
    display: inline-flex;
    &.standalone { position: relative; left: auto; }
  }
  .agentButton {
    width: 42px;
    height: 42px;
    padding: 0;
    border-color: rgba(255, 255, 255, 0.24);
    background: var(--tf-brand-agent-gradient);
    color: var(--tf-cta-text);
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.34), var(--tf-shadow-cta);
  }
  @media (max-width: 1100px) {
    .crumbs .projectName { max-width: 110px; }
  }
  @media (max-width: 900px) {
    .crumbs .projectName { display: none; }
    .crumbs .separator { display: none; }
  }
}

.manualContent { max-height: 70vh; overflow-y: auto; padding: 0 12px 12px; }
</style>
