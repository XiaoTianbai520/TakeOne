<template>
  <section ref="panelElement" class="documentPanel" aria-label="文档工作区">
    <!-- 冲突提示常驻渲染区：保存被服务端乐观锁拒绝时立即出现，且不依赖图层的挂载时机。 -->
    <div v-if="conflictContainers.length" class="documentConflicts" role="region" aria-label="保存冲突">
      <saveConflictBanner
        v-for="container in conflictContainers"
        :key="container.id"
        :label="container.session.context.resource.label"
        reloadLabel="载入服务器版本"
        :reloading="!!reloadingContainers[container.id]"
        @reload="reloadConflict(container)"
        @dismiss="dismissConflict(container)" />
    </div>
    <dockview-vue class="documentLayout" :theme="theme" :disableAutoResizing="!demoAssets" :disableFloatingGroups="true" @ready="onLayoutReady" />
    <button
      v-if="!demoAssets"
      ref="filesToggle"
      type="button"
      class="filesToggle"
      :class="{ active: filesVisible }"
      aria-label="文件树"
      title="工作区文件"
      :aria-expanded="filesVisible"
      aria-controls="workspaceFiles"
      aria-haspopup="dialog"
      data-floating-trigger="workspaceFiles"
      @click="toggleFiles">
      <icon-folder :size="16" aria-hidden="true" /><span>文件树</span>
    </button>
    <floatingPanel
      v-if="!demoAssets"
      v-model:open="filesVisible"
      id="workspaceFiles"
      class="filesFloating"
      title="工作区文件"
      ariaLabel="工作区文件"
      :width="336"
      :initialLeft="22"
      :initialTop="104"
      closeLabel="关闭文件树">
      <fileTree v-if="filesVisible" :directory="directory" :activeSelection="activeSelection" :params="floatingTreeParams" />
    </floatingPanel>
    <el-dialog v-if="demoAssets" v-model="demoFiles" appendToBody title="打开文档或画布节点" width="460px" alignCenter draggable>
      <dockview-vue class="demoFilePicker" :theme="theme" :disableFloatingGroups="true" @ready="mountFileTree" />
    </el-dialog>
    <openWithDialog ref="openWithRef" />
    <quickOpen v-if="directory" ref="quickOpenRef" :directory="directory" @open="selection => openSelection(selection).catch(reportError)" />
    <workspaceSearch v-if="directory" ref="searchRef" :directory="directory" :active="active" :replaceFile="replaceSearchFile" @open="openSearchResult" />
  </section>
</template>

<script setup lang="ts">
import { v4 } from "uuid";
import { computed, nextTick, onActivated, onBeforeUnmount, onDeactivated, reactive, ref, shallowReactive, shallowRef, watch } from "vue";
import { DockviewVue, type DockviewApi, type DockviewReadyEvent } from "dockview-vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconFolder } from "@tabler/icons-vue";
import type { ExtResource } from "@/extensions/runtime";
import { useWorkspaceStore } from "@/stores/workspace";
import { settings, settingsStorage } from "@/stores/settings";
import useWorkspaceFiles from "@/lib/workspaceFiles";
import { waitForControlValue } from "../canvas/waitForControlValue";
import { isCanvasFile } from "@/pages/workspace/canvasFile";
import type { DocumentNode, DocumentNodeOptions } from "../canvas/canvasFiles";
import fileTree, { type FileAction, type FileTreeItem, type TreeSelection } from "./components/fileTree.vue";
import openWithDialog from "./components/openWithDialog.vue";
import quickOpen from "./components/quickOpen.vue";
import workspaceSearch from "./components/workspaceSearch.vue";
import editorHost from "./editorHost.vue";
import { createDocumentSession, documentError, type DocumentSession, type EditorParams, type EditorView, type TabAction } from "./documentSession";
import saveConflictBanner from "@/components/saveConflictBanner.vue";
import floatingPanel from "@/pages/workspace/components/floatingPanel.vue";
import { theme } from "./theme";
import { extensionCandidates, resolveExtension } from "./extensions";
import "dockview-vue/dist/styles/dockview.css";

