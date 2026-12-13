<template>
  <el-dialog v-model="visible" class="assetDrawer" width="536px" title="资产详情" top="0" appendToBody :closeOnClickModal="!saving" @closed="emit('close')">
    <div class="detailBody">
      <div class="stage">
        <span v-if="mediaFailed">无法预览此媒体</span>
        <el-image v-else-if="item.mediaType === 'image'" :src="source" :alt="displayName(item.name)" fit="contain"
          :previewSrcList="[source]" previewTeleported @error="mediaFailed = true" />
        <video v-else-if="item.mediaType === 'video'" :src="source" controls preload="metadata" @error="mediaFailed = true" />
        <audio v-else :src="source" controls preload="metadata" @error="mediaFailed = true" />
      </div>
      <template v-if="!item.deletedAt">
        <input v-if="editing" ref="nameInput" v-model="name" class="editName" aria-label="资产名称" maxlength="160"
          @blur="saveName" @keydown.enter="nameInput?.blur()" @keydown.esc.stop="editing = false" />
        <button v-else class="name" :disabled="saving || loading" @click="editName">{{ displayName(item.name) }} <icon-pencil :size="16" /></button>
      </template>
      <h3 v-else>{{ displayName(item.name) }}</h3>
      <p class="location"><icon-folder :size="16" />{{ folderTrail(folders, item.folderId) }}</p>
      <el-select v-if="!item.deletedAt" :modelValue="item.tags.map(tag => tag.id)" multiple filterable
        placeholder="添加标签" aria-label="资产标签" :disabled="loading || saving || !tags.length" @change="saveTags">
        <el-option v-for="tag in tags" :key="tag.id" :value="tag.id" :label="tag.name" />
      </el-select>
      <p v-else>{{ item.tags.map(tag => tag.name).join(" · ") }}</p>
      <section>
        <h3>基本信息</h3>
        <dl>
          <dt>格式</dt><dd>{{ item.extension.toUpperCase() }}</dd>
          <dt>文件大小</dt><dd>{{ fileSize(item.byteSize) }}</dd>
          <template v-if="item.mediaType !== 'audio'"><dt>分辨率</dt><dd>{{ item.width && item.height ? resolution(item) : "—" }}</dd></template>
          <template v-if="item.mediaType !== 'image'"><dt>时长</dt><dd>{{ duration(item.durationMs) }}</dd></template>
          <template v-if="meta.ratio"><dt>画幅</dt><dd>{{ meta.ratio }}</dd></template>
          <dt>创建人</dt><dd>{{ item.createdByName || "—" }}</dd>
          <dt>创建时间</dt><dd>{{ dateText(item.createdAt) }}</dd>
        </dl>
      </section>
      <section v-if="Object.keys(meta).length || item.sourceNodeId || item.sourceCanvasId">
        <h3>AI 生成信息</h3>
        <dl>
          <template v-if="meta.modelId"><dt>模型</dt><dd>{{ meta.modelId }}</dd></template>
          <template v-if="meta.providerId"><dt>供应商</dt><dd>{{ meta.providerId }}</dd></template>
          <template v-if="meta.resolution"><dt>生成尺寸</dt><dd>{{ meta.resolution }}</dd></template>
          <template v-if="meta.duration"><dt>生成时长</dt><dd>{{ meta.duration }}</dd></template>
          <template v-if="item.sourceCanvasId"><dt>来源画布</dt><dd>{{ item.sourceCanvasId }}</dd></template>
          <template v-if="item.sourceNodeId"><dt>来源节点</dt><dd><button v-if="item.scope === 'project' && item.sourceCanvasId" @click="emit('locate', item.sourceCanvasId, item.sourceNodeId)">定位来源画布节点</button><template v-else>{{ item.sourceNodeId }}</template></dd></template>
          <template v-if="meta.batchId"><dt>生成批次</dt><dd>{{ meta.batchId }}</dd></template>
          <template v-if="meta.sourceTaskId"><dt>生成任务</dt><dd>{{ meta.sourceTaskId }}</dd></template>
          <template v-if="meta.sourceVideoAssetId"><dt>来源视频</dt><dd>{{ meta.sourceVideoAssetId }}</dd></template>
        </dl>
        <div v-if="prompt" class="prompt">
          <div>提示词<button @click="copyPrompt"><icon-copy :size="15" />复制</button></div>
          <p>{{ prompt }}</p>
        </div>
      </section>
    </div>
    <template #footer>
      <div class="detailActions">
        <button v-if="!item.deletedAt" :disabled="saving" @click="emit('remove', item)"><icon-trash :size="17" />移入回收站</button>
        <a :href="source" :download="displayName(item.name) + '.' + item.extension"><icon-download :size="16" />下载</a>
        <button v-if="!item.deletedAt" class="transfer" :disabled="saving" :title="'复制后只继承预设标签'" @click="transfer">
          <icon-folder-plus :size="17" />{{ item.scope === "personal" ? "添加到项目" : "收藏到个人库" }}
        </button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { IconCopy, IconDownload, IconFolder, IconFolderPlus, IconPencil, IconTrash } from "@tabler/icons-vue";
import { assetsApi, type AssetFolder, type AssetItemVO, type AssetTag } from "@/lib/assetsApi";
import { writeClipboardText } from "@/lib/clipboard";
import { assetError, dateText, displayName, duration, fileSize, folderTrail, resolution } from "./assetDisplay";

