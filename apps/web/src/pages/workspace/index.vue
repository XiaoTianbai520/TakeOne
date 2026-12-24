<template>
  <main
    class="workspacePage"
    :class="{ agentLayoutAnimating, drawerTransitioning, noLayoutTransition: drawerResizing }"
    :style="workspaceVars">
    <div class="ambientBackdrop" aria-hidden="true">
      <div class="ambientOrb orb1" />
      <div class="ambientOrb orb2" />
      <div class="ambientOrb orb3" />
    </div>

    <!-- 全出血舞台：画布与文档共用同一外框，切换零跳动。 -->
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
    </section>

    <!-- 岛 1：左上身份与画布切换 -->
    <header class="islandTopLeft glassIsland" aria-label="项目与画布">
      <button
        class="brandLogoButton"
        type="button"
        title="返回项目台"
        aria-label="返回项目台"
        @click="goHome">
        <img :src="logoUrl" alt="" />
      </button>
      <div class="projectNameSlot">
        <input
          v-if="canRenameProject"
          class="projectNameInput"
          aria-label="项目名称"
          :title="projectName"
          :value="projectNameDraft"
          maxlength="120"
          spellcheck="false"
          autocomplete="off"
          @input="onProjectNameInput"
          @keydown.stop
          @keydown.enter="onProjectNameEnter"
          @keydown.esc.prevent="cancelProjectName"
          @blur="saveProjectName" />
        <span v-else class="projectName" role="heading" aria-level="1">{{ projectName }}</span>
      </div>
      <div class="canvasSwitchWrap" :class="{ collapsed: activePanel !== 'canvas' }">
        <span class="islandSep" aria-hidden="true" />
        <div id="workspaceCanvasSwitcherSlot" class="canvasSwitcherSlot" />
      </div>
    </header>

    <!-- 岛 2：顶部居中模式切换 -->
    <div class="islandTopCenter glassIsland panelSwitcher">
      <springSegmented
        :modelValue="activePanel"
        :options="panelOptions"
        :iconSize="14"
        ariaLabel="切换面板"
        @update:modelValue="switchPanel" />
    </div>

    <!-- 岛 3：右上 Agent 与系统操作 -->
    <div class="islandTopRight glassIsland" aria-label="助手与系统操作">
      <el-tooltip content="TakeOne Agent" placement="bottom" :showArrow="false" :hideAfter="0" :enterable="false" :triggerKeys="[]">
        <span class="agentButtonWrap">
          <liquidButton
            class="agentButton"
            :class="{ active: agentVisible }"
            variant="primary"
            shape="circle"
            iconMotion="spark"
            aria-label="TakeOne Agent"
            aria-controls="agentPanel"
            :aria-expanded="agentVisible"
            data-floating-trigger="agent"
            @click="toggleAgent">
            <template #icon><icon-sparkles :size="17" /></template>
          </liquidButton>
        </span>
      </el-tooltip>
      <span class="islandSep" aria-hidden="true" />
      <workspaceMenu
        class="workspaceMenu"
        @openSettings="settingsVisible = true"
        @openAdmin="openAdminSettings"
        @openManual="manualVisible = true" />
    </div>

    <!-- 岛 4：左中竖向辅助入口 -->
    <nav class="islandLeftRail glassIsland" aria-label="工作区导航">
      <LayoutGroup id="workspace-rail-nav">
        <div class="railGroup">
          <button
            class="railItem assetsButton"
            :class="{ active: assetsVisible }"
            type="button"
            title="素材库"
            aria-label="素材库"
            :aria-expanded="assetsVisible"
            aria-controls="workspaceAssets"
            data-floating-trigger="workspaceAssets"
            @click="toggleAssets">
            <Motion v-if="assetsVisible" layoutId="workspace-rail-indicator" class="railIndicator" :transition="springBouncy" />
            <icon-photo :size="18" aria-hidden="true" />
          </button>
          <button
            class="railItem"
            type="button"
            title="快速打开（Ctrl+P）"
            aria-label="快速打开"
            aria-haspopup="dialog"
            data-floating-trigger="quickOpen"
            @click="openShellQuickOpen">
            <icon-search :size="18" aria-hidden="true" />
          </button>
          <button
            class="railItem"
            type="button"
            title="技能与模型"
            aria-label="技能与模型"
            @click="openSkillsSettings">
            <icon-book :size="18" aria-hidden="true" />
          </button>
        </div>
      </LayoutGroup>
    </nav>

    <!-- 岛 5：底部居中核心创作工具栏（仅画布模式） -->
    <Transition name="islandPop">
      <div
        v-show="activePanel === 'canvas'"
        ref="bottomCenterRef"
        class="islandBottomCenter glassIsland"
        role="toolbar"
        aria-label="画布工具">
        <el-tooltip content="添加节点" placement="top" :showArrow="false" :hideAfter="0" :enterable="false" :triggerKeys="[]">
          <liquidButton
            class="addNodeButton"
            variant="primary"
            iconMotion="rotate"
            :disabled="!canvasPanelRef?.canvasReady || settingsVisible"
            aria-label="添加节点"
            aria-haspopup="menu"
            @click="canvasPanelRef?.addNodeAtPointer()">
            <template #icon><icon-plus :size="16" /></template>
            添加节点
          </liquidButton>
        </el-tooltip>
        <span class="islandSep" aria-hidden="true" />
        <el-tooltip
          :content="selectedTool === 'move' ? '移动工具' : '切换为移动工具'"
          placement="top"
          :showArrow="false"
          :hideAfter="0"
          :enterable="false"
          :triggerKeys="[]">
          <liquidButton
            class="toolIconBtn"
            :class="{ activeTool: selectedTool === 'move' }"
            variant="subtle"
            :aria-pressed="selectedTool === 'move'"
            aria-label="移动工具"
            @click="selectedTool = 'move'">
            <template #icon><icon-pointer :size="16" /></template>
          </liquidButton>
        </el-tooltip>
        <el-tooltip
          :content="selectedTool === 'hand' ? '抓手工具' : '切换为抓手工具'"
          placement="top"
          :showArrow="false"
          :hideAfter="0"
          :enterable="false"
          :triggerKeys="[]">
          <liquidButton
            class="toolIconBtn"
            :class="{ activeTool: selectedTool === 'hand' }"
            variant="subtle"
            :aria-pressed="selectedTool === 'hand'"
            aria-label="抓手工具"
            @click="selectedTool = 'hand'">
            <template #icon><icon-hand-stop :size="16" /></template>
          </liquidButton>
        </el-tooltip>
      </div>
    </Transition>

    <!-- 左侧可调宽紧凑素材库抽屉：不挤压画布宽度，不点外误关。 -->
    <AnimatePresence>
      <Motion
        v-if="assetsVisible"
        id="workspaceAssets"
        key="workspace-asset-drawer"
        class="assetDrawerMotion"
        :initial="{ opacity: 0, x: -20, scale: 0.96 }"
        :animate="{ opacity: 1, x: 0, scale: 1 }"
        :exit="{ opacity: 0, x: -16, scale: 0.96, transition: { duration: 0.18, ease: [0.4, 0, 0.2, 1] } }"
        :transition="springBouncy">
        <aside class="assetDrawer glassIsland" role="region" aria-label="素材库">
          <div
            class="drawerResizeHandle"
            role="separator"
            aria-label="调整素材库抽屉宽度"
            aria-orientation="vertical"
            :aria-valuemin="DRAWER_MIN_WIDTH"
            :aria-valuemax="DRAWER_MAX_WIDTH"
            :aria-valuenow="drawerWidth"
            tabindex="0"
            @pointerdown.stop="startDrawerResize"
            @keydown="resizeDrawerByKey" />
          <workspaceAssetLibrary
            ref="assetLibraryRef"
            v-model:scope="assetScope"
            :key="workspaceStore.project?.id ?? 'none'"
            :projectId="workspaceStore.project?.id ?? null"
            :projectName="workspaceStore.project?.name ?? null"
            :role="workspaceStore.project?.role ?? null"
            :directory="workspaceStore.project?.directory"
            @close="closeAssets" />
        </aside>
      </Motion>
    </AnimatePresence>

    <quickOpen
      v-if="workspaceStore.project?.directory"
      ref="shellQuickOpenRef"
      :directory="workspaceStore.project.directory"
      @open="onShellQuickOpenPick" />

    <floatingAgent
      v-model="agentVisible"
      @resize="onAgentResize"
      @layoutAnimating="agentLayoutAnimating = $event" />

    <settings v-model="settingsVisible" v-model:panel="settingsPanel" />
    <el-dialog v-model="manualVisible" title="使用手册" width="min(860px, calc(100vw - 48px))" alignCenter appendToBody destroyOnClose>
      <div class="manualContent"><messageMarkdown :content="userManual" /></div>
    </el-dialog>
  </main>
