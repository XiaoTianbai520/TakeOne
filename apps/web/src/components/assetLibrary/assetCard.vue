<template>
  <article
    class="assetCard"
    :class="[`assetType-${asset.mediaType}`, `layout-${layout}`, { selected, active }]"
    role="button"
    tabindex="0"
    draggable="true"
    :aria-label="`预览素材 ${asset.name}`"
    @dragstart="onDragStart"
    @click="onCardClick"
    @keydown.enter="onCardKeydown"
    @keydown.space="onCardKeydown">
    <div class="assetCardStage" :style="stageStyle">
      <button
        type="button"
        class="assetCardCheck"
        :class="{ checked: selected }"
        role="checkbox"
        :aria-checked="selected"
        :aria-label="selected ? `取消选择 ${asset.name}` : `选择 ${asset.name}`"
        data-testid="asset-card-select"
        @click.stop="$emit('toggle-select', asset)"
        @keydown.stop>
        <IconCheck v-if="selected" :size="13" stroke="2.4" aria-hidden="true" />
      </button>
      <img
        v-if="isImage && imageSource && !imageFailed"
        class="assetCardImage"
        :src="imageSource"
        :alt="asset.name"
        loading="lazy"
        draggable="false"
        @error="imageFailed = true" />
      <span v-else class="assetCardGlyph" aria-hidden="true">
        <component :is="typeIcon" :size="36" stroke="1.4" />
      </span>

      <span class="assetCardKind">{{ typeLabel }}</span>
      <span v-if="extraLabel" class="assetCardExtra">{{ extraLabel }}</span>

      <button
        v-if="asset.capabilities.canEdit"
        class="assetCardStar"
        :class="{ active: asset.favorite }"
        type="button"
        :aria-label="asset.favorite ? `取消收藏 ${asset.name}` : `收藏 ${asset.name}`"
        :aria-pressed="asset.favorite"
        :disabled="busy"
        @click.stop="$emit('favorite', asset)">
        <component :is="asset.favorite ? IconStarFilled : IconStar" :size="15" />
      </button>

      <div class="assetCardHover">
        <div class="assetCardHoverRow">
          <button
            v-if="canAdd"
            type="button"
            class="assetCardAction"
            :aria-label="`加入画布 ${asset.name}`"
            :disabled="busy"
            @click.stop="$emit('add', asset)">
            <IconPlus :size="15" aria-hidden="true" />
            <span>加入画布</span>
          </button>
          <button
            type="button"
            class="assetCardAction"
            :aria-label="`预览 ${asset.name}`"
            @click.stop="$emit('preview', asset)">
            <IconEye :size="15" aria-hidden="true" />
            <span>预览</span>
          </button>
          <button
            type="button"
            class="assetCardAction"
            :aria-label="`下载原件 ${asset.name}`"
            @click.stop="$emit('download', asset)">
            <IconDownload :size="15" aria-hidden="true" />
            <span>下载</span>
          </button>
          <button
            v-if="asset.capabilities.canEdit"
            type="button"
            class="assetCardAction"
            :aria-label="`移动素材 ${asset.name}`"
            data-testid="asset-card-move"
            :disabled="busy"
            @click.stop="$emit('move', asset)">
            <IconArrowsMove :size="15" aria-hidden="true" />
            <span>移动</span>
          </button>
          <button
            v-if="canCurate"
            type="button"
            class="assetCardAction"
            :aria-label="`${asset.curated ? '取消精选' : '加入精选'} ${asset.name}`"
            :aria-pressed="asset.curated"
            data-testid="asset-card-curate"
            :disabled="busy"
            @click.stop="$emit('curate', asset)">
            <IconSparkles :size="15" aria-hidden="true" />
            <span>{{ curateLabel }}</span>
          </button>
        </div>
        <div v-if="showCopyTrigger || canUpdate || canUpdateContent" class="assetCardHoverRow">
          <button
            v-if="showCopyTrigger"
            type="button"
            class="assetCardAction"
            data-testid="asset-copy-trigger"
            :aria-label="`复制 ${asset.name} 到项目`"
            :disabled="busy"
            @click.stop="$emit('copy', asset)">
            <IconCopy :size="15" aria-hidden="true" />
            <span>复制到项目</span>
          </button>
          <button
            v-if="canUpdate"
            type="button"
            class="assetCardAction"
            data-testid="asset-update-source-trigger"
            :aria-label="`用原件更新副本 ${asset.name}`"
            :disabled="busy"
            @click.stop="$emit('updateSource', asset)">
            <IconRefresh :size="15" aria-hidden="true" />
            <span>从原件更新</span>
          </button>
          <button
            v-if="canUpdateContent"
            type="button"
            class="assetCardAction"
            data-testid="asset-content-update-trigger"
            :aria-label="`更新原件内容 ${asset.name}`"
            :disabled="busy"
            @click.stop="$emit('updateContent', asset)">
            <IconPencil :size="15" aria-hidden="true" />
            <span>更新内容</span>
          </button>
        </div>
      </div>
    </div>

    <div class="assetCardMeta">
      <p class="assetCardName" :title="asset.name">{{ asset.name }}</p>
      <p class="assetCardSub">
        <span>{{ typeLabel }}</span>
        <span class="assetDot" aria-hidden="true">·</span>
        <span>{{ sizeLabel }}</span>
        <span class="assetDot" aria-hidden="true">·</span>
        <span>{{ dateLabel }}</span>
      </p>
      <p
        v-if="provenance"
        class="assetCardProvenance"
        data-testid="asset-copy-provenance"
        :title="provenance.detail">
        <IconCopy :size="12" aria-hidden="true" />
        <span>{{ provenance.short }}</span>
      </p>
      <div v-if="asset.tags.length" class="assetCardTags">
        <span v-for="tag in asset.tags.slice(0, 2)" :key="tag" class="assetCardTag">#{{ tag }}</span>
        <span v-if="asset.tags.length > 2" class="assetCardTagMore">+{{ asset.tags.length - 2 }}</span>
      </div>
    </div>
  </article>
