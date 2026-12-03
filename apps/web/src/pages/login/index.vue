<template>
  <main class="loginPage">
    <section class="brandPane" aria-label="TakeOne">
      <div class="brandGrid" aria-hidden="true" />
      <div class="brandGlow" aria-hidden="true" />
      <div class="brandTop">
        <img class="brandGlyph" :src="logoUrl" alt="" />
        <span class="brandWord">TakeOne</span>
        <span class="brandBadge">STUDIO</span>
      </div>
      <div class="brandMain">
        <p class="brandEyebrow">AI SHORT DRAMA WORKSPACE</p>
        <h1 class="brandHeadline">把一句话，<br />变成一整部短剧。</h1>
        <p class="brandDesc">剧本、分镜、画面与配音在同一条画布上完成，<br />重复劳动交给 Agent。</p>
        <div class="brandChips" aria-label="支持的内容类型">
          <span><i class="typeText" />文本</span>
          <span><i class="typeImage" />图像</span>
          <span><i class="typeVideo" />视频</span>
          <span><i class="typeAudio" />音频</span>
        </div>
      </div>
      <div class="brandFoot">
        <span>v1.1.0 · 私有部署版</span>
        <span>11 个 Agent 工具 · 7 类画布节点</span>
      </div>
    </section>

    <section class="formPane" aria-label="登录">
      <div class="formCard">
        <div v-if="loadingBootstrap" class="formLoading" role="status"><span class="spin" aria-hidden="true" />正在读取登录配置…</div>
        <template v-else>
          <transition name="paneFade" mode="out-in">
            <form v-if="mode === 'login'" key="login" class="authForm" novalidate @submit.prevent="submitLogin">
              <h2 class="formTitle">登录工作台</h2>
              <p class="formSub">使用工作室分配的账号继续创作。</p>
              <label class="fieldLabel" for="loginUsername">用户名</label>
              <div class="field" :class="{ focus: focusField === 'username', error: !!submitError }">
                <icon-user :size="16" aria-hidden="true" />
                <input id="loginUsername" ref="usernameInput" v-model="loginForm.username" name="username" autocomplete="username" :placeholder="hasUsers ? '请输入用户名' : '请输入管理员用户名'" :disabled="submitting" @focus="focusField = 'username'" @blur="focusField = ''" />
              </div>
              <label class="fieldLabel" for="loginPassword">密码</label>
              <div class="field" :class="{ focus: focusField === 'password', error: !!submitError }">
                <icon-lock :size="16" aria-hidden="true" />
                <input id="loginPassword" v-model="loginForm.password" :type="showPassword ? 'text' : 'password'" name="password" autocomplete="current-password" placeholder="请输入密码" :disabled="submitting" @focus="focusField = 'password'" @blur="focusField = ''" />
                <button class="eyeButton" type="button" :aria-label="showPassword ? '隐藏密码' : '显示密码'" :aria-pressed="showPassword" @click="showPassword = !showPassword"><component :is="showPassword ? IconEyeOff : IconEye" :size="16" /></button>
              </div>
              <div class="formRow">
                <el-checkbox v-model="loginForm.rememberMe" :disabled="submitting">记住我</el-checkbox>
                <button class="linkButton" type="button" :aria-expanded="forgotVisible" @click="forgotVisible = !forgotVisible">忘记密码？</button>
              </div>
              <div v-if="forgotVisible" class="forgotTip" role="status">请联系系统管理员在后台重置密码。</div>
              <button class="primaryButton" type="submit" :disabled="submitting">
                <span v-if="submitting" class="spin" aria-hidden="true" />{{ submitting ? "登录中" : "登录" }}
              </button>
              <p v-if="submitError" class="formError" role="alert">{{ submitError }}</p>
              <template v-if="canRegister">
                <div class="formDivider">首次使用 TakeOne？</div>
                <button class="ghostButton" type="button" :disabled="submitting" @click="switchMode('register')">创建账号</button>
              </template>
              <p v-else-if="bootstrap?.hasUsers" class="formHelp">管理员已关闭公开注册，如需新账号请联系系统管理员。</p>
              <p v-else class="formHelp">遇到问题？联系工作室管理员。</p>
            </form>

            <form v-else key="register" class="authForm" novalidate @submit.prevent="submitRegister">
              <h2 class="formTitle">创建账号</h2>
              <p class="formSub">{{ bootstrap?.hasUsers ? "注册后即可拥有独立的模型配置与个人空间。" : "这是本系统第一个账号，将自动成为系统管理员。" }}</p>
              <label class="fieldLabel" for="registerUsername">用户名</label>
              <div class="field" :class="{ focus: focusField === 'username', error: !!usernameError }">
                <icon-user :size="16" aria-hidden="true" />
                <input id="registerUsername" ref="usernameInput" v-model="signup.username" name="username" autocomplete="username" placeholder="3-32 位字母、数字、_ 或 -" :disabled="submitting" @focus="focusField = 'username'" @blur="focusField = ''" />
              </div>
              <p v-if="usernameError" class="fieldHint" role="alert">{{ usernameError }}</p>
              <label class="fieldLabel" for="registerNickname">昵称（选填）</label>
              <div class="field" :class="{ focus: focusField === 'nickname' }">
                <icon-mood-smile :size="16" aria-hidden="true" />
                <input id="registerNickname" v-model="signup.nickname" name="nickname" autocomplete="nickname" placeholder="展示给协作成员，默认同用户名" maxlength="32" :disabled="submitting" @focus="focusField = 'nickname'" @blur="focusField = ''" />
              </div>
              <label class="fieldLabel" for="registerPassword">密码</label>
              <div class="field" :class="{ focus: focusField === 'password', error: !!passwordError }">
                <icon-lock :size="16" aria-hidden="true" />
                <input id="registerPassword" v-model="signup.password" :type="showPassword ? 'text' : 'password'" name="new-password" autocomplete="new-password" placeholder="8–72 个字符密码" :disabled="submitting" @focus="focusField = 'password'" @blur="focusField = ''" />
                <button class="eyeButton" type="button" :aria-label="showPassword ? '隐藏密码' : '显示密码'" :aria-pressed="showPassword" @click="showPassword = !showPassword"><component :is="showPassword ? IconEyeOff : IconEye" :size="16" /></button>
              </div>
              <label class="fieldLabel" for="registerConfirm">确认密码</label>
              <div class="field" :class="{ focus: focusField === 'confirm', error: !!passwordError }">
                <icon-lock :size="16" aria-hidden="true" />
                <input id="registerConfirm" v-model="signup.confirm" :type="showPassword ? 'text' : 'password'" name="confirm-password" autocomplete="new-password" placeholder="再次输入密码" :disabled="submitting" @focus="focusField = 'confirm'" @blur="focusField = ''" />
              </div>
              <p v-if="passwordError" class="fieldHint" role="alert">{{ passwordError }}</p>
              <div class="formRow">
                <el-checkbox v-model="signup.rememberMe" :disabled="submitting">记住我</el-checkbox>
              </div>
              <button class="primaryButton" type="submit" :disabled="submitting">
                <span v-if="submitting" class="spin" aria-hidden="true" />{{ submitting ? "注册中" : "注册并登录" }}
              </button>
              <p v-if="submitError" class="formError" role="alert">{{ submitError }}</p>
              <div class="formDivider">已有账号？</div>
              <button class="ghostButton" type="button" :disabled="submitting" @click="switchMode('login')">返回登录</button>
            </form>
          </transition>
        </template>
      </div>
      <footer class="formFoot"><span>私有部署 · 仅限授权成员</span><span>v1.1.0</span></footer>
    </section>
  </main>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from "vue";