</template>

<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, provide, ref, shallowRef, watch, type ComponentPublicInstance } from "vue";
import { onBeforeRouteLeave, useRouter } from "vue-router";
import axios from "axios";
import { AnimatePresence, LayoutGroup, Motion } from "motion-v";
import {
  IconBook,
  IconFileText,
  IconHandStop,
  IconPhoto,
  IconPlus,
  IconPointer,
  IconSearch,
  IconSparkles,
  IconVector,
} from "@tabler/icons-vue";
import { ElMessage, ElMessageBox } from "element-plus";
import liquidButton from "@/components/ui/liquidButton.vue";
import springSegmented, { type SpringSegmentOption } from "@/components/ui/springSegmented.vue";
import { springBouncy } from "@/components/ui/motionTokens";
import settings from "@/components/settings/index.vue";
import { useWorkspaceStore } from "@/stores/workspace";
import type { AssetScope, AssetView } from "@/components/assetLibrary/types";
import userManual from "../../../../../docs/userManual.md?raw";
import logoUrl from "@toonflow/assets/logo.svg";
import canvasPanel from "./panels/canvas/canvasHost.vue";
import workspaceAssetLibrary from "@/components/assetLibrary/workspaceAssetLibrary.vue";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import type { DocumentNodeOptions } from "./panels/canvas/canvasFiles";
import workspaceMenu from "./components/workspaceMenu.vue";
import floatingAgent from "./components/floatingAgent.vue";
import quickOpen from "./panels/document/components/quickOpen.vue";
import type { TreeSelection } from "./panels/document/components/fileTree.vue";
import { registerFloating } from "./floatingLayer";
import { computeBottomCenterLeft } from "./floatingGeometry";