</template>

<script setup lang="ts">
import { computed, ref, watch, type Component } from "vue";
import {
  IconArrowsMove,
  IconCheck,
  IconCopy,
  IconDownload,
  IconEye,
  IconFileText,
  IconMusic,
  IconPencil,
  IconPhoto,
  IconPlus,
  IconRefresh,
  IconSparkles,
  IconStar,
  IconStarFilled,
  IconVideo,
} from "@tabler/icons-vue";
import { assetImageUrl } from "./api";
import { canToggleCurated, curationLabel } from "./assetCuration";
import { copyProvenance } from "./assetCopy";
import { canUpdateAssetContent } from "./assetContentUpdate";
import { writeAssetDragPayload } from "./assetDrag";
import type { AssetView } from "./types";
import type { AssetLayoutMode } from "./assetWorkspace";
import { formatAssetDate, formatBytes, formatDuration, mediaTypeLabel } from "./assetFormat";

const props = withDefaults(
  defineProps<{
    asset: AssetView;
    busy?: boolean;
    layout?: AssetLayoutMode;
    selected?: boolean;
    active?: boolean;
    /** 是否提供「加入画布」入口（工作台画布可用时）。 */
    canAdd?: boolean;
    /** 是否提供「复制到项目」入口（个人素材且当前用户可复制时）。 */
    canCopy?: boolean;
  }>(),
  { busy: false, layout: "grid", selected: false, active: false, canAdd: false, canCopy: false },
);

const emit = defineEmits<{
  preview: [asset: AssetView];
  download: [asset: AssetView];
  favorite: [asset: AssetView];
  add: [asset: AssetView];
  move: [asset: AssetView];
  "toggle-select": [asset: AssetView];
  copy: [asset: AssetView];
  updateSource: [asset: AssetView];
  updateContent: [asset: AssetView];
  curate: [asset: AssetView];
}>();

const imageFailed = ref(false);

function onCardClick(event: MouseEvent): void {
  const target = event.target as HTMLElement | null;
  if (target?.closest(".assetCardCheck, .assetCardAction, .assetCardStar")) return;
  emit("preview", props.asset);
}

