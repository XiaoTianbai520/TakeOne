<template>
  <el-dialog v-model="open" class="projectImportDialog" title="添加到项目" width="440px" alignCenter appendToBody :closeOnClickModal="false" :closeOnPressEscape="!busy" :showClose="!busy" @closed="emit('close')">
    <p>副本会保留预设标签，自定义标签留在个人资产库。</p>
    <el-select v-model="projectId" placeholder="选择项目" filterable :loading="loading" aria-label="目标项目">
      <el-option v-for="project in projects" :key="project.id!" :value="project.id!" :label="project.name" />
    </el-select>
    <p v-if="failed" role="alert">项目列表加载失败。<el-button text @click="load">重试</el-button></p>
    <template #footer>
      <el-button :disabled="busy" @click="open = false">取消</el-button>
      <el-button type="primary" :disabled="!projectId" :loading="busy" @click="submit">添加到项目</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { assetsApi } from "@/lib/assetsApi";
import { useWorkspaceStore } from "@/stores/workspace";
import { useAssetLibraryStore } from "@/stores/assetLibrary";
import { assetError } from "./assetDisplay";

const props = defineProps<{ assetId: string }>();
const emit = defineEmits<{ close: [] }>();
const workspace = useWorkspaceStore();
const store = useAssetLibraryStore();
const open = ref(true);
const loading = ref(true);
const failed = ref(false);
const busy = ref(false);
const projectId = ref<number>();
const projects = computed(() => workspace.projectList.filter(item => item.id !== null));

async function load() {
  loading.value = true;
  failed.value = false;
  try { await workspace.loadProjects(); }
  catch { failed.value = true; }
  finally { loading.value = false; }
}

async function submit() {
  if (!projectId.value || busy.value) return;
  const targetProjectId = projectId.value;
  busy.value = true;
  try {
    await assetsApi.transfer(props.assetId, { targetScope: "project", targetProjectId });
    store.invalidate({ scope: "project", projectId: targetProjectId });
    ElMessage.success("已添加到项目，仅继承预设标签");
    open.value = false;
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { busy.value = false; }
}

onMounted(load);
</script>