defineOptions({ components: { fileTree, editorHost } });
const demoAssets = import.meta.env.DEV && import.meta.env.assetPrototype;
const demoFiles = ref(false);
const props = defineProps<{
  readNodes: (directory: string, options?: DocumentNodeOptions) => Promise<DocumentNode[]>;
  focusNode: (directory: string, canvasPath: string, nodeId: string) => Promise<void>;
  readNode: (directory: string, canvasPath: string, nodeId: string) => Promise<{ label: string; outputs: { id: string; label: string; text: string }[] }>;
  saveNode: (directory: string, canvasPath: string, nodeId: string, handleId: string, text: string, expectedText?: string) => Promise<void>;
  mountNode: (directory: string, canvasPath: string, nodeId: string, target: HTMLElement) => Promise<() => void>;
  resolveNodeFile: (directory: string, path: string) => Promise<{ canvasPath: string; nodeId: string; label: string } | undefined>;
  observeNode: (directory: string, canvasPath: string, nodeId: string, onState: (state: { dirty: boolean; error: string; deleted: boolean }) => void) => Promise<{ release(): void; flushSave(): Promise<void> }>;
  flushNodes: () => Promise<void>;
  fileAction: (directory: string, action: "copy" | "rename" | "move" | "delete", path: string, target?: string, nodeId?: string) => Promise<void>;
}>();
const workspace = useWorkspaceStore();
const directory = workspace.project?.directory;
const editorApi = shallowRef<DockviewApi>();
const activeSelection = shallowRef<TreeSelection>();
const sessions = new Map<string, DocumentSession>();
const views = new Map<string, EditorView>();
const sessionWatchers = new Map<DocumentSession, () => void>();
const uniqueSessions = () => [...new Set(sessions.values())];
const refreshQueue = new Set<DocumentSession>();
const refreshing = new Set<DocumentSession>();
let visibleSessions = new Set<DocumentSession>();
const lifetime = new AbortController();
const disposables: { dispose(): void }[] = [];
const openWithRef = ref<InstanceType<typeof openWithDialog>>();
const quickOpenRef = ref<InstanceType<typeof quickOpen>>();
const searchRef = ref<InstanceType<typeof workspaceSearch>>();
const panelElement = ref<HTMLElement>();
let changingFiles = false;
let openRevision = 0;
let opening = Promise.resolve();
let fileRevision = 0;
const active = ref(true);
const filesVisible = ref(false);
const filesToggle = ref<HTMLButtonElement>();
const fileTreeRevision = ref(0);
let refreshFileTree = () => { fileTreeRevision.value++; };
let restoring = false;
let rebuilding = false;
let layoutTimer: ReturnType<typeof setTimeout> | undefined;
const layoutKey = `toonflow:documentLayout:${directory}`;
type SavedTab = { id?: string; preview?: boolean; selection: TreeSelection; extensionId: string };
type SavedLayout = { layout: ReturnType<DockviewApi["toJSON"]>; tabs: SavedTab[]; treeWidth?: number };
const closedTabs: SavedTab[] = [];
let savedLayout: SavedLayout | undefined;
try { savedLayout = JSON.parse(settingsStorage.getItem(layoutKey) ?? "null") ?? undefined; } catch { /* 旧布局损坏时从空工作区开始。 */ }

function toggleFiles() {
  filesVisible.value = !filesVisible.value;
}

function openFromFloatingTree(selection: TreeSelection, preview = false) {
  filesVisible.value = false;
  if (demoAssets) demoFiles.value = false;
  void openSelection(selection, lifetime.signal, false, undefined, preview).catch(reportError);
}

const floatingTreeParams = computed(() => ({
  params: {
    directory: directory ?? "",
    revision: fileTreeRevision.value,
    selection: activeSelection,
    open: openFromFloatingTree,
    quickOpen: () => quickOpenRef.value?.open(),
    search: () => searchRef.value?.open(),
    readNodes: props.readNodes,
    focusNode: props.focusNode,
    executeFileAction,
  },
}));

function editorParams(id: string, session: DocumentSession): EditorParams {
  return { session, view: views.get(id)!, close: () => closeEditor(id).catch(reportError), action: action => { void tabAction(id, action).catch(reportError); } };
}

function updateTabDescriptions() {
  for (const [id, session] of sessions) {
    const resource = session.context.resource;
    const duplicate = uniqueSessions().some(other => other !== session && other.context.resource.label === resource.label);
    views.get(id)!.description = duplicate ? (resource.kind === "canvasNode" ? resource.path : resource.path.split("/").slice(0, -1).join("/") || `工作区`) : "";
  }
}

function keepOpen(id: string) {
  const view = views.get(id);
  if (view) view.preview = false;
  saveLayout();
}

function addView(id: string, session: DocumentSession, preview = false, position?: { referencePanel: string; direction: "right" | "below" }) {
  if (sessions.has(id) || editorApi.value?.getPanel(id)) throw new Error("标签已打开，请重新选择");
  sessions.set(id, session);
  views.set(id, shallowReactive({ preview, description: "" }));
  try {
    editorApi.value!.addPanel({ id, title: session.context.resource.label, component: "extView", tabComponent: "editorTab", params: editorParams(id, session), position });
    updateTabDescriptions();
  } catch (error) { if (sessions.get(id) === session) { sessions.delete(id); views.delete(id); } throw error; }
}

function saveLayout() {
  clearTimeout(layoutTimer);
  if (restoring || changingFiles || !editorApi.value) return;
  const layout = editorApi.value.toJSON();
  // 仅保存布局与文件身份，不序列化运行中的组件、闭包或未保存正文。
  const panels = Object.fromEntries(Object.entries(layout.panels).map(([id, panel]) => [id, { ...panel, params: undefined }]));
  try {
    settingsStorage.setItem(layoutKey, JSON.stringify({ layout: { ...layout, panels },
      tabs: [...sessions].map(([id, session]) => ({ id, preview: views.get(id)?.preview, selection: selectionOf(session.context.resource), extensionId: session.extension.id })) }));
  } catch { /* 存储满或被禁用时仍允许正常编辑。 */ }
}

function scheduleLayoutSave() {
  clearTimeout(layoutTimer);
  layoutTimer = setTimeout(saveLayout, 250);
}

async function restoreLayout() {
  const saved = savedLayout;
  savedLayout = undefined;
  if (!saved || !Array.isArray(saved.tabs)) return;
  restoring = true;
  try {
    for (const tab of saved.tabs) {
      try { await openSelection(tab.selection, lifetime.signal, false, tab.extensionId, tab.preview, tab.id); }
      catch { /* 已删除的文件或扩展不阻止其余标签恢复。 */ }
    }
    const api = editorApi.value!;
    if (saved.layout && Object.keys(saved.layout.panels).length === sessions.size && Object.keys(saved.layout.panels).every(id => sessions.has(id))) {
      const panels = Object.fromEntries(Object.entries(saved.layout.panels).map(([id, panel]) => [id, { ...panel, contentComponent: "extView", tabComponent: "editorTab", params: editorParams(id, sessions.get(id)!) }]));
      rebuilding = true;
      try { api.fromJSON({ ...saved.layout, panels }); }
      finally { rebuilding = false; }
    }
  } catch (error) { reportError(error); }
  finally { restoring = false; saveLayout(); }
}

