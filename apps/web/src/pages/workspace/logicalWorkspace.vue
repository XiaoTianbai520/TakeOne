<template>
  <main class="logicalWorkspace">
    <header class="workspaceHeader">
      <router-link to="/home" class="brand" aria-label="返回 TakeOne 项目台"><img :src="logo" alt="TakeOne" />项目台</router-link>
      <span class="projectName">{{ workspace.project?.name }}</span>
      <el-button text :aria-pressed="sidebarOpen" @click="sidebarOpen = !sidebarOpen">资源面板</el-button>
      <el-button text :aria-pressed="agentOpen" @click="agentOpen = !agentOpen">TakeOne 助手</el-button>
      <workspaceMenu @openSettings="settingsOpen = true" @openAdmin="settingsTab = 'admin'; settingsOpen = true" />
    </header>
    <div class="workspaceBody" :style="{ paddingRight: agentWidth + 'px' }">
      <aside v-show="sidebarOpen" class="workspaceSidebar">
        <nav class="sectionTabs" aria-label="资源分类">
          <button v-for="tab in tabs" :key="tab.id" :aria-pressed="section === tab.id" @click="chooseSection(tab.id)">{{ tab.label }}</button>
        </nav>
        <creativeObjects v-if="section === 'objects'" :projectId="projectId" :canvasId="activeCanvas" :docId="activeDocument" :flush="flush"
          @canvas="openCanvas" @document="openDocument" @removed="removeObject" />
        <workspaceAssets ref="projectAssetPanel" v-if="projectAssetsOpened" v-show="section === 'project'" :projectId="projectId" :personal="false" :allowPurge="canPurge"
          :flush="flushCanvases" @locate="(canvasId, nodeId) => openCanvas(canvasId, nodeId)" />
        <workspaceAssets ref="personalAssetPanel" v-if="personalAssetsOpened" v-show="section === 'personal'" :projectId="projectId" :personal="true" :allowPurge="true" :flush="flushCanvases" />
      </aside>
      <section class="stage" aria-label="创作工作区">
        <nav class="openObjects" aria-label="已打开的创作对象">
          <button v-for="id in openCanvases" :key="id" :aria-current="surface === 'canvas' && activeCanvas === id ? 'true' : undefined"
            @click="openCanvas(id)">{{ canvasName(id) }}</button>
          <button v-if="activeDocument" :aria-current="surface === 'document' ? 'true' : undefined" @click="openDocument(activeDocument)">{{ docTitle }}</button>
        </nav>
        <div v-show="surface === 'canvas'" class="canvasStage">
          <canvasPanel v-for="entry in canvasEntries" v-show="entry.binding.canvasId === activeCanvas" :key="entry.binding.canvasId" :ref="entry.mount"
            v-model:selectedTool="selectedTool" class="canvasPanel" :runtimeKey="entry.binding.canvasId" :logicalCanvas="entry.binding"
            :active="surface === 'canvas' && entry.binding.canvasId === activeCanvas" :settingsVisible="settingsOpen" :selectLogicalCanvas="openCanvas" :resolveCanvasContext="resolveCanvasContext"
            @openAssets="chooseSection('project')" @openTrash="openTrash" />
          <div v-if="loading || activeInstance?.logicalLoading" class="center" role="status">正在载入画布…</div>
          <div v-else-if="loadFailed || activeInstance?.loadError" class="center"><el-button @click="activeInstance ? activeInstance.loadLogical() : initialize()">画布载入失败，重试</el-button></div>
          <div v-else-if="!activeCanvas" class="center">从左侧新建画布</div>
          <saveConflictBanner v-if="activeInstance?.saveConflict" class="conflict" :label="canvasName(activeCanvas)" @reload="activeInstance?.reloadConflict()" @dismiss="activeInstance?.dismissConflict()" />
          <el-button v-else-if="activeInstance?.conflictPending" class="conflict" text @click="activeInstance.reopenConflict()">查看画布版本冲突</el-button>
          <div v-if="activeInstance?.canvasReady" class="canvasTools">
            <el-button :disabled="settingsOpen" @click="activeInstance?.addNodeAtPointer()">添加节点</el-button>
            <el-button :aria-pressed="selectedTool === 'hand'" @click="selectedTool = selectedTool === 'hand' ? 'move' : 'hand'">{{ selectedTool === "hand" ? "抓手" : "移动" }}</el-button>
          </div>
        </div>
        <documentEditor v-if="activeDocument" v-show="surface === 'document'" :key="activeDocument" ref="editor"
          :projectId="projectId" :docId="activeDocument" :title="docTitle" />
      </section>
    </div>
    <floatingAgent v-model="agentOpen" :projectId="projectId" :topOffset="56" @tool="handleAgentTool" @resize="agentWidth = $event" />
    <settings v-model="settingsOpen" v-model:panel="settingsTab" />
  </main>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, provide, ref, shallowReactive, type ComponentPublicInstance } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute } from "vue-router";
