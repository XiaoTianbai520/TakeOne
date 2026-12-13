<template>
  <component v-if="renderer" :is="renderer" :tool="tool" v-bind="renderer === questionCard ? { projectId } : {}" />
  <el-text v-if="rendererError" type="danger">工具界面加载失败，请停止后重试：{{ rendererError }}</el-text>
  <chat-reasoning v-model:collapsed="collapsed" class="messageReasoning toolCall" expandIconPlacement="left">
    <template #expandIcon><component :is="collapsed ? IconChevronRight : IconChevronDown" :size="14" aria-hidden="true" /></template>
    <template #header>
      <span class="toolHeader" :data-status="tool.status">
        <icon-tool :size="14" />
        <span class="toolName">{{ semanticName || (renderer ? "操作工具" : tool.name || "工具调用") }}</span>
        <span class="toolState">{{ tool.name === 'subAgent' && tool.status === 'success' ? '调用已返回' : toolStatusLabels[tool.status] }}</span>
      </span>
    </template>
    <div v-if="!collapsed && showDetails" class="toolDetails">
      <template v-for="(data, index) in [args, result]" :key="index">
        <template v-if="data">
          <span class="toolLabel">
            {{ index === 0 ? "参数" : "结果" }}
            <el-button v-if="!data.markdown" text size="small" :icon="IconCopy" :aria-label="index === 0 ? '复制工具参数' : '复制工具结果'" @click="emit('copy', data.content)" />
          </span>
          <messageMarkdown v-if="data.markdown" class="toolData" :class="{ toolError: index === 1 && tool.status === 'error' }" :content="data.markdown" :codeOptions="toolCodeOptions" />
          <pre v-else class="toolData toolPlain" :class="{ toolError: index === 1 && tool.status === 'error' }" tabindex="0" :aria-label="index === 0 ? '工具参数' : '工具结果'">{{ data.content }}</pre>
        </template>
      </template>
    </div>
  </chat-reasoning>
  <ul v-if="rows.length" class="toolResults" :aria-label="semanticName">
    <li v-for="row in rows" :key="row.docId ?? row.assetId ?? row.folderId">
      <img v-if="row.assetId && ['image', 'video'].includes(row.mediaType ?? '')" :src="assetsApi.thumbnailUrl(row.assetId)" loading="lazy" alt="" />
      <button v-if="row.docId && openDocument" type="button" @click="openDocument(row.docId)">{{ row.title }}</button>
      <button v-else-if="row.assetId && openAsset" type="button" @click="openAsset(row.assetId)">{{ row.title }}</button>
      <span v-else>{{ row.title }}</span>
      <small v-if="row.tags.length">{{ row.tags.join(" · ") }}</small>
    </li>
  </ul>
  <div v-if="semanticName && tool.status === 'success' && !rows.length && Array.isArray(parsedResult) && !parsedResult.length" class="toolEmpty">没有匹配结果</div>
</template>

<script setup lang="ts">
import { computed, inject, onErrorCaptured, ref, shallowRef, watch, type Component } from "vue";
import { questionCard, nodeFocusCard } from "@/components/agent/toolCards";
import { IconChevronDown, IconChevronRight, IconCopy, IconTool } from "@tabler/icons-vue";
import chatReasoning from "@tdesign-vue-next/chat/es/chat-reasoning";
import { assetsApi } from "@/lib/assetsApi";
import { parseToolResult, semanticToolName, semanticToolRows } from "./toolCards/semanticTools";
import type { AgentToolCall } from "./types";
import messageMarkdown from "@/components/messageMarkdown.vue";