async function chooseExtension(resource: ExtResource, force: boolean) {
  const options = await extensionCandidates(resource);
  if (!options.length) throw new Error(`没有支持此资源的内置扩展：${resource.label}`);
  const key = resource.kind === "canvasNode" ? "canvasNode" : resource.path.split(".").at(-1)!.toLowerCase();
  const associations = settings.value.documentExtensions as Record<string, string> | undefined;
  const defaultId = options.find(option => option.id === associations?.[key])?.id;
  if (!force && (defaultId || options.length === 1)) return resolveExtension(resource, defaultId ?? options[0]!.id);
  const choice = await openWithRef.value?.choose(resource.label, options, defaultId);
  if (!choice) return;
  if (choice.makeDefault) settings.value.documentExtensions = { ...associations, [key]: choice.id };
  return resolveExtension(resource, choice.id);
}

function selectionOf(resource: ExtResource): TreeSelection {
  return resource.kind === "file" ? { filePath: resource.path, label: resource.label }
    : { canvasPath: resource.path, nodeId: resource.nodeId, label: resource.label };
}

function mountFileTree({ api }: DockviewReadyEvent) {
  const tree = api.addPanel({ id: "files", component: "fileTree", initialWidth: 260, minimumWidth: 180,
    params: { directory, selection: activeSelection, executeFileAction, readNodes: props.readNodes, focusNode: props.focusNode,
      open: (selection: TreeSelection, preview = false) => {
        if (demoAssets) demoFiles.value = false;
        void openSelection(selection, lifetime.signal, false, undefined, preview).catch(reportError);
      },
      quickOpen: () => { demoFiles.value = false; quickOpenRef.value?.open(); },
      search: () => { demoFiles.value = false; searchRef.value?.open(); } },
  });
  tree.group.header.hidden = true;
  let treeRevision = 0;
  refreshFileTree = () => tree.api.updateParameters({ revision: ++treeRevision });
  tree.group.locked = "no-drop-target";
  return tree;
}

function onLayoutReady(event: DockviewReadyEvent) {
  if (!directory) return;
  const { api } = event;
  if (demoAssets) {
    const editor = api.addPanel({ id: "editors", component: "editorHost", params: { ready: onEditorReady } });
    editor.group.header.hidden = true;
    return;
  }
  // 文件树按需悬浮；停靠区只保留编辑器标签组，占满整个文档面板。
  const editor = api.addPanel({ id: "editors", component: "editorHost", params: { ready: onEditorReady } });
  editor.group.header.hidden = true;
  const observer = new ResizeObserver(([entry]) => {
    if (!entry || entry.contentRect.width <= 0) return;
    api.layout(entry.contentRect.width, entry.contentRect.height);
  });
  observer.observe(panelElement.value!.querySelector(".documentLayout")!);
  disposables.push({ dispose: () => observer.disconnect() });
}

function onEditorReady({ api }: DockviewReadyEvent) {
  editorApi.value = api;
  disposables.push(api.onDidActivePanelChange(panel => {
    const session = panel && sessions.get(panel.id);
    activeSelection.value = session ? selectionOf(session.context.resource) : undefined;
    refreshDocuments();
  }));
  disposables.push(api.onDidRemovePanel(panel => {
    if (rebuilding) return;
    const session = sessions.get(panel.id);
    sessions.delete(panel.id);
    views.delete(panel.id);
    if (session && !uniqueSessions().includes(session)) {
      session.cancelSave();
      sessionWatchers.get(session)?.();
      sessionWatchers.delete(session);
    }
    updateTabDescriptions();
  }));
  disposables.push(api.onDidLayoutChange(() => {
    scheduleLayoutSave();
    refreshDocuments();
  }));
  void restoreLayout();
}

function reportError(error: unknown) { ElMessage.error(documentError(error)); }

// 同文件并发保存被服务端 SHA-256 revision 拒绝时，按容器展示冲突横幅，引导载入服务器版本而不静默覆盖。
type ConflictContainer = { id: string; session: DocumentSession };
const conflictContainers = ref<ConflictContainer[]>([]);
const reloadingContainers = reactive<Record<string, boolean>>({});
const dismissedConflicts = new Set<string>();

function refreshConflicts() {
  const seen = new Set<string>();
  const next: ConflictContainer[] = [];
  for (const panel of editorApi.value?.panels ?? []) {
    const group = panel.group;
    if (seen.has(group.id)) continue;
    const conflicted = group.panels.map(item => sessions.get(item.id)).find(session => session && session.conflict && !dismissedConflicts.has(session.context.resource.path.toLowerCase()));
    if (!conflicted) continue;
    seen.add(group.id);
    next.push({ id: group.id, session: conflicted });
  }
  for (const session of uniqueSessions()) if (!session.conflict) dismissedConflicts.delete(session.context.resource.path.toLowerCase());
  conflictContainers.value = next;
}

