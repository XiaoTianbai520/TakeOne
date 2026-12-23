<template>
  <div v-if="documentTarget" class="nodeDocumentPlaceholder" :style="canvasSize" aria-hidden="true" />
  <teleport :to="documentTarget ?? 'body'" :disabled="!documentTarget">
  <div ref="skeletonElement" v-bind="$attrs" class="nodeSkeleton" :class="{ documentNode: documentTarget }" @wheel.capture="zoomCanvas" @dblclick.stop="focusNode" @contextmenu="documentTarget && openMenu($event)">
    <el-dropdown
      ref="menu"
      trigger="contextmenu"
      virtualTriggering
      :virtualRef="menuAnchor"
      placement="bottom-start"
      :showArrow="false"
      :showTimeout="0"
      :hideTimeout="0"
      @command="handleCommand">
      <template #dropdown>
        <el-dropdown-menu>
          <el-dropdown-item v-if="assetOutputs.length && saveNodeToAssets" command="saveAsset" :icon="IconFolderPlus">保存到素材库</el-dropdown-item>
          <el-dropdown-item :divided="!!(assetOutputs.length && saveNodeToAssets)" command="copy" :icon="IconCopy">复制节点</el-dropdown-item>
          <el-dropdown-item command="duplicate" :icon="IconCopyPlus">创建副本</el-dropdown-item>
          <el-dropdown-item command="delete" :icon="IconTrash">删除节点</el-dropdown-item>
          <el-dropdown-item divided command="clipboard" :icon="IconCopy" :disabled="!copyNodeToClipboard || copyingToClipboard">
            复制到剪贴板
          </el-dropdown-item>
        </el-dropdown-menu>
      </template>
    </el-dropdown>
    <Transition name="slotFloatTop">
      <div
        v-if="documentTarget || (topVisible && slotsVisible)"
        class="floatingSlot topSlot nodrag nopan nowheel"
        :style="{ width: typeof topWidth === 'number' ? `${topWidth}px` : topWidth }"
        @pointerdown.stop
        @mousedown.stop
        @dblclick.stop
        @keydown.stop
        @contextmenu.stop>
        <slot name="top">
          <el-card class="mediaToolbar" shadow="never" :bodyStyle="{ padding: '5px' }">
            <el-button
              :icon="IconFolderPlus"
              :disabled="!assetOutputs.length || !saveNodeToAssets"
              text
              title="添加到素材库"
              aria-label="添加到素材库"
              @click.stop="handleCommand('saveAsset')">添加到素材库</el-button>
            <slot name="topActions" />
            <el-divider direction="vertical" />
            <slot name="topRightActions" />
            <el-button
              :tag="downloadUrl ? 'a' : 'button'"
              :href="downloadUrl || undefined"
              :download="downloadName"
              :icon="IconDownload"
              :disabled="!downloadUrl"
              :loading="downloading"
              :aria-busy="downloading"
              text
              :title="downloading ? '正在保存…' : '下载'"
              aria-label="下载"
              @downloadstate="downloading = $event.detail"
              @click.stop />
            <el-button
              v-if="fullscreenVisible"
              :icon="IconMaximize"
              :disabled="!downloadUrl"
              text
              title="全屏"
              aria-label="全屏"
              @click.stop="emit('fullscreen')" />
          </el-card>
        </slot>
      </div>
    </Transition>
    <Transition name="slotFloatBottom">
      <div
        v-if="$slots.bottom && (documentTarget || (bottomVisible && slotsVisible))"
        ref="bottomSlotElement"
        class="floatingSlot bottomSlot nodrag nopan nowheel"
        :style="{
          width: typeof bottomWidth === 'number' ? `${bottomWidth}px` : bottomWidth,
          '--bottomShiftX': bottomShiftX ? `${bottomShiftX}px` : '0px',
        }"
        @pointerdown.stop
        @mousedown.stop
        @dblclick.stop
        @keydown.stop
        @contextmenu.stop>
        <slot name="bottom" />
      </div>
    </Transition>
    <div v-show="!documentTarget" class="titleBar">
      <span v-if="nodeCategory" class="nodeTypeDot" :class="`type-${nodeCategory}`" aria-hidden="true" />
      <component v-else :is="icon ?? IconBox" class="titleIcon" :size="15" aria-hidden="true" />
      <input
        v-if="editingLabel"
        ref="labelInput"
        v-model="labelDraft"
        class="labelInput nodrag nopan"
        aria-label="节点名称"
        @pointerdown.stop
        @mousedown.stop
        @dblclick.stop
        @keydown.stop
        @keydown.enter="confirmLabel"
        @keydown.esc.prevent="editingLabel = false"
        @blur="saveLabel" />
      <span
        v-else
        class="labelText"
        tabindex="0"
        :title="`${label}（双击编辑名称）`"
        @dblclick.stop="editLabel"
        @keydown.enter.stop.prevent="editLabel">
        {{ label }}
      </span>
      <span class="nodeStatusBadge" aria-hidden="true"><span class="pulseDot" />生成中</span>
      <div class="nodeActions nodrag nopan" @pointerdown.stop @mousedown.stop @dblclick.stop>
        <el-button :icon="IconTrash" text title="移除节点" aria-label="移除节点" @click.stop="deleteNode" :loading="deleting" />
      </div>
    </div>
    <div class="cardContainer">
      <el-card
        class="contentCard"
        :class="{ selected: node.selected, dragging: node.dragging, liveGlass: liveGlassEnabled }"
        shadow="never"
        :bodyStyle="{ padding: '0px' }"
        :style="{ minHeight: `${cardHeight}px` }">
        <div v-if="loading" class="loadingContent" role="status" aria-label="节点加载中">
          <icon-loader2 class="loadingIcon" :size="24" aria-hidden="true" />
          <span>加载中...</span>
        </div>
        <slot v-else-if="previewReady || documentTarget" />
      </el-card>
      <template v-for="group in handleGroups" :key="group.type">
        <handle
          v-for="(item, index) in group.items"
          :id="item.id"
          :key="item.id"
          v-show="!documentTarget"
          class="nodeHandle"
          :class="{
            connected: isHandleConnected(item),
            connectedNodeActive: isHandleNodeActive(item),
            linking: localStartHandle?.id === item.id && localStartHandle.type === group.type,
          }"
          :type="group.type"
          :connectable="!loading"
          :position="group.position"
          :isValidConnection="validateConnection"
          :data-connection-status="getHandleStatus(item)"
          :style="{ top: `${((index + 1) / (group.items.length + 1)) * 100}%` }"
          :title="`${item.label ?? item.id} · ${Array.isArray(item.dataType) ? item.dataType.join(' / ') : item.dataType}`"
          :aria-label="`${item.label ?? item.id} · ${Array.isArray(item.dataType) ? item.dataType.join(' / ') : item.dataType}`"
          @pointermove="moveHandle"
          @pointerleave="resetHandle"
          @pointercancel="resetHandle">
          <span class="handleIcon handleCore" aria-hidden="true" />
        </handle>
      </template>
    </div>
  </div>
  </teleport>
