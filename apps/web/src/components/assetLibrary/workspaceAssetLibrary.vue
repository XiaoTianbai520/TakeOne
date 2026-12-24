<template>
  <div class="workspaceAssetLibrary">
    <!-- 工作台素材库紧凑双层顶栏：第一行作用域切换与操作，第二行完整归属提示防截断。 -->
    <header class="scopeBar">
      <div class="scopeTopRow">
        <div class="scopeSwitchRow">
          <springSegmented
            v-if="scopeOptions.length > 1"
            class="scopeSwitch"
            :modelValue="activeScope"
            :options="scopeOptions"
            :iconSize="13"
            ariaLabel="素材库作用域"
            @update:modelValue="onScopeChange" />
          <span v-else class="scopeSingle">
            <IconUser :size="13" aria-hidden="true" />
            个人
          </span>
        </div>
        <div class="scopeActions">
          <button
            type="button"
            class="scopeIconBtn"
            aria-label="上传素材"
            title="上传素材"
            data-testid="asset-upload-trigger"
            :disabled="!canUpload"
            @click="openUpload">
            <IconCloudUpload :size="15" aria-hidden="true" />
          </button>
          <button
            type="button"
            class="scopeIconBtn"
            aria-label="展开完整管理"
            title="展开完整管理"
            data-testid="asset-expand-full"
            @click="fullModalOpen = true">
            <IconArrowsMaximize :size="15" aria-hidden="true" />
          </button>
          <button
            type="button"
            class="scopeIconBtn"
            aria-label="关闭素材库"
            title="收起素材库 (Esc)"
            @click="emit('close')">
            <IconX :size="15" aria-hidden="true" />
          </button>
        </div>
      </div>
      <p class="scopeOwnership" :class="`scope-${activeScope}`" data-testid="asset-scope-ownership" role="status" :title="ownership">
        <span class="ownershipDot" aria-hidden="true"></span>
        <span class="ownershipText">{{ ownership }}</span>
      </p>
    </header>

    <div class="workspaceAssetScroll">
      <assetLibraryView
        ref="viewRef"
        :key="viewKey"
        class="workspaceAssetView"
        mode="compact"
        :scope="activeScope"
        :projectId="activeScope === 'project' ? projectId ?? null : null"
        :projectName="projectName ?? null"
        :canUpload="canUpload"
        :canAdd="!!projectId && !!addLibraryAssetToCanvas"
        @add="addToCanvas" />
    </div>

    <!-- 展开完整管理：双栏毛玻璃大窗，与首页个人素材库复用同一套视图组件。 -->
    <Teleport to="body">
      <AnimatePresence>
        <Motion
          v-if="fullModalOpen"
          key="full-asset-scrim"
          class="fullAssetModalScrim assetModalScrim"
          data-floating-managed="true"
          :initial="{ opacity: 0 }"
          :animate="{ opacity: 1 }"
          :exit="{ opacity: 0, transition: { duration: 0.16 } }"
          @pointerdown.self="fullModalOpen = false">
          <Motion
            key="full-asset-panel"
            ref="fullModalPanelRef"
            class="fullAssetModalPanel assetModalPanel"
            role="dialog"
            aria-modal="true"
            aria-label="完整素材库管理"
            tabindex="-1"
            :initial="{ opacity: 0, y: 16, scale: 0.97 }"
            :animate="{ opacity: 1, y: 0, scale: 1 }"
            :exit="{ opacity: 0, y: 10, scale: 0.97, transition: { duration: 0.16 } }"
            :transition="springPanel">
            <div class="fullAssetModalBar">
              <springSegmented
                v-if="scopeOptions.length > 1"
                :modelValue="activeScope"
                :options="scopeOptions"
                :iconSize="13"
                ariaLabel="完整素材库作用域"
                @update:modelValue="onScopeChange" />
              <span class="fullAssetModalOwnership">{{ ownership }}</span>
              <button
                type="button"
                class="scopeIconBtn"
                aria-label="关闭完整管理"
                title="关闭"
                @click="fullModalOpen = false">
                <icon-x :size="16" aria-hidden="true" />
              </button>
            </div>
            <div class="fullAssetModalBody">
              <assetLibraryView
                :key="`full:${viewKey}`"
                mode="full"
                :scope="activeScope"
                :projectId="activeScope === 'project' ? projectId ?? null : null"
                :projectName="projectName ?? null"
                :canUpload="canUpload"
                :canAdd="!!projectId && !!addLibraryAssetToCanvas"
                @add="addToCanvas" />
            </div>
          </Motion>
        </Motion>
      </AnimatePresence>
    </Teleport>

    <!-- 从画布节点保存产物：选择保存到当前项目（成员共享）或个人（仅自己可见）。 -->
    <el-dialog
      v-model="saveVisible"
      title="保存到素材库"
      width="480px"
      alignCenter
      appendToBody
      :closeOnClickModal="false"
      :closeOnPressEscape="!saving"
      :showClose="!saving"
      @opened="focusNameInput"
      @closed="resetSaveDialog">
      <el-form class="saveForm" labelPosition="top" @submit.prevent="saveAsset">
        <el-form-item label="素材名称">
          <el-input
            ref="nameInputRef"
            v-model="assetName"
            aria-label="素材名称"
            placeholder="输入完整文件名"
            :disabled="saving"
            @keydown.enter.prevent="saveAsset" />
        </el-form-item>
        <el-form-item v-if="outputs.length > 1" label="节点输出">
          <el-select v-model="selectedOutput" aria-label="节点输出" :disabled="saving">
            <el-option v-for="(item, index) in outputs" :key="index" :label="item.label" :value="index" />
          </el-select>
        </el-form-item>
        <el-form-item label="保存空间">
          <el-radio-group v-model="saveScope" aria-label="保存空间" :disabled="saving">
            <el-radio v-if="canSaveProject" value="project">当前项目（成员共享）</el-radio>
            <el-radio value="personal">个人素材库（仅自己可见）</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="saveGenerationInfo" label="资产生成参数">
          <div class="saveGenerationMeta" data-testid="asset-save-generation-meta">
            <p v-if="saveGenerationInfo.sourceLabel"><span>来源</span>{{ saveGenerationInfo.sourceLabel }}</p>
            <p v-if="saveGenerationInfo.modelLabel"><span>模型</span>{{ saveGenerationInfo.modelLabel }}</p>
            <p v-if="saveGenerationInfo.workflowLabel"><span>工作流版本</span>{{ saveGenerationInfo.workflowLabel }}</p>
            <p v-if="saveGenerationInfo.outputLabel"><span>输出</span>{{ saveGenerationInfo.outputLabel }}</p>
            <p v-for="param in saveGenerationInfo.params" :key="param.label">
              <span :title="param.label">{{ param.label }}</span>{{ param.value }}
            </p>
          </div>
        </el-form-item>
        <el-form-item v-if="selectedAssetId" label="上游工作流">
          <label class="saveWorkflowOption" data-testid="asset-save-workflow-option">
            <input
              type="checkbox"
              :checked="preserveWorkflow"
              :disabled="saving"
              @change="onWorkflowOptionChange" />
            <span>保留上游工作流</span>
          </label>
          <p class="saveWorkflowHint">{{ SAVE_WORKFLOW_HINT }}</p>
        </el-form-item>
        <el-form-item label="目标文件夹">
          <el-select
            v-model="saveFolderId"
            aria-label="目标文件夹"
            :loading="saveFoldersLoading"
            :disabled="saving"
            placeholder="根目录（不放入文件夹）"
            style="width: 100%">
            <el-option v-for="option in saveFolderOptions" :key="option.id || 'root'" :label="option.label" :value="option.id" />
          </el-select>
        </el-form-item>
        <p v-if="saveFoldersError" class="saveFolderHint" role="alert">{{ saveFoldersError }}</p>
        <p class="saveTargetHint" data-testid="asset-save-target-hint" :title="saveTargetHint">{{ saveTargetHint }}</p>
      </el-form>
      <template #footer>
        <el-button :disabled="saving" @click="saveVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!assetName.trim() || saving" @click="saveAsset">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, inject, nextTick, onBeforeUnmount, ref, watch, type Component } from "vue";