function onCardKeydown(event: KeyboardEvent): void {
  // 仅卡片自身聚焦时响应 Enter/Space；勾选框与操作按钮的键盘事件不触发预览。
  if (event.target !== event.currentTarget) return;
  event.preventDefault();
  emit("preview", props.asset);
}

const stageStyle = computed<Record<string, string>>(() => {
  const style: Record<string, string> = {};
  if (props.layout !== "masonry") return style;
  const asset = props.asset;
  const raw = asset.width && asset.height ? asset.width / asset.height : 4 / 3;
  style["--assetThumbAspect"] = String(Math.min(2.1, Math.max(0.62, raw)));
  return style;
});

function onDragStart(event: DragEvent) {
  if (!event.dataTransfer) return;
  event.dataTransfer.effectAllowed = "copy";
  writeAssetDragPayload(event.dataTransfer, {
    id: props.asset.id,
    name: props.asset.name,
    mimeType: props.asset.mimeType,
    mediaType: props.asset.mediaType,
    scope: props.asset.scope === "project" ? "project" : "personal",
    projectId: props.asset.projectId ?? null,
  });
}

watch(
  () => props.asset.id,
  () => {
    imageFailed.value = false;
  },
);

const TYPE_ICONS: Record<string, Component> = {
  image: IconPhoto,
  video: IconVideo,
  audio: IconMusic,
  text: IconFileText,
};

const isImage = computed(() => props.asset.mediaType === "image");
const typeIcon = computed<Component>(() => TYPE_ICONS[props.asset.mediaType] ?? IconFileText);
const typeLabel = computed(() => mediaTypeLabel(props.asset.mediaType));
const sizeLabel = computed(() => formatBytes(props.asset.sizeBytes));
const dateLabel = computed(() => formatAssetDate(props.asset.updatedAt));

const imageSource = computed(() => {
  if (!isImage.value) return "";
  return assetImageUrl(props.asset, "thumbnail");
});

const extraLabel = computed(() => {
  const asset = props.asset;
  if ((asset.mediaType === "video" || asset.mediaType === "audio") && asset.durationMs) {
    return formatDuration(asset.durationMs);
  }
  if (asset.mediaType === "image" && asset.width && asset.height) {
    return `${asset.width}×${asset.height}`;
  }
  return "";
});

/** 服务端能力：个人素材可复制为项目副本；项目素材复制到其他项目由服务端按成员角色裁决。 */
const canCopyToProject = computed(() => props.asset.capabilities.canCopyToProject === true);
/** 复制入口：个人素材走当前工作台项目复制流程；可编辑的项目素材走「复制到项目」目录选择流程。 */
const showCopyTrigger = computed(() => {
  if (props.canCopy) return true;
  if (canCopyToProject.value) return true;
  return props.asset.scope === "project" && props.asset.capabilities.canEdit === true;
});
/** 主动更新入口：副本 + 可读原件 + 可写目标项目（以服务端能力为准；最终授权仍由服务端判定）。 */
const canUpdate = computed(() => props.asset.capabilities.canUpdateFromSource === true && !!props.asset.sourceAssetId);
/** 原件内容更新入口：非副本且可编辑（最终授权与校验仍由服务端判定）。 */
const canUpdateContent = computed(() => canUpdateAssetContent(props.asset));
/** 精选入口以服务端 capabilities.canCurate 为唯一依据（编辑者仅可见本人生成产物的入口）。 */
const canCurate = computed(() => canToggleCurated(props.asset));
const curateLabel = computed(() => curationLabel(props.asset));
/** 副本来源追溯摘要；原件为 null。 */
const provenance = computed(() => copyProvenance(props.asset));
</script>

