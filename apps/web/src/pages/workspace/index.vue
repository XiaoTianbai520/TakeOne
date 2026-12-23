<template>
  <main class="workspacePage">
    <div class="ambientBackdrop" aria-hidden="true">
      <div class="ambientOrb orb1" />
      <div class="ambientOrb orb2" />
      <div class="ambientOrb orb3" />
    </div>

    <section class="workspaceMain">
      <header class="workspaceTopbar">
        <div class="projectNameSlot">
          <span v-if="demoAssets" class="railLogo" aria-hidden="true"><img :src="logoUrl" alt="" /></span>
          <input
            v-if="demoAssets"
            class="demoProjectName"
            aria-label="项目名称"
            :title="workspaceStore.project?.name"
            :value="workspaceStore.project?.name"
            @change="renameDemoProject"
            @keydown.stop
            @keydown.enter="finishProjectName"
            @keydown.esc="finishProjectName" />
          <input
            v-else-if="canRenameProject"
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
        <div class="panelSwitcherSlot panelSwitcher">
          <springSegmented
            :modelValue="activePanel"
            :options="panelOptions"
            :iconSize="14"
            ariaLabel="切换面板"
            @update:modelValue="switchPanel" />
        </div>
        <div class="workspaceActions">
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
                aria-haspopup="dialog"
                data-floating-trigger="agent"
                @click="toggleAgent">
                <template #icon><icon-sparkles :size="19" /></template>
              </liquidButton>
            </span>
          </el-tooltip>
          <workspaceMenu class="workspaceMenu" @openSettings="settingsVisible = true" @openAdmin="openAdminSettings" @openManual="manualVisible = true" />
        </div>
      </header>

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

        <!-- 素材库：唯一入口在画布左下工具栏，按需悬浮，不占据画布宽度。 -->
        <floatingPanel
          v-if="!assetPrototype"
          v-model:open="assetsVisible"
          id="workspaceAssets"
          class="floatingAssets"
          title="素材库"
          ariaLabel="素材库浮窗"
          persistent
          :width="940"
          :initialLeft="22"
          :initialTop="104">
          <workspaceAssetLibrary
            ref="assetLibraryRef"
            :key="workspaceStore.project?.id ?? 'none'"
            :projectId="workspaceStore.project?.id ?? null"
            :projectName="workspaceStore.project?.name ?? null"
            :role="workspaceStore.project?.role ?? null"
            :directory="workspaceStore.project?.directory" />
        </floatingPanel>

        <div v-if="!assetPrototype" class="workspaceDock" role="toolbar" aria-label="画布工具栏">
          <el-tooltip content="素材库" placement="top" :showArrow="false" :hideAfter="0" :enterable="false" :triggerKeys="[]">
            <liquidButton
              class="dockButton assetsButton"
              :class="{ active: assetsVisible }"
              variant="subtle"
              aria-label="素材库"
              :aria-expanded="assetsVisible"
              aria-controls="workspaceAssets"
              aria-haspopup="dialog"
              data-floating-trigger="assets"
              @click="toggleAssets">
              <template #icon><icon-photo :size="18" /></template>素材库
            </liquidButton>
          </el-tooltip>
        </div>

        <div v-if="assetPrototype" class="demoTools">
          <liquidButton class="libraryButton" :class="{ expanded: assetsVisible }"
            aria-label="素材库" :aria-expanded="assetsVisible" aria-controls="workspaceAssets" aria-haspopup="dialog"
            @click="assetsVisible = !assetsVisible">
            <template #icon><icon-photo :size="18" /></template>素材库
          </liquidButton>
        </div>

        <!-- 快速打开：底部中央唯一入口，画布与文档模式共用。 -->
        <div v-if="!assetPrototype" class="quickOpenDock">
          <el-tooltip content="快速打开文件或节点" placement="top" :showArrow="false" :hideAfter="0" :enterable="false" :triggerKeys="[]">
            <liquidButton
              class="quickOpenEntry"
              variant="subtle"
              aria-label="快速打开"
              aria-haspopup="dialog"
              title="快速打开文件或节点（Ctrl+P）"
              @click="openShellQuickOpen">
              <template #icon><icon-search :size="17" /></template>快速打开
              <kbd class="quickOpenKbd" aria-hidden="true">Ctrl P</kbd>
            </liquidButton>
          </el-tooltip>
        </div>
        <quickOpen
          v-if="!assetPrototype && workspaceStore.project?.directory"
          ref="shellQuickOpenRef"
          :directory="workspaceStore.project.directory"
          @open="onShellQuickOpenPick" />
      </section>
    </section>

    <floatingAgent v-model="agentVisible" />
    <settings v-model="settingsVisible" v-model:panel="settingsPanel" />
    <el-dialog v-model="manualVisible" title="使用手册" width="min(860px, calc(100vw - 48px))" alignCenter appendToBody destroyOnClose>
      <div class="manualContent"><messageMarkdown :content="userManual" /></div>
    </el-dialog>
  </main>