import axios from "axios";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { IconEye, IconEyeOff, IconLock, IconMoodSmile, IconUser } from "@tabler/icons-vue";
import logoUrl from "@toonflow/assets/logo.svg";
import { bootstrapState, fetchBootstrap, isNewPasswordValid, login as loginAccount, register, type AuthUser } from "@/stores/auth";

type Mode = "login" | "register";
type FocusField = "" | "username" | "nickname" | "password" | "confirm";

const route = useRoute();
const router = useRouter();
const bootstrap = computed(() => bootstrapState.value);
const loadingBootstrap = ref(true);
const mode = ref<Mode>("login");
const submitting = ref(false);
const submitError = ref("");
const usernameError = ref("");
const passwordError = ref("");
const forgotVisible = ref(false);
const showPassword = ref(false);
const focusField = ref<FocusField>("");
const usernameInput = ref<HTMLInputElement>();
const loginForm = reactive({ username: "", password: "", rememberMe: false });
const signup = reactive({ username: "", nickname: "", password: "", confirm: "", rememberMe: false });

const canRegister = computed(() => !!bootstrap.value && (bootstrap.value.allowRegistration || !bootstrap.value.hasUsers));
const hasUsers = computed(() => bootstrap.value?.hasUsers === true);

onMounted(async () => {
  try { await fetchBootstrap(); }
  catch (error) { submitError.value = errorText(error, "读取登录配置失败，请刷新重试"); }
  finally { loadingBootstrap.value = false; }
});