<style scoped lang="scss">
.assetCard {
  --assetTypeColor: var(--tf-accent);
  --assetTypeSoft: color-mix(in srgb, var(--tf-accent) 16%, transparent);
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
  border-radius: var(--tf-r-card, 18px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  backdrop-filter: var(--tf-blur-card);
  -webkit-backdrop-filter: var(--tf-blur-card);
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    inset 0 0 0 1px var(--tf-specular-ring),
    var(--tf-shadow-card);
  cursor: pointer;
  transition:
    border-color 180ms ease,
    box-shadow 180ms ease,
    transform 180ms ease;
}

.assetCard.assetType-image {
  --assetTypeColor: var(--tf-type-image);
  --assetTypeSoft: color-mix(in srgb, var(--assetTypeColor) 18%, transparent);
}

.assetCard.assetType-video {
  --assetTypeColor: var(--tf-type-video);
  --assetTypeSoft: color-mix(in srgb, var(--assetTypeColor) 18%, transparent);
}

.assetCard.assetType-audio {
  --assetTypeColor: var(--tf-type-audio);
  --assetTypeSoft: color-mix(in srgb, var(--assetTypeColor) 18%, transparent);
}

.assetCard.assetType-text {
  --assetTypeColor: var(--tf-type-text);
  --assetTypeSoft: color-mix(in srgb, var(--assetTypeColor) 18%, transparent);
}

.assetCard:hover,
.assetCard:focus-visible {
  transform: translateY(-2px);
  border-color: color-mix(in srgb, var(--tf-accent) 42%, var(--tf-line));
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    inset 0 0 0 1px var(--tf-specular-ring),
    0 14px 30px -18px color-mix(in srgb, var(--tf-accent) 55%, transparent),
    var(--tf-shadow-card);
}

.assetCard:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--tf-accent) 70%, transparent);
  outline-offset: 2px;
}

.assetCardStage {
  position: relative;
  aspect-ratio: 4 / 3;
  overflow: hidden;
  background:
    radial-gradient(circle at 28% 18%, var(--assetTypeSoft), transparent 58%),
    var(--tf-glass-inset);
  border-bottom: 1px solid var(--tf-line);
}

.assetCardImage {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.assetCardGlyph {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  color: var(--assetTypeColor);
  opacity: 0.92;
}

.assetCardKind,
.assetCardExtra {
  position: absolute;
  bottom: 8px;
  height: 22px;
  padding: 0 8px;
  display: inline-flex;
  align-items: center;
  border-radius: 999px;
  font-size: 11px;
  line-height: 1;
  letter-spacing: 0.02em;
  background: color-mix(in srgb, var(--tf-glass-card) 78%, transparent);
  border: 1px solid var(--tf-line);
  color: var(--tf-text-2);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  pointer-events: none;
}

.assetCardKind {
  left: 8px;
}

.assetCardExtra {
  right: 8px;
  font-variant-numeric: tabular-nums;
}

.assetCardStar {
  position: absolute;
  top: 8px;
  right: 8px;
  width: 28px;
  height: 28px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: color-mix(in srgb, var(--tf-glass-card) 82%, transparent);
  color: var(--tf-text-2);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  cursor: pointer;
  transition:
    color 150ms ease,
    background-color 150ms ease,
    transform 150ms ease,
    opacity 150ms ease;
}

.assetCardStar:hover {
  color: var(--tf-text);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  transform: scale(1.06);
}

.assetCardStar.active {
  color: var(--tf-type-text);
  border-color: color-mix(in srgb, var(--tf-type-text) 45%, transparent);
}

.assetCardStar:disabled {
  opacity: 0.55;
  cursor: progress;
}

.assetCardHover {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  align-content: center;
  /* 操作按钮停靠底部，卡片中心留给单击预览。 */
  justify-content: flex-end;
  gap: 8px;
  padding: 10px;
  background: linear-gradient(to top, color-mix(in srgb, var(--tf-media-bg) 70%, transparent), color-mix(in srgb, var(--tf-media-bg) 22%, transparent) 62%, transparent);
  opacity: 0;
  transition: opacity 180ms ease;
  /* 遮罩本身不拦截点击：卡片中心仍可单击预览，只有悬浮操作按钮可点击。 */
  pointer-events: none;
}

.assetCardHoverRow {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 6px;
  max-width: 100%;
}

.assetCard:hover .assetCardHover,
.assetCard:focus-visible .assetCardHover,
.assetCard:focus-within .assetCardHover {
  opacity: 1;
}

.assetCardAction {
  pointer-events: auto;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 32px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-media-border);
  background: var(--tf-media-chip);
  color: var(--tf-media-text);
  font-size: 11.5px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  transition:
    background-color 150ms ease,
    transform 150ms ease,
    opacity 150ms ease;
}