const props = defineProps<{ asset: AssetItemVO; folders: AssetFolder[]; tags: AssetTag[]; targetProjectId?: number }>();
const emit = defineEmits<{ close: []; updated: [item: AssetItemVO]; remove: [item: AssetItemVO]; transferred: [item: AssetItemVO]; chooseProject: [id: string]; locate: [canvasId: string, nodeId: string] }>();
const item = ref(props.asset);
const visible = ref(true);
const loading = ref(true);
const saving = ref(false);
const editing = ref(false);
const mediaFailed = ref(false);
const name = ref("");
const nameInput = ref<HTMLInputElement>();
const source = computed(() => assetsApi.contentUrl(item.value.id));
const meta = computed(() => item.value.generationMeta ?? {});
const prompt = computed(() => typeof meta.value.prompt === "string" ? meta.value.prompt : "");
const canTransfer = computed(() => item.value.scope === "project" || !!props.targetProjectId);
const request = new AbortController();

onMounted(async () => {
  try {
    item.value = await assetsApi.get(props.asset.id, request.signal);
  } catch (error) {
    if (!request.signal.aborted) {
      ElMessage.error(assetError(error));
      visible.value = false;
    }
  } finally { loading.value = false; }
});
onBeforeUnmount(() => request.abort());

async function editName() {
  name.value = displayName(item.value.name);
  editing.value = true;
  await nextTick();
  nameInput.value?.select();
}

function saveName() {
  if (!editing.value) return;
  editing.value = false;
  const value = name.value.trim();
  if (!value) return ElMessage.warning("名称不能为空");
  if (value !== displayName(item.value.name)) void update({ name: value });
}

function saveTags(tagIds: string[]) {
  void update({ tagIds });
}

async function update(patch: { name?: string; tagIds?: string[] }) {
  if (saving.value) return;
  saving.value = true;
  try {
    item.value = await assetsApi.update(item.value.id, patch);
    emit("updated", item.value);
    ElMessage.success("修改已保存");
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { saving.value = false; }
}

async function transfer() {
  if (saving.value) return;
  if (!canTransfer.value) return emit("chooseProject", item.value.id);
  saving.value = true;
  try {
    const copy = await assetsApi.transfer(item.value.id, item.value.scope === "project"
      ? { targetScope: "personal" } : { targetScope: "project", targetProjectId: props.targetProjectId! });
    emit("transferred", copy);
    ElMessage.success("已复制到目标库，仅继承预设标签");
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { saving.value = false; }
}

async function copyPrompt() {
  try {
    await writeClipboardText(prompt.value);
    ElMessage.success("提示词已复制");
  } catch { ElMessage.error("复制失败，请手动复制"); }
}
</script>

<style lang="scss">
.el-dialog.assetDrawer {
  display: flex;
  flex-direction: column;
  margin: 0 0 0 auto;
  padding: 0;
  height: 100dvh;
  border-left: 1px solid var(--tf-line-strong);
  border-radius: 0;
  background: var(--tf-panel);
  color: var(--tf-text);
  animation: drawerEnter 200ms ease;
  .el-dialog__header {
    padding: 20px 24px;
    border-bottom: 1px solid var(--tf-line);
    .el-dialog__title { font-size: 17px; font-weight: 600; }
    .el-dialog__headerbtn { top: 8px; right: 8px; }
  }
  .el-dialog__body { min-height: 0; flex: 1; overflow: auto; }
  button:not([class^="el-"]), a {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 0;
    border: 0;
    font-size: 13px;
    background: transparent;
    color: var(--tf-message-text);
    cursor: pointer;
    &:disabled { opacity: .5; cursor: not-allowed; }
    &:hover:not(:disabled) { color: var(--tf-accent); }
    &:focus-visible { outline: 2px solid var(--tf-accent); }
  }
  .detailBody {
    padding: 20px 24px;
    font-size: 13px;
    overflow-wrap: anywhere;
    .stage {
      display: grid;
      place-items: center;
      width: 100%;
      aspect-ratio: 16/9;
      border-radius: 10px;
      overflow: hidden;
      margin-bottom: 18px;
      background: var(--tf-inset);
      .el-image, video { width: 100%; height: 100%; max-height: 275px; object-fit: contain; }
    }
    .name, .editName { min-height: 32px; font-size: 17px; font-weight: 600; color: var(--tf-text); text-align: left; }
    .editName { width: 100%; background: var(--tf-inset); border: 1px solid var(--tf-accent); border-radius: 8px; }
    .location { display: flex; align-items: center; gap: 8px; color: var(--tf-text-2); }
    h3 { margin: 0 0 18px; font-weight: 600; font-size: 15px; color: var(--tf-text); }
    section {
      border-top: 1px solid var(--tf-line);
      margin-top: 20px;
      padding-top: 20px;
      dl {
        display: grid;
        grid-template-columns: 64px 1fr 64px 1fr;
        gap: 12px 8px;
        dt { color: var(--tf-text-2); }
        dd { margin: 0; }
      }
      .prompt {
        margin-top: 18px;
        padding: 14px 16px;
        border-radius: 9px;
        border: 1px solid var(--tf-line);
        background: var(--tf-inset);
        div { display: flex; justify-content: space-between; color: var(--tf-text-2); }
        p { margin: 12px 0 0; white-space: pre-wrap; line-height: 1.8; }
      }
    }
  }
  .el-dialog__footer { padding: 20px 24px; border-top: 1px solid var(--tf-line); }
  .detailActions {
    display: flex;
    align-items: center;
    gap: 10px;
    button:first-child svg { color: var(--tf-danger); }
    a, .transfer { height: 36px; border: 1px solid var(--tf-line); padding: 0 16px; border-radius: 9px; }
    a { margin-left: auto; text-decoration: none; }
    .transfer { background: var(--tf-cta); color: var(--tf-cta-text); }
  }
}
@keyframes drawerEnter { from { transform: translateX(100%); } }
@media (prefers-reduced-motion: reduce) { .el-dialog.assetDrawer { animation: none; } }
</style>