async function reloadConflict(container: ConflictContainer) {
  if (reloadingContainers[container.id]) return;
  const { session } = container;
  dismissedConflicts.delete(session.context.resource.path.toLowerCase());
  if (session.context.dirty) {
    const confirmed = await ElMessageBox.confirm("载入服务器版本会放弃你尚未保存的修改，此操作无法撤销。", "载入服务器版本", {
      type: "warning", confirmButtonText: "载入", cancelButtonText: "取消",
    }).then(() => true).catch(() => false);
    if (!confirmed) return;
  }
  reloadingContainers[container.id] = true;
  try {
    await session.reloadDisk();
  } catch (error) { ElMessage.error(documentError(error)); }
  finally { reloadingContainers[container.id] = false; refreshConflicts(); }
}

function dismissConflict(container: ConflictContainer) {
  dismissedConflicts.add(container.session.context.resource.path.toLowerCase());
  refreshConflicts();
}

watch(() => editorApi.value?.panels.map(panel => panel.id).join("|"), refreshConflicts);
watch(() => uniqueSessions().map(session => session.conflict).join("|"), refreshConflicts);

function relativePath(path: string) {
  const parts = path.replaceAll("\\", "/").split("/").filter(part => part && part !== ".");
  if (!parts.length || /^[\\/]/.test(path) || /^[a-z][a-z\d+.-]*:/i.test(path) || path.includes("\0") || parts.includes("..")) {
    throw new Error("请选择工作区内的文件或目录");
  }
  return parts.join("/");
}

function pathIdentity(path: string) {
  const normalized = relativePath(path);
  return /^(?:[a-z]:[\\/]|\\\\|\/\/)/i.test(directory ?? "") ? normalized.toLowerCase() : normalized;
}

function openSelection(selection: TreeSelection, signal = lifetime.signal, forceChoice = false, extensionId?: string, preview = false, restoredId?: string) {
  const request = ++openRevision;
  // 打开方式选择、关闭旧扩展和登记视图共用顺序队列，避免异步保存时同一资源重复登记。
  const result = opening.then(() => openSelectionNow(selection, signal, forceChoice, extensionId, preview, restoredId, request));
  opening = result.then(() => {}, () => {});
  return result;
}

async function openSelectionNow(selection: TreeSelection, signal: AbortSignal, forceChoice: boolean, extensionId: string | undefined, preview: boolean, restoredId: string | undefined, request: number) {
  const revision = fileRevision;
  signal.throwIfAborted();
  if (changingFiles) throw new Error("文件操作尚未完成，请稍后再打开");
  if (!directory || workspace.project?.directory !== directory) throw new Error("工作目录已切换");
  const api = await waitForControlValue(() => editorApi.value, signal);
  const resource: ExtResource = "filePath" in selection
    ? { kind: "file", directory, path: relativePath(selection.filePath), label: selection.label }
    : { kind: "canvasNode", directory, path: relativePath(selection.canvasPath), nodeId: selection.nodeId, label: selection.label };
  if (resource.kind === "file" && /\.json$/i.test(resource.path) && await isCanvasFile(useWorkspaceFiles(directory), resource.path)) {
    throw new Error("画布文件请展开后打开节点，不能作为普通文本编辑");
  }
  signal.throwIfAborted();
  if (changingFiles || revision !== fileRevision || workspace.project?.directory !== directory) throw new Error("文件或工作目录已变更，请重新打开");
  const resourceId = JSON.stringify([resource.kind, directory, pathIdentity(resource.path), resource.kind === "canvasNode" ? resource.nodeId : ""]);
  const matching = [...sessions].filter(([, session]) => {
    const current = session.context.resource;
    return current.kind === resource.kind && pathIdentity(current.path) === pathIdentity(resource.path)
      && (current.kind !== "canvasNode" || resource.kind === "canvasNode" && current.nodeId === resource.nodeId);
  });
  const match = matching.find(([id]) => api.getPanel(id)?.group === api.activeGroup) ?? matching[0];
  const existing = match && api.getPanel(match[0]);
  if (existing && !forceChoice) {
    if (preview && request !== openRevision) return;
    if (restoredId && !sessions.has(restoredId) && resource.kind === "file") {
      addView(restoredId, match![1], preview);
      return match![1];
    }
    existing.api.setActive();
    if (!preview) keepOpen(existing.id);
    const session = match![1];
    await session.ready;
    signal.throwIfAborted();
    return session;
  }
  let extension = extensionId ? await resolveExtension(resource, extensionId) : await chooseExtension(resource, forceChoice);
  signal.throwIfAborted();
  if (!extension) return;
  if (preview && request !== openRevision) return;
  if (changingFiles || revision !== fileRevision) throw new Error("文件已变更，请重新打开");
  // 等待选择期间可能已从其他入口打开同一文件。
  const concurrent = [...sessions].find(([, session]) => session.context.resource.kind === resource.kind
    && pathIdentity(session.context.resource.path) === pathIdentity(resource.path)
    && (resource.kind === "file" || session.context.resource.kind === "canvasNode" && session.context.resource.nodeId === resource.nodeId));
  if (concurrent) {
    if (concurrent[1].extension.id === extension.id) {
      api.getPanel(concurrent[0])!.api.setActive();
      if (!preview) keepOpen(concurrent[0]);
      return concurrent[1];
    }
    for (const [viewId, current] of [...sessions]) if (current === concurrent[1]) await closeEditor(viewId);
  }
  signal.throwIfAborted();
  if (changingFiles || revision !== fileRevision || workspace.project?.directory !== directory) throw new Error("文件或工作目录已变更，请重新打开");
  if (preview && !restoring && !restoredId) {
    for (const panel of [...(api.activeGroup?.panels ?? [])]) {
      if (!views.get(panel.id)?.preview) continue;
      const current = sessions.get(panel.id)!;
      if (current.context.dirty || current.context.error) { keepOpen(panel.id); continue; }
      await closeEditor(panel.id, false);
    }
  }
  if (preview && request !== openRevision) return;
  const id = restoredId ?? resourceId;
  const nodeResource = resource.kind === "canvasNode" ? resource : undefined;
  const session = createDocumentSession(resource, extension, nodeResource
    ? target => props.mountNode(nodeResource.directory, nodeResource.path, nodeResource.nodeId, target) : undefined,
    nodeResource ? onState => props.observeNode(nodeResource.directory, nodeResource.path, nodeResource.nodeId, onState) : undefined,
    () => {
      editorApi.value?.getPanel(id)?.api.close();
      // 节点删除先落盘，再重读 JSON 文件树，避免立即刷新读到删除前的节点。
      if (!changingFiles && !lifetime.signal.aborted) void props.flushNodes().then(refreshFileTree).catch(reportError);
    }, async path => {
      await openSelection({ filePath: path, label: path.split("/").at(-1)! });
      refreshFileTree();
    });
  session.context.active = active.value;
  try {
    addView(id, session, preview);
    sessionWatchers.set(session, watch(() => session.context.dirty, dirty => {
      if (dirty) for (const [viewId, current] of sessions) if (current === session) keepOpen(viewId);
    }, { flush: "sync" }));
  } catch (error) {
    session.cancelSave();
    if (sessions.get(id) === session) sessions.delete(id);
    throw error;
  }
  await session.ready;
  signal.throwIfAborted();
  return session;
}