function errorText(error: unknown, fallback: string) {
  if (axios.isAxiosError<{ message?: string; data?: { code?: string } | null }>(error)) {
    const status = error.response?.status;
    const code = error.response?.data?.data?.code;
    if (status === 403 && code === "REGISTRATION_CLOSED") return "管理员已关闭公开注册，请联系系统管理员";
    if (status === 409 && code === "EEXIST") return "该用户名已被占用，请换一个";
    if (status === 429) return "尝试过于频繁，请稍后再试";
    if (code === "USER_DISABLED") return "账号已被禁用，请联系管理员";
    return error.response?.data?.message || fallback;
  }
  return error instanceof Error && error.message && !["Network Error", "timeout of 15000ms exceeded"].includes(error.message) ? error.message : "网络异常，请重试";
}

function switchMode(next: Mode) {
  if (submitting.value) return;
  mode.value = next;
  submitError.value = "";
  usernameError.value = "";
  passwordError.value = "";
  forgotVisible.value = false;
  signup.confirm = "";
  void nextTick(() => usernameInput.value?.focus());
}

function enter(user: AuthUser) {
  const redirect = typeof route.query.redirect === "string" && route.query.redirect.startsWith("/") && !route.query.redirect.startsWith("//")
    ? route.query.redirect : null;
  void router.replace(redirect ?? (user.helloCompleted ? "/home" : "/hello"));
}

async function submitLogin() {
  if (submitting.value) return;
  submitError.value = "";
  const username = loginForm.username.trim();
  if (!username) { submitError.value = "请输入用户名"; usernameInput.value?.focus(); return; }
  if (!loginForm.password) { submitError.value = "请输入密码"; return; }
  submitting.value = true;
  try {
    enter(await loginAccount({ username, password: loginForm.password, rememberMe: loginForm.rememberMe }));
  } catch (error) {
    // 统一文案：不区分账号不存在与密码错误。
    submitError.value = errorText(error, "用户名或密码不正确");
    loginForm.password = "";
  } finally { submitting.value = false; }
}

async function submitRegister() {
  if (submitting.value) return;
  submitError.value = "";
  usernameError.value = "";
  passwordError.value = "";
  const username = signup.username.trim();
  const nickname = signup.nickname.trim();
  if (!/^[a-zA-Z0-9_-]{3,32}$/.test(username)) { usernameError.value = "用户名需为 3-32 位字母、数字、下划线或连字符"; return; }
  if (nickname && nickname.length > 32) { usernameError.value = "昵称不能超过 32 个字符"; return; }
  if (!isNewPasswordValid(signup.password)) { passwordError.value = "密码长度需为 8–72 个字符"; return; }
  if (signup.password !== signup.confirm) { passwordError.value = "两次输入的密码不一致"; return; }
  submitting.value = true;
  try {
    const user = await register({ username, nickname: nickname || undefined, password: signup.password, rememberMe: signup.rememberMe });
    if (!hasUsers.value) ElMessage.success("首个账号已注册，你已成为系统管理员");
    enter(user);
  } catch (error) {
    submitError.value = errorText(error, "注册失败，请重试");
  } finally { submitting.value = false; }
}
</script>