import { ElMessage, type InputInstance } from "element-plus";
import { IconArrowsMaximize, IconCloudUpload, IconFolder, IconUser, IconX } from "@tabler/icons-vue";
import { AnimatePresence, Motion } from "motion-v";
import { springPanel } from "@/components/ui/motionTokens";
import springSegmented, { type SpringSegmentOption } from "@/components/ui/springSegmented.vue";
import { registerFloating } from "@/pages/workspace/floatingLayer";
import useWorkspaceFiles from "@/lib/workspaceFiles";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import { currentUser } from "@/stores/auth";
import type { ProjectRole } from "@/stores/workspace";
import assetLibraryView from "./assetLibraryView.vue";
import { assetScopeKey, assetScopeOptions, assetScopeOwnership } from "./assetScope";
import { suggestSaveFileName, validateSaveFileName, withCompatibleExtension } from "./assetSave";
import { describeAssetError } from "./assetErrors";
import { describeGenerationMeta } from "./assetCuration";
import {
  SAVE_WORKFLOW_HINT,
  buildNodeSaveRequest,
  canSaveToProject,
  defaultNodeSaveScope,
  resolveNodeOutputAssetId,
  type NodeSaveOutput,
} from "./assetNodeSave";
import { assetUploadApi, getAsset, getFolderTree, saveGeneratedAsset } from "./api";
import { folderSelectOptions } from "./assetReuse";
import { createXhrPutTransport, uploadAsset } from "./uploadManager";
import type { AssetScope, AssetView, FolderNode } from "./types";