.assetCardAction:hover {
  background: var(--tf-media-chip-strong);
  transform: translateY(-1px);
}

.assetCardAction:disabled {
  opacity: 0.55;
  cursor: progress;
  transform: none;
}

.assetCardMeta {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 11px 12px 12px;
  min-width: 0;
}

.assetCardName {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--tf-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.assetCardSub {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.assetDot {
  opacity: 0.6;
}

.assetCardProvenance {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  font-size: 11px;
  line-height: 1.5;
  color: color-mix(in srgb, var(--tf-accent) 72%, var(--tf-text-2));
}

.assetCardProvenance span {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.assetCardTags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 2px;
}

.assetCardTag,
.assetCardTagMore {
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 11px;
  line-height: 1.5;
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  border: 1px solid var(--tf-line);
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.assetCardTagMore {
  color: var(--tf-text-3);
}

/* ==================== 多选与当前预览态 ==================== */

.assetCard.selected {
  border-color: color-mix(in srgb, var(--tf-accent) 68%, var(--tf-line));
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    0 0 0 1px color-mix(in srgb, var(--tf-accent) 46%, transparent),
    var(--tf-shadow-card);
}

.assetCard.active {
  border-color: color-mix(in srgb, var(--tf-accent) 52%, var(--tf-line));
}

.assetCardCheck {
  position: absolute;
  top: 8px;
  left: 8px;
  z-index: 2;
  width: 24px;
  height: 24px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0;
  border-radius: 8px;
  border: 1px solid color-mix(in srgb, var(--tf-text) 30%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-glass-card) 82%, transparent);
  color: var(--tf-media-text);
  cursor: pointer;
  opacity: 0;
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  transition:
    opacity 140ms ease,
    background-color 140ms ease,
    border-color 140ms ease;
}

.assetCard:hover .assetCardCheck,
.assetCard:focus-within .assetCardCheck,
.assetCardCheck:focus-visible,
.assetCard.selected .assetCardCheck {
  opacity: 1;
}

.assetCardCheck:hover {
  border-color: color-mix(in srgb, var(--tf-accent) 70%, transparent);
}

.assetCardCheck.checked {
  background: var(--tf-accent);
  border-color: var(--tf-accent);
  color: var(--tf-on-accent);
}

.assetCardCheck:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--tf-accent) 72%, transparent);
  outline-offset: 2px;
}

/* ==================== 瀑布流：按素材固有比例展示 ==================== */

.assetCard.layout-masonry .assetCardStage {
  aspect-ratio: var(--assetThumbAspect, 4 / 3);
}

/* ==================== 列表：横向紧凑行 ==================== */

.assetCard.layout-list {
  flex-direction: row;
  align-items: stretch;
  border-radius: 14px;
}

.assetCard.layout-list:hover,
.assetCard.layout-list:focus-visible {
  transform: none;
}

.assetCard.layout-list .assetCardStage {
  flex: none;
  width: 132px;
  aspect-ratio: auto;
  border-bottom: none;
  border-right: 1px solid var(--tf-line);
}

.assetCard.layout-list .assetCardImage {
  position: absolute;
  inset: 0;
}

.assetCard.layout-list .assetCardMeta {
  flex: 1;
  min-width: 0;
  justify-content: center;
  gap: 4px;
  padding: 10px 14px;
}

.assetCard.layout-list .assetCardName {
  font-size: 13.5px;
}

.assetCard.layout-list .assetCardExtra {
  display: none;
}

.assetCard.layout-list .assetCardAction {
  width: 30px;
  padding: 0;
  justify-content: center;
}

.assetCard.layout-list .assetCardAction span {
  display: none;
}

@media (prefers-reduced-motion: reduce) {
  .assetCard,
  .assetCardStar,
  .assetCardHover,
  .assetCardAction,
  .assetCardCheck {
    transition-duration: 0.01ms !important;
  }

  .assetCard:hover,
  .assetCardAction:hover,
  .assetCardStar:hover {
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