<style lang="scss" scoped>
// 登录页固定深色品牌语境（对齐 docs/design/loginDesign.html），不随浅色主题切换。
.loginPage {
  --loginBg: #0e0f13;
  --loginPanel: var(--tf-panel, #14151a);
  --loginText: var(--tf-text, #eceef1);
  --loginText2: var(--tf-text-2, #9aa0a8);
  --loginText3: var(--tf-text-3, #626873);
  --loginLine: var(--tf-line, #23242b);
  --loginLineSoft: var(--tf-line-soft, #1c1d23);
  --loginInset: var(--tf-inset, #101117);
  --loginAccent: var(--tf-accent, #6e9eff);
  --loginAccentSoft: var(--tf-accent-soft, rgba(110, 158, 255, 0.14));
  --loginCta: var(--tf-cta, #f2f3f5);
  --loginCtaText: var(--tf-cta-text, #101114);
  display: flex;
  min-height: 100dvh;
  background: var(--loginBg);
  color: var(--loginText);
  font-size: 13px;
  line-height: 1.6;

  .brandPane {
    position: relative;
    display: flex;
    flex: 0 0 50%;
    flex-direction: column;
    justify-content: space-between;
    min-width: 0;
    padding: 44px 56px;
    overflow: hidden;
    background: linear-gradient(135deg, #2b3f6e 0%, #1e2e52 46%, #16213c 100%);
  }
  .brandGrid,
  .brandGlow { position: absolute; inset: 0; pointer-events: none; }
  .brandGrid {
    background-image: linear-gradient(rgba(207, 224, 255, 0.055) 1px, transparent 1px), linear-gradient(90deg, rgba(207, 224, 255, 0.055) 1px, transparent 1px);
    background-size: 64px 64px;
    mask-image: linear-gradient(120deg, rgba(0, 0, 0, 0.9), transparent 78%);
  }
  .brandGlow {
    inset: auto;
    top: -180px;
    left: -140px;
    width: 520px;
    height: 520px;
    background: radial-gradient(circle, rgba(110, 158, 255, 0.3), rgba(110, 158, 255, 0) 62%);
  }
  .brandTop,
  .brandMain,
  .brandFoot { position: relative; z-index: 1; }
  .brandTop {
    display: flex;
    align-items: center;
    gap: 10px;
    .brandGlyph { width: 36px; height: 36px; flex: none; }
    .brandWord { color: #e8eeff; font-size: 19px; font-weight: 600; letter-spacing: -0.3px; line-height: 1.3; }
    .brandBadge {
      padding: 3px 6px 2px;
      border: 1px solid rgba(207, 224, 255, 0.34);
      border-radius: 4px;
      color: #cfe0ff;
      font-size: 9.5px;
      line-height: 1;
      letter-spacing: 0.18em;
    }
  }
  .brandEyebrow { margin: 0; color: rgba(207, 224, 255, 0.58); font-size: 10.5px; letter-spacing: 0.16em; }
  .brandHeadline {
    margin: 14px 0;
    color: #f2f6ff;
    font-size: 34px;
    font-weight: 600;
    line-height: 1.28;
    letter-spacing: -0.6px;
  }
  .brandDesc { max-width: 400px; margin: 0; color: rgba(207, 224, 255, 0.72); font-size: 13px; line-height: 1.85; }
  .brandChips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 24px;
    span {
      display: flex;
      align-items: center;
      gap: 6px;
      padding: 5px 10px;
      border: 1px solid rgba(207, 224, 255, 0.22);
      border-radius: 999px;
      background: rgba(11, 12, 15, 0.18);
      color: rgba(232, 238, 255, 0.86);
      font-size: 11.5px;
    }
    i { width: 5px; height: 5px; border-radius: 50%; }
    .typeText { background: var(--tf-type-text, #e8a33d); }
    .typeImage { background: var(--tf-type-image, #e56ba0); }
    .typeVideo { background: var(--tf-type-video, #4cc38a); }
    .typeAudio { background: var(--tf-type-audio, #9e8cff); }
  }
  .brandFoot {
    display: flex;
    flex-direction: column;
    gap: 4px;
    color: rgba(207, 224, 255, 0.55);
    font-size: 10.5px;
  }

  .formPane {
    display: flex;
    flex: 0 0 50%;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    min-width: 0;
    padding: 44px 56px;
    border-left: 1px solid var(--loginLine);
  }
  .formCard { width: 340px; max-width: 100%; }
  .formLoading { display: flex; align-items: center; gap: 8px; color: var(--loginText2); font-size: 12.5px; }
  .formTitle { margin: 0; color: var(--loginText); font-size: 24px; font-weight: 600; letter-spacing: -0.4px; }
  .formSub { margin: 8px 0 6px; color: var(--loginText2); font-size: 12.5px; }

  .fieldLabel { display: block; margin: 18px 0 6px; color: var(--loginText2); font-size: 11.5px; }
  .field {
    position: relative;
    display: flex;
    align-items: center;
    gap: 9px;
    height: 40px;
    padding: 0 12px;
    border: 1px solid var(--loginLine);
    border-radius: 8px;
    background: var(--loginInset);
    color: var(--loginText3);
    transition: border-color 140ms ease, box-shadow 140ms ease;
    &.focus { border-color: var(--loginAccent); box-shadow: 0 0 0 3px var(--loginAccentSoft); color: var(--loginAccent); }
    &.error { border-color: var(--el-color-danger, #e5636b); }
    > svg { flex: none; }
    input {
      flex: 1;
      min-width: 0;
      height: 100%;
      border: 0;
      outline: 0;
      background: transparent;
      color: var(--loginText);
      font: inherit;
      font-size: 13px;
      &::placeholder { color: var(--loginText3); }
      &:disabled { opacity: 0.6; }
    }
    .eyeButton {
      display: flex;
      flex: none;
      padding: 0;
      border: 0;
      background: transparent;
      color: var(--loginText3);
      cursor: pointer;
      &:hover { color: var(--loginText); }
      &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; border-radius: 4px; }
    }
  }
  .fieldHint { margin: 6px 0 0; color: var(--el-color-danger, #e5636b); font-size: 11.5px; }
  .formRow {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-top: 16px;
    :deep(.el-checkbox) { --el-checkbox-text-color: var(--loginText2); height: 20px; font-size: 12.5px; margin-right: 0; }
  }
  .linkButton {
    padding: 0;
    border: 0;
    background: transparent;
    color: var(--loginAccent);
    font: inherit;
    font-size: 12.5px;
    cursor: pointer;
    &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; border-radius: 4px; }
  }
  .forgotTip {
    margin-top: 10px;
    padding: 8px 10px;
    border: 1px solid var(--loginLineSoft);
    border-radius: 8px;
    background: var(--loginPanel);
    color: var(--loginText2);
    font-size: 12px;
  }
  .primaryButton {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    width: 100%;
    height: 40px;
    margin-top: 20px;
    border: 0;
    border-radius: 10px;
    background: var(--loginCta);
    color: var(--loginCtaText);
    font: inherit;
    font-size: 13.5px;
    font-weight: 500;
    cursor: pointer;
    transition: opacity 140ms ease;
    &:hover:not(:disabled) { opacity: 0.86; }
    &:disabled { opacity: 0.4; cursor: progress; }
    &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; }
  }
  .formError { margin: 10px 0 0; color: var(--el-color-danger, #e5636b); font-size: 12px; }
  .formDivider {
    display: flex;
    align-items: center;
    gap: 10px;
    margin: 20px 0 14px;
    color: var(--loginText3);
    font-size: 10.5px;
    &::before,
    &::after { content: ""; flex: 1; height: 1px; background: var(--loginLineSoft); }
  }
  .ghostButton {
    width: 100%;
    height: 38px;
    border: 1px solid var(--loginLine);
    border-radius: 9px;
    background: var(--tf-panel-2, rgba(23, 24, 30, 0.5));
    color: var(--loginText2);
    font: inherit;
    font-size: 12.5px;
    cursor: pointer;
    transition: border-color 140ms ease, color 140ms ease;
    &:hover:not(:disabled) { border-color: var(--tf-line-strong, #2a2d38); color: var(--loginText); }
    &:disabled { opacity: 0.5; cursor: progress; }
    &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; }
  }
  .formHelp { margin: 20px 0 0; color: var(--loginText3); font-size: 11px; line-height: 1.7; }
  .formFoot {
    display: flex;
    justify-content: space-between;
    gap: 12px;
    width: 340px;
    max-width: 100%;
    margin-top: 48px;
    color: var(--loginText3);
    font-size: 10.5px;
  }

  .spin {
    width: 14px;
    height: 14px;
    border: 2px solid rgba(16, 17, 20, 0.22);
    border-top-color: #101114;
    border-radius: 50%;
    animation: loginSpin 900ms linear infinite;
  }
  .formLoading .spin { border-color: rgba(110, 158, 255, 0.25); border-top-color: var(--loginAccent); }
  @keyframes loginSpin { to { transform: rotate(360deg); } }
  .paneFade-enter-active,
  .paneFade-leave-active { transition: opacity 160ms ease, transform 160ms ease; }
  .paneFade-enter-from,
  .paneFade-leave-to { opacity: 0; transform: translateY(6px); }
}

// 768–1079：单列，品牌区改为顶部横带。
@media (max-width: 1079px) {
  .loginPage { flex-direction: column; }
  .loginPage .brandPane,
  .loginPage .formPane { flex: none; width: 100%; flex-basis: auto; }
  .loginPage .brandPane { padding: 28px 32px; }
  .loginPage .formPane { padding: 32px; border-left: 0; border-top: 1px solid var(--loginLine); }
  .loginPage .brandFoot { flex-direction: row; gap: 16px; margin-top: 20px; }
}

// < 768：208px 品牌带 + 表单全宽，输入 44px、按钮 46px。
@media (max-width: 767px) {
  .loginPage {
    .brandPane {
      height: 208px;
      padding: 18px 22px 0;
      justify-content: flex-start;
      .brandGlyph { width: 29px; height: 29px; }
      .brandWord { font-size: 16.5px; }
      .brandHeadline { margin: 26px 0 0; width: 300px; max-width: 100%; font-size: 22px; line-height: 1.38; letter-spacing: -0.4px; }
      .brandEyebrow,
      .brandDesc,
      .brandFoot { display: none; }
      .brandChips { gap: 5px; margin-top: 14px; span { padding: 2px 7px; font-size: 10px; } }
    }
    .formPane { align-items: stretch; justify-content: flex-start; padding: 22px 22px 28px; box-sizing: border-box; }
    .formCard { width: 100%; }
    .formTitle { font-size: 20px; letter-spacing: -0.3px; }
    .formSub { margin-top: 4px; font-size: 12px; }
    .field { height: 44px; }
    .primaryButton { height: 46px; }
    .formRow { flex-wrap: nowrap; white-space: nowrap; }
    .formFoot { width: 100%; margin-top: 28px; }
  }
}

@media (prefers-reduced-motion: reduce) {
  .loginPage .spin { animation: none; }
  .loginPage .paneFade-enter-active,
  .loginPage .paneFade-leave-active { transition: none; }
}
</style>