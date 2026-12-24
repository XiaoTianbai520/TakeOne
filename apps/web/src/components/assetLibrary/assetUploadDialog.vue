<template>
  <Teleport to="body">
    <AnimatePresence>
      <Motion
        v-if="modelValue"
        key="asset-upload-scrim"
        class="assetModalMask assetModalScrim"
        :initial="{ opacity: 0 }"
        :animate="{ opacity: 1 }"
        :exit="{ opacity: 0, transition: { duration: 0.16 } }"
        @mousedown.self="close">
        <Motion
          key="asset-upload-panel"
          as="section"
          class="assetModal uploadDialog assetModalPanel"
          role="dialog"
          aria-modal="true"
          aria-labelledby="assetUploadTitle"
          :initial="{ opacity: 0, y: 14, scale: 0.97 }"
          :animate="{ opacity: 1, y: 0, scale: 1 }"
          :exit="{ opacity: 0, y: 8, scale: 0.97, transition: { duration: 0.15 } }"
          :transition="springPanel">
        <header class="modalHeader">
          <div class="modalHeading">
            <h2 id="assetUploadTitle" class="modalTitle">导入素材</h2>
            <p class="modalSubtitle">可选择多个文件、整个文件夹，或把文件/文件夹拖到这里、直接粘贴图片；确认目标空间后再开始导入，文件夹层级会被保留。</p>
          </div>
          <button type="button" class="modalClose" aria-label="关闭上传窗口" @click="close">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="modalBody uploadBody">
          <div class="uploadTarget" data-testid="asset-import-target">
            <span class="uploadTargetLabel">导入到</span>
            <strong class="uploadTargetSpace">{{ targetSpaceLabel }}</strong>
            <span class="uploadTargetFolder" :title="targetFolderLabel">文件夹：{{ targetFolderLabel }}</span>
          </div>

          <div
            class="uploadDrop"
            :class="{ dragging: dragActive }"
            role="button"
            tabindex="0"
            aria-label="选择文件，或把文件、文件夹拖到这里，也可粘贴图片"
            @click="pickFiles"
            @keydown.enter.prevent="pickFiles"
            @keydown.space.prevent="pickFiles"
            @dragenter.prevent="dragActive = true"
            @dragover.prevent="dragActive = true"
            @dragleave.prevent="onDragLeave"
            @drop.prevent="onDrop">
            <span class="uploadDropIcon" aria-hidden="true"><IconCloudUpload :size="28" stroke="1.6" /></span>
            <span class="uploadDropTitle">点击选择文件，或把文件、文件夹拖到这里</span>
            <span class="uploadDropHint">支持图片 · 视频 · 音频 · 文本；大文件自动分片，可直接按 Ctrl+V 粘贴图片</span>
            <input
              ref="fileInputRef"
              class="uploadInput"
              type="file"
              multiple
              :accept="ACCEPT_ATTRIBUTE"
              tabindex="-1"
              aria-hidden="true"
              @click.stop
              @change="onInputChange" />
            <input
              ref="folderInputRef"
              class="uploadInput"
              type="file"
              multiple
              tabindex="-1"
              aria-hidden="true"
              @click.stop
              @change="onFolderInputChange" />
          </div>

          <div class="uploadPickActions">
            <button type="button" class="pickButton" data-testid="asset-pick-files" :disabled="busyLocked" @click="pickFiles">
              <IconFilePlus :size="15" aria-hidden="true" />
              选择文件
            </button>
            <button type="button" class="pickButton" data-testid="asset-pick-folder" :disabled="busyLocked" @click="pickFolder">
              <IconFolderPlus :size="15" aria-hidden="true" />
              选择文件夹
            </button>
            <span class="uploadPickHint">粘贴图片请在窗口打开时按 Ctrl+V</span>
          </div>

          <p v-if="!entries.length" class="uploadEmptyNote">选择文件或文件夹后会先列在下方，确认目标空间后再开始导入。</p>

          <ul v-else class="uploadQueue" aria-label="待导入文件列表">
            <li
              v-for="entry in entries"
              :key="entry.key"
              class="uploadEntry"
              :class="[`status-${entry.status}`, { invalid: !entry.valid }]"
              data-testid="asset-import-entry">
              <span class="uploadEntryIcon" aria-hidden="true">
                <component :is="entryIcon(entry.mediaType)" :size="18" />
              </span>
              <div class="uploadEntryMain">
                <p class="uploadEntryName" :title="entry.relativePath">{{ entry.name }}</p>
                <p v-if="entry.directories.length" class="uploadEntryPath" :title="entry.relativePath">
                  <IconFolder :size="12" aria-hidden="true" />
                  {{ entry.directories.join(" / ") }}
                </p>
                <p class="uploadEntryStatus">
                  <span class="uploadEntryState">{{ formatImportEntryStatus(entry) }}</span>
                  <span class="uploadEntrySize">{{ formatBytes(entry.size) }}</span>
                </p>
                <div
                  v-if="entry.status === 'uploading' || entry.status === 'queued'"
                  class="uploadProgress"
                  role="progressbar"
                  :aria-label="`${entry.name} 上传进度`"
                  aria-valuemin="0"
                  aria-valuemax="100"
                  :aria-valuenow="clampProgress(entry.progress)">
                  <span class="uploadProgressBar" :style="{ width: `${clampProgress(entry.progress)}%` }" />
                </div>
                <p
                  v-if="(entry.status === 'error' || entry.status === 'aborted') && entry.message"
                  class="uploadEntryError"
                  :class="{ muted: entry.status === 'aborted' }"
                  role="alert">
                  {{ entry.message }}
                </p>
              </div>
              <div class="uploadEntryActions">
                <button
                  v-if="entry.status === 'uploading' || entry.status === 'queued'"
                  type="button"
                  class="entryAction"
                  :aria-label="`取消上传 ${entry.name}`"
                  @click="cancelEntry(entry)">
                  取消
                </button>
                <button
                  v-else-if="entry.valid && entry.retryable && (entry.status === 'error' || entry.status === 'aborted')"
                  type="button"
                  class="entryAction primary"
                  :aria-label="`重试上传 ${entry.name}`"
                  @click="retryEntry(entry)">
                  重试
                </button>
                <button
                  v-if="entry.status !== 'uploading' && entry.status !== 'queued'"
                  type="button"
                  class="entryAction danger"
                  :aria-label="`移除 ${entry.name}`"
                  @click="removeEntry(entry)">
                  移除
                </button>
              </div>
            </li>
          </ul>
        </div>

        <footer class="modalFooter uploadFooter">
          <span class="uploadSummary" data-testid="asset-import-summary">{{ summaryText }}</span>
          <div class="uploadFooterActions">
            <template v-if="!started">
              <button v-if="entries.length" type="button" class="pickButton" :disabled="hasActive" @click="clearEntries">
                清空列表
              </button>
              <liquidButton
                variant="primary"
                shape="pill"
                data-testid="asset-import-start"
                :disabled="summary.importable === 0 || hasActive"
                @click="startImport">
                <template #icon><IconUpload :size="15" /></template>
                开始导入{{ summary.importable ? ` (${summary.importable})` : "" }}
              </liquidButton>
            </template>
            <template v-else>
              <button v-if="hasActive" type="button" class="pickButton danger" data-testid="asset-import-cancel-all" @click="cancelAll">
                取消全部上传
              </button>
              <button v-else-if="summary.retryable > 0" type="button" class="pickButton" data-testid="asset-import-retry-failed" @click="retryFailed">
                重试失败项 ({{ summary.retryable }})
              </button>
              <liquidButton variant="primary" shape="pill" :disabled="hasActive" @click="close">
                <template #icon><IconCheck :size="15" /></template>
                完成
              </liquidButton>
            </template>
          </div>
        </footer>
        </Motion>
      </Motion>
    </AnimatePresence>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch, type Component } from "vue";