type AssetSaveOutput = NodeSaveOutput;

const props = defineProps<{
  /** 当前项目 ID；为 null 时仅提供个人素材库。 */
  projectId?: number | null;
  projectName?: string | null;
  /** 当前用户在该项目中的角色；编辑者及以上可上传项目素材。 */
  role?: ProjectRole | null;
  /** 当前项目的工作区目录（用于读取画布节点产物原件）。 */
  directory?: string;
}>();

const emit = defineEmits<{ close: [] }>();
const activeScope = defineModel<AssetScope>("scope", { default: "project" });
if (props.projectId == null && activeScope.value === "project") {
  activeScope.value = "personal";
}
const fullModalOpen = ref(false);
const fullModalPanelRef = ref<{ $el?: HTMLElement } | HTMLElement | null>(null);
const viewRef = ref<InstanceType<typeof assetLibraryView>>();
let unregisterFullModal: (() => void) | undefined;

function closeFullModal(): void {
  fullModalOpen.value = false;
}

watch(fullModalOpen, (open, previous) => {
  unregisterFullModal?.();
  unregisterFullModal = undefined;
  if (open) {
    unregisterFullModal = registerFloating({
      id: "workspaceAssetsFullModal",
      element: () => {
        const target = fullModalPanelRef.value;
        return target instanceof HTMLElement ? target : (target?.$el ?? null);
      },
      onEscape: closeFullModal,
    });
    void nextTick(() => {
      const target = fullModalPanelRef.value;
      const el = target instanceof HTMLElement ? target : target?.$el;
      el?.focus({ preventScroll: true });
    });
  } else if (previous) {
    // 关闭完整管理大窗后同步刷新底层抽屉，并把焦点还给展开按钮。
    viewRef.value?.refresh();
    void nextTick(() => {
      document.querySelector<HTMLElement>('[data-testid="asset-expand-full"]')?.focus({ preventScroll: true });
    });
  }
});

onBeforeUnmount(() => {
  unregisterFullModal?.();
  unregisterFullModal = undefined;
});
function openUpload(): void {
  viewRef.value?.openUpload();
}
// 由工作台注入：先确认个人素材复制为项目副本，再切到画布并生成节点；未提供时只隐藏入口。
const addLibraryAssetToCanvas = inject<((asset: AssetView) => Promise<boolean>) | undefined>("addLibraryAssetToCanvas", undefined);

const scopeIcons: Record<AssetScope, Component> = { personal: IconUser, project: IconFolder };
const scopeOptions = computed<SpringSegmentOption<AssetScope>[]>(() =>
  assetScopeOptions(props.projectId, props.projectName).map(option => ({ ...option, icon: scopeIcons[option.value] })),
);
const viewKey = computed(() =>
  assetScopeKey(activeScope.value, props.projectId ?? null, currentUser.value?.id ?? null),
);
const ownership = computed(() => assetScopeOwnership(activeScope.value, props.projectName, props.projectId ?? null));
const canEditProject = computed(() => {
  const role = props.role;
  if (!role) return true;
  return role === "owner" || role === "manager" || role === "editor";
});
const canUpload = computed(() => activeScope.value === "personal" || canEditProject.value);
const canSaveProject = computed(() => canSaveToProject(props.projectId ?? null, props.role ?? null));

async function addToCanvas(asset: AssetView): Promise<void> {
  if (!addLibraryAssetToCanvas) return;
  await addLibraryAssetToCanvas(asset);
}