const { tool, projectId } = defineProps<{ tool: AgentToolCall; projectId: number }>();
const openDocument = inject<(id: string) => Promise<void>>("openAgentDocument");
const openAsset = inject<(id: string) => Promise<void>>("openAgentAsset");
const semanticName = computed(() => semanticToolName(tool));
const rows = computed(() => semanticToolRows(tool));
const parsedResult = computed(() => parseToolResult(tool.result));
const showDetails = computed(() => !!semanticName.value || canvasTools.has(tool.name));
const emit = defineEmits<{ copy: [content: string] }>();
const renderer = shallowRef<Component>();
const rendererError = ref("");
const canvasTools = new Set(["getCanvas", "findCanvasNodes", "getCanvasNodes", "getCanvasEdges", "getNodeTools", "addCanvas", "switchCanvas", "renameCanvas", "addNode", "deleteNodes", "moveNodes", "renameNodes", "connectNodes", "deleteEdges", "selectNodes", "arrangeCanvas", "fitCanvas", "nodeTools"]);
watch(() => [tool.name, tool.question?.callId] as const, ([name]) => {
  rendererError.value = "";
  // ACT: 媒体生成等工具会在内部通过 askUser 通道请求确认，问题卡片必须挂到发起调用的工具上。
  renderer.value = name === "askUser" || tool.question?.callId ? questionCard : canvasTools.has(name) ? nodeFocusCard : undefined;
}, { immediate: true });
onErrorCaptured(error => {
  if (!renderer.value) return;
  renderer.value = undefined;
  rendererError.value = error.message;
  return false;
});
const collapsed = defineModel<boolean>("collapsed", { default: true });
const toolStatusLabels = { running: "调用中…", success: "已完成", error: "调用失败", interrupted: "已中断" };
const toolCodeOptions = { maxHeight: 240, lineNumbers: false };
const args = computed(() => formatToolData(tool.args));
const result = computed(() => formatToolData(tool.result));

function formatToolData(value: unknown) {
  if (value === undefined) return;
  try {
    const parsed = typeof value === "string" ? parseToolResult(value) : value;
    if (parsed === undefined) throw new Error("无法解析工具输出");
    const content = JSON.stringify(parsed, (key, item) => /^(directory|cwd|filePath|workspaceDir|storageKey)$/i.test(key) || (key === "path" && typeof item === "string") ? undefined : item, 2) ?? "";
    // ACT: 超过 16K 字符只渲染完整文本，限制高亮与 token DOM 开销；更大数据量可改为虚拟行。
    return { content, markdown: content.length <= 16_384 ? `~~~json\n${content}\n~~~` : undefined };
  } catch {
    return { content: tool.status === "error" ? "操作失败，可调整输入后重试。" : "", markdown: undefined };
  }
}
</script>

<style scoped lang="scss">
.toolResults {
  margin: 4px 0;
  padding: 0 0 0 18px;
  list-style: none;
  li { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 4px 0; }
  img { width: 30px; height: 30px; object-fit: cover; border-radius: 5px; }
  button { border: 0; padding: 0; background: transparent; color: var(--el-color-primary); cursor: pointer; text-align: left; overflow-wrap: anywhere; }
  span, small { color: var(--el-text-color-secondary); overflow-wrap: anywhere; }
}
.toolEmpty { margin-left: 18px; font-size: 12px; color: var(--el-text-color-secondary); }

.toolCall {
  min-width: 0;
  :deep(.t-collapse-panel__icon) { color: var(--el-text-color-secondary); }

  .toolHeader {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
    color: var(--el-text-color-secondary);

    .toolName {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .toolState {
      flex-shrink: 0;
      font-size: 12px;
    }

    &[data-status="error"] .toolState { color: var(--el-color-danger); }
  }

  .toolDetails {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
    font-size: 12px;

    .toolLabel {
      display: flex;
      align-items: center;
      justify-content: space-between;
      color: var(--el-text-color-secondary);
    }

    .toolData {
      margin: 0 0 6px;
      font-size: 12px;
      line-height: 1.5;

      :deep([data-stream-markdown="code-block"]) {
        margin: 0;
        border-radius: var(--ui-radius);
      }

      :deep([data-stream-markdown="code-block-content"]) {
        overscroll-behavior: contain;
        pre {
          white-space: pre;
          overflow-wrap: normal;
        }
      }

      &.toolError :deep([data-stream-markdown="code-block"]) { border-color: var(--el-color-danger-light-5); }

      &.toolPlain {
        min-width: 0;
        max-width: 100%;
        max-height: 240px;
        padding: 12px;
        overflow: auto;
        overscroll-behavior: contain;
        white-space: pre;
        overflow-wrap: normal;
        font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
        color: var(--el-text-color-primary);
        background: var(--el-fill-color-light);
        border: 1px solid var(--el-border-color-lighter);
        border-radius: var(--ui-radius);

        &.toolError { border-color: var(--el-color-danger-light-5); }
      }
    }
  }
}
</style>