import { AnimatePresence, Motion } from "motion-v";
import { springPanel } from "@/components/ui/motionTokens";
import { ElMessage } from "element-plus";
import {
  IconCheck,
  IconCloudUpload,
  IconFilePlus,
  IconFileText,
  IconFolder,
  IconFolderPlus,
  IconMusic,
  IconPhoto,
  IconUpload,
  IconVideo,
  IconX,
} from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import { assetUploadApi, createFolder, getFolderTree } from "./api";
import type { AssetMediaType, AssetScope, AssetView, FolderNode } from "./types";
import { ACCEPT_ATTRIBUTE, formatBytes } from "./assetFormat";
import { assetErrorCode, describeAssetError } from "./assetErrors";
import {
  beginImport,
  beginRetry,
  createImportEntry,
  formatImportEntryStatus,
  summarizeImport,
  type ImportEntry,
} from "./assetImport";
import {
  collectDroppedItems,
  collectPastedImages,
  filesFromFileList,
  type CollectedImportFile,
  type DataTransferItemLike,
} from "./assetImportSources";
import { describeImportTarget, findChildFolderId, type CreatedFolderRow } from "./assetFolders";
import {
  createXhrPutTransport,
  uploadAsset,
  type UploadProgress,
} from "./uploadManager";

type FileEntry = ImportEntry<File>;