function onScopeChange(value: AssetScope): void {
  if (value === activeScope.value) return;
  activeScope.value = value;
}

watch(
  () => props.projectId ?? null,
  (next, previous) => {
    if (next === previous) return;
    // 切换项目或项目关闭：保存对话框与素材视图都不得沿用上一个项目的作用域。
    saveVisible.value = false;
    outputs.value = [];
    activeScope.value = next != null ? "project" : "personal";
  },
);

// ------------------------------------------------------------------ 保存节点产物到素材库

const saveVisible = ref(false);
const saving = ref(false);
const sourceLabel = ref("");
const saveDirectory = ref<string | undefined>();
const outputs = ref<AssetSaveOutput[]>([]);
const selectedOutput = ref(0);
const assetName = ref("");
const nameInputRef = ref<InputInstance>();
const saveScope = ref<AssetScope>("project");
const saveFolderId = ref("");
const saveFoldersLoading = ref(false);
const saveFoldersError = ref("");
const saveFolderTree = ref<FolderNode[]>([]);
const saveFolderOptions = computed(() => folderSelectOptions(saveFolderTree.value));
let saveFoldersRequest = 0;
const preserveWorkflow = ref(false);
const selectedAssetDetail = ref<AssetView | null>(null);
let saveDetailRequest = 0;

/** 读取保存目标空间可选的文件夹；失败时仍可保存到根目录，不阻塞保存。 */
async function loadSaveFolders(): Promise<void> {
  if (!saveVisible.value) return;
  const requestId = ++saveFoldersRequest;
  const targetScope = saveScope.value;
  const targetProject = targetScope === "project" ? props.projectId ?? null : null;
  saveFolderId.value = "";
  saveFolderTree.value = [];
  saveFoldersError.value = "";
  if (targetScope === "project" && targetProject == null) return;
  saveFoldersLoading.value = true;
  try {
    const tree = await getFolderTree(targetScope, targetProject);
    if (requestId !== saveFoldersRequest) return;
    saveFolderTree.value = tree.items;
  } catch (error) {
    if (requestId !== saveFoldersRequest) return;
    saveFolderTree.value = [];
    saveFoldersError.value = describeAssetError(error, "无法加载文件夹，仍可保存到根目录");
  } finally {
    if (requestId === saveFoldersRequest) saveFoldersLoading.value = false;
  }
}

watch([saveVisible, saveScope, () => props.projectId], () => {
  void loadSaveFolders();
});

const mimeByExtension: Record<string, string> = {
  png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", webp: "image/webp", gif: "image/gif", avif: "image/avif",
  bmp: "image/bmp", svg: "image/svg+xml",
  mp4: "video/mp4", webm: "video/webm", mov: "video/quicktime", mkv: "video/x-matroska",
  mp3: "audio/mpeg", wav: "audio/wav", ogg: "audio/ogg", flac: "audio/flac", m4a: "audio/mp4", aac: "audio/aac",
  txt: "text/plain", md: "text/markdown", json: "application/json", csv: "text/csv", html: "text/html",
};

function mimeTypeFor(output: NodeOutput | undefined): string {
  if (!output) return "application/octet-stream";
  if (typeof output.value === "object" && output.value !== null) {
    const media = output.value as { url?: string; mimeType?: string };
    if (media.mimeType) return media.mimeType;
    const extension = (media.url ?? "").split("?")[0]?.split(".").pop()?.toLowerCase() ?? "";
    return mimeByExtension[extension] ?? "application/octet-stream";
  }
  return output.dataType === "STRING" ? "text/plain" : "application/json";
}

const selectedOutputItem = computed(() => outputs.value[selectedOutput.value]);
const selectedMimeType = computed(() => mimeTypeFor(selectedOutputItem.value?.output));
const suggestedName = computed(() => suggestSaveFileName(sourceLabel.value, selectedMimeType.value));
const selectedAssetId = computed(() => resolveNodeOutputAssetId(selectedOutputItem.value ?? {}));
const saveGenerationInfo = computed(() => describeGenerationMeta(selectedAssetDetail.value));

const saveTargetHint = computed(() =>
  saveScope.value === "project"
    ? assetScopeOwnership("project", props.projectName, props.projectId ?? null)
    : assetScopeOwnership("personal", props.projectName, props.projectId ?? null),
);

function focusNameInput(): void {
  void nextTick(() => nameInputRef.value?.focus());
}

function onWorkflowOptionChange(event: Event): void {
  preserveWorkflow.value = (event.target as HTMLInputElement).checked;
}