import { ElMessage, ElMessageBox } from "element-plus";
import logo from "@toonflow/assets/logo.svg";
import { assetsApi } from "@/lib/assetsApi";
import type { AgentToolCall } from "@/components/agent/types";
import { semanticToolRows, toolProjectChanges } from "@/components/agent/toolCards/semanticTools";
import { documentApi } from "@/lib/documentApi";
import { useWorkspaceStore } from "@/stores/workspace";
import { useCreativeObjectsStore } from "@/stores/creativeObjects";
import { useAssetLibraryStore } from "@/stores/assetLibrary";
import saveConflictBanner from "@/components/saveConflictBanner.vue";
import settings from "@/components/settings/index.vue";
import canvasPanel from "./panels/canvas/index.vue";
import { waitForControlValue } from "./panels/canvas/waitForControlValue";
import creativeObjects from "./components/creativeObjects.vue";
import documentEditor from "./components/documentEditor.vue";
import workspaceAssets from "./components/workspaceAssets.vue";
import workspaceMenu from "./components/workspaceMenu.vue";
import floatingAgent from "./components/floatingAgent.vue";

const projectId = Number(useRoute().params.projectId);
const workspace = useWorkspaceStore();
const objectsStore = useCreativeObjectsStore();
const assetStore = useAssetLibraryStore();
const objects = objectsStore.projectFor(projectId);
const tabs = [{ id: "objects", label: "创作对象" }, { id: "project", label: "项目资产" }, { id: "personal", label: "个人资产" }] as const;
const section = ref<(typeof tabs)[number]["id"]>("objects");
const surface = ref<"canvas" | "document">("canvas");
const sidebarOpen = ref(true);
const projectAssetsOpened = ref(false);
const personalAssetsOpened = ref(false);
const agentOpen = ref(workspace.pendingAgentMessage?.projectId === projectId);
const agentWidth = ref(0);
const settingsOpen = ref(false);
const settingsTab = ref("");
const selectedTool = ref<"move" | "hand">("move");
type CanvasEntry = { binding: { projectId: number; canvasId: string }; mount: (value: Element | ComponentPublicInstance | null) => void };
const canvasEntries = ref<CanvasEntry[]>([]);
const openCanvases = computed(() => canvasEntries.value.map(entry => entry.binding.canvasId));
const activeCanvas = ref("");
const activeDocument = ref("");
const activeDocTitle = ref("");
const docTitle = computed(() => objects.documents.find(item => item.id === activeDocument.value)?.title ?? activeDocTitle.value);
const canvasInstances = shallowReactive(new Map<string, InstanceType<typeof canvasPanel>>());
const activeInstance = computed(() => canvasInstances.get(activeCanvas.value));
const editor = ref<InstanceType<typeof documentEditor>>();
const projectAssetPanel = ref<InstanceType<typeof workspaceAssets>>();
const personalAssetPanel = ref<InstanceType<typeof workspaceAssets>>();
const canPurge = computed(() => workspace.project?.role === "owner" || workspace.project?.role === "manager");
const loading = ref(false);
const loadFailed = ref(false);
const lifetime = new AbortController();
let switching = false;
onBeforeUnmount(() => lifetime.abort());
function resolveCanvasContext(id: string) { return canvasInstances.get(id)?.getCanvasContext(); }
provide("inspectCanvas", (id: string) => {
  const panel = canvasInstances.get(id);
  return panel?.canvasReady ? panel.getMentionNodes() : undefined;
});
provide("canvasLabel", canvasName);
provide("openAgentDocument", openDocument);
provide("openAgentAsset", openAgentAsset);
provide("canvas", () => activeInstance.value?.getCanvasContext());
provide("activateCanvasPanel", () => activeCanvas.value ? openCanvas(activeCanvas.value) : false);

