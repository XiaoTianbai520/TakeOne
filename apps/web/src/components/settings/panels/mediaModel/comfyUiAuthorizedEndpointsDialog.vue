<template>
  <el-dialog
    v-model="visible"
    title="授权内网 ComfyUI 地址"
    width="min(620px, calc(100vw - 32px))"
    alignCenter
    appendToBody>
    <div class="authorizedEndpoints">
      <el-alert
        class="policyAlert"
        type="info"
        :closable="false"
        showIcon
        title="仅精确匹配的 scheme://host:port 内网或本机 ComfyUI 地址允许由 TakeOne 后端直连；通用 HTTP 媒体供应商仍受既有内网拦截策略约束。" />

      <div class="addRow">
        <el-input
          v-model="endpointUrl"
          class="urlInput"
          placeholder="精确地址，例如 http://127.0.0.1:8188"
          aria-label="授权 ComfyUI 地址"
          @keyup.enter="addEndpoint" />
        <el-input
          v-model="description"
          class="descInput"
          maxlength="256"
          placeholder="备注（选填）"
          aria-label="授权地址备注"
          @keyup.enter="addEndpoint" />
        <el-button type="primary" :loading="adding" @click="addEndpoint">添加授权</el-button>
      </div>

      <el-alert v-if="errorMessage" class="errorAlert" type="error" :title="errorMessage" :closable="false" showIcon />

      <el-table v-loading="loading" :data="endpoints" class="endpointTable" emptyText="暂未登记授权的内网 ComfyUI 地址">
        <el-table-column prop="endpointOrigin" label="精确服务地址" minWidth="220" />
        <el-table-column label="备注" minWidth="160">
          <template #default="{ row }">
            <span class="mutedText">{{ row.description || "—" }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90" align="right">
          <template #default="{ row }">
            <el-popconfirm
              title="移除后，指向该内网地址的 ComfyUI 连接将被拦截，已保存配置会保留。"
              confirmButtonText="移除"
              cancelButtonText="取消"
              @confirm="removeEndpoint(row.id)">
              <template #reference>
                <el-button text type="danger" :loading="removingId === row.id">移除</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, watch } from "vue";
import { ElMessage } from "element-plus";
import {
  addAuthorizedComfyUiEndpoint,
  deleteAuthorizedComfyUiEndpoint,
  extractApiError,
  listAuthorizedComfyUiEndpoints,
  type ComfyUiAuthorizedEndpoint,
} from "./comfyUiApi";

const visible = defineModel<boolean>({ default: false });

const endpoints = ref<ComfyUiAuthorizedEndpoint[]>([]);
const loading = ref(false);
const adding = ref(false);
const removingId = ref("");
const endpointUrl = ref("");
const description = ref("");
const errorMessage = ref("");

watch(visible, (open) => {
  if (open) {
    errorMessage.value = "";
    void loadEndpoints();
  }
});

async function loadEndpoints() {
  loading.value = true;
  errorMessage.value = "";
  try {
    endpoints.value = await listAuthorizedComfyUiEndpoints();
  } catch (error) {
    errorMessage.value = extractApiError(error, "读取授权内网地址失败");
  } finally {
    loading.value = false;
  }
}

async function addEndpoint() {
  if (adding.value) return;
  errorMessage.value = "";
  if (!endpointUrl.value.trim()) {
    errorMessage.value = "请填写精确的 ComfyUI 服务地址";
    return;
  }
  adding.value = true;
  try {
    const created = await addAuthorizedComfyUiEndpoint(endpointUrl.value, description.value);
    endpoints.value = [...endpoints.value, created];
    endpointUrl.value = "";
    description.value = "";
    ElMessage.success("授权内网地址已添加");
  } catch (error) {
    errorMessage.value = extractApiError(error, "添加授权内网地址失败");
  } finally {
    adding.value = false;
  }
}

async function removeEndpoint(id: string) {
  if (removingId.value) return;
  removingId.value = id;
  errorMessage.value = "";
  try {
    await deleteAuthorizedComfyUiEndpoint(id);
    endpoints.value = endpoints.value.filter((each) => each.id !== id);
    ElMessage.success("授权内网地址已移除");
  } catch (error) {
    errorMessage.value = extractApiError(error, "移除授权内网地址失败");
  } finally {
    removingId.value = "";
  }
}
</script>

<style lang="scss" scoped>
.authorizedEndpoints {
  display: flex;
  flex-direction: column;
  gap: 12px;

  .addRow {
    display: flex;
    gap: 8px;

    .urlInput {
      flex: 1.4;
    }

    .descInput {
      flex: 1;
    }
  }

  .mutedText {
    color: var(--el-text-color-secondary);
    font-size: 12px;
  }
}
</style>
