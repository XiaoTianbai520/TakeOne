<template>
  <Teleport to="body">
    <div v-if="modelValue && asset" class="cuMask assetModalScrim" @mousedown.self="requestClose">
      <section
        class="cuModal assetModalPanel"
        role="dialog"
        aria-modal="true"
        aria-labelledby="assetContentUpdateTitle"
        data-testid="asset-content-update-dialog">
        <header class="cuHeader">
          <div class="cuHeading">
            <h2 id="assetContentUpdateTitle" class="cuTitle">更新原件内容</h2>
            <p class="cuSubtitle">用新文件替换原件内容并保留素材 ID；已有项目副本不会自动同步。</p>
          </div>
          <button
            type="button"
            class="cuClose"
            aria-label="关闭内容更新窗口"
            data-testid="asset-content-update-close"
            :disabled="submitting"
            @click="requestClose">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="cuBody">
          <p class="cuCurrent" data-testid="asset-content-update-current">{{ summary.currentLine }}</p>
          <div class="cuFacts">
            <p>{{ summary.versionLine }}</p>
            <p>{{ summary.copyLine }}</p>
            <p class="cuGuard">
              <IconAlertCircle :size="14" aria-hidden="true" />
              <span>{{ summary.guardLine }}</span>
            </p>
          </div>

          <div class="cuFileField">
            <span class="cuLabel">替换文件（仅支持与原件相同类型与扩展名：{{ acceptLabel }}）</span>
            <div class="cuPicker">
              <button
                type="button"
                class="cuPickButton"
                data-testid="asset-content-update-pick"
                :disabled="submitting"
                @click="pickFile">
                <IconCloudUpload :size="15" aria-hidden="true" />
                选择文件
              </button>
              <span
                v-if="selectedFile"
                class="cuFileName"
                data-testid="asset-content-update-selected"
                :title="selectedFile.name">
                {{ selectedFile.name }} · {{ formatBytes(selectedFile.size) }}
              </span>
              <span v-else class="cuHint">尚未选择替换文件</span>
              <input
                ref="fileInputRef"
                class="cuFileInput"
                type="file"
                :accept="accept"
                data-testid="asset-content-update-file"
                tabindex="-1"
                aria-hidden="true"
                :disabled="submitting"
                @change="onFileChange" />
            </div>
            <p v-if="fileError" class="cuError" role="alert" data-testid="asset-content-update-file-error">
              {{ fileError }}
            </p>
          </div>

          <p v-if="statusText" class="cuStatus" role="status" data-testid="asset-content-update-status">
            <IconLoader2 :size="14" class="cuSpin" aria-hidden="true" />
            {{ statusText }}
          </p>
          <div
            v-if="progressPercent !== null"
            class="cuProgress"
            role="progressbar"
            aria-label="原件内容上传进度"
            aria-valuemin="0"
            aria-valuemax="100"
            :aria-valuenow="progressPercent">
            <span class="cuProgressBar" :style="{ width: `${progressPercent}%` }" />
          </div>

          <p v-if="error" class="cuError" role="alert" data-testid="asset-content-update-error">{{ error }}</p>
        </div>

        <footer class="cuFooter">
          <button
            type="button"
            class="cuCancel"
            data-testid="asset-content-update-cancel"
            :disabled="submitting"
            @click="requestClose">
            取消
          </button>
          <liquidButton
            variant="primary"
            shape="pill"
            data-testid="asset-content-update-confirm"
            :loading="submitting"
            :disabled="!canConfirm"
            @click="confirm">
            {{ submitting ? "正在更新…" : "确认更新原件" }}
          </liquidButton>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { IconAlertCircle, IconCloudUpload, IconLoader2, IconX } from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import { assetContentUpdateApi, getAsset } from "./api";