const messageMarkdown = defineAsyncComponent(() => import("@/components/messageMarkdown.vue"));
const documentPanel = defineAsyncComponent(() => import("./panels/document/index.vue"));

const DRAWER_MIN_WIDTH = 320;
const DRAWER_MAX_WIDTH = 560;
const DRAWER_DEFAULT_WIDTH = 360;

type Panel = "canvas" | "document";
const router = useRouter();
const activePanel = ref<Panel>("canvas");
const selectedTool = ref<"move" | "hand">("move");
const workspaceStore = useWorkspaceStore();

const panelOptions: SpringSegmentOption<Panel>[] = [
  { label: "画布", value: "canvas", icon: IconVector },
  { label: "文档", value: "document", icon: IconFileText },
];

// Agent 默认停靠展开；素材库抽屉默认收起按需打开。
const agentVisible = ref(true);
const agentPush = ref(352);
const agentLayoutAnimating = ref(false);
const assetsVisible = ref(false);
const assetScope = ref<AssetScope>(workspaceStore.project?.id != null ? "project" : "personal");
watch(() => workspaceStore.project?.id ?? null, (id, previous) => {
  if (id === previous) return;
  assetScope.value = id != null ? "project" : "personal";
});
const drawerWidth = ref(DRAWER_DEFAULT_WIDTH);
const drawerResizing = ref(false);
const drawerTransitioning = ref(false);
let drawerTransitionTimer = 0;
let stopActiveDrawerResize: (() => void) | undefined;
const viewportWidth = ref(typeof window === "undefined" ? 1440 : window.innerWidth);
const bottomCenterRef = ref<HTMLElement>();
const bottomCenterWidth = ref(196);
const bottomLeftWidth = ref(232);
let bottomLeftObserver: ResizeObserver | undefined;
let bottomCenterObserver: ResizeObserver | undefined;
let unregisterDrawerEsc: (() => void) | undefined;

const assetDrawerOffset = computed(() => (assetsVisible.value ? drawerWidth.value + 72 : 0));