async function closeEditor(id: string, remember = true) {
  const session = sessions.get(id);
  if (!session) return;
  if (session.closing) throw new Error("文档正在关闭，请稍后再试");
  session.closing = true;
  const release = session.lock();
  try {
    await session.context.flushSave();
    if (remember) closedTabs.push({ selection: selectionOf(session.context.resource), extensionId: session.extension.id });
    if (closedTabs.length > 20) closedTabs.shift();
    editorApi.value?.getPanel(id)?.api.close();
  } finally { session.closing = false; release(); }
}

async function tabAction(id: string, action: TabAction) {
  const api = editorApi.value;
  if (!api) return;
  if (action === "reopen") {
    const tab = closedTabs.at(-1);
    if (tab) { await openSelection(tab.selection, lifetime.signal, false, tab.extensionId); closedTabs.pop(); }
    return;
  }
  const panel = api.getPanel(id);
  if (!panel) return;
  if (action === "keepOpen") { keepOpen(id); return; }
  if (action === "splitRight" || action === "splitDown") {
    const session = sessions.get(id)!;
    keepOpen(id);
    if (session.context.resource.kind === "canvasNode") {
      // ACT: 画布节点保留唯一运行实例，分屏只移动，不能复制 Teleport 的挂载目标。
      if (panel.group.panels.length < 2) { ElMessage.info("画布节点只有一个视图，请先打开另一标签再移动到分屏"); return; }
      panel.api.moveTo({ group: panel.group, position: action === "splitRight" ? "right" : "bottom" });
    } else {
      const viewId = `${id}:${v4()}`;
      addView(viewId, session, false, { referencePanel: id, direction: action === "splitRight" ? "right" : "below" });
    }
    return;
  }
  const ids = action === "closeAll" ? api.panels.map(panel => panel.id)
    : action === "closeOthers" ? api.panels.filter(panel => panel.id !== id).map(panel => panel.id)
      : action === "closeRight" ? panel.group.panels.slice(panel.group.panels.indexOf(panel) + 1).map(panel => panel.id) : [id];
  for (const viewId of ids) { try { await closeEditor(viewId); } catch (error) { reportError(error); } }
}

async function flushSave() {
  const pending = uniqueSessions().map(session => ({ session, release: session.lock() }));
  try { await Promise.all(pending.map(({ session }) => session.context.flushSave())); }
  finally { pending.forEach(({ release }) => release()); }
}
function cancelSave() { for (const session of uniqueSessions()) session.cancelSave(); }
function currentSession() { return sessions.get(editorApi.value?.activePanel?.id ?? ""); }

function snapshot(session: DocumentSession | undefined, includeText: boolean) {
  return {
    selection: session ? selectionOf(session.context.resource) : null,
    handleId: session?.handleId || (session?.extension.text ? "text" : null),
    dirty: session?.context.dirty ?? false,
    saveError: session?.context.error || null,
    ...(includeText ? { text: session?.context.text ?? "", readOnly: !session?.extension.text && !session?.handleId } : {}),
  };
}

async function readSession(session: DocumentSession) {
  await session.ready;
  const resource = session.context.resource;
  if (resource.kind !== "canvasNode") return;
  const node = await props.readNode(resource.directory, resource.path, resource.nodeId);
  const output = node.outputs.find(output => output.id === session.handleId) ?? node.outputs[0];
  session.handleId = output?.id ?? "";
  session.context.text = output?.text ?? "";
}

function getDocument(includeText = true) {
  const session = currentSession();
  if (!includeText || !session) return snapshot(session, includeText);
  return readSession(session).then(() => {
    if (currentSession() !== session) throw new Error("文档已切换，请重新读取");
    return snapshot(session, true);
  });
}