async function openAgentAsset(id: string) {
  try {
    const item = await assetsApi.get(id);
    lifetime.signal.throwIfAborted();
    if (item.scope === "project" && item.projectId !== projectId) throw new Error("资产不在当前项目中");
    sidebarOpen.value = true;
    chooseSection(item.scope);
    await nextTick();
    (item.scope === "project" ? projectAssetPanel : personalAssetPanel).value?.openDetail(item);
  } catch {
    if (!lifetime.signal.aborted) ElMessage.warning("无法打开资产，资产可能已删除或无权访问");
  }
}

function handleAgentTool(tool: AgentToolCall) {
  const changes = toolProjectChanges(tool);
  if (!changes || lifetime.signal.aborted) return;
  if (changes.projectAssets) assetStore.invalidate({ scope: "project", projectId });
  if (changes.personalAssets) assetStore.invalidate({ scope: "personal" });
  if (changes.documents) {
    void objectsStore.loadDocuments(projectId).catch(() => ElMessage.warning("无法刷新文档列表，请稍后重试"));
    const changed = semanticToolRows(tool).find(row => row.docId === activeDocument.value);
    if (changed) void editor.value?.refreshAfterAgentEdit();
  }
}

onMounted(initialize);
onBeforeRouteLeave(confirmLeave);
onBeforeRouteUpdate((to, from) => to.params.projectId === from.params.projectId || confirmLeave());

async function initialize() {
  loading.value = true;
  loadFailed.value = false;
  try {
    await objectsStore.loadCanvases(projectId);
    const first = objects.canvases.find(item => item.id === objects.canvasId) ?? objects.canvases[0];
    if (first) await openCanvas(first.id);
  } catch { loadFailed.value = true; }
  finally { loading.value = false; }
}

function setCanvas(id: string, value: Element | ComponentPublicInstance | null) {
  if (value) {
    if (canvasInstances.get(id) !== value) canvasInstances.set(id, value as InstanceType<typeof canvasPanel>);
  } else {
    canvasInstances.delete(id);
  }
}
function canvasName(id: string) { return objects.canvases.find(item => item.id === id)?.name ?? "画布"; }
function chooseSection(id: typeof section.value) {
  if (id === "project") projectAssetsOpened.value = true;
  if (id === "personal") personalAssetsOpened.value = true;
  section.value = id;
  sidebarOpen.value = true;
}
function openTrash() {
  assetStore.libraryFor({ scope: "project", projectId }).trash = true;
  chooseSection("project");
}
async function flushCanvases() { await Promise.all([...canvasInstances.values()].map(panel => panel.flushSave())); }
async function flush() { await editor.value?.flush(); await flushCanvases(); }

async function openCanvas(id: string, nodeId?: string) {
  if (switching) return false;
  switching = true;
  try {
    await editor.value?.flush();
    if (activeCanvas.value !== id) await activeInstance.value?.flushSave();
    if (!openCanvases.value.includes(id)) {
      canvasEntries.value = [...canvasEntries.value, { binding: { projectId, canvasId: id }, mount: value => setCanvas(id, value) }];
    }
    activeCanvas.value = objects.canvasId = id;
    surface.value = "canvas";
    if (nodeId) {
      const signal = AbortSignal.any([lifetime.signal, AbortSignal.timeout(6000)]);
      const panel = await waitForControlValue(() => {
        const instance = canvasInstances.get(id);
        return instance?.canvasReady || instance?.loadError ? instance : undefined;
      }, signal);
      if (!panel.canvasReady) throw new Error(panel.loadError);
      await nextTick();
      await panel.focusNode(nodeId);
    }
    return true;
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : "无法打开画布");
    return false;
  } finally { switching = false; }
}