const bottomCenterLeft = computed(() => computeBottomCenterLeft({
  viewportWidth: viewportWidth.value,
  agentPush: agentPush.value,
  assetDrawerOffset: assetDrawerOffset.value,
  bottomLeftWidth: bottomLeftWidth.value,
  bottomCenterWidth: bottomCenterWidth.value,
}));

const workspaceVars = computed(() => ({
  "--agentPush": `${agentPush.value}px`,
  "--drawerWidth": `${drawerWidth.value}px`,
  "--assetDrawerOffset": `${assetDrawerOffset.value}px`,
  "--bottomCenterLeft": `${bottomCenterLeft.value}px`,
}));

function onAgentResize(pushWidth: number) {
  agentPush.value = pushWidth;
}

function toggleAgent() {
  agentVisible.value = !agentVisible.value;
}

function goHome() {
  void router.push("/home");
}

function toggleAssets() {
  assetsVisible.value = !assetsVisible.value;
}

function closeAssets() {
  assetsVisible.value = false;
  void nextTick(() => {
    document.querySelector<HTMLElement>('[data-floating-trigger="workspaceAssets"]')?.focus({ preventScroll: true });
  });
}

watch(assetsVisible, (visible) => {
  drawerTransitioning.value = true;
  if (drawerTransitionTimer) window.clearTimeout(drawerTransitionTimer);
  drawerTransitionTimer = window.setTimeout(() => {
    drawerTransitioning.value = false;
    drawerTransitionTimer = 0;
  }, 400);
  unregisterDrawerEsc?.();
  unregisterDrawerEsc = undefined;
  if (visible) {
    // 抽屉不传 onOutside：点击画布外部不自动关闭，仅主动按钮或 Esc 收起。
    unregisterDrawerEsc = registerFloating({
      id: "workspaceAssets",
      element: () => document.getElementById("workspaceAssets"),
      onEscape: closeAssets,
    });
  } else {
    assetLibraryRef.value?.closeTransient();
  }
});

function startDrawerResize(event: PointerEvent) {
  if (event.button !== 0) return;
  event.preventDefault();
  stopActiveDrawerResize?.();
  drawerResizing.value = true;
  const startX = event.clientX;
  const startWidth = drawerWidth.value;
  const onMove = (moveEvent: PointerEvent) => {
    drawerWidth.value = Math.min(DRAWER_MAX_WIDTH, Math.max(DRAWER_MIN_WIDTH, Math.round(startWidth + moveEvent.clientX - startX)));
  };
  const onUp = () => {
    drawerResizing.value = false;
    window.removeEventListener("pointermove", onMove);
    window.removeEventListener("pointerup", onUp);
    window.removeEventListener("pointercancel", onUp);
    if (stopActiveDrawerResize === onUp) stopActiveDrawerResize = undefined;
  };
  stopActiveDrawerResize = onUp;
  window.addEventListener("pointermove", onMove);
  window.addEventListener("pointerup", onUp);
  window.addEventListener("pointercancel", onUp);
}

function resizeDrawerByKey(event: KeyboardEvent) {
  if (event.key === "ArrowLeft") {
    event.preventDefault();
    drawerWidth.value = Math.max(DRAWER_MIN_WIDTH, drawerWidth.value - 16);
  } else if (event.key === "ArrowRight") {
    event.preventDefault();
    drawerWidth.value = Math.min(DRAWER_MAX_WIDTH, drawerWidth.value + 16);
  }
}

function observeBottomLeftIsland() {
  bottomLeftObserver?.disconnect();
  const el = document.querySelector<HTMLElement>(".canvasControlsCard");
  if (el) {
    bottomLeftWidth.value = Math.ceil(el.getBoundingClientRect().width) || 232;
    bottomLeftObserver = new ResizeObserver((entries) => {
      const entry = entries[0];
      if (entry && entry.contentRect.width > 0) {
        bottomLeftWidth.value = Math.ceil(entry.borderBoxSize?.[0]?.inlineSize ?? entry.contentRect.width + 12);
      }
    });
    bottomLeftObserver.observe(el);
  }
  bottomCenterObserver?.disconnect();
  const centerEl = bottomCenterRef.value;
  if (centerEl) {
    bottomCenterWidth.value = Math.ceil(centerEl.getBoundingClientRect().width) || 196;
    bottomCenterObserver = new ResizeObserver((entries) => {
      const entry = entries[0];
      if (entry && entry.contentRect.width > 0) {
        bottomCenterWidth.value = Math.ceil(entry.borderBoxSize?.[0]?.inlineSize ?? entry.contentRect.width + 10);
      }
    });
    bottomCenterObserver.observe(centerEl);
  }
}