</template>

<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, provide, ref, shallowRef, watch, type ComponentPublicInstance } from "vue";
import { onBeforeRouteLeave } from "vue-router";
import axios from "axios";
import { IconVector, IconFileText, IconPhoto, IconSearch, IconSparkles } from "@tabler/icons-vue";
import { ElMessage, ElMessageBox } from "element-plus";
import liquidButton from "@/components/ui/liquidButton.vue";
import springSegmented, { type SpringSegmentOption } from "@/components/ui/springSegmented.vue";
import settings from "@/components/settings/index.vue";
import { useWorkspaceStore } from "@/stores/workspace";
import type { AssetView } from "@/components/assetLibrary/types";
import userManual from "../../../../../docs/userManual.md?raw";
import logoUrl from "@toonflow/assets/logo.svg";
import canvasPanel from "./panels/canvas/canvasHost.vue";
import workspaceAssetLibrary from "@/components/assetLibrary/workspaceAssetLibrary.vue";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import type { DocumentNodeOptions } from "./panels/canvas/canvasFiles";
import workspaceMenu from "./components/workspaceMenu.vue";
import floatingAgent from "./components/floatingAgent.vue";
import floatingPanel from "./components/floatingPanel.vue";
import quickOpen from "./panels/document/components/quickOpen.vue";
import type { TreeSelection } from "./panels/document/components/fileTree.vue";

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
// 浮窗按需出现：默认全部收起，工作台打开时只有画布（或上次所在模式）。
const agentVisible = ref(false);
const assetsVisible = ref(Boolean(demoAssets && /[?&](variant|scope)=/.test(location.hash)));
if (demoAssets) {
  provide("demoLibraryVisible", assetsVisible);
  watch(assetsVisible, visible => { if (visible) agentVisible.value = false; });
  watch(agentVisible, visible => { if (visible) assetsVisible.value = false; });
}
function toggleAgent() { agentVisible.value = !agentVisible.value; }

/* ---------- 顶栏项目名：owner / manager 可直接改名，editor 只读 ---------- */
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
  // 失败时回退到服务端确认的名称，不保留未保存的草稿误导用户。
  void workspaceStore.renameProject(project.id, next)
    .catch(() => undefined)
    .finally(() => { projectNameDraft.value = workspaceStore.project?.name || projectName.value; });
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

const assetLibraryRef = ref<InstanceType<typeof workspaceAssetLibrary>>();
// 浮窗关闭时仅隐藏素材库（保留当前会话的筛选/视图/选择），并收起其内部临时弹层，避免残留。
watch(assetsVisible, visible => {
  if (!visible) assetLibraryRef.value?.closeTransient();
});
const settingsVisible = ref(false);
const settingsPanel = ref("");
function openAdminSettings() { settingsPanel.value = "admin"; settingsVisible.value = true; }
const manualVisible = ref(false);
const canvasPanelRef = ref<InstanceType<typeof canvasPanel>>();
function toggleAssets() { assetsVisible.value = !assetsVisible.value; }

/* ---------- 快速打开：底部中央单入口（画布 + 文档共用） ---------- */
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
onMounted(() => window.addEventListener("keydown", onShellKeydown, true));
onBeforeUnmount(() => window.removeEventListener("keydown", onShellKeydown, true));