import type { AssetView } from "./types";
import { formatBytes } from "./assetFormat";
import { assetErrorCode } from "./assetErrors";
import {
  buildContentUpdateRequest,
  canUpdateAssetContent,
  contentUpdateAccept,
  contentUpdateErrorAction,
  contentUpdateSummary,
  describeContentUpdateError,
  newContentUpdateKey,
  runContentUpdate,
  validateContentUpdateFile,
  type ContentUpdateProgress,
} from "./assetContentUpdate";
import { createXhrPutTransport } from "./uploadManager";

const props = defineProps<{
  modelValue: boolean;
  asset: AssetView | null;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  updated: [asset: AssetView];
  refreshed: [asset: AssetView];
}>();

const transport = createXhrPutTransport();
const selectedFile = ref<File | null>(null);
const fileError = ref("");
const error = ref("");
const submitting = ref(false);
const progress = ref<ContentUpdateProgress | null>(null);
const operationKey = ref(newContentUpdateKey());
const fileInputRef = ref<HTMLInputElement | null>(null);
let seq = 0;
let abortController: AbortController | null = null;

const summary = computed(() =>
  props.asset
    ? contentUpdateSummary(props.asset)
    : { currentLine: "", versionLine: "", copyLine: "", guardLine: "" },
);
const accept = computed(() => contentUpdateAccept(props.asset));
const acceptLabel = computed(() => accept.value.replaceAll(",", " / "));
const canConfirm = computed(() => {
  const asset = props.asset;
  if (!asset || !selectedFile.value || fileError.value || submitting.value) return false;
  if (!canUpdateAssetContent(asset)) return false;
  return !!buildContentUpdateRequest(asset, selectedFile.value, operationKey.value);
});
const progressPercent = computed(() => {
  const current = progress.value;
  if (!current || current.phase === "creating" || current.phase === "done") return null;
  return current.percent;
});
const statusText = computed(() => {
  if (!submitting.value) return "";
  const phase = progress.value?.phase ?? "creating";
  if (phase === "uploading") return `正在上传新内容 ${progress.value?.percent ?? 0}%…`;
  if (phase === "completing") return "正在校验内容并切换新版本…";
  return "正在创建更新会话…";
});

function resetState(): void {
  seq += 1;
  abortController?.abort();
  abortController = null;
  selectedFile.value = null;
  fileError.value = "";
  error.value = "";
  submitting.value = false;
  progress.value = null;
  operationKey.value = newContentUpdateKey();
  if (fileInputRef.value) fileInputRef.value.value = "";
}

function isCanceledError(value: unknown): boolean {
  const errorLike = value as { name?: unknown; code?: unknown } | null;
  return (
    !!errorLike &&
    (errorLike.name === "AbortError" || errorLike.name === "CanceledError" || errorLike.code === "ERR_CANCELED")
  );
}

function requestClose(): void {
  if (submitting.value) return;
  seq += 1;
  emit("update:modelValue", false);
}

function pickFile(): void {
  if (submitting.value) return;
  fileInputRef.value?.click();
}

function applyFile(file: File | null): void {
  const asset = props.asset;
  selectedFile.value = file;
  fileError.value = "";
  error.value = "";
  progress.value = null;
  if (!file || !asset) return;
  const check = validateContentUpdateFile(asset, file);
  if (!check.ok) fileError.value = check.error;
}

function onFileChange(event: Event): void {
  const input = event.target as HTMLInputElement | null;
  applyFile(input?.files?.[0] ?? null);
}

