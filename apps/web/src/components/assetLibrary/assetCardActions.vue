<template>
  <div class="assetCardActions" :class="[`surface-${surface}`, { iconOnly }]">
    <div class="assetCardActionGroup">
      <button
        v-if="canAdd"
        type="button"
        class="assetCardAction"
        :aria-label="`加入画布 ${asset.name}`"
        title="加入画布"
        :disabled="busy"
        @click.stop="$emit('add', asset)">
        <icon-plus :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">加入画布</span>
      </button>
      <button
        type="button"
        class="assetCardAction"
        :aria-label="`预览 ${asset.name}`"
        title="预览"
        @click.stop="$emit('preview', asset)">
        <icon-eye :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">预览</span>
      </button>
      <button
        type="button"
        class="assetCardAction"
        :aria-label="`下载原件 ${asset.name}`"
        title="下载原件"
        @click.stop="$emit('download', asset)">
        <icon-download :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">下载</span>
      </button>
      <button
        v-if="asset.capabilities.canEdit"
        type="button"
        class="assetCardAction"
        :aria-label="`移动素材 ${asset.name}`"
        title="移动素材"
        data-testid="asset-card-move"
        :disabled="busy"
        @click.stop="$emit('move', asset)">
        <icon-arrows-move :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">移动</span>
      </button>
      <button
        v-if="canCurate"
        type="button"
        class="assetCardAction"
        :aria-label="`${asset.curated ? '取消精选' : '加入精选'} ${asset.name}`"
        :title="curateLabel"
        :aria-pressed="asset.curated"
        data-testid="asset-card-curate"
        :disabled="busy"
        @click.stop="$emit('curate', asset)">
        <icon-sparkles :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">{{ curateLabel }}</span>
      </button>
    </div>
    <div v-if="showCopyTrigger || canUpdate || canUpdateContent" class="assetCardActionGroup">
      <button
        v-if="showCopyTrigger"
        type="button"
        class="assetCardAction"
        data-testid="asset-copy-trigger"
        :aria-label="`复制 ${asset.name} 到项目`"
        title="复制到项目"
        :disabled="busy"
        @click.stop="$emit('copy', asset)">
        <icon-copy :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">复制到项目</span>
      </button>
      <button
        v-if="canUpdate"
        type="button"
        class="assetCardAction"
        data-testid="asset-update-source-trigger"
        :aria-label="`用原件更新副本 ${asset.name}`"
        title="从原件更新"
        :disabled="busy"
        @click.stop="$emit('updateSource', asset)">
        <icon-refresh :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">从原件更新</span>
      </button>
      <button
        v-if="canUpdateContent"
        type="button"
        class="assetCardAction"
        data-testid="asset-content-update-trigger"
        :aria-label="`更新原件内容 ${asset.name}`"
        title="更新原件内容"
        :disabled="busy"
        @click.stop="$emit('updateContent', asset)">
        <icon-pencil :size="iconSize" aria-hidden="true" />
        <span v-if="!iconOnly">更新内容</span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from "vue";
import {
  IconArrowsMove,
  IconCopy,
  IconDownload,
  IconEye,
  IconPencil,
  IconPlus,
  IconRefresh,
  IconSparkles,
} from "@tabler/icons-vue";
import { canToggleCurated, curationLabel } from "./assetCuration";
import { canUpdateAssetContent } from "./assetContentUpdate";
import type { AssetView } from "./types";

const props = withDefaults(
  defineProps<{
    asset: AssetView;
    busy?: boolean;
    canAdd?: boolean;
    iconOnly?: boolean;
    /** media 用于缩略图遮罩浮层，panel 用于紧凑卡片底部工具栏。 */
    surface?: "media" | "panel";
  }>(),
  {
    busy: false,
    canAdd: false,
    iconOnly: false,
    surface: "media",
  },
);

defineEmits<{
  preview: [asset: AssetView];
  download: [asset: AssetView];
  add: [asset: AssetView];
  move: [asset: AssetView];
  copy: [asset: AssetView];
  updateSource: [asset: AssetView];
  updateContent: [asset: AssetView];
  curate: [asset: AssetView];
}>();

const iconSize = computed(() => (props.iconOnly ? 14 : 15));
const showCopyTrigger = computed(() => {
  if (props.asset.capabilities.canCopyToProject === true) return true;
  return props.asset.scope === "project" && props.asset.capabilities.canEdit === true;
});
const canUpdate = computed(() => props.asset.capabilities.canUpdateFromSource === true && !!props.asset.sourceAssetId);
const canUpdateContent = computed(() => canUpdateAssetContent(props.asset));
const canCurate = computed(() => canToggleCurated(props.asset));
const curateLabel = computed(() => curationLabel(props.asset));
</script>

<style scoped lang="scss">
.assetCardActions {
  display: flex;
  flex-direction: column;
  align-items: center;
  align-content: center;
  gap: 8px;

  .assetCardActionGroup {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: center;
    gap: 6px;
    max-width: 100%;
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
      background-color var(--tf-dur-fast) var(--tf-ease-standard),
      border-color var(--tf-dur-fast) var(--tf-ease-standard),
      color var(--tf-dur-fast) var(--tf-ease-standard),
      transform var(--tf-dur-fast) var(--tf-ease-standard),
      opacity var(--tf-dur-fast) var(--tf-ease-standard);

    &:hover {
      background: var(--tf-media-chip-strong);
      transform: translateY(-1px);
    }

    &:disabled {
      opacity: 0.55;
      cursor: progress;
      transform: none;
    }

    &:focus-visible {
      outline: 2px solid var(--tf-accent);
      outline-offset: 2px;
    }
  }

  &.surface-panel {
    .assetCardActionGroup {
      justify-content: flex-start;
    }

    .assetCardAction {
      border-color: var(--tf-line);
      background: var(--tf-glass-inset);
      color: var(--tf-text-2);
      backdrop-filter: none;
      -webkit-backdrop-filter: none;

      &:hover {
        border-color: color-mix(in srgb, var(--tf-accent) 42%, var(--tf-line));
        background: var(--tf-glass-pill-active);
        color: var(--tf-text);
      }
    }
  }

  &.iconOnly {
    flex-direction: row;
    flex-wrap: wrap;
    align-items: center;
    gap: 4px;

    .assetCardActionGroup {
      gap: 4px;
    }

    .assetCardAction {
      width: 24px;
      height: 24px;
      padding: 0;
      justify-content: center;
      border-radius: 8px;
    }
  }
}

@container (max-width: 260px) {
  .assetCardActions.surface-media {
    gap: 4px;
    padding: 8px;

    .assetCardActionGroup {
      gap: 4px;
    }

    .assetCardAction {
      width: 26px;
      height: 26px;
      padding: 0;
      justify-content: center;
      border-radius: 8px;
      backdrop-filter: none;
      -webkit-backdrop-filter: none;

      span {
        display: none;
      }
    }
  }
}

@media (prefers-reduced-motion: reduce) {
  .assetCardActions .assetCardAction {
    transition-duration: 0.01ms !important;

    &:hover {
      transform: none;
    }
  }
}
</style>