async function openDocument(id: string) {
  if (switching) return;
  switching = true;
  try {
    await activeInstance.value?.flushSave();
    if (id !== activeDocument.value) await editor.value?.flush();
    activeDocTitle.value = objects.documents.find(item => item.id === id)?.title ?? (await documentApi(projectId).get(id)).title;
    activeDocument.value = objects.docId = id;
    surface.value = "document";
  } catch (error) { ElMessage.error(error instanceof Error ? error.message : "无法打开文档"); }
  finally { switching = false; }
}

async function removeObject(kind: "canvas" | "document", id: string) {
  if (kind === "canvas") {
    canvasInstances.get(id)?.cancelSave();
    canvasEntries.value = canvasEntries.value.filter(item => item.binding.canvasId !== id);
    if (activeCanvas.value === id) {
      activeCanvas.value = "";
      if (objects.canvases[0]) await openCanvas(objects.canvases[0].id);
    }
  } else if (activeDocument.value === id) {
    activeDocument.value = "";
    objects.docId = undefined;
    surface.value = "canvas";
  }
}

async function confirmLeave() {
  try { await flush(); return true; }
  catch {
    const leave = await ElMessageBox.confirm("仍有修改无法保存。离开项目会丢弃本地未保存的内容。", "项目未保存", {
      type: "warning", confirmButtonText: "仍然离开", cancelButtonText: "留在项目",
    }).catch(() => false);
    if (leave) for (const panel of canvasInstances.values()) panel.cancelSave();
    return !!leave;
  }
}
</script>

<style scoped lang="scss">
.logicalWorkspace {
  height: 100dvh; color: var(--tf-text); background: var(--tf-bg); display: flex; flex-direction: column; font-size: 13px; overflow: hidden;
  .workspaceHeader {
    display: flex; align-items: center; gap: 10px; flex: 0 0 56px; padding: 0 18px; background: var(--tf-chrome); border-bottom: 1px solid var(--tf-line);
    .brand { display: flex; align-items: center; gap: 8px; text-decoration: none; color: var(--tf-text-2); img { width: 30px; height: 30px; } }
    .projectName { margin-right: auto; font-weight: 600; }
  }
  .workspaceBody {
    display: flex; flex: 1; min-height: 0; min-width: 0;
    .workspaceSidebar {
      display: flex; flex-direction: column; flex: 0 0 284px; min-height: 0; background: var(--tf-chrome); border-right: 1px solid var(--tf-line);
      .sectionTabs { display: flex; gap: 2px; margin: 10px 8px 2px; padding: 3px; border-radius: 10px; background: var(--tf-inset); button { flex: 1; } }
    }
    .stage {
      display: flex; flex-direction: column; flex: 1; min-width: 0; min-height: 0;
      .openObjects { display: flex; gap: 4px; overflow: auto; background: var(--tf-chrome); padding: 4px 8px; border-bottom: 1px solid var(--tf-line); }
      .canvasStage {
        position: relative; flex: 1; min-height: 0;
        .canvasPanel { position: absolute; inset: 0; }
        .center { position: absolute; inset: 0; display: grid; place-content: center; color: var(--tf-text-2); pointer-events: none; button { pointer-events: auto; } }
        .conflict { position: absolute; inset: 0 0 auto; z-index: 10; }
        .canvasTools { position: absolute; bottom: 22px; left: 50%; transform: translateX(-50%); display: flex; }
      }
    }
    nav button {
      white-space: nowrap; cursor: pointer; color: var(--tf-text-2); background: transparent; border: 0; border-radius: 8px; padding: 8px;
      &:hover { color: var(--tf-text); background: var(--tf-panel-2); }
      &[aria-current="true"], &[aria-pressed="true"] { background: var(--tf-accent-soft); color: var(--tf-accent); }
      &:focus-visible { outline: 2px solid var(--tf-accent); }
    }
  }
}
</style>