/** 生成产物保存前读取详情，在弹窗中展示脱敏生成参数与可保留的上游工作流信息。 */
async function loadSelectedAssetDetail(): Promise<void> {
  const requestId = ++saveDetailRequest;
  const assetId = selectedAssetId.value;
  selectedAssetDetail.value = null;
  if (!saveVisible.value || !assetId) return;
  try {
    const detail = await getAsset(assetId);
    if (requestId !== saveDetailRequest || selectedAssetId.value !== assetId) return;
    selectedAssetDetail.value = detail;
  } catch {
    if (requestId === saveDetailRequest) selectedAssetDetail.value = null;
  }
}

function resetSaveDialog(): void {
  if (saving.value) return;
  outputs.value = [];
  sourceLabel.value = "";
  selectedOutput.value = 0;
  assetName.value = "";
  preserveWorkflow.value = false;
  selectedAssetDetail.value = null;
  saveDetailRequest += 1;
  saveFolderId.value = "";
  saveFolderTree.value = [];
  saveFoldersError.value = "";
  saveFoldersRequest += 1;
  saveFoldersLoading.value = false;
}

/** 画布节点「添加到素材库」：打开保存对话框，默认保存到当前浏览空间。 */
function openSave(label: string, items: AssetSaveOutput[]): void {
  if (!items.length) return;
  outputs.value = items;
  sourceLabel.value = label;
  saveDirectory.value = props.directory;
  selectedOutput.value = 0;
  preserveWorkflow.value = false;
  selectedAssetDetail.value = null;
  saveScope.value = defaultNodeSaveScope(activeScope.value, props.projectId ?? null, props.role ?? null);
  assetName.value = suggestSaveFileName(label, mimeTypeFor(items[0]?.output));
  saveVisible.value = true;
  void loadSelectedAssetDetail();
}

watch(selectedOutput, () => {
  if (!saveVisible.value) return;
  assetName.value = suggestedName.value;
  void loadSelectedAssetDetail();
});

async function saveAsset(): Promise<void> {
  if (saving.value) return;
  const item = selectedOutputItem.value;
  if (!item) return;
  const nameCheck = validateSaveFileName(assetName.value);
  if (nameCheck !== true) {
    ElMessage.warning(nameCheck);
    focusNameInput();
    return;
  }
  const targetScope = saveScope.value;
  if (targetScope === "project" && !canSaveProject.value) {
    ElMessage.warning("当前无法保存到项目素材库，请改存到个人素材库");
    return;
  }
  const mimeType = selectedMimeType.value;
  const fileName = withCompatibleExtension(assetName.value, mimeType);
  const request = buildNodeSaveRequest({
    assetId: selectedAssetId.value,
    targetScope,
    targetProjectId: props.projectId ?? null,
    activeProjectId: props.projectId ?? null,
    name: fileName,
    folderId: saveFolderId.value || null,
    preserveWorkflow: preserveWorkflow.value,
  });
  saving.value = true;
  try {
    if (request.kind === "save-generated") {
      await saveGeneratedAsset(request.assetId, request.payload);
    } else {
      const output = item.output;
      const blob: Blob = typeof output.value === "object" && output.value !== null
        ? new Blob([await useWorkspaceFiles(() => saveDirectory.value).read((output.value as { url: string }).url)], { type: mimeType })
        : new Blob([String(output.value)], { type: mimeType });
      const file = new File([blob], fileName, { type: mimeType });
      await uploadAsset(assetUploadApi, createXhrPutTransport(), {
        file,
        scope: targetScope,
        projectId: targetScope === "project" ? props.projectId ?? undefined : undefined,
        folderId: saveFolderId.value || null,
      });
    }
    saveVisible.value = false;
    ElMessage.success(targetScope === "project" ? "已保存到项目素材库" : "已保存到个人素材库");
    await revealSaved(targetScope);
  } catch (error) {
    ElMessage.error(describeAssetError(error, "保存到素材库失败，请重试"));
  } finally {
    saving.value = false;
  }
}

/** 保存后切到目标空间并刷新，让刚保存的素材立即可见。 */
async function revealSaved(target: AssetScope): Promise<void> {
  if (activeScope.value !== target) {
    activeScope.value = target;
    return;
  }
  await nextTick();
  viewRef.value?.refresh();
}

