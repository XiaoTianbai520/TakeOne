<template>
  <el-dialog
    v-model="visible"
    :title="dialogTitle"
    width="min(560px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose>
    <el-form labelPosition="top" class="instanceForm" @submit.prevent="submit">
      <el-form-item label="实例名称">
        <el-input
          v-model="form.name"
          maxlength="128"
          placeholder="例如：工作室主 ComfyUI"
          aria-label="实例名称" />
      </el-form-item>

      <el-form-item label="服务地址">
        <el-input
          v-model="form.endpointUrl"
          placeholder="例如：http://127.0.0.1:8188 或 https://comfy.example.com"
          aria-label="服务地址" />
        <div class="fieldHint">
          <span v-if="form.scope === 'public'">公共实例可直接连接本机或局域网 ComfyUI 服务，不会自动写入个人实例的内网授权白名单。</span>
          <span v-else>连接本机或局域网 ComfyUI 前，需先由系统管理员在“授权内网地址”中登记精确地址。</span>
        </div>
      </el-form-item>

      <el-form-item label="认证方式">
        <el-select v-model="form.authType" class="fullWidth" aria-label="认证方式">
          <el-option label="无认证" value="none" />
          <el-option label="Bearer 令牌" value="bearer" />
          <el-option label="Basic 用户名与密码" value="basic" />
          <el-option label="自定义认证请求头" value="header" />
        </el-select>
      </el-form-item>

      <template v-if="form.authType === 'bearer'">
        <el-form-item label="Bearer 令牌">
          <el-input
            v-model="form.token"
            type="password"
            showPassword
            autocomplete="new-password"
            :disabled="form.clearCredentials"
            :placeholder="secretPlaceholder"
            aria-label="Bearer 令牌" />
        </el-form-item>
      </template>

      <template v-if="form.authType === 'basic'">
        <el-form-item label="认证用户名">
          <el-input
            v-model="form.username"
            autocomplete="off"
            :disabled="form.clearCredentials"
            placeholder="输入用户名"
            aria-label="认证用户名" />
        </el-form-item>
        <el-form-item label="认证密码">
          <el-input
            v-model="form.password"
            type="password"
            showPassword
            autocomplete="new-password"
            :disabled="form.clearCredentials"
            :placeholder="secretPlaceholder"
            aria-label="认证密码" />
        </el-form-item>
      </template>

      <template v-if="form.authType === 'header'">
        <el-form-item label="请求头名称">
          <el-input
            v-model="form.headerName"
            autocomplete="off"
            :disabled="form.clearCredentials"
            placeholder="例如：X-API-Key"
            aria-label="请求头名称" />
        </el-form-item>
        <el-form-item label="请求头密钥值">
          <el-input
            v-model="form.headerValue"
            type="password"
            showPassword
            autocomplete="new-password"
            :disabled="form.clearCredentials"
            :placeholder="secretPlaceholder"
            aria-label="请求头密钥值" />
        </el-form-item>
      </template>

      <div v-if="isEdit && editingInstance?.hasCredentials && form.authType !== 'none'" class="credentialRow">
        <el-text size="small" type="info">
          当前已保存脱敏凭据：{{ editingInstance.authSecretMasked || "••••••" }}（留空则保持不变）
        </el-text>
        <el-checkbox v-model="form.clearCredentials">清除已保存凭据</el-checkbox>
      </div>

      <template v-if="form.scope === 'public'">
        <el-form-item label="创作者访问范围">
          <el-radio-group v-model="form.accessPolicy" aria-label="创作者访问范围">
            <el-radio value="all_creators">全部创作者可用</el-radio>
            <el-radio value="selected_creators">仅指定创作者可用</el-radio>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="form.accessPolicy === 'selected_creators'" label="授权创作者">
          <el-select
            v-model="form.grantedUserIds"
            class="fullWidth"
            multiple
            filterable
            collapseTags
            collapseTagsTooltip
            :loading="loadingCreators"
            placeholder="选择允许使用此公共实例的创作者"
            aria-label="授权创作者">
            <el-option
              v-for="creator in creators"
              :key="creator.id"
              :label="`${creator.nickname} (${creator.username})`"
              :value="creator.id" />
          </el-select>
        </el-form-item>
      </template>

      <el-form-item label="启用状态">
        <el-switch v-model="form.enabled" aria-label="启用实例" />
      </el-form-item>

      <el-alert
        v-if="probeResult"
        class="statusAlert"
        :type="probeAlertType"
        :title="probeAlertTitle"
        :description="probeResult.message"
        :closable="false"
        showIcon />

      <el-alert
        v-if="submitError"
        class="statusAlert"
        type="error"
        :title="submitError"
        :closable="false"
        showIcon />
    </el-form>

    <template #footer>
      <div class="dialogFooter">
        <el-button :loading="testing" :disabled="saving" @click="runConnectionTest">测试连接</el-button>
        <div class="footerRight">
          <el-button :disabled="saving || testing" @click="visible = false">取消</el-button>
          <el-button type="primary" :loading="saving" :disabled="testing" @click="submit">
            {{ isEdit ? "保存更改" : "添加实例" }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import {
  buildComfyUiInstancePayload,
  buildComfyUiProbePayload,
  createComfyUiInstance,
  extractApiError,
  getComfyUiStatusMeta,
  listActiveCreators,
  testComfyUiConnection,
  updateComfyUiInstance,
  type ComfyUiInstance,
  type ComfyUiInstanceFormState,
  type ComfyUiInstanceScope,
  type ComfyUiProbeResult,
  type CreatorOption,
} from "./comfyUiApi";

const visible = defineModel<boolean>({ default: false });
const props = defineProps<{
  scope: ComfyUiInstanceScope;
  instance?: ComfyUiInstance;
}>();
const emit = defineEmits<{ saved: [instance: ComfyUiInstance] }>();

const form = reactive<ComfyUiInstanceFormState>({
  name: "",
  scope: "personal",
  endpointUrl: "",
  authType: "none",
  token: "",
  username: "",
  password: "",
  headerName: "",
  headerValue: "",
  clearCredentials: false,
  enabled: true,
  accessPolicy: "all_creators",
  grantedUserIds: [],
});

const creators = ref<CreatorOption[]>([]);
const loadingCreators = ref(false);
const saving = ref(false);
const testing = ref(false);
const submitError = ref("");
const probeResult = ref<ComfyUiProbeResult | null>(null);

const editingInstance = computed(() => props.instance);
const isEdit = computed(() => Boolean(props.instance));
const dialogTitle = computed(() => {
  const scopeLabel = form.scope === "public" ? "公共 ComfyUI 实例" : "个人 ComfyUI 实例";
  return isEdit.value ? `编辑${scopeLabel}` : `添加${scopeLabel}`;
});
const secretPlaceholder = computed(() =>
  isEdit.value && editingInstance.value?.hasCredentials
    ? "留空以保留已保存凭据"
    : "输入访问凭据（不会以明文回显）",
);
const probeAlertType = computed(() => {
  if (!probeResult.value) return "info";
  const mapped = getComfyUiStatusMeta(probeResult.value.status).type;
  return mapped === "danger" ? "error" : mapped;
});
const probeAlertTitle = computed(() => {
  if (!probeResult.value) return "";
  const statusLabel = getComfyUiStatusMeta(probeResult.value.status).label;
  return `${statusLabel}（耗时 ${probeResult.value.latencyMs} ms）`;
});

watch(
  visible,
  (open) => {
    if (!open) return;
    resetForm();
    if (form.scope === "public") {
      void loadCreators();
    }
  },
  { immediate: true },
);

function resetForm() {
  submitError.value = "";
  probeResult.value = null;
  const target = props.instance;
  if (target) {
    form.name = target.name;
    form.scope = target.scope;
    form.endpointUrl = target.endpointUrl;
    form.authType = target.authType;
    form.token = "";
    form.username = target.authUsername ?? "";
    form.password = "";
    form.headerName = target.authHeaderName ?? "";
    form.headerValue = "";
    form.clearCredentials = false;
    form.enabled = target.enabled;
    form.accessPolicy = target.accessPolicy;
    form.grantedUserIds = Array.isArray(target.grantedUserIds) ? [...target.grantedUserIds] : [];
  } else {
    form.name = "";
    form.scope = props.scope;
    form.endpointUrl = "";
    form.authType = "none";
    form.token = "";
    form.username = "";
    form.password = "";
    form.headerName = "";
    form.headerValue = "";
    form.clearCredentials = false;
    form.enabled = true;
    form.accessPolicy = props.scope === "public" ? "all_creators" : "owner_only";
    form.grantedUserIds = [];
  }
}

async function loadCreators() {
  loadingCreators.value = true;
  try {
    creators.value = await listActiveCreators();
  } catch (error) {
    ElMessage.error(extractApiError(error, "读取创作者列表失败"));
  } finally {
    loadingCreators.value = false;
  }
}

async function runConnectionTest() {
  if (testing.value) return;
  submitError.value = "";
  if (!form.endpointUrl.trim()) {
    submitError.value = "请先填写 ComfyUI 服务地址";
    return;
  }
  testing.value = true;
  try {
    const payload = buildComfyUiProbePayload(form, editingInstance.value?.id);
    probeResult.value = await testComfyUiConnection(payload);
  } catch (error) {
    submitError.value = extractApiError(error, "检测 ComfyUI 连接失败");
  } finally {
    testing.value = false;
  }
}

async function submit() {
  if (saving.value) return;
  submitError.value = "";
  if (!form.name.trim()) {
    submitError.value = "请填写 ComfyUI 实例名称";
    return;
  }
  if (!form.endpointUrl.trim()) {
    submitError.value = "请填写 ComfyUI 服务地址";
    return;
  }
  saving.value = true;
  try {
    const payload = buildComfyUiInstancePayload(form, isEdit.value, editingInstance.value?.revision);
    const saved = isEdit.value && editingInstance.value
      ? await updateComfyUiInstance(editingInstance.value.id, payload)
      : await createComfyUiInstance(payload);
    ElMessage.success(isEdit.value ? "ComfyUI 实例已更新" : "ComfyUI 实例已添加");
    emit("saved", saved);
    visible.value = false;
  } catch (error) {
    submitError.value = extractApiError(error, isEdit.value ? "更新 ComfyUI 实例失败" : "添加 ComfyUI 实例失败");
  } finally {
    saving.value = false;
  }
}
</script>

<style lang="scss" scoped>
.instanceForm {
  .fullWidth {
    width: 100%;
  }

  .fieldHint {
    margin-top: 4px;
    color: var(--el-text-color-secondary);
    font-size: 12px;
    line-height: 1.5;
  }

  .credentialRow {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 14px;
  }

  .statusAlert {
    margin-top: 8px;
  }
}

.dialogFooter {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;

  .footerRight {
    display: flex;
    gap: 8px;
  }
}
</style>