</template>

<script setup lang="ts">
import { v4 } from "uuid";
import { computed, inject, nextTick, onScopeDispose, ref, shallowRef, watch, watchEffect, type Component, type ShallowRef } from "vue";
import { Handle, Position, getTransformForBounds, pointToRendererPoint, useNode, useVueFlow, wheelDelta, type NodeDragEvent, type NodeMouseEvent } from "@vue-flow/core";
import {
  IconTrash,
  IconCopy,
  IconCopyPlus,
  IconFolderPlus,
  IconDownload,
  IconMaximize,
  IconBox,
  IconLoader2,
} from "@tabler/icons-vue";
import { ElCard, ElButton, ElDivider, ElDropdown, ElDropdownMenu, ElDropdownItem, ElMessage } from "element-plus";
import type { DropdownInstance } from "element-plus";
import { validateConnection } from "./connection";
import { useNodeEvent } from "./nodeEvent";
import type { NodeConnectionFeedback, NodeData, NodeHandle } from "./connection";
import type { NodeOutput } from "./values";
import type { NodeDocumentContext } from "./nodeDocument";
import { resolveNodeOutputAssetId } from "@/components/assetLibrary/assetNodeSave";

defineOptions({ inheritAttrs: false });

const topVisible = defineModel<boolean>("topVisible", { default: false });
const bottomVisible = defineModel<boolean>("bottomVisible", { default: false });
const emit = defineEmits<{ fullscreen: [] }>();
const downloading = ref(false);
const props = withDefaults(
  defineProps<
    NodeData & {
      icon?: Component;
      loading?: boolean;
      previewReady?: boolean;
      topWidth?: string | number;
      bottomWidth?: string | number;
      downloadUrl?: string;
      downloadName?: string;
      fullscreenVisible?: boolean;
    }
  >(),
  {
    label: "未命名节点",
    handles: () => [],
    outputs: () => ({}),
    previewReady: true,
    fullscreenVisible: true,
    topWidth: "20vw",
    bottomWidth: "20vw",
  }
);
const handleGroups = computed(() => [
  { type: "target" as const, position: Position.Left, items: props.handles.filter((item) => item.type === "target") },
  { type: "source" as const, position: Position.Right, items: props.handles.filter((item) => item.type === "source") },
]);
const cardHeight = computed(() => Math.max(100, ...handleGroups.value.map((group) => (group.items.length + 1) * 44)));
const { id: nodeId, node } = useNode();
const nodeCategory = computed<"text" | "image" | "video" | "audio" | undefined>(() => {
  const type = (node.type ?? "").toLowerCase();
  if (type.includes("text")) return "text";
  if (type.includes("image")) return "image";
  if (type.includes("video")) return "video";
  if (type.includes("audio")) return "audio";
  return undefined;
});
const documentContext = inject<NodeDocumentContext | undefined>("nodeDocument", undefined);
const documentTarget = computed(() => documentContext?.targets.get(nodeId));
const skeletonElement = ref<HTMLElement>();
const bottomSlotElement = ref<HTMLElement>();
const bottomShiftX = ref(0);
const canvasSize = shallowRef<{ width: string; height: string }>();
let documentLease: symbol | undefined;
function mountDocument(target: HTMLElement) {
  const element = skeletonElement.value;
  if (!documentContext || !element || !target.isConnected) throw new Error("节点视图尚未就绪");
  if (!documentTarget.value) canvasSize.value = {
    width: `${element.offsetWidth || node.dimensions.width || 220}px`,
    height: `${element.offsetHeight || node.dimensions.height || 128}px`,
  };
  const lease = Symbol();
  documentLease = lease;
  // ACT: 只移动原节点的界面，保留画布中的运行实例和尺寸；同一节点仅允许一个文档显示位置。
  documentContext.targets.set(nodeId, target);
  return () => {
    if (documentLease !== lease) return;
    documentLease = undefined;
    documentContext.targets.delete(nodeId);
    void nextTick(() => {
      if (!documentTarget.value) updateNodeInternals([nodeId]);
    });
  };
}
watch(() => props.loading, loading => {
  if (loading) {
    if (documentContext?.mounts.get(nodeId) === mountDocument) documentContext.mounts.delete(nodeId);
  } else documentContext?.mounts.set(nodeId, mountDocument);
}, { immediate: true });
onScopeDispose(() => {
  documentLease = undefined;
  if (documentContext?.mounts.get(nodeId) !== mountDocument) return;
  documentContext.mounts.delete(nodeId);
  documentContext.targets.delete(nodeId);
});
const selectionConnection = inject<ShallowRef<NodeConnectionFeedback | undefined>>("selectionConnection");
const nodeEvent = useNodeEvent();
node.isValidTargetPos = (...args) => nodeEvent.emit("canConnect", ...args);
const {
  d3Zoom,
  d3Selection,
  zoomActivationKeyCode,
  zoomOnPinch,
  setViewport,
  minZoom,
  maxZoom,
  viewport,
  vueFlowRef,
  addNodes,
  addEdges,
  toObject,
  getNodes,
  getSelectedNodes,
  findNode,
  addSelectedNodes,
  removeSelectedElements,
  removeNodes,
  removeEdges,
  updateNodeInternals,
  connectionLookup,
  connectionStartHandle,
  connectionEndHandle,
  connectionStatus,
  onPaneClick,
  onPaneContextMenu,
  onSelectionContextMenu,
  onConnectStart,
  onMoveStart,
  onNodeContextMenu,
  onNodeDragStart,
  onNodeClick,
  onSelectionStart,
} = useVueFlow();
const localStartHandle = computed(() => (connectionStartHandle.value?.nodeId === nodeId ? connectionStartHandle.value : undefined));
const localEndHandle = computed(() => (connectionEndHandle.value?.nodeId === nodeId ? connectionEndHandle.value : undefined));
const localSelectionConnection = computed(() => (selectionConnection?.value?.nodeId === nodeId ? selectionConnection.value : undefined));
// 动态毛玻璃性能分级：常规画布（<= 24 节点）启用轻量真毛玻璃透出底层点阵，超出自动降级模拟玻璃保帧率（见 ADR 0006）。
const liveGlassEnabled = computed(() => !documentTarget.value && getNodes.value.length <= 24);
const connectedHandles = computed<Set<string>>((previous) => {
  const connected = new Set(
    props.handles.filter((item) => connectionLookup.value.get(`${nodeId}-${item.type}-${item.id}`)?.size).map((item) => `${item.type}-${item.id}`)
  );
  return previous?.size === connected.size && [...connected].every((key) => previous.has(key)) ? previous : connected;
});

