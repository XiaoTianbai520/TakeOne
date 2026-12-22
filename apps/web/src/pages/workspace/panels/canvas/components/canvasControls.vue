<template>
  <Transition name="miniMapPop">
    <mini-map
      v-if="showMap"
      class="canvasMiniMap"
      position="bottom-left"
      :pannable="true"
      :zoomable="true"
      nodeColor="var(--tf-mini-node)"
      maskColor="var(--tf-scrim)" />
  </Transition>
  <panel class="canvasControlsPanel" position="bottom-left">
    <el-card class="canvasControlsCard" shadow="never" :bodyStyle="{ padding: '3px 6px' }">
      <div class="canvasControls">
        <template v-if="demoAssets && active">
          <el-button class="toolButton libraryButton" text aria-label="素材库" aria-haspopup="dialog"
            aria-controls="workspaceAssets" :aria-expanded="libraryVisible" @click="libraryVisible = !libraryVisible">
            <icon-photo :size="17" />素材库
          </el-button>
          <span class="librarySeparator" aria-hidden="true" />
        </template>
        <!-- trigger 用 contextmenu 是为了让整理按钮只由 arrangeNodes 控制显隐，同时仍保留点击外部自动关闭 -->
        <el-tooltip :showArrow="false" content="整理画布" placement="top" :hideAfter="0" :enterable="false" :triggerKeys="[]" :disabled="undoPopoverVisible">
          <span class="toolTrigger">
            <el-popover trigger="contextmenu" placement="top-start" :width="180" v-model:visible="undoPopoverVisible">
              <template #reference>
                <el-button class="toolButton" text :disabled="!canArrange" aria-label="整理画布" @click="arrangeNodes">
                  <icon-sitemap :size="18" />
                </el-button>
              </template>
              <div class="zoomMenu">
                <el-button class="zoomAction" style="width: 100%" text @click="undoArrange">撤销整理</el-button>
              </div>
            </el-popover>
          </span>
        </el-tooltip>
        <el-tooltip :showArrow="false" :content="showMap ? '隐藏地图' : '显示地图'" placement="top" :hideAfter="0" :enterable="false" :triggerKeys="[]">
          <el-button
            class="toolButton"
            text
            :type="showMap ? 'primary' : 'default'"
            :aria-pressed="showMap"
            aria-label="显示或隐藏地图"
            @click="showMap = !showMap">
            <icon-map :size="18" />
          </el-button>
        </el-tooltip>
        <el-tooltip :showArrow="false" :content="snapEnabled ? '关闭网格吸附' : '开启网格吸附'" placement="top" :hideAfter="0" :enterable="false" :triggerKeys="[]">
          <el-button
            class="toolButton"
            text
            :type="snapEnabled ? 'primary' : 'default'"
            :aria-pressed="snapEnabled"
            aria-label="网格吸附"
            @click="snapEnabled = !snapEnabled">
            <icon-magnet :size="18" />
          </el-button>
        </el-tooltip>
        <el-tooltip :showArrow="false" :content="showEdges ? '隐藏连线' : '显示连线'" placement="top" :hideAfter="0" :enterable="false" :triggerKeys="[]">
          <el-button
            class="toolButton"
            text
            :type="showEdges ? 'primary' : 'default'"
            :aria-pressed="showEdges"
            aria-label="显示或隐藏连线"
            @click="showEdges = !showEdges">
            <icon-arrow-guide :size="18" />
          </el-button>
        </el-tooltip>
        <el-tooltip :showArrow="false" content="适应视图" placement="top" :hideAfter="0" :enterable="false" :triggerKeys="[]">
          <el-button class="toolButton" text aria-label="适应视图" @click="fitView()">
            <icon-focus-centered :size="18" />
          </el-button>
        </el-tooltip>
        <el-tooltip :showArrow="false"
          content="缩放菜单（滚轮调整缩放）"
          placement="top"
          :hideAfter="0"
          :enterable="false"
          :triggerKeys="[]"
          :disabled="zoomMenuVisible">
          <span class="toolTrigger">
            <el-popover v-model:visible="zoomMenuVisible" trigger="click" placement="top-start" :width="216">
              <template #reference>
                <el-button
                  class="toolButton"
                  text
                  aria-label="缩放菜单"
                  @wheel.stop.prevent="$event.deltaY && applyZoom(Math.min(800, Math.max(20, zoomPercent - Math.sign($event.deltaY))))">
                  {{ zoomPercent }}%
                </el-button>
              </template>
              <div class="zoomMenu">
                <el-input-number
                  class="zoomInput"
                  :modelValue="zoomPercent"
                  :min="20"
                  :max="800"
                  :controls="false"
                  aria-label="缩放百分比"
                  @change="applyZoom">
                  <template #suffix>%</template>
                </el-input-number>
                <el-button class="zoomAction" text @click="zoomIn()">放大</el-button>
                <el-button class="zoomAction" text @click="zoomOut()">缩小</el-button>
                <el-button v-if="!demoAssets" class="zoomAction" text @click="fitView()">适合屏幕</el-button>
              </div>
            </el-popover>
          </span>
        </el-tooltip>
      </div>
    </el-card>
  </panel>
</template>

<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, watch, type Ref } from "vue";
import { Panel, useVueFlow, type XYPosition } from "@vue-flow/core";
import { MiniMap } from "@vue-flow/minimap";
import { IconMap, IconMagnet, IconFocusCentered, IconPhoto } from "@tabler/icons-vue";
import { ElMessage } from "element-plus";
import { arrangeCanvas } from "../arrangeCanvas";

