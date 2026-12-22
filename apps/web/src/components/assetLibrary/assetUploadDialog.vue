<template>
  <Teleport to="body">
    <div v-if="modelValue" class="assetModalMask" @mousedown.self="close">
      <section class="assetModal uploadDialog" role="dialog" aria-modal="true" aria-labelledby="assetUploadTitle">
        <header class="modalHeader">
          <div class="modalHeading">
            <h2 id="assetUploadTitle" class="modalTitle">上传素材</h2>
            <p class="modalSubtitle">支持图片、视频、音频与文本类文件，可一次选择多个文件；大文件会自动分片上传。</p>
          </div>
          <button type="button" class="modalClose" aria-label="关闭上传窗口" :disabled="hasActive" @click="close">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="modalBody uploadBody">
          <div
            class="uploadDrop"
            :class="{ dragging: dragActive }"
            role="button"
            tabindex="0"
            aria-label="选择或拖入要上传的文件"
            @click="pickFiles"
            @keydown.enter.prevent="pickFiles"
            @keydown.space.prevent="pickFiles"
            @dragenter.prevent="dragActive = true"
            @dragover.prevent="dragActive = true"
            @dragleave.prevent="onDragLeave"
            @drop.prevent="onDrop">
            <span class="uploadDropIcon" aria-hidden="true"><IconCloudUpload :size="28" stroke="1.6" /></span>
            <span class="uploadDropTitle">点击选择文件，或把文件拖到这里</span>
            <span class="uploadDropHint">图片 · 视频 · 音频 · 文本</span>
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
          </div>

          <p v-if="!entries.length" class="uploadEmptyNote">选择文件后会立即开始上传，上传完成的素材会出现在素材库中。</p>

          <ul v-else class="uploadQueue" aria-label="上传队列">
            <li v-for="entry in entries" :key="entry.key" class="uploadEntry" :class="`status-${entry.status}`">
              <span class="uploadEntryIcon" aria-hidden="true">
                <component :is="entryIcon(entry.mediaType)" :size="18" />
              </span>
              <div class="uploadEntryMain">
                <p class="uploadEntryName" :title="entry.name">{{ entry.name }}</p>
                <p class="uploadEntryStatus">
                  <span class="uploadEntryState">{{ phaseText(entry) }}</span>
                  <span class="uploadEntrySize">{{ formatBytes(entry.size) }}</span>
                </p>
                <div
                  v-if="entry.status === 'uploading' || entry.status === 'queued'"
                  class="uploadProgress"
                  role="progressbar"
                  :aria-label="`${entry.name} 上传进度`"
                  aria-valuemin="0"
                  aria-valuemax="100"
                  :aria-valuenow="entry.progress">
                  <span class="uploadProgressBar" :style="{ width: `${Math.min(100, Math.max(0, entry.progress))}%` }" />
                </div>
                <p v-if="entry.status === 'error' && entry.message" class="uploadEntryError" role="alert">{{ entry.message }}</p>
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
                  v-else-if="entry.status === 'error'"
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
          <span class="uploadSummary">{{ summaryText }}</span>
          <liquidButton variant="primary" shape="pill" :disabled="hasActive" @click="close">
            <template #icon><IconCheck :size="15" /></template>
            完成
          </liquidButton>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch, type Component } from "vue";
import { ElMessage } from "element-plus";
import {
  IconCheck,
  IconCloudUpload,
  IconFileText,
  IconMusic,
  IconPhoto,
  IconVideo,
  IconX,
} from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import { assetUploadApi } from "./api";
import type { AssetMediaType, AssetScope, AssetView } from "./types";
import { ACCEPT_ATTRIBUTE, formatBytes, inferMimeType } from "./assetFormat";
import { describeAssetError } from "./assetErrors";
import {
  createXhrPutTransport,
  uploadAsset,
  type UploadPhase,
  type UploadProgress,
} from "./uploadManager";

type QueueStatus = "queued" | "uploading" | "done" | "error" | "aborted";

interface QueueEntry {
  key: string;
  file: File;
  name: string;
  size: number;
  mediaType: AssetMediaType;
  idempotencyKey: string;
  status: QueueStatus;
  phase: UploadPhase;
  progress: number;
  message: string;
  asset: AssetView | null;
}

const props = defineProps<{
  modelValue: boolean;
  scope: AssetScope;
  projectId?: number | null;
  folderId?: string | null;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  uploaded: [asset: AssetView];
}>();

const MAX_PARALLEL = 2;
const transport = createXhrPutTransport();