async function focusNode(event: MouseEvent) {
  if (documentTarget.value) return;
  const element = event.currentTarget as HTMLElement;
  await nextTick();
  const flowElement = vueFlowRef.value;
  if (!flowElement || !element.isConnected) return;
  const flowRect = flowElement.getBoundingClientRect();
  const agentWidth = Math.max(0, parseFloat(getComputedStyle(flowElement).getPropertyValue("--agentWidth")) || 0);
  const availableWidth = flowRect.width - agentWidth;
  if (availableWidth <= 0 || flowRect.height <= 0) return;
  const rects = [element, ...element.querySelectorAll<HTMLElement>(":scope > .floatingSlot")]
    .filter((item) => item.getClientRects().length)
    .map((item) => item.getBoundingClientRect());
  const left = Math.min(...rects.map((rect) => rect.left));
  const top = Math.min(...rects.map((rect) => rect.top));
  const origin = pointToRendererPoint({ x: left - flowRect.left, y: top - flowRect.top }, viewport.value);
  const targetViewport = getTransformForBounds(
    {
      ...origin,
      width: (Math.max(...rects.map((rect) => rect.right)) - left) / viewport.value.zoom,
      height: (Math.max(...rects.map((rect) => rect.bottom)) - top) / viewport.value.zoom,
    },
    availableWidth, flowRect.height, minZoom.value, maxZoom.value, 0.2
  );
  await setViewport(targetViewport, { duration: 300 });
}