interface ImportSession {
  token: number;
  scope: AssetScope;
  projectId: number | null;
  baseFolderId: string | null;
  spaceLabel: string;
  folderLabel: string;
}

const props = defineProps<{
  modelValue: boolean;
  scope: AssetScope;
  projectId?: number | null;
  folderId?: string | null;
  folderLabel?: string | null;
  projectName?: string | null;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  uploaded: [asset: AssetView];
}>();

const MAX_PARALLEL = 2;
const transport = createXhrPutTransport();

const entries = ref<FileEntry[]>([]);
const dragActive = ref(false);
const started = ref(false);
const session = ref<ImportSession | null>(null);
const fileInputRef = ref<HTMLInputElement | null>(null);
const folderInputRef = ref<HTMLInputElement | null>(null);
const controllers = new Map<string, AbortController>();
let runningCount = 0;
let keySeed = 0;
/** 每次打开/关闭/切换目标空间都会自增；在飞回调必须匹配当前值才能写回状态。 */
let sessionToken = 0;
let previousBodyOverflow: string | null = null;

// 目录树与本次会话新建文件夹缓存：同一批导入逐级解析，重试时复用已创建目录。
let folderTree: FolderNode[] = [];
let folderTreeLoaded = false;
let folderChain: Promise<unknown> = Promise.resolve();
const createdFolders: CreatedFolderRow[] = [];

const TYPE_ICONS: Record<AssetMediaType, Component> = {
  image: IconPhoto,
  video: IconVideo,
  audio: IconMusic,
  text: IconFileText,
};

const summary = computed(() => summarizeImport(entries.value));
const hasActive = computed(() => summary.value.active > 0);
const busyLocked = computed(() => hasActive.value);

const targetSpaceLabel = computed(
  () => session.value?.spaceLabel ?? describeImportTarget(props.scope, props.projectName),
);
const targetFolderLabel = computed(
  () => session.value?.folderLabel ?? ((props.folderLabel ?? "").trim() || "根目录（未分类）"),
);

const summaryText = computed(() => {
  const value = summary.value;
  if (!value.total) return "尚未选择文件";
  const importableTotal = value.total - value.invalid;
  if (!started.value) {
    const parts: string[] = [];
    if (value.importable) parts.push(`待导入 ${value.importable}`);
    if (value.invalid) parts.push(`无法导入 ${value.invalid}`);
    return parts.join(" · ") || "没有可导入的文件";
  }
  const parts = [`已导入 ${value.done} / ${importableTotal}`];
  if (value.active) parts.push(`进行中 ${value.active}`);
  if (value.failed - value.invalid > 0) parts.push(`失败 ${value.failed - value.invalid}`);
  if (value.aborted) parts.push(`已取消 ${value.aborted}`);
  return parts.join(" · ");
});

function entryIcon(type: AssetMediaType): Component {
  return TYPE_ICONS[type] ?? IconFileText;
}

function clampProgress(progress: number): number {
  if (!Number.isFinite(progress)) return 0;
  return Math.min(100, Math.max(0, Math.round(progress)));
}

function makeKey(): string {
  keySeed += 1;
  return `asset-import-${Date.now()}-${keySeed}`;
}