const documentPanelCache = shallowRef<{ directory: string; instance: InstanceType<typeof documentPanel> }>();
const documentPanelRef = computed(() => documentPanelCache.value?.directory === workspaceStore.project?.directory ? documentPanelCache.value?.instance : undefined);
watch(() => workspaceStore.project?.directory, () => { documentPanelCache.value = undefined; pendingOpenSelection = undefined; }, { flush: "sync" });
function setDocumentPanel(value: Element | ComponentPublicInstance | null) {
  const directory = workspaceStore.project?.directory;
  // KeepAlive 失活会清空模板 ref，保留同一工作区实例以协调后台文档保存和文件操作。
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
  if (demoAssets) { demoRef.value?.openSave(label, outputs); return; }
  // 素材库浮窗按需挂载：从节点保存素材时先打开浮窗，再调用其保存流程。
  if (!assetsVisible.value) assetsVisible.value = true;
  void nextTick(() => assetLibraryRef.value?.openSave(label, outputs));
});
provide("mentionCanvas", () => canvasPanelRef.value?.mentionSource);
provide("activateCanvasPanel", () => switchPanel("canvas"));
// 素材库「加入画布」：先在画布内完成复制确认/稳定 ID 引用，再生成节点；画布未打开时先切到画布。
provide("addLibraryAssetToCanvas", async (asset: AssetView) => {
  if (demoAssets) return false;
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
    if (demoAssets && activePanel.value !== value) assetsVisible.value = false;
    if (value === "canvas") pendingOpenSelection = undefined;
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

  // 左侧只有项目名。
  .projectNameSlot {
    display: flex;
    flex: 0 1 auto;
    align-items: center;
    min-width: 0;
    max-width: 34vw;
  }

  .projectName {
    display: block;
    overflow: hidden;
    max-width: 100%;
    padding: 6px 8px;
    margin-left: -8px;
    color: var(--tf-text);
    font-size: 14px;
    font-weight: 600;
    letter-spacing: 0.01em;
    text-overflow: ellipsis;
    white-space: nowrap;
    user-select: text;
  }

  .projectNameInput {
    width: clamp(7em, 20vw, 22em);
    min-width: 0;
    max-width: 100%;
    padding: 6px 8px;
    margin-left: -8px;
    border: 1px solid transparent;
    border-radius: var(--tf-r-control);
    background: transparent;
    color: var(--tf-text);
    font: inherit;
    font-size: 14px;
    font-weight: 600;
    letter-spacing: 0.01em;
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

  .panelSwitcherSlot {
    position: absolute;
    top: 50%;
    left: 50%;
    z-index: 2;
    transform: translate(-50%, -50%);
  }

  // 右侧只保留助手入口与工作区菜单（成员、设置、使用手册、账号）。
  .workspaceActions {
    display: flex;
    flex: 0 0 auto;
    align-items: center;
    gap: 10px;
    margin-left: auto;

    :deep(.menuContent) {
      flex-direction: row;
      gap: 2px;
    }
  }

  .agentButtonWrap { display: inline-flex; }

  .agentButton {
    width: 36px;
    height: 36px;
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

  .workspaceBody { display: flex; flex: 1; min-height: 0; }

  .workspaceStage { position: relative; flex: 1; min-width: 0; min-height: 0; overflow: hidden; }

  // 浮窗只做覆盖，画布/文档始终占满整个舞台，宽度与缩放不受开关影响。
  .canvasPanel,
  .documentPanelHost {
    position: absolute;
    inset: 0;
    width: 100%;
    container: canvasWorkspace / inline-size;
  }
  .canvasPanel.backgroundPanel { opacity: 0; visibility: hidden; pointer-events: none; }

  .workspaceTopbar .railLogo { flex: none; margin: 0; width: 32px; height: 32px; }
  .railLogo {
    display: grid;
    place-items: center;
    width: 30px;
    height: 30px;
    border: 1px solid var(--tf-brand-logo-border);
    border-radius: calc(var(--tf-r-control) + 1px);
    background: var(--tf-brand-gradient);
    box-shadow: inset 0 1px 0 var(--tf-on-strong-inset), var(--tf-brand-logo-shadow);
    img { width: 18px; height: 18px; }
  }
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

  // 画布左下：唯一素材库入口。
  .workspaceDock {
    position: absolute;
    bottom: 22px;
    left: 18px;
    z-index: 5;
    display: inline-flex;
    align-items: center;
    gap: 4px;
    padding: 5px;
    border: 1px solid var(--tf-line);
    border-radius: calc(var(--tf-r-card) + 2px);
    background: var(--tf-glass-elevated);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
    backdrop-filter: var(--tf-blur-popover);
    -webkit-backdrop-filter: var(--tf-blur-popover);

    .dockButton {
      height: 34px;
      padding: 0 12px;
      margin: 0;
      border-radius: var(--tf-r-control);
      color: var(--tf-text-2);
      font-size: 12px;
      white-space: nowrap;

      &.active {
        border-color: var(--tf-accent-ring);
        background: var(--tf-accent-soft);
        color: var(--tf-accent);
      }
    }
  }

  .demoTools {
    position: absolute;
    bottom: 22px;
    left: 18px;
    z-index: 5;
    display: flex;

    .libraryButton {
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
  }

  // 底部中央：唯一快速打开入口。
  .quickOpenDock {
    position: absolute;
    bottom: 22px;
    left: 50%;
    z-index: 5;
    transform: translateX(-50%);

    .quickOpenEntry {
      height: 40px;
      padding: 0 9px 0 13px;
      border: 1px solid var(--tf-line);
      border-radius: calc(var(--tf-r-card) + 2px);
      background: var(--tf-glass-elevated);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
      backdrop-filter: var(--tf-blur-popover);
      -webkit-backdrop-filter: var(--tf-blur-popover);
      color: var(--tf-text-2);
      font-size: 12px;
      font-weight: 500;
      white-space: nowrap;

      &:hover { color: var(--tf-text); border-color: var(--tf-accent-ring); }

      .quickOpenKbd {
        display: inline-flex;
        align-items: center;
        height: 22px;
        margin-left: 4px;
        padding: 0 6px;
        border: 1px solid var(--tf-line-soft);
        border-radius: 6px;
        background: var(--tf-glass-pill-track);
        color: var(--tf-text-3);
        font-family: inherit;
        font-size: 10.5px;
        letter-spacing: 0.02em;
      }
    }
  }

  @media (max-width: 1100px) {
    .projectNameSlot { max-width: 26vw; }
  }
}

.manualContent { max-height: 70vh; overflow-y: auto; padding: 0 12px 12px; }
</style>