async function openDocument(args: Record<string, unknown>, signal: AbortSignal) {
  let selection: TreeSelection;
  if (typeof args.path === "string") selection = { filePath: args.path, label: args.path.split(/[\\/]/).at(-1)! };
  else if (typeof args.canvasPath === "string" && typeof args.nodeId === "string") selection = { canvasPath: args.canvasPath, nodeId: args.nodeId, label: args.nodeId };
  else throw new Error("请指定文件 path，或画布 canvasPath 和 nodeId");
  const session = await openSelection(selection, signal);
  if (!session) throw new Error("已取消选择打开方式");
  if (typeof args.handleId === "string" && session.context.resource.kind === "canvasNode") {
    const resource = session.context.resource;
    const node = await props.readNode(resource.directory, resource.path, resource.nodeId);
    if (!node.outputs.some(output => output.id === args.handleId)) throw new Error("文本输出不存在");
    session.handleId = args.handleId;
  }
  signal.throwIfAborted();
  if (currentSession() !== session) throw new Error("文档已切换，请重新读取");
}

async function writeDocument(args: Record<string, unknown>, signal: AbortSignal) {
  signal.throwIfAborted();
  const session = currentSession();
  if (!session || session.closing || session.context.loading) throw new Error("请先打开需要编辑的文档");
  if (typeof args.text !== "string" || typeof args.expectedText !== "string") throw new Error("需要 text 和读取时的 expectedText");
  await readSession(session);
  signal.throwIfAborted();
  if (currentSession() !== session) throw new Error("文档已切换，请重新读取");
  if (session.closing || session.context.loading) throw new Error("文档正在关闭或加载，请稍后再试");
  if (session.context.text !== args.expectedText) throw new Error("文档内容已变化，请重新读取后编辑");
  const resource = session.context.resource;
  if (resource.kind === "canvasNode") {
    if (!session.handleId) throw new Error("当前节点没有可编辑的文本输出");
    await props.saveNode(resource.directory, resource.path, resource.nodeId, session.handleId, args.text, args.expectedText);
    await readSession(session);
  } else {
    if (!session.extension.text) throw new Error("当前文件扩展不支持文本编辑");
    session.context.updateText(args.text);
    await session.context.flushSave();
  }
  signal.throwIfAborted();
}

async function openSearchResult(location: { path: string; line: number; column: number; query: string }) {
  try {
    const session = await openSelection({ filePath: location.path, label: location.path.split("/").at(-1)! });
    const id = editorApi.value?.activePanel?.id;
    if (session && id && sessions.get(id) === session) views.get(id)!.location = { ...location, revision: Date.now() };
  } catch (error) { reportError(error); }
}

async function replaceSearchFile(path: string, expectedText: string, nextText: string) {
  if (!directory || workspace.project?.directory !== directory || changingFiles) throw new Error("工作区或文件正在变更，请重新搜索");
  path = relativePath(path);
  changingFiles = true;
  fileRevision++;
  try {
    const files = useWorkspaceFiles(directory);
    if (/\.json$/i.test(path) && await isCanvasFile(files, path)) throw new Error("画布 JSON 不支持全文替换，请编辑节点内容");
    const node = await props.resolveNodeFile(directory, path);
    if (node) {
      const document = await props.readNode(directory, node.canvasPath, node.nodeId);
      const output = document.outputs.find(output => output.text === expectedText);
      if (!output) throw new Error("节点内容已变化，请重新搜索");
      await props.saveNode(directory, node.canvasPath, node.nodeId, output.id, nextText, expectedText);
      await props.flushNodes();
      return;
    }
    const session = uniqueSessions().find(session => session.context.resource.kind === "file" && pathIdentity(session.context.resource.path) === pathIdentity(path));
    if (session) {
      await session.ready;
      if (!session.extension.text || session.context.loading || session.context.text !== expectedText) throw new Error("打开的文档内容已变化或不可编辑，请重新搜索");
      session.context.updateText(nextText);
      const release = session.lock();
      try { await session.context.flushSave(); } finally { release(); }
    } else {
      const snapshot = await files.readTextSnapshot(path);
      if (snapshot.text !== expectedText) throw new Error("磁盘内容已变化，请重新搜索");
      await files.writeTextSnapshot(path, nextText, snapshot);
    }
  } finally { changingFiles = false; }
}