async function confirm(): Promise<void> {
  const asset = props.asset;
  const file = selectedFile.value;
  if (!asset || !file || submitting.value) return;
  if (!canUpdateAssetContent(asset)) {
    error.value = "当前素材不支持直接更新原件内容";
    return;
  }
  const check = validateContentUpdateFile(asset, file);
  if (!check.ok) {
    fileError.value = check.error;
    return;
  }
  if (!buildContentUpdateRequest(asset, file, operationKey.value)) return;
  submitting.value = true;
  error.value = "";
  progress.value = null;
  const mySeq = seq;
  abortController?.abort();
  const controller = new AbortController();
  abortController = controller;
  try {
    const updated = await runContentUpdate(assetContentUpdateApi, transport, {
      asset,
      file,
      idempotencyKey: operationKey.value,
      signal: controller.signal,
      onProgress: next => {
        if (mySeq === seq) progress.value = next;
      },
    });
    if (mySeq !== seq || props.asset?.id !== asset.id) return;
    emit("updated", updated);
    ElMessage.success("已更新原件内容");
    emit("update:modelValue", false);
  } catch (failure) {
    if (mySeq !== seq || isCanceledError(failure)) return;
    error.value = describeContentUpdateError(failure, "更新原件内容失败，原件保持不变，请重试");
    const action = contentUpdateErrorAction(assetErrorCode(failure));
    if (action === "renew") operationKey.value = newContentUpdateKey();
    if (action === "reload-asset") {
      operationKey.value = newContentUpdateKey();
      try {
        const latest = await getAsset(asset.id);
        if (mySeq !== seq) return;
        emit("refreshed", latest);
      } catch {
        // 刷新失败时保留错误提示，用户可关闭后重试。
      }
    }
  } finally {
    if (mySeq === seq) submitting.value = false;
    if (abortController === controller) abortController = null;
  }
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key !== "Escape" || !props.modelValue) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  if (submitting.value) return;
  requestClose();
}

watch(
  () => [props.modelValue, props.asset?.id] as const,
  ([visible]) => {
    if (visible) resetState();
  },
  { immediate: true },
);

onMounted(() => window.addEventListener("keydown", onKeydown, true));
onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown, true);
  seq += 1;
  abortController?.abort();
  abortController = null;
});
</script>