const entries = ref<QueueEntry[]>([]);
const dragActive = ref(false);
const fileInputRef = ref<HTMLInputElement | null>(null);
const controllers = new Map<string, AbortController>();
let runningCount = 0;
let keySeed = 0;
let previousBodyOverflow: string | null = null;

const TYPE_ICONS: Record<AssetMediaType, Component> = {
  image: IconPhoto,
  video: IconVideo,
  audio: IconMusic,
  text: IconFileText,
};

const activeCount = computed(
  () => entries.value.filter(entry => entry.status === "uploading" || entry.status === "queued").length,
);
const hasActive = computed(() => activeCount.value > 0);
const doneCount = computed(() => entries.value.filter(entry => entry.status === "done").length);
const failedCount = computed(() => entries.value.filter(entry => entry.status === "error").length);

const summaryText = computed(() => {
  if (!entries.value.length) return "尚未选择文件";
  const parts = [`已完成 ${doneCount.value} / ${entries.value.length}`];
  if (failedCount.value) parts.push(`失败 ${failedCount.value}`);
  if (hasActive.value) parts.push(`上传中 ${activeCount.value}`);
  return parts.join(" · ");
});

function entryIcon(type: AssetMediaType): Component {
  return TYPE_ICONS[type] ?? IconFileText;
}

function makeKey(): string {
  keySeed += 1;
  return `asset-upload-${Date.now()}-${keySeed}`;
}

