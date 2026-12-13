<template>
  <span class="mentionContent"><template v-for="(part, index) in parts" :key="index"><el-tooltip v-if="part.mention" :content="sourceLabel(part.mention)" :showArrow="false"><button class="mentionTag" type="button" :aria-label="`预览 ${mentionName(part.mention)}`" @click="preview(part.mention.id)"><mentionThumbnail v-if="mentionThumbnailProps(part.mention).thumbnail" class="inlineMentionThumbnail" v-bind="mentionThumbnailProps(part.mention)"><icon-at :size="13" /></mentionThumbnail><icon-at v-else :size="13" /><span class="mentionLabel">{{ mentionName(part.mention) }}</span></button></el-tooltip><template v-else>{{ part.text }}</template></template></span>
  <el-dialog v-model="previewVisible" :title="selected?.label || '提及内容'" width="min(720px, 90vw)" alignCenter appendToBody destroyOnClose>
    <div v-if="selected" class="mentionPreview">
      <p class="mentionSource">{{ sourceLabel(selected) }}</p>
      <p v-if="loading || error || unavailable" :role="error || unavailable ? 'alert' : 'status'">{{ loading ? '正在读取…' : error || unavailable }}</p>
      <img v-else-if="previewUrl && ['IMAGE', 'MASK'].includes(selected.dataType)" :src="previewUrl" :alt="selected.label" @error="error = '无法预览该图片'" />
      <video v-else-if="previewUrl && selected.dataType === 'VIDEO'" :src="previewUrl" controls playsinline preload="metadata" @error="error = '无法预览该视频'" />
      <audio v-else-if="previewUrl && selected.dataType === 'AUDIO'" :src="previewUrl" controls preload="metadata" @error="error = '无法预览该音频'" />
      <p v-else-if="selected.dataType === 'FILE'" class="fileName"><icon-file :size="20" />{{ selected.label }}</p>
      <template v-else>
        <pre>{{ textValue.slice(0, 12000) }}</pre>
        <p v-if="textValue.length > 12000">…（预览已截取，发送保留完整内容）</p>
      </template>
      <el-button v-if="removable" text type="danger" @click="removeSelected">移除此引用</el-button>
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { assetsApi } from "@/lib/assetsApi";
import { useAssetStatus } from "@/lib/canvasMedia";
import { IconAt, IconFile } from "@tabler/icons-vue";
import type { AgentMention } from "./types";
import { mentionName, mentionParts, mentionThumbnailProps } from "./mentionText";
import mentionThumbnail from "./mentionThumbnail.vue";

const props = defineProps<{ content?: string; mentions?: AgentMention[]; removable?: boolean }>();
const emit = defineEmits<{ remove: [id: string] }>();
const parts = computed(() => mentionParts(props.content ?? "", props.mentions));
const previewVisible = ref(false);
const selectedId = ref("");
const selected = computed(() => props.mentions?.find(mention => mention.id === selectedId.value));
const assetId = computed(() => previewVisible.value ? (selected.value?.value as { assetId?: string } | null)?.assetId : undefined);
const status = useAssetStatus(assetId);
const loading = computed(() => !!assetId.value && status.value === "checking");
const previewUrl = computed(() => assetId.value && status.value === "available" ? assetsApi.contentUrl(assetId.value) : "");
const error = ref("");
const unavailable = computed(() => selected.value && ["IMAGE", "MASK", "VIDEO", "AUDIO"].includes(selected.value.dataType) && (!assetId.value || ["deleted", "unavailable"].includes(status.value)) ? "引用资产已移入回收站或无法访问" : "");
const textValue = computed(() => {
  const value = selected.value?.value;
  return typeof value === "string" ? value : JSON.stringify(value, null, 2) ?? "";
});

function sourceLabel(mention: AgentMention) {
  return mention.source.kind === "asset" ? mentionName(mention)
    : `${mention.source.canvasName} / ${mention.source.nodeName} / ${mention.source.outputName}（${mention.source.nodeId}）`;
}

function preview(id: string) {
  selectedId.value = id;
  previewVisible.value = true;
}

function removeSelected() {
  emit("remove", selectedId.value);
  previewVisible.value = false;
}

watch([previewVisible, selected], () => { error.value = ""; });

defineExpose({ preview });
</script>

<style scoped lang="scss">
.mentionContent {
  white-space: pre-wrap;
  overflow-wrap: anywhere;

  .mentionTag {
    display: inline-flex;
    align-items: center;
    gap: 3px;
    max-width: 100%;
    margin: 1px 2px;
    padding: 1px 5px;
    border: none;
    border-radius: var(--el-border-radius-small);
    background: var(--el-color-primary-light-9);
    color: var(--el-color-primary);
    font: inherit;
    text-align: left;
    vertical-align: middle;
    overflow-wrap: anywhere;
    cursor: pointer;

    svg { flex-shrink: 0; }
    .inlineMentionThumbnail { width: 24px; height: 24px; border-radius: 3px; }
    .mentionLabel { min-width: 0; }
  }
}

.mentionPreview {
  .mentionSource { color: var(--el-text-color-secondary); overflow-wrap: anywhere; }
  img, video { display: block; max-width: 100%; max-height: 60vh; margin: auto; }
  audio { width: 100%; }
  pre { max-height: 55vh; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; font: inherit; }
  .fileName { display: flex; align-items: center; gap: 8px; }
}
</style>
