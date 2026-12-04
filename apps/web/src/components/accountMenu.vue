<template>
  <el-dropdown class="accountMenu" trigger="click" :placement="compact ? 'right-end' : 'bottom-end'" :showArrow="false" @command="handleCommand">
    <button class="accountTrigger" :class="{ compact }" type="button" :title="compact ? displayText : undefined" :aria-label="`当前账号 ${displayText}`" aria-haspopup="menu">
      <span class="avatar" aria-hidden="true">{{ initial }}</span>
      <template v-if="!compact">
        <span class="accountName">{{ displayText }}</span>
        <el-tag v-if="user?.role === 'admin'" size="small" effect="plain" class="roleTag">管理员</el-tag>
        <icon-chevron-down :size="14" aria-hidden="true" />
      </template>
    </button>
    <template #dropdown>
      <el-dropdown-menu>
        <el-dropdown-item command="profile" :icon="IconUser">个人资料</el-dropdown-item>
        <el-dropdown-item command="password" :icon="IconKey">修改密码</el-dropdown-item>
        <el-dropdown-item command="admin" v-if="user?.role === 'admin'" :icon="IconUsers" divided>用户与系统管理</el-dropdown-item>
        <el-dropdown-item command="logout" :icon="IconLogout" divided>退出登录</el-dropdown-item>
      </el-dropdown-menu>
    </template>
  </el-dropdown>

  <el-dialog v-model="profileVisible" title="个人资料" width="min(420px, calc(100vw - 32px))" alignCenter appendToBody>
    <el-form labelPosition="top" @submit.prevent>
      <el-form-item label="用户名">
        <el-input :modelValue="user?.username ?? ''" disabled />
      </el-form-item>
      <el-form-item label="昵称" :error="profileError">
        <el-input v-model="nickname" maxlength="32" showWordLimit placeholder="1-32 个字符" :disabled="savingProfile" @keyup.enter="saveProfile" />
      </el-form-item>
      <p class="dialogHint">项目成员列表与协作界面会优先显示“昵称 (用户名)”。</p>
    </el-form>
    <template #footer>
      <el-button @click="profileVisible = false">取消</el-button>
      <el-button type="primary" :loading="savingProfile" @click="saveProfile">保存</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="passwordVisible" title="修改密码" width="min(420px, calc(100vw - 32px))" alignCenter appendToBody>
    <el-form labelPosition="top" @submit.prevent>
      <el-form-item label="当前密码">
        <el-input v-model="passwordForm.old" type="password" autocomplete="current-password" showPasswordOn="click" />
      </el-form-item>
      <el-form-item label="新密码" :error="passwordError">
        <el-input v-model="passwordForm.next" type="password" autocomplete="new-password" showPasswordOn="click" placeholder="8–72 个字符" />
      </el-form-item>
      <el-form-item label="确认新密码">
        <el-input v-model="passwordForm.confirm" type="password" autocomplete="new-password" showPasswordOn="click" />
      </el-form-item>
      <p class="dialogHint">修改后，你在其他设备上的登录会立即失效。</p>
    </el-form>
    <template #footer>
      <el-button @click="passwordVisible = false">取消</el-button>
      <el-button type="primary" :loading="savingPassword" @click="savePassword">修改密码</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import axios from "axios";
import { ElMessage } from "element-plus";
import { IconChevronDown, IconKey, IconLogout, IconUser, IconUsers } from "@tabler/icons-vue";
import { changePassword, currentUser, displayName, isNewPasswordValid, logout, updateProfile } from "@/stores/auth";

defineProps<{ compact?: boolean }>();
const emit = defineEmits<{ logout: []; openAdmin: [] }>();
const user = computed(() => currentUser.value);
const displayText = computed(() => currentUser.value ? displayName(currentUser.value) : "未登录");
const initial = computed(() => (currentUser.value?.username || "?").slice(0, 1).toUpperCase());
const profileVisible = ref(false);
const passwordVisible = ref(false);
const nickname = ref("");
const profileError = ref("");
const passwordError = ref("");
const savingProfile = ref(false);
const savingPassword = ref(false);
const passwordForm = reactive({ old: "", next: "", confirm: "" });

watch(profileVisible, visible => { if (visible) { nickname.value = currentUser.value?.nickname ?? ""; profileError.value = ""; } });
watch(passwordVisible, visible => { if (visible) { Object.assign(passwordForm, { old: "", next: "", confirm: "" }); passwordError.value = ""; } });

function errorText(error: unknown, fallback: string) {
  return axios.isAxiosError<{ message?: string }>(error) ? error.response?.data?.message || fallback : error instanceof Error ? error.message : fallback;
}

async function handleCommand(command: string) {
  if (command === "profile") profileVisible.value = true;
  else if (command === "password") passwordVisible.value = true;
  else if (command === "admin") emit("openAdmin");
  else if (command === "logout") {
    try { await logout(); }
    finally { emit("logout"); }
  }
}

async function saveProfile() {
  const value = nickname.value.trim();
  if (!value || value.length > 32) { profileError.value = "昵称需为 1-32 个字符"; return; }
  savingProfile.value = true;
  try {
    await updateProfile(value);
    ElMessage.success("个人资料已更新");
    profileVisible.value = false;
  } catch (error) { profileError.value = errorText(error, "个人资料更新失败"); }
  finally { savingProfile.value = false; }
}

async function savePassword() {
  passwordError.value = "";
  if (!passwordForm.old) { passwordError.value = "请输入当前密码"; return; }
  if (!isNewPasswordValid(passwordForm.next)) { passwordError.value = "新密码长度需为 8–72 个字符"; return; }
  if (passwordForm.next === passwordForm.old) { passwordError.value = "新密码不能与当前密码相同"; return; }
  if (passwordForm.next !== passwordForm.confirm) { passwordError.value = "两次输入的新密码不一致"; return; }
  savingPassword.value = true;
  try {
    await changePassword(passwordForm.old, passwordForm.next);
    ElMessage.success("密码已修改，其他设备上的登录已失效");
    passwordVisible.value = false;
  } catch (error) { passwordError.value = errorText(error, "密码修改失败"); }
  finally { savingPassword.value = false; }
}
</script>

<style lang="scss" scoped>
.accountMenu { display: inline-flex; min-width: 0; }
.accountTrigger {
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: min(260px, 100%);
  height: 34px;
  padding: 0 10px 0 4px;
  border: 1px solid var(--tf-line);
  border-radius: 999px;
  background: var(--tf-panel);
  color: var(--tf-text-2);
  font: inherit;
  font-size: 12.5px;
  cursor: pointer;
  transition: border-color 140ms ease, color 140ms ease;
  &:hover { border-color: var(--tf-line-strong); color: var(--tf-text); }
  &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }
  .avatar {
    display: grid;
    place-items: center;
    flex: none;
    width: 26px;
    height: 26px;
    border-radius: 50%;
    background: linear-gradient(135deg, #3a4d7a, #5b3f6e);
    color: #fff;
    font-size: 11.5px;
  }
  .accountName { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .roleTag { flex: none; }
  > svg { flex: none; }
  &.compact {
    justify-content: center;
    width: 40px;
    height: 40px;
    padding: 0;
    border-color: transparent;
    border-radius: 10px;
    background: transparent;
    &:hover { background: var(--tf-panel-2); }
    .avatar { width: 30px; height: 30px; }
  }
}
.dialogHint { margin: 0; color: var(--el-text-color-secondary); font-size: 12px; }
</style>