function makeIdempotencyKey(): string {
  const cryptoApi = globalThis.crypto as Crypto | undefined;
  if (cryptoApi && typeof cryptoApi.randomUUID === "function") return cryptoApi.randomUUID();
  return `upload-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
}

function guessMediaType(name: string, declaredType: string): AssetMediaType {
  const mime = inferMimeType(name, declaredType);
  if (mime.startsWith("image/")) return "image";
  if (mime.startsWith("video/")) return "video";
  if (mime.startsWith("audio/")) return "audio";
  return "text";
}

function phaseText(entry: QueueEntry): string {
  if (entry.status === "queued") return "等待上传…";
  if (entry.status === "done") return "已完成";
  if (entry.status === "aborted") return "已取消";
  if (entry.status === "error") return "上传失败";
  switch (entry.phase) {
    case "creating":
      return "准备上传…";
    case "completing":
      return "校验并保存…";
    case "uploading":
      return `上传中 ${entry.progress}%`;
    default:
      return "上传中…";
  }
}

function isAbortError(error: unknown, signal?: AbortSignal): boolean {
  if (signal?.aborted) return true;
  if (!error || typeof error !== "object") return false;
  const name = (error as { name?: string }).name;
  const code = (error as { code?: string }).code;
  return name === "AbortError" || code === "ABORT_ERR" || code === "ERR_CANCELED";
}

function pickFiles(): void {
  fileInputRef.value?.click();
}

function onInputChange(event: Event): void {
  const input = event.target as HTMLInputElement;
  addFiles(Array.from(input.files ?? []));
  input.value = "";
}

function onDragLeave(event: DragEvent): void {
  const related = event.relatedTarget as Node | null;
  const current = event.currentTarget as HTMLElement | null;
  if (related && current && current.contains(related)) return;
  dragActive.value = false;
}

function onDrop(event: DragEvent): void {
  dragActive.value = false;
  const files = Array.from(event.dataTransfer?.files ?? []);
  addFiles(files);
}

function addFiles(files: File[]): void {
  if (!files.length) return;
  for (const file of files) {
    const entry: QueueEntry = {
      key: makeKey(),
      file,
      name: file.name,
      size: file.size,
      mediaType: guessMediaType(file.name, file.type),
      idempotencyKey: makeIdempotencyKey(),
      status: "queued",
      phase: "creating",
      progress: 0,
      message: "",
      asset: null,
    };
    entries.value.push(entry);
  }
  pump();
}

function pump(): void {
  for (const entry of entries.value) {
    if (runningCount >= MAX_PARALLEL) break;
    if (entry.status === "queued") {
      runningCount += 1;
      void startEntry(entry);
    }
  }
}

async function startEntry(entry: QueueEntry): Promise<void> {
  const controller = new AbortController();
  controllers.set(entry.key, controller);
  entry.status = "uploading";
  entry.phase = "creating";
  entry.progress = 0;
  entry.message = "";
  try {
    const asset = await uploadAsset(assetUploadApi, transport, {
      file: entry.file,
      scope: props.scope,
      projectId: props.projectId ?? null,
      folderId: props.folderId ?? null,
      idempotencyKey: entry.idempotencyKey,
      concurrency: 3,
      signal: controller.signal,
      onProgress: (progress: UploadProgress) => {
        if (controller.signal.aborted) return;
        if (entry.status !== "uploading") return;
        entry.phase = progress.phase;
        entry.progress = progress.phase === "done" ? 100 : progress.percent;
      },
    });
    entry.status = "done";
    entry.phase = "done";
    entry.progress = 100;
    entry.message = "";
    entry.asset = asset;
    emit("uploaded", asset);
  } catch (error) {
    if (isAbortError(error, controller.signal)) {
      entry.status = "aborted";
      entry.phase = "aborted";
      entry.message = "已取消上传";
    } else {
      entry.status = "error";
      entry.message = describeAssetError(error, "上传失败，请重试");
    }
  } finally {
    controllers.delete(entry.key);
    runningCount = Math.max(0, runningCount - 1);
    pump();
  }
}

function cancelEntry(entry: QueueEntry): void {
  if (entry.status === "uploading") {
    controllers.get(entry.key)?.abort();
    return;
  }
  if (entry.status === "queued") {
    entry.status = "aborted";
    entry.phase = "aborted";
    entry.message = "已取消上传";
  }
}

function retryEntry(entry: QueueEntry): void {
  if (entry.status !== "error") return;
  entry.status = "queued";
  entry.phase = "creating";
  entry.progress = 0;
  entry.message = "";
  pump();
}

function removeEntry(entry: QueueEntry): void {
  if (entry.status === "uploading" || entry.status === "queued") return;
  const index = entries.value.findIndex(item => item.key === entry.key);
  if (index >= 0) entries.value.splice(index, 1);
}

function close(): void {
  if (hasActive.value) {
    ElMessage.warning("仍有文件在上传，请等待完成或取消后再关闭");
    return;
  }
  emit("update:modelValue", false);
}

function cancelAll(): void {
  for (const controller of controllers.values()) controller.abort();
  for (const entry of entries.value) {
    if (entry.status === "queued") {
      entry.status = "aborted";
      entry.phase = "aborted";
      entry.message = "已取消上传";
    }
  }
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key === "Escape" && props.modelValue) {
    event.preventDefault();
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
      if (!entries.value.some(entry => entry.status === "uploading" || entry.status === "queued")) {
        entries.value = [];
      }
      dragActive.value = false;
      lockBody();
    } else {
      unlockBody();
      cancelAll();
      entries.value = [];
    }
  },
);

onMounted(() => {
  window.addEventListener("keydown", onKeydown);
  if (props.modelValue) lockBody();
});

onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown);
  cancelAll();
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
  background: rgba(6, 8, 14, 0.52);
  backdrop-filter: blur(6px);
  -webkit-backdrop-filter: blur(6px);
}

.assetModal {
  display: flex;
  flex-direction: column;
  width: min(640px, 100%);
  max-height: min(86vh, 760px);
  overflow: hidden;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  color: var(--tf-text);
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    inset 0 0 0 1px var(--tf-specular-ring),
    0 32px 80px -28px rgba(0, 0, 0, 0.55);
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
    color 150ms ease,
    background-color 150ms ease;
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
  gap: 14px;
}

.uploadDrop {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 26px 18px;
  text-align: center;
  border-radius: var(--tf-r-card, 16px);
  border: 1px dashed color-mix(in srgb, var(--tf-accent) 42%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 6%, var(--tf-glass-inset));
  cursor: pointer;
  transition:
    border-color 160ms ease,
    background-color 160ms ease;
}

.uploadDrop:hover,
.uploadDrop:focus-visible,
.uploadDrop.dragging {
  border-color: color-mix(in srgb, var(--tf-accent) 78%, transparent);
  background: color-mix(in srgb, var(--tf-accent) 12%, var(--tf-glass-inset));
  outline: none;
}

.uploadDropIcon {
  width: 52px;
  height: 52px;
  display: grid;
  place-items: center;
  border-radius: 16px;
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
  border-color: color-mix(in srgb, #e5484d 45%, var(--tf-line));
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
  color: #e5484d;
  word-break: break-word;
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
  background: linear-gradient(90deg, var(--tf-accent), color-mix(in srgb, var(--tf-accent) 62%, #ffffff));
  transition: width 160ms ease;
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
    color 140ms ease,
    background-color 140ms ease,
    border-color 140ms ease;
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
  color: #e5484d;
  border-color: color-mix(in srgb, #e5484d 42%, transparent);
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

@media (prefers-reduced-motion: reduce) {
  .modalClose,
  .uploadDrop,
  .uploadProgressBar,
  .entryAction {
    transition-duration: 0.01ms !important;
  }
}
</style>