/** 浮窗收起时由工作台调用：关闭素材库内部打开的预览/移动/标签等临时弹层；保存对话框在保存中不中断。 */
function closeTransient(): void {
  fullModalOpen.value = false;
  if (!saving.value) saveVisible.value = false;
  viewRef.value?.closeTransient();
}

defineExpose({ openSave, closeTransient });
</script>

<style scoped lang="scss">
.workspaceAssetLibrary {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  color: var(--tf-text);
}

.scopeBar {
  display: flex;
  flex: 0 0 auto;
  flex-direction: column;
  gap: 7px;
  padding: 9px 10px 8px;
  border-bottom: 1px solid var(--tf-line-soft);
  background: var(--tf-glass-inset);
}

.scopeTopRow {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
}

.scopeSwitchRow {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}

.scopeActions {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex: 0 0 auto;
}

.scopeIconBtn {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: var(--tf-r-chip);
  background: transparent;
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    transform var(--tf-dur-spring) var(--tf-ease-bouncy),
    background-color var(--tf-dur-fast) ease,
    color var(--tf-dur-fast) ease;

  &:hover:not(:disabled) {
    background: var(--tf-glass-pill-active);
    color: var(--tf-text);
    transform: scale(1.06);
  }
  &:active:not(:disabled) { transform: scale(0.94); }
  &:disabled { opacity: 0.4; cursor: not-allowed; }
}

.scopeSingle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-pill);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  font-weight: 500;
}

.scopeOwnership {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  margin: 0;
  padding: 3px 8px;
  border: 1px solid var(--tf-line);
  border-radius: 999px;
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 11px;
  font-weight: 500;
  line-height: 1.4;
}

.ownershipDot {
  flex: 0 0 auto;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--tf-accent);
  box-shadow: 0 0 0 2px var(--tf-accent-soft);
}

.scopeOwnership.scope-personal .ownershipDot {
  background: var(--tf-type-audio);
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--tf-type-audio) 20%, transparent);
}

.ownershipText {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.workspaceAssetScroll {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.workspaceAssetView {
  flex: 1 1 auto;
  min-width: 0;
  min-height: 0;
}

.fullAssetModalScrim {
  position: fixed;
  inset: 0;
  z-index: 1200;
  display: grid;
  place-items: center;
  padding: 24px;
}

.fullAssetModalPanel {
  display: flex;
  flex-direction: column;
  width: min(1180px, calc(100vw - 48px));
  height: min(760px, calc(100dvh - 64px));
  border: 1px solid var(--tf-line-strong);
  border-radius: var(--tf-r-dialog);
  background: var(--tf-glass-elevated);
  backdrop-filter: var(--tf-blur-popover);
  -webkit-backdrop-filter: var(--tf-blur-popover);
  overflow: hidden;
}

.fullAssetModalBar {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  gap: 12px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--tf-line-soft);
  background: var(--tf-glass-inset);
}

.fullAssetModalOwnership {
  flex: 1;
  min-width: 0;
  color: var(--tf-text-2);
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.fullAssetModalBody {
  flex: 1 1 auto;
  min-height: 0;
  padding: 14px 18px 18px;
  overflow-y: auto;
}

.saveTargetHint {
  margin: -4px 0 0;
  padding: 8px 11px;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-control);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12px;
  line-height: 1.5;
  overflow: hidden;
  text-overflow: ellipsis;
}

.saveFolderHint {
  margin: -4px 0 0;
  color: var(--tf-warning);
  font-size: 12px;
  line-height: 1.5;
}

.saveGenerationMeta {
  display: grid;
  gap: 4px;
  width: 100%;
  padding: 8px 11px;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-control);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12px;
  line-height: 1.5;

  p {
    display: flex;
    gap: 8px;
    margin: 0;
    overflow-wrap: anywhere;
  }

  span {
    flex: 0 0 auto;
    color: var(--tf-text-3);
  }
}

.saveWorkflowOption {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: var(--tf-text);
  font-size: 13px;
  line-height: 1.5;
  cursor: pointer;

  input {
    width: 14px;
    height: 14px;
    margin: 0;
    accent-color: var(--tf-accent);
  }
}

.saveWorkflowHint {
  margin: 4px 0 0;
  color: var(--tf-text-3);
  font-size: 12px;
  line-height: 1.5;
}

@media (prefers-reduced-motion: reduce) {
  .workspaceAssetLibrary,
  .scopeIconBtn,
  .scopeOwnership,
  .saveTargetHint {
    transition: none;
    transform: none;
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
