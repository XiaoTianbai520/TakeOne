<template>
  <div class="accountPanel">
    <section class="profileCard" aria-labelledby="profileTitle">
      <div class="profileHead">
        <span class="avatar" aria-hidden="true">{{ initial }}</span>
        <div class="profileText">
          <h3 id="profileTitle">{{ user ? displayName(user) : "未登录" }}</h3>
          <p>{{ user?.role === "admin" ? "系统管理员" : "普通用户" }} · 注册于 {{ joinedAt }}</p>
        </div>
        <el-tag :type="user?.role === 'admin' ? 'warning' : 'info'" effect="plain">{{ user?.role === "admin" ? "管理员" : "成员" }}</el-tag>
      </div>
      <el-form labelPosition="top" class="profileForm" @submit.prevent="saveProfile">
        <el-form-item label="用户名">
          <el-input :modelValue="user?.username ?? ''" disabled />
        </el-form-item>
        <el-form-item label="昵称" :error="profileError">
          <el-input v-model="nickname" maxlength="32" showWordLimit placeholder="1-32 个字符" :disabled="savingProfile" />
        </el-form-item>
        <el-button type="primary" nativeType="submit" :loading="savingProfile" class="inlineAction">保存资料</el-button>
      </el-form>
    </section>

    <section class="passwordCard" aria-labelledby="passwordTitle">
      <h3 id="passwordTitle">修改密码</h3>
      <p class="description">修改后，你在其他设备上的登录会立即失效，当前设备保持登录。</p>
      <el-form labelPosition="top" class="passwordForm" @submit.prevent="savePassword">
        <el-form-item label="当前密码">
          <el-input v-model="passwordForm.old" type="password" autocomplete="current-password" showPasswordOn="click" :disabled="savingPassword" />
        </el-form-item>
        <el-form-item label="新密码" :error="passwordError">
          <el-input v-model="passwordForm.next" type="password" autocomplete="new-password" showPasswordOn="click" placeholder="8–72 个字符" :disabled="savingPassword" />
        </el-form-item>
        <el-form-item label="确认新密码">
          <el-input v-model="passwordForm.confirm" type="password" autocomplete="new-password" showPasswordOn="click" :disabled="savingPassword" />
        </el-form-item>
        <el-button type="primary" nativeType="submit" :loading="savingPassword" class="inlineAction">修改密码</el-button>
      </el-form>
    </section>

    <section class="sessionCard" aria-labelledby="sessionTitle">
      <h3 id="sessionTitle">登录会话</h3>
      <p class="description">退出后需要重新输入用户名和密码。</p>
      <el-button :icon="IconLogout" :loading="loggingOut" @click="signOut">退出登录</el-button>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useRouter } from "vue-router";
import axios from "axios";
import { ElMessage } from "element-plus";
import { IconLogout } from "@tabler/icons-vue";
import { changePassword, currentUser, displayName, isNewPasswordValid, logout, updateProfile } from "@/stores/auth";

const router = useRouter();
const user = computed(() => currentUser.value);
const initial = computed(() => (user.value?.username || "?").slice(0, 1).toUpperCase());
const joinedAt = computed(() => user.value?.createdAt ? new Date(user.value.createdAt).toLocaleDateString("zh-CN", { hour12: false }) : "—");
const nickname = ref(user.value?.nickname ?? "");
const profileError = ref("");
const passwordError = ref("");
const savingProfile = ref(false);
const savingPassword = ref(false);
const loggingOut = ref(false);
const passwordForm = reactive({ old: "", next: "", confirm: "" });

watch(user, value => { if (value) nickname.value = value.nickname; });

function errorText(error: unknown, fallback: string) {
  return axios.isAxiosError<{ message?: string }>(error) ? error.response?.data?.message || fallback : error instanceof Error ? error.message : fallback;
}

async function saveProfile() {
  const value = nickname.value.trim();
  if (!value || value.length > 32) { profileError.value = "昵称需为 1-32 个字符"; return; }
  profileError.value = "";
  savingProfile.value = true;
  try {
    await updateProfile(value);
    ElMessage.success("个人资料已更新");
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
    Object.assign(passwordForm, { old: "", next: "", confirm: "" });
    ElMessage.success("密码已修改，其他设备上的登录已失效");
  } catch (error) { passwordError.value = errorText(error, "密码修改失败"); }
  finally { savingPassword.value = false; }
}

async function signOut() {
  if (loggingOut.value) return;
  loggingOut.value = true;
  try {
    await logout();
    await router.replace("/login");
  } catch (error) { ElMessage.error(errorText(error, "退出登录失败")); }
  finally { loggingOut.value = false; }
}
</script>

<style lang="scss" scoped>
.accountPanel {
  display: flex;
  flex-direction: column;
  gap: 20px;
  padding: 0 4px 8px;

  h3 { margin: 0; color: var(--el-text-color-primary); font-size: 14px; font-weight: 600; }
  .description { margin: 6px 0 14px; color: var(--el-text-color-secondary); font-size: 12.5px; line-height: 1.6; }
  .inlineAction { align-self: flex-start; }

  .profileCard,
  .passwordCard,
  .sessionCard {
    padding: 16px 18px;
    border: 1px solid var(--tf-line);
    border-radius: var(--tf-r-card);
    background: var(--tf-glass-card);
    box-shadow: inset 0 1px 0 var(--tf-specular-ring);
  }
  .profileHead {
    display: flex;
    align-items: center;
    gap: 14px;
    margin-bottom: 16px;
    .avatar {
      display: grid;
      place-items: center;
      flex: none;
      width: 44px;
      height: 44px;
      border-radius: 50%;
      background: linear-gradient(135deg, var(--tf-accent), color-mix(in srgb, var(--tf-accent) 62%, #1d2638));
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.34), 0 6px 16px var(--tf-accent-soft);
      color: #fff;
      font-size: 18px;
      font-weight: 600;
    }
    .profileText { flex: 1; min-width: 0; }
    p { margin: 4px 0 0; color: var(--el-text-color-secondary); font-size: 12px; }
  }
  .profileForm :deep(.el-form-item),
  .passwordForm :deep(.el-form-item) { margin-bottom: 14px; }
  .passwordForm { max-width: 420px; }
}
</style>