const props = defineProps<{
  active: boolean;
  canvasId: string;
  directory: string | undefined;
  batchHistory: (action: () => Promise<void>) => Promise<void>;
}>();
const demoAssets = import.meta.env.DEV && import.meta.env.assetPrototype;
const libraryVisible = demoAssets ? inject<Ref<boolean>>("demoLibraryVisible")! : ref(false);
const snapEnabled = defineModel<boolean>("snapEnabled", { required: true });
const showEdges = defineModel<boolean>("showEdges", { required: true });
const showMap = ref(false);
const zoomMenuVisible = ref(false);
const flow = useVueFlow();
const { viewport, zoomTo, zoomIn, zoomOut, fitView, getNodes, updateNode } = flow;
const zoomPercent = computed(() => Math.round(viewport.value.zoom * 100));
const layoutSnapshot = ref<{ id: string; position: XYPosition }[]>();
const undoPopoverVisible = ref(false);
const arranging = ref(false);
let arrangeController: AbortController | undefined;
const canArrange = computed(() => {
  const nodes = getNodes.value.filter((node) => !node.parentNode);
  return (
    !!props.canvasId &&
    !!props.directory &&
    !arranging.value &&
    nodes.length > 0 &&
    nodes.every((node) => node.dimensions.width > 0 && node.dimensions.height > 0)
  );
});
defineExpose({ arrangeNodes });

watch(
  () => [props.canvasId, props.directory],
  () => {
    arrangeController?.abort();
    layoutSnapshot.value = undefined;
    undoPopoverVisible.value = false;
  },
  { flush: "sync" }
);
onBeforeUnmount(() => arrangeController?.abort());

function applyZoom(value: number | undefined) {
  if (value !== undefined && Number.isFinite(value)) void zoomTo(value / 100);
}

async function arrangeNodes() {
  if (!canArrange.value) return;
  const controller = new AbortController();
  arrangeController = controller;
  arranging.value = true;
  try {
    await props.batchHistory(async () => {
      const { snapshot, arrangedNodeIds } = await arrangeCanvas(flow, controller.signal);
      controller.signal.throwIfAborted();
      if (!arrangedNodeIds.length) return;
      layoutSnapshot.value = snapshot;
      undoPopoverVisible.value = true;
    });
  } catch (error) {
    if (!controller.signal.aborted) ElMessage.error(error instanceof Error ? error.message : "整理画布失败");
  } finally {
    arrangeController = undefined;
    arranging.value = false;
  }
}

async function undoArrange() {
  const snapshot = layoutSnapshot.value;
  if (!snapshot) return;
  try {
    await props.batchHistory(async () => {
      const nodeIds = new Set(getNodes.value.map((node) => node.id));
      snapshot.forEach(({ id, position }) => {
        if (nodeIds.has(id)) updateNode(id, { position });
      });
      layoutSnapshot.value = undefined;
      undoPopoverVisible.value = false;
    });
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : "撤销整理失败");
  }
}
</script>

<style lang="scss" scoped>
.canvasMiniMap.vue-flow__minimap {
  bottom: 52px;
  overflow: hidden;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-card);
  background: var(--tf-glass-elevated);
  backdrop-filter: var(--tf-blur-card);
  -webkit-backdrop-filter: var(--tf-blur-card);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
  transform-origin: bottom left;
}

.miniMapPop-enter-active,
.miniMapPop-leave-active {
  transition: opacity 200ms ease, transform 320ms var(--tf-ease-bouncy);
}
.miniMapPop-enter-from,
.miniMapPop-leave-to {
  opacity: 0;
  transform: translateY(10px) scale(0.92);
}

@container canvasWorkspace (max-width: 1040px) {
  .canvasControlsPanel.vue-flow__panel { bottom: 52px; }
  .canvasMiniMap.vue-flow__minimap { bottom: 104px; }
}

.canvasControlsCard {
  height: 40px;
  box-sizing: border-box;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-card);
  background: var(--tf-glass-elevated);
  backdrop-filter: var(--tf-blur-bar);
  -webkit-backdrop-filter: var(--tf-blur-bar);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
}

.canvasControls {
  display: flex;
  align-items: center;
  gap: 2px;

  .toolTrigger {
    display: inline-flex;
  }

  .librarySeparator { width: 1px; height: 18px; background: var(--tf-line); margin: 0 4px; }
  .toolButton.libraryButton {
    width: auto;
    padding: 0 9px;
    font-size: 13px;
    :deep(> span) { display: inline-flex; align-items: center; gap: 6px; }
    &[aria-expanded="true"] { background: var(--tf-accent-soft); color: var(--tf-accent); }
  }

  .toolButton {
    width: 32px;
    height: 32px;
    flex-shrink: 0;
    margin-left: 0;
    padding: 0;
    border-radius: var(--tf-r-control);
    font-size: 12px;
    font-variant-numeric: tabular-nums;
    transition:
      transform var(--tf-dur-spring) var(--tf-ease-bouncy),
      background-color var(--tf-dur-fast) ease,
      color var(--tf-dur-fast) ease;

    &:hover:not(:disabled) {
      background: var(--tf-glass-pill-active);
      transform: translateY(-1px) scale(1.05);
    }

    &:active:not(:disabled) {
      transform: scale(0.93);
      transition-duration: 90ms;
    }

    &[aria-pressed="true"] {
      background: var(--tf-accent-soft);
      color: var(--tf-accent);
    }
  }
}

.zoomMenu {
  display: flex;
  flex-direction: column;

  .zoomInput {
    width: 100%;
  }

  .zoomAction {
    justify-content: flex-start;
    margin-left: 0;
  }
}
</style>