function zoomCanvas(event: WheelEvent) {
  if (documentTarget.value) return;
  if (document.fullscreenElement) return;
  if (!(zoomActivationKeyCode.value === true || (event.ctrlKey && zoomOnPinch.value)) || !d3Zoom.value || !d3Selection.value) return;
  const bounds = d3Selection.value.node()?.getBoundingClientRect();
  if (!bounds) return;
  event.preventDefault();
  event.stopPropagation();
  d3Zoom.value.scaleBy(d3Selection.value, 2 ** wheelDelta(event), [event.clientX - bounds.left, event.clientY - bounds.top]);
}

const slotsHiddenByInteraction = ref(false);
// ACT: 多选只操作节点；未选中的节点仍可通过 v-model 主动打开槽位。
const slotsVisible = computed(() => !slotsHiddenByInteraction.value && (!node.selected || getSelectedNodes.value.length <= 1));
function updateBottomShift() {
  if (documentTarget.value || !bottomVisible.value || !slotsVisible.value) {
    bottomShiftX.value = 0;
    return;
  }
  const slot = bottomSlotElement.value;
  const host = skeletonElement.value;
  const flow = vueFlowRef.value;
  if (!slot || !host || !flow) {
    bottomShiftX.value = 0;
    return;
  }
  const zoom = viewport.value.zoom || 1;
  const flowRect = flow.getBoundingClientRect();
  const hostRect = host.getBoundingClientRect();
  const slotWidth = slot.offsetWidth * zoom;
  if (!slotWidth || flowRect.width <= 0) {
    bottomShiftX.value = 0;
    return;
  }
  const margin = 12;
  const centerX = hostRect.left + hostRect.width / 2;
  const halfWidth = slotWidth / 2;
  const minLeft = flowRect.left + margin;
  const maxRight = flowRect.right - margin;
  let deltaScreen = 0;
  if (slotWidth > maxRight - minLeft) deltaScreen = minLeft - (centerX - halfWidth);
  else if (centerX - halfWidth < minLeft) deltaScreen = minLeft - (centerX - halfWidth);
  else if (centerX + halfWidth > maxRight) deltaScreen = maxRight - (centerX + halfWidth);
  bottomShiftX.value = Math.abs(deltaScreen) < 0.5 ? 0 : deltaScreen / zoom;
}
watch(
  [
    () => documentTarget.value,
    () => bottomVisible.value,
    () => slotsVisible.value,
    () => viewport.value.x,
    () => viewport.value.y,
    () => viewport.value.zoom,
    () => node.position.x,
    () => node.position.y,
    bottomSlotElement,
  ],
  updateBottomShift,
  { flush: "post" }
);
onSelectionStart(() => {
  slotsHiddenByInteraction.value = true;
});
onNodeDragStart(({ nodes }: NodeDragEvent) => {
  if (nodes.some((item) => item.id === nodeId)) slotsHiddenByInteraction.value = true;
});
onNodeClick(({ node: clickedNode }: NodeMouseEvent) => {
  if (clickedNode.id === nodeId) slotsHiddenByInteraction.value = false;
});
const editingLabel = ref(false);
const labelDraft = ref("");
const labelInput = ref<HTMLInputElement>();

const deleting = ref(false);
const menu = ref<DropdownInstance>();
const menuAnchor = shallowRef({ getBoundingClientRect: () => new DOMRect() });
onPaneClick(() => menu.value?.handleClose());
onPaneContextMenu(() => menu.value?.handleClose());
onSelectionContextMenu(() => menu.value?.handleClose());
onConnectStart(() => menu.value?.handleClose());
onMoveStart(() => menu.value?.handleClose());
onNodeContextMenu(({ event, node }: NodeMouseEvent) => {
  if (node.id === nodeId) void openMenu(event);
  else menu.value?.handleClose();
});

async function openMenu(event: MouseEvent | TouchEvent) {
  event.preventDefault();
  if (documentTarget.value) event.stopPropagation();
  menu.value?.handleClose();
  const point = "changedTouches" in event ? event.changedTouches[0] : event;
  if (!point) return;
  menuAnchor.value = { getBoundingClientRect: () => new DOMRect(point.clientX, point.clientY, 0, 0) };
  await nextTick();
  menu.value?.handleOpen();
}

async function deleteNode() {
  if (deleting.value) return;
  deleting.value = true;
  try {
    await nodeEvent.emit("delete");
    removeNodes(nodeId);
  } catch (error) {
    const message = (error as { response?: { data?: { message?: string } } })?.response?.data?.message;
    ElMessage.error(message || (error instanceof Error ? error.message : "节点删除失败"));
  } finally {
    deleting.value = false;
  }
}