function onViewportResize() {
  viewportWidth.value = window.innerWidth;
}

/* ---------- 左上岛项目名：owner / manager 可直接改名，editor 只读 ---------- */
const projectName = computed(() => workspaceStore.project?.name || "未命名项目");
const projectNameDraft = ref(projectName.value);
const canRenameProject = computed(() => {
  const role = workspaceStore.project?.role;
  return role === "owner" || role === "manager";
});
watch([() => workspaceStore.project?.id, projectName], () => { projectNameDraft.value = projectName.value; }, { immediate: true });
function onProjectNameInput(event: Event) { projectNameDraft.value = (event.target as HTMLInputElement).value; }
function blurProjectName() {
  const active = document.activeElement;
  if (active instanceof HTMLElement && active.classList.contains("projectNameInput")) active.blur();
}
function onProjectNameEnter(event: KeyboardEvent) {
  if (event.isComposing) return;
  blurProjectName();
}
function cancelProjectName() {
  projectNameDraft.value = projectName.value;
  blurProjectName();
}
function saveProjectName() {
  const project = workspaceStore.project;
  if (!project || !canRenameProject.value) { projectNameDraft.value = projectName.value; return; }
  const next = projectNameDraft.value.trim();
  if (!next || next === project.name) { projectNameDraft.value = project.name; return; }
  void workspaceStore.renameProject(project.id, next)
    .catch(() => undefined)
    .finally(() => { projectNameDraft.value = workspaceStore.project?.name || projectName.value; });
}

const assetLibraryRef = ref<InstanceType<typeof workspaceAssetLibrary>>();
const settingsVisible = ref(false);
const settingsPanel = ref("");
function openAdminSettings() { settingsPanel.value = "admin"; settingsVisible.value = true; }
function openSkillsSettings() { settingsPanel.value = "pluginMarket"; settingsVisible.value = true; }
const manualVisible = ref(false);
const canvasPanelRef = ref<InstanceType<typeof canvasPanel>>();

