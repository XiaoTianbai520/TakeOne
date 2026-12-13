<template>
  <input ref="picker" type="file" hidden multiple :accept="accept" @change="pick" />
  <section v-if="tasks.length && !minimized" class="uploadPanel" aria-label="上传资产">
    <div class="panelHeading">
      <strong>上传资产</strong>
      <span aria-live="polite">{{ completed }} / {{ tasks.length }} 已完成</span>
      <button class="iconAction" aria-label="收起上传面板" @click="minimized = true"><icon-minus :size="18" /></button>
      <button v-if="!running" class="iconAction" aria-label="关闭上传面板" @click="tasks = []"><icon-x :size="18" /></button>
    </div>
    <button class="dropZone" @click="picker?.click()">
      <span><icon-cloud-upload :size="20" /> 拖拽到此处或 <b>选择文件</b></span>
      每张图片不超过 50 MB，单个视频或音频不超过 500 MB
    </button>
    <div class="queue">
      <div v-for="task in tasks" :key="task.id" class="task">
        <icon-file-music v-if="task.kind === 'audio'" :size="24" />
        <icon-movie v-else-if="task.kind === 'video'" :size="24" />
        <icon-photo v-else :size="24" />
        <div class="taskInfo">
          <span :title="task.name">{{ task.name }}</span>
          <div class="progress">
            <small :class="{ danger: task.error }">{{ task.error || fileSize(task.bytes) }}</small>
            <progress v-if="task.status === '上传中'" :value="task.percent" max="100" :aria-label="task.name" />
          </div>
        </div>
        <button v-if="task.status === '失败'" class="retry" @click="retry(task)"><icon-refresh :size="15" />重试</button>
        <span v-else :class="{ success: task.status === '已完成' }">{{ task.status === "上传中" ? task.percent + "%" : task.status }}</span>
      </div>
    </div>
  </section>
  <button v-else-if="tasks.length" class="minimized secondary" @click="minimized = false">
    <icon-cloud-upload :size="18" />上传资产 {{ completed }} / {{ tasks.length }}
  </button>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from "vue";
import { IconCloudUpload, IconFileMusic, IconMinus, IconMovie, IconPhoto, IconRefresh, IconX } from "@tabler/icons-vue";
import { assetsApi, type AssetItemVO, type LibraryScope } from "@/lib/assetsApi";
import { assetError, displayName, fileSize } from "./assetDisplay";

const props = defineProps<{ library: LibraryScope; folderId?: string }>();
const emit = defineEmits<{ uploaded: [] }>();
const picker = ref<HTMLInputElement>();
const minimized = ref(false);
const formats = {
  image: ["png", "jpg", "jpeg", "webp", "gif", "bmp", "avif"],
  video: ["mp4", "webm", "mov", "mkv", "m4v"],
  audio: ["mp3", "wav", "ogg", "m4a", "aac", "flac", "opus"],
};
const accept = Object.values(formats).flat().map(ext => "." + ext).join(",");
type UploadTask = {
  id: number;
  name: string;
  kind?: AssetItemVO["mediaType"];
  bytes: number;
  file?: File;
  folderId?: string;
  percent: number;
  status: "等待中" | "上传中" | "已完成" | "失败" | "已跳过";
  error: string;
};
const tasks = ref<UploadTask[]>([]);
const completed = computed(() => tasks.value.filter(task => task.status === "已完成").length);
const running = ref(0);
const controller = new AbortController();
let sequence = 0;
let refreshTimer: number | undefined;

function pick() {
  if (picker.value?.files) enqueue(Array.from(picker.value.files));
  if (picker.value) picker.value.value = "";
}

function enqueue(files: File[]) {
  minimized.value = false;
  for (const file of files) {
    const ext = file.name.match(/\.([a-z0-9]+)$/i)?.[1]?.toLowerCase();
    const kind = (Object.keys(formats) as AssetItemVO["mediaType"][]).find(type => ext && formats[type].includes(ext));
    const limit = kind === "image" ? 50 : 500;
    const error = !kind ? "不支持此文件格式" : !file.size ? "文件为空" :
      file.size > limit * 1024 * 1024 ? `${fileSize(file.size)}，超过 ${limit} MB 上限` : "";
    tasks.value.push({
      id: ++sequence, kind, file: error ? undefined : file, bytes: file.size, name: displayName(file.name),
      folderId: props.folderId, percent: 0, status: error ? "已跳过" : "等待中", error,
    });
  }
  pump();
}

function retry(task: UploadTask) {
  task.error = "";
  task.percent = 0;
  task.status = "等待中";
  pump();
}

function pump() {
  if (controller.signal.aborted) return;
  while (running.value < 3) {
    const task = tasks.value.find(item => item.status === "等待中");
    if (!task?.file) break;
    void upload(task, task.file);
  }
}

async function upload(task: UploadTask, file: File) {
  task.status = "上传中";
  running.value++;
  try {
    await assetsApi.upload(props.library, file, {
      folderId: task.folderId, signal: controller.signal,
      onProgress: percent => { task.percent = Math.min(percent, 99); },
    });
    task.percent = 100;
    task.status = "已完成";
    task.file = undefined;
    clearTimeout(refreshTimer);
    refreshTimer = window.setTimeout(() => emit("uploaded"), 150);
  } catch (error) {
    task.error = assetError(error);
    task.status = "失败";
  } finally {
    running.value--;
    pump();
  }
}

onBeforeUnmount(() => {
  controller.abort();
  clearTimeout(refreshTimer);
});
defineExpose({ enqueue, choose: () => picker.value?.click() });
</script>

<style scoped lang="scss">
.uploadPanel, .minimized {
  position: absolute;
  right: 32px;
  bottom: 68px;
  z-index: 3;
  background: var(--tf-panel);
  border: 1px solid var(--tf-line-strong);
  box-shadow: var(--tf-shadow-float);
}
.uploadPanel {
  width: 426px;
  padding: 16px 20px;
  border-radius: 14px;
  font-size: 12px;
  color: var(--tf-text-2);
  .panelHeading, .task, .progress, .retry, .dropZone span { display: flex; align-items: center; gap: 10px; }
  .panelHeading {
    margin-bottom: 12px;
    strong { color: var(--tf-text); font-size: 16px; font-weight: 600; }
    span { margin-right: auto; }
  }
  .dropZone {
    width: 100%;
    padding: 14px 0;
    border: 1px dashed var(--tf-text-3);
    background: var(--tf-inset);
    color: var(--tf-text-2);
    font-size: 12px;
    span {
      justify-content: center;
      margin-bottom: 6px;
      color: var(--tf-text);
      font-size: 13px;
      b, svg { color: var(--tf-accent); font-weight: 500; }
    }
  }
  .queue {
    max-height: 40vh;
    overflow: auto;
    .task {
      min-height: 60px;
      border-bottom: 1px solid var(--tf-line);
      &:last-child { border: none; }
      .taskInfo {
        flex: 1;
        min-width: 0;
        span { display: block; color: var(--tf-text); font-size: 13px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
        .progress {
          margin-top: 4px;
          small { font-size: 12px; }
          progress { flex: 1; min-width: 0; height: 6px; accent-color: var(--tf-accent); }
        }
      }
      .retry { color: var(--tf-accent); gap: 4px; }
      .success { color: var(--tf-success); }
    }
  }
}
</style>