const copyNodeToClipboard = inject<((node: { type?: string; data: NodeData }) => Promise<void>) | undefined>("copyNodeToClipboard", undefined);
const copyingToClipboard = ref(false);
const saveNodeToAssets = inject<((label: string, outputs: { label: string; output: NodeOutput }[]) => void) | undefined>(
  "saveNodeToAssets",
  undefined
);
const nodeAssetId = computed(() => {
  const value = (node.data as NodeData & { assetId?: unknown }).assetId;
  return typeof value === "string" ? value : undefined;
});
const assetOutputs = computed(() =>
  props.handles.flatMap((handle) => {
    const output = props.outputs[handle.id];
    if (handle.type !== "source" || !output || (output.dataType === "STRING" && !output.value.trim())) return [];
    const label = handle.label ?? handle.id;
    const assetId = resolveNodeOutputAssetId({ label, output }, nodeAssetId.value);
    return [{ label, output, ...(assetId ? { assetId } : {}) }];
  })
);

async function handleCommand(command: string) {
  if (command === "saveAsset") saveNodeToAssets?.(props.label, assetOutputs.value);
  if (command === "clipboard" && copyNodeToClipboard && !copyingToClipboard.value) {
    copyingToClipboard.value = true;
    try {
      const patch = await nodeEvent.emit("copy");
      const data = { ...node.data, ...patch };
      await copyNodeToClipboard({ type: node.type, data });
      ElMessage.success("已复制到剪贴板");
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : "节点复制失败");
    } finally {
      copyingToClipboard.value = false;
    }
  }
  if (command === "delete") void deleteNode();
  if (command === "copy" || command === "duplicate") {
    let data: NodeData;
    try {
      const patch = await nodeEvent.emit("copy");
      data = JSON.parse(JSON.stringify({ ...node.data, ...patch }));
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : "节点复制失败");
      return;
    }
    if (findNode(nodeId) !== node) return;
    const id = v4();
    const incomingEdges = command === "duplicate" ? toObject().edges.filter((edge) => edge.target === nodeId) : [];
    const copyPosition = { x: node.position.x, y: node.position.y + node.dimensions.height + 32 };
    const nearbyNodes = getNodes.value
      .filter(
        (item) =>
          item.parentNode === node.parentNode &&
          item.position.x < copyPosition.x + node.dimensions.width &&
          item.position.x + item.dimensions.width > copyPosition.x
      )
      .sort((a, b) => a.position.y - b.position.y);
    for (const item of nearbyNodes) {
      if (copyPosition.y < item.position.y + item.dimensions.height + 32 && copyPosition.y + node.dimensions.height + 32 > item.position.y)
        copyPosition.y = item.position.y + item.dimensions.height + 32;
    }
    removeSelectedElements();
    addNodes({
      id,
      zIndex: node.zIndex,
      type: node.type,
      position: copyPosition,
      data: { ...data, label: `${props.label} - 副本` },
      parentNode: node.parentNode,
    });
    await nextTick();
    addSelectedNodes([findNode(id)!]);
    addEdges(incomingEdges.map((edge) => ({ ...JSON.parse(JSON.stringify(edge)), id: v4(), target: id, selected: false })));
  }
}

async function editLabel() {
  labelDraft.value = props.label;
  editingLabel.value = true;
  await nextTick();
  labelInput.value?.select();
}

function saveLabel() {
  if (!editingLabel.value) return;
  const label = labelDraft.value.trim();
  if (label) node.data.label = label;
  editingLabel.value = false;
}

function confirmLabel(event: KeyboardEvent) {
  if (event.isComposing) return;
  event.preventDefault();
  saveLabel();
}

function moveHandle(event: PointerEvent) {
  if (event.pointerType === "touch") return;
  const element = event.currentTarget as HTMLElement;
  const rect = element.getBoundingClientRect();
  if (!rect.width || !rect.height) return;
  // 以 Handle 中心为原点，按画布缩放还原距离，限制总偏移半径为 6px。
  const x = ((event.clientX - rect.left - rect.width / 2) / rect.width) * 18;
  const y = ((event.clientY - rect.top - rect.height / 2) / rect.height) * 18;
  const strength = Math.min(0.3, 6 / (Math.hypot(x, y) || 1));
  element.style.setProperty("--handleX", `${x * strength}px`);
  element.style.setProperty("--handleY", `${y * strength}px`);
}

function resetHandle(event: PointerEvent) {
  const element = event.currentTarget as HTMLElement;
  element.style.removeProperty("--handleX");
  element.style.removeProperty("--handleY");
}

function isHandleConnected(item: NodeHandle) {
  return connectedHandles.value.has(`${item.type}-${item.id}`);
}

function isHandleNodeActive(item: NodeHandle) {
  const connections = connectionLookup.value.get(`${nodeId}-${item.type}-${item.id}`);
  if (!connections?.size) return false;
  if (node.selected || node.dragging) return true;
  for (const connection of connections.values()) {
    const otherNode = findNode(item.type === "source" ? connection.target : connection.source);
    if (otherNode?.selected || otherNode?.dragging) return true;
  }
  return false;
}