<style scoped lang="scss">
.cuMask {
  position: fixed;
  inset: 0;
  z-index: 3400;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px;
  .cuModal {
    display: flex;
    flex-direction: column;
    width: min(600px, 100%);
    max-height: calc(100vh - 64px);
    overflow: hidden;
    border-radius: var(--tf-r-card, 20px);
    border: 1px solid var(--tf-line);
    background: var(--tf-glass-elevated, var(--tf-glass-card));
    color: var(--tf-text);
    backdrop-filter: blur(28px) saturate(1.2);
    -webkit-backdrop-filter: blur(28px) saturate(1.2);

    .cuHeader {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 16px;
      padding: 20px 22px 12px;

      .cuHeading {
        display: flex;
        flex-direction: column;
        gap: 5px;
        min-width: 0;

        .cuTitle {
          margin: 0;
          font-size: 17px;
          font-weight: 600;
          letter-spacing: -0.01em;
          color: var(--tf-text);
        }

        .cuSubtitle {
          margin: 0;
          font-size: 12.5px;
          line-height: 1.55;
          color: var(--tf-text-2);
        }
      }

      .cuClose {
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

        &:hover:not(:disabled) {
          color: var(--tf-text);
          background: var(--tf-glass-card);
        }

        &:disabled {
          opacity: 0.45;
          cursor: not-allowed;
        }
      }
    }

    .cuBody {
      display: flex;
      flex-direction: column;
      gap: 12px;
      padding: 4px 22px 16px;
      overflow-y: auto;
      min-height: 0;

      .cuCurrent {
        margin: 0;
        padding: 9px 12px;
        border-radius: var(--tf-r-control, 12px);
        border: 1px solid var(--tf-line);
        background: var(--tf-glass-inset);
        font-size: 13px;
        font-weight: 500;
        color: var(--tf-text);
        overflow-wrap: anywhere;
      }

      .cuFacts {
        display: flex;
        flex-direction: column;
        gap: 6px;
        font-size: 12.5px;
        line-height: 1.55;
        color: var(--tf-text-2);

        p {
          margin: 0;
        }

        .cuGuard {
          display: flex;
          align-items: flex-start;
          gap: 6px;
          padding: 8px 10px;
          border-radius: 10px;
          border: 1px solid color-mix(in srgb, var(--tf-accent) 28%, var(--tf-line));
          background: var(--tf-accent-soft);
          color: var(--tf-text-2);

          svg {
            flex: none;
            margin-top: 2px;
            color: var(--tf-accent);
          }
        }
      }

      .cuFileField {
        display: flex;
        flex-direction: column;
        gap: 8px;

        .cuLabel {
          font-size: 12.5px;
          color: var(--tf-text-2);
        }

        .cuPicker {
          position: relative;
          display: flex;
          align-items: center;
          gap: 10px;
          min-height: 48px;
          padding: 8px 12px;
          border-radius: var(--tf-r-control, 12px);
          border: 1px dashed var(--tf-line-strong);
          background: var(--tf-glass-inset);

          .cuPickButton {
            flex: none;
            display: inline-flex;
            align-items: center;
            gap: 6px;
            height: 32px;
            padding: 0 12px;
            border-radius: 999px;
            border: 1px solid color-mix(in srgb, var(--tf-accent) 40%, transparent);
            background: var(--tf-accent-soft);
            color: var(--tf-accent);
            font-size: 12.5px;
            font-weight: 500;
            cursor: pointer;
            transition: background-color var(--tf-dur-fast) var(--tf-ease-standard);

            &:hover:not(:disabled) {
              background: color-mix(in srgb, var(--tf-accent) 22%, transparent);
            }

            &:disabled {
              opacity: 0.5;
              cursor: not-allowed;
            }
          }

          .cuFileName {
            min-width: 0;
            overflow: hidden;
            text-overflow: ellipsis;
            white-space: nowrap;
            font-size: 12.5px;
            color: var(--tf-text);
          }

          .cuHint {
            font-size: 12.5px;
            color: var(--tf-text-3);
          }

          .cuFileInput {
            position: absolute;
            width: 1px;
            height: 1px;
            opacity: 0;
            pointer-events: none;
          }
        }
      }

      .cuStatus {
        display: inline-flex;
        align-items: center;
        gap: 7px;
        margin: 0;
        font-size: 12.5px;
        color: var(--tf-text-2);

        .cuSpin {
          animation: cuSpin 1s linear infinite;
        }
      }

      .cuProgress {
        height: 6px;
        overflow: hidden;
        border-radius: 999px;
        background: var(--tf-glass-inset);
        border: 1px solid var(--tf-line);

        .cuProgressBar {
          display: block;
          height: 100%;
          border-radius: inherit;
          background: var(--tf-accent);
          transition: width var(--tf-dur-fast) var(--tf-ease-standard);
        }
      }

      .cuError {
        margin: 0;
        font-size: 12.5px;
        line-height: 1.5;
        color: var(--tf-danger);
        word-break: break-word;
      }
    }

    .cuFooter {
      display: flex;
      align-items: center;
      justify-content: flex-end;
      gap: 8px;
      padding: 14px 22px 18px;
      border-top: 1px solid var(--tf-line);

      .cuCancel {
        height: 32px;
        padding: 0 14px;
        border-radius: 999px;
        border: 1px solid var(--tf-line);
        background: var(--tf-glass-inset);
        color: var(--tf-text-2);
        font-size: 12.5px;
        cursor: pointer;
        transition:
          color var(--tf-dur-fast) var(--tf-ease-standard),
          background-color var(--tf-dur-fast) var(--tf-ease-standard);

        &:hover:not(:disabled) {
          color: var(--tf-text);
          background: var(--tf-glass-card);
        }

        &:disabled {
          opacity: 0.5;
          cursor: not-allowed;
        }
      }
    }

    @media (prefers-reduced-motion: reduce) {
      .cuClose,
      .cuPickButton,
      .cuCancel,
      .cuProgressBar {
        transition-duration: 0.01ms !important;
      }

      .cuSpin {
        animation-duration: 0.01ms !important;
      }
    }
  }
}

@keyframes cuSpin {
  to {
    transform: rotate(360deg);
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