async function executeFileAction(action: FileAction, item: FileTreeItem, target?: string) {
  if (!directory || workspace.project?.directory !== directory) throw new Error("工作目录已切换");
  if (action === "openWith") {
    await openSelection({ filePath: item.path, label: item.name }, lifetime.signal, true);
    return;
  }
  const files = useWorkspaceFiles(directory);
  if (action === "create") return files.write(item.path, "", true);
  if (action === "mkdir") return files.mkdir(item.path);
  if (changingFiles) throw new Error("文件操作尚未完成，请稍后再试");
  if (!item.path || (item.type === "node" && (action !== "delete" || !item.nodeId))) throw new Error("不能修改这个文件树条目");
  const sourcePath = relativePath(item.path);
  if (target !== undefined) target = relativePath(target);
  if (item.type === "canvas" && ["rename", "move"].includes(action) && !target?.toLowerCase().endsWith(".json")) throw new Error("画布文件须保留 .json 后缀");
  changingFiles = true;
  fileRevision++;
  const pending = [...sessions.entries()].map(([id, session]) => ({ id, session, release: session.lock() }));
  const previousLayout = editorApi.value?.toJSON();
  const renamed: { id: string; nextId: string; preview: boolean; selection: TreeSelection; extensionId: string; wasActive: boolean }[] = [];
  try {
    await Promise.all(pending.map(({ session }) => session.context.flushSave()));
    await props.fileAction(directory, action, sourcePath, target, item.type === "node" ? item.nodeId : undefined);
    if (action !== "copy") {
      const sourceIdentity = pathIdentity(sourcePath);
      for (const { id, session } of pending) {
        if (item.type === "node" && (session.context.resource.kind !== "canvasNode" || session.context.resource.nodeId !== item.nodeId)) continue;
        const path = pathIdentity(session.context.resource.path);
        if (path === sourceIdentity || path.startsWith(`${sourceIdentity}/`)) {
          if (action === "rename" || action === "move") {
            const resource = session.context.resource;
            const renamedPath = `${target}${resource.path.slice(sourcePath.length)}`;
            renamed.push({
              id, nextId: `document:${v4()}`, preview: views.get(id)?.preview ?? false,
              selection: selectionOf({ ...resource, path: renamedPath, label: resource.kind === "file" ? renamedPath.split("/").at(-1)! : resource.label }),
              extensionId: session.extension.id, wasActive: editorApi.value?.activePanel?.id === id,
            });
          }
          editorApi.value?.getPanel(id)?.api.close();
        }
      }
    }
  } finally {
    changingFiles = false;
    pending.forEach(({ release }) => release());
  }
  for (const entry of renamed.sort((left, right) => Number(left.wasActive) - Number(right.wasActive))) {
    const resource: ExtResource = "filePath" in entry.selection
      ? { kind: "file", directory, path: entry.selection.filePath, label: entry.selection.label }
      : { kind: "canvasNode", directory, path: entry.selection.canvasPath, label: entry.selection.label, nodeId: entry.selection.nodeId };
    const supported = (await extensionCandidates(resource)).some(extension => extension.id === entry.extensionId);
    await openSelection(entry.selection, lifetime.signal, false, supported ? entry.extensionId : undefined, entry.preview, entry.nextId).catch(reportError);
  }
  const remappedIds = new Map(renamed.map(entry => [entry.id, entry.nextId]));
  const expectedIds = previousLayout && Object.keys(previousLayout.panels).map(id => remappedIds.get(id) ?? id);
  // 重开期间用户可能继续关闭或打开标签，此时以当前布局为准，不恢复过时的布局快照。
  if (renamed.length && previousLayout && expectedIds?.length === sessions.size && expectedIds.every(id => sessions.has(id))) {
    const layout: SavedLayout["layout"] = JSON.parse(JSON.stringify({ ...previousLayout, panels: {} }, (_key, value) => typeof value === "string" ? remappedIds.get(value) ?? value : value));
    layout.panels = Object.fromEntries(Object.entries(previousLayout.panels).map(([oldId, panel]) => {
      const id = remappedIds.get(oldId) ?? oldId;
      const session = sessions.get(id)!;
      return [id, { ...panel, id, title: session.context.resource.label, params: editorParams(id, session) }];
    }));
    rebuilding = true;
    try { editorApi.value!.fromJSON(layout); } finally { rebuilding = false; }
  }
  saveLayout();
}
async function performFileAction(currentDirectory: string, action: "copy" | "rename" | "move" | "delete", path: string, target?: string, entryType: "canvas" | "directory" = "canvas") {
  if (currentDirectory !== directory) throw new Error("工作目录已切换");
  await executeFileAction(action, { key: path, path, name: path.split(/[\\/]/).at(-1)!, type: entryType }, target);
  refreshFileTree();
}
function beforeUnload(event: BeforeUnloadEvent) {
  saveLayout();
  if (![...sessions.values()].some(session => session.context.dirty)) return;
  event.preventDefault();
  event.returnValue = "";
}
function drainRefreshQueue() {
  if (!active.value || lifetime.signal.aborted) { refreshQueue.clear(); return; }
  // ACT: 只检查可见分组中的文档，最多同时读两个文件；隐藏标签切回来时再读取。
  for (const session of refreshQueue) {
    if (refreshing.size >= 2) break;
    refreshQueue.delete(session);
    if (!visibleSessions.has(session)) continue;
    refreshing.add(session);
    void session.refreshDisk().catch(error => { session.context.error = documentError(error); }).finally(() => {
      refreshing.delete(session);
      drainRefreshQueue();
    });
  }
}
function refreshDocuments(force = false) {
  if (!active.value || lifetime.signal.aborted) return;
  const visible = new Set((editorApi.value?.panels ?? []).filter(panel => panel.api.isVisible)
    .map(panel => sessions.get(panel.id)).filter((session): session is DocumentSession => !!session));
  for (const session of visible) {
    if ((force || !visibleSessions.has(session)) && !refreshing.has(session)) refreshQueue.add(session);
  }
  visibleSessions = visible;
  drainRefreshQueue();
}
function onWindowFocus() { refreshDocuments(true); }
function onDocumentKeydown(event: KeyboardEvent) {
  if (!active.value || event.altKey || !(event.ctrlKey || event.metaKey)) return;
  const target = event.target instanceof Element ? event.target : undefined;
  if (target && target !== document.body && !target.closest(".documentPanel")) return;
  const api = editorApi.value;
  if (!api) return;
  if (!event.shiftKey && event.key.toLowerCase() === "p") {
    event.preventDefault(); quickOpenRef.value?.open();
  } else if (event.shiftKey && event.key.toLowerCase() === "f") {
    event.preventDefault(); searchRef.value?.open();
  } else if (event.shiftKey && event.key.toLowerCase() === "t") {
    event.preventDefault(); void tabAction("", "reopen").catch(reportError);
  } else if (event.key.toLowerCase() === "w" && api.activePanel) {
    event.preventDefault(); void tabAction(api.activePanel.id, "close").catch(reportError);
  } else if (event.key === "Tab" || event.key === "PageDown" || event.key === "PageUp") {
    event.preventDefault();
    const panels = api.panels;
    const index = panels.findIndex(panel => panel.id === api.activePanel?.id);
    const backwards = event.shiftKey || event.key === "PageUp";
    panels[(index + (backwards ? -1 : 1) + panels.length) % panels.length]?.api.setActive();
  }
}
window.addEventListener("beforeunload", beforeUnload);
window.addEventListener("focus", onWindowFocus);
window.addEventListener("keydown", onDocumentKeydown, true);
onActivated(() => { active.value = true; for (const session of uniqueSessions()) session.context.active = true; refreshDocuments(true); refreshFileTree(); });
onDeactivated(() => { filesVisible.value = false; active.value = false; refreshQueue.clear(); visibleSessions.clear(); for (const session of uniqueSessions()) session.context.active = false; });
onBeforeUnmount(() => {
  window.removeEventListener("beforeunload", beforeUnload);
  window.removeEventListener("focus", onWindowFocus);
  window.removeEventListener("keydown", onDocumentKeydown, true);
  clearTimeout(layoutTimer);
  saveLayout();
  lifetime.abort(new Error("文档工作区已关闭"));
  cancelSave();
  sessionWatchers.forEach(stop => stop());
  disposables.forEach(disposable => disposable.dispose());
});
defineExpose({ flushSave, cancelSave, getDocument, openDocument, writeDocument, performFileAction,
  openSelection: (selection: TreeSelection, preview?: boolean) => openSelection(selection, lifetime.signal, false, undefined, preview),
  openQuickOpen: () => quickOpenRef.value?.open(),
  openDemoFiles: () => { demoFiles.value = true; } });