function getHandleStatus(item: NodeHandle) {
  const selection = localSelectionConnection.value;
  if (selection?.handles.some((handle) => handle.id === item.id && handle.type === item.type)) return selection.status;
  const target = localEndHandle.value;
  return target?.id === item.id && target.type === item.type ? connectionStatus.value : null;
}

watchEffect(() => {
  if (props.loading) return;
  // 仅同步端口快照供跨节点校验；端口状态由具体 node 维护。
  if (JSON.stringify(node.data.handles) !== JSON.stringify(props.handles)) node.data.handles = props.handles.map((item) => ({ ...item }));
});
watchEffect(() => {
  if (props.loading) return;
  // 输出由 node 持有，画布仅共享当前值；不使用 JSON 比较或触发端口重测。
  node.data.outputs = props.outputs;
});
// 比较内容，避免内联数组的新引用触发渲染循环。
watch(
  () => JSON.stringify([props.label, props.handles]),
  () => {
    if (props.loading) return;
    removeEdges((edges) =>
      edges.filter(
        (edge) =>
          (edge.source === nodeId && !props.handles.some((item) => item.type === "source" && item.id === edge.sourceHandle)) ||
          (edge.target === nodeId && !props.handles.some((item) => item.type === "target" && item.id === edge.targetHandle))
      )
    );
    if (!documentTarget.value) updateNodeInternals([nodeId]);
  },
  { flush: "post" }
);
</script>