function makeIdempotencyKey(): string {
  const cryptoApi = globalThis.crypto as Crypto | undefined;
  if (cryptoApi && typeof cryptoApi.randomUUID === "function") return cryptoApi.randomUUID();
  return `upload-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
}

function createAbortError(): Error {
  const error = new Error("已取消上传");
  error.name = "AbortError";
  return error;
}

function isAbortError(error: unknown, signal?: AbortSignal): boolean {
  if (signal?.aborted) return true;
  if (!error || typeof error !== "object") return false;
  const name = (error as { name?: string }).name;
  const code = (error as { code?: string }).code;
  return name === "AbortError" || code === "ABORT_ERR" || code === "ERR_CANCELED";
}

function resetFolderCache(): void {
  folderTree = [];
  folderTreeLoaded = false;
  folderChain = Promise.resolve();
  createdFolders.splice(0, createdFolders.length);
}

function resetSession(): void {
  sessionToken += 1;
  controllers.clear();
  runningCount = 0;
  entries.value = [];
  started.value = false;
  dragActive.value = false;
  session.value = null;
  resetFolderCache();
}

function markFolderInputs(): void {
  folderInputRef.value?.setAttribute("webkitdirectory", "");
  folderInputRef.value?.setAttribute("directory", "");
}

function openSession(): void {
  resetSession();
  session.value = {
    token: sessionToken,
    scope: props.scope,
    projectId: props.projectId ?? null,
    baseFolderId: props.folderId ?? null,
    spaceLabel: describeImportTarget(props.scope, props.projectName),
    folderLabel: (props.folderLabel ?? "").trim() || "根目录（未分类）",
  };
  lockBody();
  void nextTick(markFolderInputs);
}

// ---------------------------------------------------------------- 候选收集

function pickFiles(): void {
  if (!session.value) return;
  fileInputRef.value?.click();
}

function pickFolder(): void {
  if (!session.value) return;
  folderInputRef.value?.click();
}

function onInputChange(event: Event): void {
  const input = event.target as HTMLInputElement;
  const files = filesFromFileList<File>(Array.from(input.files ?? []), "files");
  input.value = "";
  addCandidates(files);
}

function onFolderInputChange(event: Event): void {
  const input = event.target as HTMLInputElement;
  const files = filesFromFileList<File>(Array.from(input.files ?? []), "folder");
  input.value = "";
  addCandidates(files);
}

function onDragLeave(event: DragEvent): void {
  const related = event.relatedTarget as Node | null;
  const current = event.currentTarget as HTMLElement | null;
  if (related && current && current.contains(related)) return;
  dragActive.value = false;
}

function onDrop(event: DragEvent): void {
  dragActive.value = false;
  const transfer = event.dataTransfer;
  if (!transfer || !session.value) return;
  // 在事件回调内同步取出条目与文件：异步遍历开始后 DataTransfer 会被浏览器清空。
  const items = Array.from(transfer.items ?? []);
  const fallbackFiles = Array.from(transfer.files ?? []);
  const token = sessionToken;
  void handleDropped(items, fallbackFiles, token);
}

async function handleDropped(items: DataTransferItem[], files: File[], token: number): Promise<void> {
  try {
    let candidates: CollectedImportFile<File>[] = [];
    if (items.length) {
      candidates = await collectDroppedItems<File>(items as unknown as DataTransferItemLike[]);
    }
    if (!candidates.length && files.length) {
      candidates = filesFromFileList<File>(files, "files");
    }
    if (token !== sessionToken || !session.value) return;
    addCandidates(candidates);
  } catch {
    if (token !== sessionToken) return;
    ElMessage.error("读取拖入的文件或文件夹失败，请重试");
  }
}

function onPaste(event: ClipboardEvent): void {
  if (!props.modelValue || !session.value) return;
  const items = event.clipboardData?.items;
  if (!items || !items.length) return;
  const token = sessionToken;
  const pasted = collectPastedImages<File>(Array.from(items) as unknown as DataTransferItemLike[], Date.now());
  if (!pasted.length || token !== sessionToken) return;
  event.preventDefault();
  addCandidates(pasted);
}

function addCandidates(candidates: CollectedImportFile<File>[]): void {
  if (!candidates.length || !session.value) return;
  for (const candidate of candidates) {
    entries.value.push(
      createImportEntry(candidate.file, {
        relativePath: candidate.relativePath,
        sourceKind: candidate.sourceKind,
        key: makeKey(),
        idempotencyKey: makeIdempotencyKey(),
      }),
    );
  }
  // 已经在导入中时，新加入的有效候选直接排队继续导入，无效候选保持“无法导入”。
  if (started.value) startImport();
}

// ---------------------------------------------------------------- 导入与重试

function startImport(): void {
  if (!session.value) return;
  const result = beginImport(entries.value);
  entries.value = result.entries;
  if (!result.startedKeys.length) return;
  started.value = true;
  pump();
}

function pump(): void {
  const current = session.value;
  if (!current) return;
  const token = sessionToken;
  for (let index = 0; index < entries.value.length && runningCount < MAX_PARALLEL; index += 1) {
    const entry = entries.value[index];
    if (entry.status !== "queued") continue;
    runningCount += 1;
    void startEntry(entry.key, token);
  }
}

async function refreshFolderTree(scope: AssetScope, projectId: number | null): Promise<void> {
  try {
    const tree = await getFolderTree(scope, projectId);
    folderTree = tree.items ?? [];
  } catch {
    folderTree = [];
  }
  folderTreeLoaded = true;
}

/**
 * 按相对目录逐级解析/创建文件夹，返回目标文件夹 ID（根目录为 baseFolderId）。
 * 通过 promise 链串行化，避免同批多个文件并发创建同名目录。
 */
function ensureTargetFolder(
  directories: string[],
  current: ImportSession,
): Promise<string | null> {
  const run = async (): Promise<string | null> => {
    if (current.token !== sessionToken) throw createAbortError();
    let parentId: string | null = current.baseFolderId;
    if (!directories.length) return parentId;
    if (!folderTreeLoaded) await refreshFolderTree(current.scope, current.projectId);
    for (const dir of directories) {
      if (current.token !== sessionToken) throw createAbortError();
      let folderId = findChildFolderId(folderTree, createdFolders, parentId, dir);
      if (!folderId) {
        try {
          const created = await createFolder({
            scope: current.scope,
            projectId: current.projectId ?? undefined,
            parentId,
            name: dir,
          });
          folderId = created.id;
        } catch (error) {
          if (assetErrorCode(error) !== "FOLDER_NAME_EXISTS") throw error;
          // 并发下其他请求已建好同名目录：刷新目录树后复用，不重复创建。
          await refreshFolderTree(current.scope, current.projectId);
          folderId = findChildFolderId(folderTree, createdFolders, parentId, dir);
          if (!folderId) throw error;
        }
      }
      if (!folderId) throw new Error("创建文件夹失败，请重试");
      if (!createdFolders.some(row => row.id === folderId)) {
        createdFolders.push({ id: folderId, parentId, name: dir });
      }
      parentId = folderId;
    }
    return parentId;
  };
  const next = folderChain.then(run, run);
  folderChain = next.catch(() => undefined);
  return next;
}

async function startEntry(key: string, token: number): Promise<void> {
  const current = session.value;
  const initial = entries.value.find(item => item.key === key);
  if (!initial || !current || token !== sessionToken) {
    runningCount = Math.max(0, runningCount - 1);
    return;
  }
  const controller = new AbortController();
  controllers.set(key, controller);
  initial.status = "uploading";
  initial.phase = "creating";
  initial.progress = 0;
  initial.message = "";
  try {
    const folderId = await ensureTargetFolder(initial.directories, current);
    if (token !== sessionToken || controller.signal.aborted) throw createAbortError();
    const asset = await uploadAsset(assetUploadApi, transport, {
      file: initial.file,
      scope: current.scope,
      projectId: current.projectId,
      folderId,
      idempotencyKey: initial.idempotencyKey,
      concurrency: 3,
      signal: controller.signal,
      onProgress: (progress: UploadProgress) => {
        if (controller.signal.aborted || token !== sessionToken) return;
        const live = entries.value.find(item => item.key === key);
        if (!live || live.status !== "uploading") return;
        live.phase = progress.phase;
        live.progress = progress.phase === "done" ? 100 : progress.percent;
      },
    });
    if (token !== sessionToken) return;
    const live = entries.value.find(item => item.key === key);
    if (!live) return;
    live.status = "done";
    live.phase = "done";
    live.progress = 100;
    live.message = "";
    live.error = "";
    live.assetId = asset.id;
    emit("uploaded", asset);
  } catch (error) {
    if (token !== sessionToken) return;
    const live = entries.value.find(item => item.key === key);
    if (!live) return;
    if (isAbortError(error, controller.signal) || controller.signal.aborted) {
      live.status = "aborted";
      live.phase = "aborted";
      live.message = "已取消上传，可重试";
    } else {
      live.status = "error";
      live.message = describeAssetError(error, "上传失败，请重试");
    }
  } finally {
    controllers.delete(key);
    runningCount = Math.max(0, runningCount - 1);
    if (token === sessionToken) pump();
  }
}

function cancelEntry(entry: FileEntry): void {
  if (entry.status === "uploading") {
    controllers.get(entry.key)?.abort();
    return;
  }
  if (entry.status === "queued") {
    entry.status = "aborted";
    entry.phase = "aborted";
    entry.message = "已取消上传，可重试";
  }
}

function retryEntry(entry: FileEntry): void {
  if (!session.value) return;
  const result = beginRetry(entries.value, [entry.key]);
  entries.value = result.entries;
  if (!result.retriedKeys.length) return;
  started.value = true;
  pump();
}

function retryFailed(): void {
  if (!session.value) return;
  const result = beginRetry(entries.value);
  entries.value = result.entries;
  if (!result.retriedKeys.length) return;
  started.value = true;
  pump();
}

function removeEntry(entry: FileEntry): void {
  if (entry.status === "uploading" || entry.status === "queued") return;
  const index = entries.value.findIndex(item => item.key === entry.key);
  if (index >= 0) entries.value.splice(index, 1);
}

function clearEntries(): void {
  if (hasActive.value) return;
  entries.value = [];
  started.value = false;
  resetFolderCache();
}

function cancelAll(): void {
  for (const controller of controllers.values()) controller.abort();
  for (const entry of entries.value) {
    if (entry.status === "queued") {
      entry.status = "aborted";
      entry.phase = "aborted";
      entry.message = "已取消上传，可重试";
    }
  }
}

function close(): void {
  // 关闭即取消在飞上传并清空待处理列表，残留内容不会在下次打开或另一个素材库里被误导入。
  if (hasActive.value) cancelAll();
  resetSession();
  unlockBody();
  emit("update:modelValue", false);
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key === "Escape" && props.modelValue) {
    event.preventDefault();
    // 模态导入窗口优先消费 Esc：不让工作台浮窗层级管理同时收起下层的素材库浮窗。
    event.stopImmediatePropagation();
    close();
  }
}

function lockBody(): void {
  if (typeof document === "undefined" || previousBodyOverflow !== null) return;
  previousBodyOverflow = document.body.style.overflow;
  document.body.style.overflow = "hidden";
}

function unlockBody(): void {
  if (typeof document === "undefined" || previousBodyOverflow === null) return;
  document.body.style.overflow = previousBodyOverflow;
  previousBodyOverflow = null;
}

watch(
  () => props.modelValue,
  open => {
    if (open) {
      openSession();
    } else {
      cancelAll();
      resetSession();
      unlockBody();
    }
  },
);

// 目标作用域/项目变化时立即取消并关闭，防止把待导入文件带进另一个库。
watch(
  () => [props.scope, props.projectId] as const,
  ([scope, projectId]) => {
    if (!props.modelValue || !session.value) return;
    if (session.value.scope === scope && session.value.projectId === (projectId ?? null)) return;
    cancelAll();
    resetSession();
    unlockBody();
    emit("update:modelValue", false);
  },
);

onMounted(() => {
  window.addEventListener("keydown", onKeydown, true);
  window.addEventListener("paste", onPaste);
  markFolderInputs();
  if (props.modelValue) openSession();
});

onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown, true);
  window.removeEventListener("paste", onPaste);
  cancelAll();
  sessionToken += 1;
  resetSession();
  unlockBody();
});
</script>

<style scoped lang="scss">
.assetModalMask {
  position: fixed;
  inset: 0;
  z-index: 3200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px;
}

.assetModal {
  display: flex;
  flex-direction: column;
  width: min(680px, 100%);
  max-height: min(86vh, 780px);
  overflow: hidden;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  color: var(--tf-text);
  backdrop-filter: blur(28px) saturate(1.2);
  -webkit-backdrop-filter: blur(28px) saturate(1.2);
}

.modalHeader {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 20px 22px 14px;
}

.modalHeading {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.modalTitle {
  margin: 0;
  font-size: 17px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--tf-text);
}

.modalSubtitle {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--tf-text-2);
}

.modalClose {
  flex: none;
  width: 32px;
  height: 32px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.modalClose:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.modalClose:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.modalBody {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 0 22px 16px;
}

.uploadBody {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.uploadTarget {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  padding: 9px 12px;
  border-radius: var(--tf-r-control, 12px);
  border: 1px solid color-mix(in srgb, var(--tf-accent) 30%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 7%, var(--tf-glass-inset));
  font-size: 12.5px;
  color: var(--tf-text-2);
}

.uploadTargetLabel {
  color: var(--tf-text-3);
}

.uploadTargetSpace {
  color: var(--tf-text);
  font-weight: 600;
}

.uploadTargetFolder {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--tf-text-2);
}

.uploadDrop {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 22px 18px;
  text-align: center;
  border-radius: var(--tf-r-card, 16px);
  border: 1px dashed color-mix(in srgb, var(--tf-accent) 42%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 6%, var(--tf-glass-inset));
  cursor: pointer;
  transition:
    border-color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.uploadDrop:hover,
.uploadDrop:focus-visible,
.uploadDrop.dragging {
  border-color: color-mix(in srgb, var(--tf-accent) 78%, transparent);
  background: color-mix(in srgb, var(--tf-accent) 12%, var(--tf-glass-inset));
  outline: none;
}

.uploadDropIcon {
  width: 48px;
  height: 48px;
  display: grid;
  place-items: center;
  border-radius: 15px;
  background: var(--tf-accent-soft);
  color: var(--tf-accent);
}

.uploadDropTitle {
  font-size: 14px;
  font-weight: 600;
  color: var(--tf-text);
}

.uploadDropHint {
  font-size: 12px;
  color: var(--tf-text-3);
}

.uploadInput {
  position: absolute;
  width: 1px;
  height: 1px;
  opacity: 0;
  pointer-events: none;
}

.uploadPickActions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.uploadPickHint {
  margin-left: auto;
  font-size: 12px;
  color: var(--tf-text-3);
}

.pickButton {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  padding: 0 12px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard),
    border-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.pickButton:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.pickButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.pickButton.danger {
  color: var(--tf-danger);
  border-color: color-mix(in srgb, var(--tf-danger) 42%, var(--tf-line));
}

.uploadEmptyNote {
  margin: 0;
  font-size: 12.5px;
  color: var(--tf-text-3);
  text-align: center;
}

.uploadQueue {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.uploadEntry {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 12px;
  border-radius: var(--tf-r-control, 14px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}

.uploadEntry.status-error {
  border-color: color-mix(in srgb, var(--tf-danger) 45%, var(--tf-line));
}

.uploadEntry.status-done {
  border-color: color-mix(in srgb, var(--tf-accent) 40%, var(--tf-line));
}

.uploadEntry.status-aborted {
  border-color: color-mix(in srgb, var(--tf-warning) 42%, var(--tf-line));
}

.uploadEntryIcon {
  flex: none;
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  border-radius: 10px;
  background: var(--tf-glass-card);
  color: var(--tf-accent);
}

.uploadEntryMain {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.uploadEntryName {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--tf-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.uploadEntryPath {
  margin: 0;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: var(--tf-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.uploadEntryStatus {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--tf-text-2);
}

.uploadEntry.status-done .uploadEntryState {
  color: var(--tf-accent);
}

.uploadEntrySize {
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.uploadEntryError {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tf-danger);
  word-break: break-word;
}

.uploadEntryError.muted {
  color: var(--tf-warning);
}

.uploadProgress {
  position: relative;
  height: 5px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--tf-text) 10%, transparent);
  overflow: hidden;
}

.uploadProgressBar {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, var(--tf-accent), color-mix(in srgb, var(--tf-accent) 62%, var(--tf-on-accent)));
  transition: width var(--tf-dur-fast) var(--tf-ease-standard);
}

.uploadEntryActions {
  flex: none;
  display: flex;
  align-items: center;
  gap: 4px;
}

.entryAction {
  height: 26px;
  padding: 0 9px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: transparent;
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard),
    border-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.entryAction:hover {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.entryAction.primary {
  color: var(--tf-accent);
  border-color: color-mix(in srgb, var(--tf-accent) 42%, transparent);
}

.entryAction.danger:hover {
  color: var(--tf-danger);
  border-color: color-mix(in srgb, var(--tf-danger) 42%, transparent);
}

.modalFooter {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 22px 18px;
  border-top: 1px solid var(--tf-line);
}

.uploadSummary {
  font-size: 12.5px;
  color: var(--tf-text-2);
  font-variant-numeric: tabular-nums;
}

.uploadFooterActions {
  display: flex;
  align-items: center;
  gap: 8px;
}

@media (prefers-reduced-motion: reduce) {
  .modalClose,
  .uploadDrop,
  .uploadProgressBar,
  .entryAction,
  .pickButton {
    transition-duration: 0.01ms !important;
  }
}

/* T5: keyboard focus ring for custom controls (docs/design.md focus-visible contract). */
button:focus-visible,
a:focus-visible,
input:focus-visible,
select:focus-visible,
textarea:focus-visible,
[role="button"]:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}
</style>