</script>

<style lang="scss">
.demoFilePicker { height: min(60vh, 520px); }
.documentPanel {
  position: relative;
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
  padding: 14px;
  overflow: hidden;
  background: transparent;

  .documentLayout {
    flex: 1;
    width: 100%;
    height: auto;
    min-height: 0;
  }

  .documentConflicts {
    flex: none;
    max-height: 40%;
    margin-bottom: 10px;
    overflow-y: auto;
  }

  .filesToggle {
    position: absolute;
    top: 62px;
    left: 22px;
    z-index: 6;
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 30px;
    padding: 0 11px;
    border: 1px solid var(--tf-line);
    border-radius: var(--tf-r-control);
    background: var(--tf-glass-pill-track);
    backdrop-filter: var(--tf-blur-popover);
    -webkit-backdrop-filter: var(--tf-blur-popover);
    box-shadow: inset 0 1px 0 var(--tf-specular-top);
    color: var(--tf-text-2);
    font-size: 12px;
    font-weight: 500;
    cursor: pointer;
    transition:
      background-color var(--tf-dur-fast) ease,
      color var(--tf-dur-fast) ease,
      border-color var(--tf-dur-fast) ease;

    &:hover,
    &.active {
      border-color: var(--tf-accent-ring);
      background: var(--tf-glass-pill-active);
      color: var(--tf-text);
    }

    &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }
  }

  .dockviewToonflow {
    --dv-background-color: transparent;
    --dv-group-view-background-color: transparent;
    --dv-tabs-and-actions-container-background-color: var(--tf-glass-inset);
    --dv-activegroup-visiblepanel-tab-background-color: var(--tf-glass-pill-active);
    --dv-activegroup-hiddenpanel-tab-background-color: transparent;
    --dv-inactivegroup-visiblepanel-tab-background-color: var(--tf-glass-pill-track);
    --dv-inactivegroup-hiddenpanel-tab-background-color: transparent;
    --dv-activegroup-visiblepanel-tab-color: var(--tf-text);
    --dv-activegroup-hiddenpanel-tab-color: var(--tf-text-2);
    --dv-inactivegroup-visiblepanel-tab-color: var(--tf-text-2);
    --dv-inactivegroup-hiddenpanel-tab-color: var(--tf-text-3);
    --dv-tab-divider-color: transparent;
    --dv-separator-border: transparent;
    --dv-tabs-and-actions-container-height: 40px;
    --dv-drag-over-background-color: var(--tf-accent-soft);
    --dv-drag-over-border-color: var(--tf-accent);

    .dv-tabs-and-actions-container {
      padding: 4px 6px 0;
      border-bottom: 1px solid var(--tf-line-soft);
      gap: 4px;
    }

    .dv-tab {
      padding: 0;
      border: 1px solid transparent;
      border-bottom: 0;
      border-radius: var(--tf-r-control) var(--tf-r-control) 0 0;
      transition: background-color var(--tf-dur-fast) ease, color var(--tf-dur-fast) ease, border-color var(--tf-dur-fast) ease;

      &:hover:not(.dv-active-tab) {
        background: var(--tf-glass-pill-track);
        color: var(--tf-text);
      }
    }

    .dv-tab.dv-active-tab {
      position: relative;
      border-color: var(--tf-line);
      box-shadow: inset 0 1px 0 var(--tf-specular-top);

      &::before {
        content: "";
        position: absolute;
        top: 0;
        right: 10px;
        left: 10px;
        height: 2px;
        border-radius: 0 0 2px 2px;
        background: var(--tf-accent);
      }
    }

    .dv-sash:hover {
      background: var(--tf-accent-ring);
    }
  }
}

.filesFloating {
  .floatingBody {
    height: min(58vh, 520px);
  }

  .fileTree {
    height: 100%;
  }
}

.filesFloating .fileTree {
  height: 100%;
}
</style>