<style lang="scss" scoped>
.nodeSkeleton {
  position: relative;
  width: 248px;
  color: var(--tf-text);
  text-align: left;

  &.documentNode {
    display: flex;
    flex-direction: column;
    gap: 16px;
    width: 100% !important;
    min-width: 0;

    .floatingSlot {
      position: static;
      width: 100% !important;
      transform: none;

      &.topSlot { order: 0; }
      &.bottomSlot { order: 2; }
    }

    .cardContainer {
      order: 1;
      min-width: 0;
    }
  }

  &:hover .cardContainer .nodeHandle .handleCore,
  &:has(.contentCard.selected) .cardContainer .nodeHandle .handleCore {
    opacity: 1;
    transform: translate(var(--handleX, 0px), var(--handleY, 0px)) scale(1);
  }

  &:hover .titleBar,
  &:has(.contentCard.selected) .titleBar {
    color: var(--tf-text);
  }

  &:hover .titleBar .nodeActions,
  &:has(.contentCard.selected) .titleBar .nodeActions {
    opacity: 1;
    visibility: visible;
  }

  &:has(.contentCard [aria-busy="true"]) .titleBar .nodeStatusBadge {
    display: inline-flex;
  }

  .floatingSlot {
    position: absolute;
    left: 50%;
    z-index: 2;
    transform: translateX(-50%);

    &.topSlot {
      bottom: calc(100% + 12px);
    }

    &.bottomSlot {
      top: calc(100% + 12px);
      transform: translateX(calc(-50% + var(--bottomShiftX, 0px)));
    }

    .mediaToolbar {
      --el-card-bg-color: var(--tf-glass-elevated);
      --el-card-border-color: var(--tf-line);
      border: 1px solid var(--tf-line);
      border-radius: var(--tf-r-card);
      background: var(--tf-glass-elevated);
      backdrop-filter: var(--tf-blur-popover);
      -webkit-backdrop-filter: var(--tf-blur-popover);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);

      &:deep(.el-button) {
        width: auto;
        min-width: 32px;
        height: 32px;
        margin: 0;
        padding: 0 9px;
        border-radius: var(--tf-r-control);
        color: var(--tf-text-2);
        text-decoration: none;
        transition:
          background-color var(--tf-dur-fast) ease,
          color var(--tf-dur-fast) ease,
          transform var(--tf-dur-spring) var(--tf-ease-bouncy);

        &:hover:not(:disabled) {
          background: var(--tf-glass-pill-active);
          color: var(--tf-text);
          transform: translateY(-1px);
        }
      }
    }

    :deep(.promptCard) {
      --el-card-bg-color: var(--tf-glass-elevated);
      --el-card-border-color: var(--tf-line);
      border: 1px solid var(--tf-line);
      border-radius: var(--tf-r-panel);
      background: var(--tf-glass-elevated);
      backdrop-filter: var(--tf-blur-popover);
      -webkit-backdrop-filter: var(--tf-blur-popover);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);

      .sendButton {
        --el-button-bg-color: var(--tf-cta);
        --el-button-border-color: color-mix(in srgb, var(--tf-cta) 68%, #fff 32%);
        --el-button-text-color: var(--tf-cta-text);
        --el-button-hover-bg-color: var(--tf-accent-hover);
        --el-button-hover-border-color: color-mix(in srgb, var(--tf-cta) 55%, #fff 45%);
        --el-button-hover-text-color: var(--tf-cta-text);
        height: 32px;
        padding: 0 14px;
        border: 1px solid color-mix(in srgb, var(--tf-cta) 68%, #fff 32%);
        border-radius: var(--tf-r-pill);
        background: linear-gradient(180deg, color-mix(in srgb, var(--tf-cta) 88%, #fff 12%) 0%, var(--tf-cta) 100%);
        color: var(--tf-cta-text);
        font-size: 12.5px;
        font-weight: 500;
        box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.36), var(--tf-shadow-cta);
        transition:
          transform var(--tf-dur-spring) var(--tf-ease-bouncy),
          box-shadow var(--tf-dur-base) var(--tf-ease-standard),
          background-color var(--tf-dur-fast) ease,
          border-color var(--tf-dur-fast) ease;

        > span {
          display: inline-flex;
          align-items: center;
          gap: 5px;
        }

        &:hover:not(.is-disabled) {
          box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.44), 0 10px 26px var(--tf-accent-glow);
          transform: translateY(-1px) scale(1.03);
        }

        &:active:not(.is-disabled) {
          transform: scale(0.96);
          transition-duration: 90ms;
        }

        &.is-disabled {
          opacity: 0.48;
          box-shadow: none;
        }

        &.isStopping {
          --el-button-bg-color: var(--tf-danger);
          --el-button-border-color: color-mix(in srgb, var(--tf-danger) 70%, #fff 30%);
          --el-button-hover-bg-color: color-mix(in srgb, var(--tf-danger) 88%, #fff 12%);
          border-color: color-mix(in srgb, var(--tf-danger) 70%, #fff 30%);
          background: linear-gradient(180deg, color-mix(in srgb, var(--tf-danger) 88%, #fff 12%) 0%, var(--tf-danger) 100%);
          box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.32), 0 8px 22px var(--tf-danger-soft);
        }
      }
    }
  }

  .slotFloatTop-enter-active,
  .slotFloatTop-leave-active,
  .slotFloatBottom-enter-active,
  .slotFloatBottom-leave-active {
    transition: opacity 180ms ease, transform 300ms var(--tf-ease-bouncy);
  }

  .slotFloatTop-enter-from,
  .slotFloatTop-leave-to {
    opacity: 0;
    transform: translateX(-50%) translateY(8px) scale(0.95);
  }

  .slotFloatBottom-enter-from,
  .slotFloatBottom-leave-to {
    opacity: 0;
    transform: translateX(calc(-50% + var(--bottomShiftX, 0px))) translateY(-8px) scale(0.96);
  }

  .titleBar {
    display: flex;
    align-items: center;
    gap: 7px;
    padding: 0 4px 7px;
    color: var(--tf-text-2);
    font-size: 12.5px;
    font-weight: 500;
    line-height: 20px;
    transition: color var(--tf-dur-fast) ease;

    .nodeTypeDot {
      width: 7px;
      height: 7px;
      flex-shrink: 0;
      border-radius: 50%;

      &.type-text { background: var(--tf-type-text); }
      &.type-image { background: var(--tf-type-image); }
      &.type-video { background: var(--tf-type-video); }
      &.type-audio { background: var(--tf-type-audio); }
    }

    .titleIcon {
      flex-shrink: 0;
      opacity: 0.85;
    }

    .nodeStatusBadge {
      display: none;
      align-items: center;
      gap: 5px;
      flex-shrink: 0;
      padding: 1px 7px;
      border-radius: var(--tf-r-pill);
      background: var(--tf-accent-soft);
      color: var(--tf-accent);
      font-size: 10.5px;
      font-weight: 600;
      line-height: 16px;

      .pulseDot {
        width: 6px;
        height: 6px;
        border-radius: 50%;
        background: var(--tf-accent);
        animation: nodeStatusPulse 1.4s ease-in-out infinite;
      }
    }

    .labelText {
      flex: 1;
      min-width: 0;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      cursor: grab;
      user-select: none;

      &:active {
        cursor: grabbing;
      }
    }

    .labelInput {
      flex: 1;
      min-width: 0;
      width: 100%;
      padding: 0 6px;
      border: 1px solid var(--tf-accent);
      border-radius: var(--tf-r-chip);
      outline: none;
      background: var(--tf-glass-inset);
      color: var(--tf-text);
      font: inherit;
      line-height: inherit;
      box-shadow: 0 0 0 3px var(--tf-accent-soft);
    }

    .nodeActions {
      opacity: 0;
      visibility: hidden;
      display: flex;
      flex-shrink: 0;
      gap: 2px;
      transition: opacity var(--tf-dur-fast) ease;

      .el-button {
        width: 24px;
        height: 24px;
        margin: 0;
        padding: 0;
        border-radius: var(--tf-r-chip);
        color: var(--tf-text-2);

        &:hover {
          color: var(--tf-danger);
          background: var(--tf-danger-soft);
        }
      }
    }
  }

  .cardContainer {
    position: relative;

    /* Tiered Glass for Canvas Nodes (<= 24 nodes: lightweight live frosted glass; > 24 nodes: simulated glass) */
    .contentCard {
      --el-card-bg-color: transparent;
      --el-card-border-color: var(--tf-node-border);
      position: relative;
      overflow: hidden;
      border: 1px solid var(--tf-node-border);
      border-radius: var(--tf-r-card);
      background: var(--tf-node-sim);
      box-shadow: var(--tf-node-specular), var(--tf-shadow-node);
      transition:
        border-color var(--tf-dur-fast) ease,
        background-color var(--tf-dur-fast) ease,
        box-shadow var(--tf-dur-base) var(--tf-ease-standard),
        transform 280ms var(--tf-ease-bouncy);

      &.liveGlass {
        background: var(--tf-node-glass);
        backdrop-filter: var(--tf-blur-node);
        -webkit-backdrop-filter: var(--tf-blur-node);
      }

      &::after {
        content: "";
        position: absolute;
        inset: 0;
        z-index: 3;
        background: linear-gradient(110deg, transparent 30%, color-mix(in srgb, var(--tf-accent) 16%, transparent) 50%, transparent 70%);
        transform: translateX(-120%);
        opacity: 0;
        pointer-events: none;
      }

      &:hover {
        border-color: var(--tf-line-strong);
      }

      &.selected {
        border-color: var(--tf-accent);
        box-shadow:
          var(--tf-node-specular),
          0 0 0 1.5px var(--tf-accent),
          0 0 0 5px var(--tf-accent-soft),
          var(--tf-shadow-float);
      }

      &.dragging {
        transform: scale(1.015);
        box-shadow: var(--tf-node-specular), 0 24px 56px rgba(0, 0, 0, 0.5);
      }

      &:has([aria-busy="true"]) {
        border-color: var(--tf-accent-ring);

        &::after {
          opacity: 1;
          animation: nodeRunShimmer 1.9s var(--tf-ease-standard) infinite;

          @media (prefers-reduced-motion: reduce) {
            animation: none;
            opacity: 0;
          }
        }
      }
    }

    .contentCard .loadingContent {
      display: flex;
      min-height: 84px;
      align-items: center;
      justify-content: center;
      gap: 8px;
      color: var(--tf-text-2);
      font-size: 12px;

      .loadingIcon {
        color: var(--tf-accent);
        animation: nodeLoading 1s linear infinite;
        @media (prefers-reduced-motion: reduce) {
          animation: none;
        }
      }
    }

    .nodeHandle {
      display: flex;
      align-items: center;
      justify-content: center;
      width: 20px;
      height: 20px;
      border: 0;
      background: transparent;
      color: var(--tf-text-2);

      &.vue-flow__handle-left {
        left: -11px;
      }

      &.vue-flow__handle-right {
        right: -11px;
      }

      &::before {
        content: "";
        position: absolute;
        inset: -12px;
        border-radius: 50%;
      }

      .handleCore {
        position: relative;
        display: grid;
        place-items: center;
        width: 14px;
        height: 14px;
        border: 1.5px solid var(--tf-line-strong);
        border-radius: 50%;
        background: var(--tf-bg);
        pointer-events: none;
        opacity: 0.35;
        transform: translate(var(--handleX, 0px), var(--handleY, 0px)) scale(0.9);
        transition:
          transform 200ms var(--tf-ease-bouncy),
          opacity 150ms ease,
          border-color 150ms ease,
          box-shadow 150ms ease;

        &::after {
          content: "";
          width: 5px;
          height: 5px;
          border-radius: 50%;
          background: transparent;
          transition: background-color 150ms ease;
        }
      }

      &.connected .handleCore,
      &.linking .handleCore,
      &.connecting .handleCore,
      &[data-connection-status] .handleCore {
        opacity: 1;
        transform: translate(var(--handleX, 0px), var(--handleY, 0px)) scale(1);
      }

      &.connected .handleCore::after {
        background: var(--tf-text-2);
      }

      &:hover .handleCore,
      &.linking .handleCore,
      &.connecting .handleCore,
      &.connectedNodeActive .handleCore,
      &[data-connection-status="valid"] .handleCore {
        opacity: 1;
        border-color: var(--tf-accent);
        box-shadow: 0 0 0 3px var(--tf-accent-soft);
        transform: translate(var(--handleX, 0px), var(--handleY, 0px)) scale(1.22);

        &::after {
          background: var(--tf-accent);
        }
      }

      &[data-connection-status="invalid"] {
        cursor: not-allowed;

        .handleCore {
          border-color: var(--tf-danger);
          box-shadow: 0 0 0 3px var(--tf-danger-soft);

          &::after {
            background: var(--tf-danger);
          }
        }
      }

      @media (prefers-reduced-motion: reduce) {
        .handleCore {
          transform: none;
          transition: none;
        }
      }
    }
  }
}
@keyframes nodeLoading {
  to {
    transform: rotate(360deg);
  }
}
@keyframes nodeRunShimmer {
  0% {
    transform: translateX(-115%);
  }
  100% {
    transform: translateX(130%);
  }
}
@keyframes nodeStatusPulse {
  0%, 100% {
    opacity: 0.45;
    transform: scale(0.85);
  }
  50% {
    opacity: 1;
    transform: scale(1.15);
  }
}
</style>