/* ---------- 快速打开：左竖岛单入口（画布 + 文档共用，支持 Ctrl+P） ---------- */
const shellQuickOpenRef = ref<InstanceType<typeof quickOpen>>();
let pendingOpenSelection: TreeSelection | undefined;
function openShellQuickOpen() {
  if (!workspaceStore.project?.directory) return;
  shellQuickOpenRef.value?.open();
}
async function onShellQuickOpenPick(selection: TreeSelection) {
  if ("filePath" in selection) {
    if (!await switchPanel("document")) return;
    await nextTick();
    const instance = documentPanelRef.value;
    if (instance) {
      try { await instance.openSelection(selection); }
      catch (error) { ElMessage.error(error instanceof Error ? error.message : "打开文件失败"); }
    } else pendingOpenSelection = selection;
    return;
  }
  try { await focusDocumentNode(workspaceStore.project?.directory ?? "", selection.canvasPath, selection.nodeId); }
  catch (error) { ElMessage.error(error instanceof Error ? error.message : "打开节点失败"); }
}
function onShellKeydown(event: KeyboardEvent) {
  if (!(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey) return;
  if (event.key.toLowerCase() !== "p") return;
  if (activePanel.value === "document") return;
  const target = event.target instanceof Element ? event.target : undefined;
  if (target?.closest("input, textarea, [contenteditable='true'], .el-overlay, [role='dialog']")) return;
  event.preventDefault();
  openShellQuickOpen();
}

onMounted(() => {
  window.addEventListener("keydown", onShellKeydown, true);
  window.addEventListener("resize", onViewportResize);
  void nextTick(observeBottomLeftIsland);
});
onBeforeUnmount(() => {
  window.removeEventListener("keydown", onShellKeydown, true);
  window.removeEventListener("resize", onViewportResize);
  if (drawerTransitionTimer) window.clearTimeout(drawerTransitionTimer);
  stopActiveDrawerResize?.();
  bottomLeftObserver?.disconnect();
  bottomCenterObserver?.disconnect();
  unregisterDrawerEsc?.();
  unregisterDrawerEsc = undefined;
});

const documentPanelCache = shallowRef<{ directory: string; instance: InstanceType<typeof documentPanel> }>();
const documentPanelRef = computed(() => documentPanelCache.value?.directory === workspaceStore.project?.directory ? documentPanelCache.value?.instance : undefined);
watch(() => workspaceStore.project?.directory, () => {
  documentPanelCache.value = undefined;
  pendingOpenSelection = undefined;
  void nextTick(() => observeBottomLeftIsland());
}, { flush: "sync" });
function setDocumentPanel(value: Element | ComponentPublicInstance | null) {
  const directory = workspaceStore.project?.directory;
  if (!value || !directory) return;
  documentPanelCache.value = { directory, instance: value as InstanceType<typeof documentPanel> };
  if (pendingOpenSelection) {
    const selection = pendingOpenSelection;
    pendingOpenSelection = undefined;
    void nextTick(() => documentPanelRef.value?.openSelection(selection).catch((error: unknown) => {
      ElMessage.error(error instanceof Error ? error.message : "打开文件失败");
    }));
  }
}

provide("canvas", () => canvasPanelRef.value?.getCanvasContext());
provide("saveNodeToAssets", (label: string, outputs: { label: string; output: NodeOutput; assetId?: string }[]) => {
  if (!assetsVisible.value) assetsVisible.value = true;
  void nextTick(() => assetLibraryRef.value?.openSave(label, outputs));
});
provide("mentionCanvas", () => canvasPanelRef.value?.mentionSource);
provide("activateCanvasPanel", () => switchPanel("canvas"));
provide("addLibraryAssetToCanvas", async (asset: AssetView) => {
  if (!workspaceStore.project) {
    ElMessage.warning("请先打开一个项目，再把素材加入画布");
    return false;
  }
  if (activePanel.value !== "canvas") {
    const switched = await switchPanel("canvas");
    if (!switched) return false;
  }
  const added = await canvasPanelRef.value?.addLibraryAsset({
    id: asset.id,
    name: asset.name,
    mimeType: asset.mimeType,
    mediaType: asset.mediaType,
    scope: asset.scope === "project" ? "project" : "personal",
    projectId: asset.projectId ?? null,
  });
  return added ?? false;
});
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
    if (value === "canvas") pendingOpenSelection = undefined;
    activePanel.value = value;
    await nextTick();
    if (value === "canvas") observeBottomLeftIsland();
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
  width: 100vw;
  height: 100dvh;
  overflow: hidden;
  background: var(--tf-bg);
  color: var(--tf-text);

  &.agentLayoutAnimating {
    .islandTopCenter {
      transition: left var(--tf-dur-layout) var(--tf-ease-layout);
    }
    .islandTopRight {
      transition: right var(--tf-dur-layout) var(--tf-ease-layout);
    }
    .islandBottomCenter {
      transition: left var(--tf-dur-layout) var(--tf-ease-layout);
    }
  }

  &.drawerTransitioning {
    .islandBottomCenter {
      transition: left var(--tf-dur-layout) var(--tf-ease-layout);
    }
  }

  &.noLayoutTransition {
    :deep(.canvasControlsPanel),
    :deep(.canvasMiniMap),
    .islandTopCenter,
    .islandTopRight,
    .islandBottomCenter,
    :deep(.documentPanel) {
      transition: none !important;
    }
  }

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

  .workspaceStage {
    position: absolute;
    inset: 0;
    z-index: 1;
    overflow: hidden;
  }

  .canvasPanel,
  .documentPanelHost {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    container: canvasWorkspace / inline-size;
  }
  .canvasPanel.backgroundPanel { opacity: 0; visibility: hidden; pointer-events: none; }

  .glassIsland {
    border: 1px solid var(--tf-line);
    background: var(--tf-glass-elevated);
    backdrop-filter: var(--tf-blur-popover);
    -webkit-backdrop-filter: var(--tf-blur-popover);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
  }

  .islandSep {
    width: 1px;
    height: 18px;
    flex-shrink: 0;
    background: var(--tf-line);
  }

  /* 岛 1：左上身份与画布切换 */
  .islandTopLeft {
    position: fixed;
    top: 14px;
    left: 14px;
    z-index: 40;
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 44px;
    max-width: calc(50vw - 120px);
    padding: 0 8px 0 7px;
    border-radius: var(--tf-r-panel);
  }

  .brandLogoButton {
    display: grid;
    flex: 0 0 auto;
    place-items: center;
    width: 30px;
    height: 30px;
    padding: 0;
    border: 1px solid var(--tf-brand-logo-border);
    border-radius: var(--tf-r-control);
    background: var(--tf-brand-gradient);
    box-shadow: inset 0 1px 0 var(--tf-on-strong-inset), var(--tf-brand-logo-shadow);
    cursor: pointer;
    transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy);

    img { width: 18px; height: 18px; }
    &:hover { transform: scale(1.06); }
    &:active { transform: scale(0.94); }
    &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }
  }

  .projectNameSlot {
    display: flex;
    flex: 0 1 auto;
    align-items: center;
    min-width: 0;
  }

  .projectName {
    display: block;
    overflow: hidden;
    max-width: 220px;
    padding: 5px 7px;
    color: var(--tf-text);
    font-size: 13.5px;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
    user-select: text;
  }

  .projectNameInput {
    width: clamp(7em, 15vw, 15em);
    min-width: 68px;
    max-width: 100%;
    padding: 5px 7px;
    border: 1px solid transparent;
    border-radius: var(--tf-r-control);
    background: transparent;
    color: var(--tf-text);
    font: inherit;
    font-size: 13.5px;
    font-weight: 600;
    text-overflow: ellipsis;
    transition:
      background-color var(--tf-dur-fast) ease,
      border-color var(--tf-dur-fast) ease;

    &:hover { background: var(--tf-glass-pill-track); }
    &:focus {
      border-color: var(--tf-accent);
      background: var(--tf-glass-inset);
      outline: none;
      box-shadow: 0 0 0 2px var(--tf-accent-soft);
    }
  }

  .canvasSwitchWrap {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    overflow: hidden;
    max-width: 240px;
    opacity: 1;
    transition:
      max-width var(--tf-dur-layout) var(--tf-ease-layout),
      opacity var(--tf-dur-fast) ease;

    &.collapsed {
      max-width: 0;
      opacity: 0;
      pointer-events: none;
    }
  }

  .canvasSwitcherSlot {
    display: inline-flex;
    align-items: center;
    min-width: 0;
  }

  /* 岛 2：顶部居中模式切换 */
  .islandTopCenter {
    position: fixed;
    top: 14px;
    left: calc((100vw - var(--agentPush, 0px)) / 2);
    z-index: 40;
    display: inline-flex;
    align-items: center;
    height: 44px;
    padding: 4px;
    border-radius: var(--tf-r-pill);
    transform: translateX(-50%);

    :deep(.springSegmented) {
      height: 34px;
      padding: 0;
      border: 0;
      background: transparent;
    }
    :deep(.segmentOption) {
      height: 34px;
      padding: 0 14px;
    }
  }

  /* 岛 3：右上 Agent 与系统操作 */
  .islandTopRight {
    position: fixed;
    top: 14px;
    right: calc(14px + var(--agentPush, 0px));
    z-index: 40;
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 44px;
    padding: 0 7px 0 6px;
    border-radius: var(--tf-r-panel);
  }

  .agentButtonWrap { display: inline-flex; }

  .agentButton {
    width: 32px;
    height: 32px;
    padding: 0;
    border-color: var(--tf-on-strong-border);
    background: var(--tf-brand-agent-gradient);
    color: var(--tf-cta-text);
    box-shadow: inset 0 1px 0 var(--tf-on-strong-inset), var(--tf-shadow-cta);

    &.active {
      border-color: var(--tf-accent-ring);
      box-shadow: 0 0 0 2px var(--tf-accent-soft), inset 0 1px 0 var(--tf-on-strong-inset), var(--tf-shadow-cta);
    }
  }

  /* 岛 4：左中竖向辅助入口 */
  .islandLeftRail {
    position: fixed;
    top: 50%;
    left: 14px;
    z-index: 42;
    display: flex;
    flex-direction: column;
    align-items: center;
    width: 48px;
    padding: 6px;
    border-radius: var(--tf-r-panel);
    transform: translateY(-50%);

    .railGroup {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 6px;
    }

    .railItem {
      position: relative;
      display: grid;
      place-items: center;
      width: 34px;
      height: 34px;
      padding: 0;
      border: 1px solid transparent;
      border-radius: var(--tf-r-control);
      background: transparent;
      color: var(--tf-text-2);
      cursor: pointer;
      transition:
        transform var(--tf-dur-spring) var(--tf-ease-bouncy),
        background-color var(--tf-dur-fast) ease,
        color var(--tf-dur-fast) ease;

      &:hover {
        background: var(--tf-glass-pill-active);
        color: var(--tf-text);
        transform: scale(1.06);
      }

      &:active {
        transform: scale(0.93);
        transition-duration: 90ms;
      }

      &.active {
        background: var(--tf-accent-soft);
        color: var(--tf-accent);
      }

      &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }
    }

    .railIndicator {
      position: absolute;
      top: 7px;
      left: -6px;
      width: 3px;
      height: 20px;
      border-radius: 3px;
      background: var(--tf-accent);
      box-shadow: 0 0 8px var(--tf-accent-soft);
    }
  }

  /* 岛 5：底部居中核心创作工具栏 */
  .islandBottomCenter {
    position: fixed;
    bottom: 18px;
    left: var(--bottomCenterLeft, 50%);
    z-index: 41;
    display: inline-flex;
    align-items: center;
    gap: 5px;
    height: 44px;
    padding: 5px;
    border-radius: var(--tf-r-card);
    transform: translateX(-50%);

    .addNodeButton {
      height: 32px;
      padding: 0 13px;
      border-radius: var(--tf-r-control);
      font-size: 12.5px;
      white-space: nowrap;
    }

    .toolIconBtn {
      width: 32px;
      height: 32px;
      padding: 0;
      border-radius: var(--tf-r-control);
      color: var(--tf-text-2);

      &.activeTool {
        background: var(--tf-accent-soft);
        border-color: var(--tf-accent-ring);
        color: var(--tf-accent);
      }
    }
  }

  .islandPop-enter-active,
  .islandPop-leave-active {
    transition:
      opacity var(--tf-dur-fast) var(--tf-ease-standard),
      transform var(--tf-dur-base) var(--tf-ease-standard);
  }
  .islandPop-enter-from,
  .islandPop-leave-to {
    opacity: 0;
    transform: translateX(-50%) translateY(14px) scale(0.95);
  }

  /* 左侧可调宽紧凑素材库抽屉 */
  .assetDrawerMotion {
    position: fixed;
    top: 68px;
    bottom: 14px;
    left: 74px;
    z-index: 44;
    width: var(--drawerWidth, 360px);
    max-width: calc(100vw - 92px);
    transform-origin: left center;
  }

  .assetDrawer {
    position: relative;
    display: flex;
    flex-direction: column;
    width: 100%;
    height: 100%;
    border-radius: var(--tf-r-panel);
    overflow: hidden;
  }

  .drawerResizeHandle {
    position: absolute;
    top: 12px;
    right: -3px;
    bottom: 12px;
    z-index: 10;
    width: 7px;
    border-radius: 4px;
    cursor: ew-resize;
    touch-action: none;

    &:hover::after,
    &:focus-visible::after {
      content: "";
      position: absolute;
      top: 30%;
      bottom: 30%;
      left: 2px;
      width: 2px;
      border-radius: 2px;
      background: var(--tf-accent);
    }
    &:focus-visible { outline: none; }
  }

  @media (max-width: 1100px) {
    .islandTopLeft { max-width: 44vw; }
    .projectName { max-width: 120px; }
  }
}

.manualContent { max-height: 70vh; overflow-y: auto; padding: 0 12px 12px; }

@media (prefers-reduced-motion: reduce) {
  .workspacePage {
    .brandLogoButton,
    .railItem,
    .islandTopCenter,
    .islandTopRight,
    .islandBottomCenter,
    .canvasSwitchWrap,
    .islandPop-enter-active,
    .islandPop-leave-active {
      transition: none !important;
      transform: none !important;
    }
  }
}
</style>
