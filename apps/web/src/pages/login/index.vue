<template>
  <main class="loginPage">
    <section class="brandPane" aria-label="TakeOne">
      <pointerGlow class="brandPointerGlow" :gridSize="24" :gridOffset="-1" :radius="640" :dotRadius="400" :restX="22" :restY="12" />
      <div class="brandBar">
        <img class="brandBadge" :src="logoBadgeUrl" alt="" />
        <span class="brandWord">TakeOne</span>
      </div>

      <div class="story">
        <p class="eyebrow">AI 短剧工作台</p>
        <h1 class="headline">把一句话，<br />变成一整部短剧。</h1>
        <p class="lede">剧本、分镜、画面与配音在同一条画布上完成。<br />搬运交给 Agent，你只需要决定故事往哪走。</p>

        <div class="flow" aria-label="画布创作链路">
          <div class="chain">
            <div class="nodeCard nodeText">
              <span class="nodeType"><i class="dot dotText" aria-hidden="true" />文本</span>
              <strong class="nodeName">剧本</strong>
            </div>
            <span class="nodeLink linkFirst" aria-hidden="true" />
            <div class="nodeCard nodeImage">
              <span class="nodeType"><i class="dot dotImage" aria-hidden="true" />图像</span>
              <strong class="nodeName">分镜</strong>
            </div>
            <span class="nodeLink linkSecond" aria-hidden="true" />
            <div class="nodeCard nodeVideo">
              <span class="nodeType"><i class="dot dotVideo" aria-hidden="true" />视频</span>
              <strong class="nodeName">镜头</strong>
            </div>
            <span class="nodeLink linkThird" aria-hidden="true" />
            <div class="nodeCard nodeAudio">
              <span class="nodeType"><i class="dot dotAudio" aria-hidden="true" />音频</span>
              <strong class="nodeName">配音</strong>
            </div>
          </div>
          <div class="flowNote">
            <span>同一条画布</span><span class="sep" aria-hidden="true">·</span><span>7 类节点</span><span class="sep" aria-hidden="true">·</span><span>11 个 Agent 工具</span>
          </div>
        </div>
      </div>

      <div class="brandFoot">
        <span>v1.1.0 · 私有部署版</span>
        <span>画布与素材保存在你的账号空间</span>
      </div>
    </section>

    <section class="formPane" aria-label="登录">
      <div class="formCol">
        <div v-if="loadingBootstrap" class="formLoading" role="status"><span class="spin" aria-hidden="true" />正在读取登录配置…</div>
        <template v-else>
          <transition name="paneFade" mode="out-in">
            <form v-if="mode === 'login'" key="login" class="authForm" novalidate @submit.prevent="submitLogin">
              <h2 class="formTitle">登录工作台</h2>
              <p class="formSub">使用工作室分配的账号继续你的项目。</p>

              <label class="fieldLabel" for="loginUsername">用户名</label>
              <div class="field" :class="{ focus: focusField === 'username', error: !!submitError, shake: shakeTarget === 'username' || shakeTarget === 'login' }">
                <icon-user :size="16" aria-hidden="true" />
                <input id="loginUsername" ref="usernameInput" v-model="loginForm.username" name="username" autocomplete="username" :placeholder="hasUsers ? '请输入用户名' : '请输入管理员用户名'" :disabled="submitting" @focus="focusField = 'username'" @blur="focusField = ''" />
              </div>

              <label class="fieldLabel" for="loginPassword">密码</label>
              <div class="field" :class="{ focus: focusField === 'password', error: !!submitError, shake: shakeTarget === 'password' || shakeTarget === 'login' }">
                <icon-lock :size="16" aria-hidden="true" />
                <input id="loginPassword" v-model="loginForm.password" :type="showPassword ? 'text' : 'password'" name="password" autocomplete="current-password" placeholder="请输入密码" :disabled="submitting" @focus="focusField = 'password'" @blur="focusField = ''" />
                <button class="eyeButton" type="button" :aria-label="showPassword ? '隐藏密码' : '显示密码'" :aria-pressed="showPassword" @click="showPassword = !showPassword"><component :is="showPassword ? IconEyeOff : IconEye" :size="16" /></button>
              </div>

              <div class="formRow">
                <el-checkbox v-model="loginForm.rememberMe" :disabled="submitting">记住我</el-checkbox>
                <button class="linkButton" type="button" :aria-expanded="forgotVisible" @click="forgotVisible = !forgotVisible">忘记密码？</button>
              </div>
              <transition name="hintReveal">
                <div v-if="forgotVisible" class="forgotTip" role="status">请联系系统管理员在后台重置密码。</div>
              </transition>

              <button class="primaryButton" type="submit" :disabled="submitting">
                <span v-if="submitting" class="spin" aria-hidden="true" />
                <span>{{ submitting ? "登录中" : "登录" }}</span>
                <icon-arrow-right v-if="!submitting" :size="15" aria-hidden="true" />
              </button>
              <transition name="hintReveal">
                <p v-if="submitError" class="formError" role="alert">{{ submitError }}</p>
              </transition>

              <template v-if="canRegister">
                <div class="formDivider">首次使用 TakeOne？</div>
                <button class="ghostButton" type="button" :disabled="submitting" @click="switchMode('register')">创建账号</button>
              </template>
              <p class="formHelp">{{ canRegister ? "遇到问题？联系工作室管理员，或查看部署文档。" : "管理员已关闭公开注册，如需新账号请联系系统管理员分配。" }}</p>
            </form>

            <form v-else key="register" class="authForm" novalidate @submit.prevent="submitRegister">
              <h2 class="formTitle">创建账号</h2>
              <p class="formSub">{{ bootstrap?.hasUsers ? "注册后即可拥有独立的模型配置与个人空间。" : "这是本系统第一个账号，将自动成为系统管理员。" }}</p>

              <label class="fieldLabel" for="registerUsername">用户名</label>
              <div class="field" :class="{ focus: focusField === 'username', error: !!usernameError, shake: shakeTarget === 'username' }">
                <icon-user :size="16" aria-hidden="true" />
                <input id="registerUsername" ref="usernameInput" v-model="signup.username" name="username" autocomplete="username" placeholder="3-32 位字母、数字、_ 或 -" :disabled="submitting" @focus="focusField = 'username'" @blur="focusField = ''" />
              </div>
              <transition name="hintReveal">
                <p v-if="usernameError" class="fieldHint" role="alert">{{ usernameError }}</p>
              </transition>

              <label class="fieldLabel" for="registerNickname">昵称（选填）</label>
              <div class="field" :class="{ focus: focusField === 'nickname' }">
                <icon-mood-smile :size="16" aria-hidden="true" />
                <input id="registerNickname" v-model="signup.nickname" name="nickname" autocomplete="nickname" placeholder="展示给协作成员，默认同用户名" maxlength="32" :disabled="submitting" @focus="focusField = 'nickname'" @blur="focusField = ''" />
              </div>

              <label class="fieldLabel" for="registerPassword">密码</label>
              <div class="field" :class="{ focus: focusField === 'password', error: !!passwordError, shake: shakeTarget === 'password' }">
                <icon-lock :size="16" aria-hidden="true" />
                <input id="registerPassword" v-model="signup.password" :type="showPassword ? 'text' : 'password'" name="new-password" autocomplete="new-password" placeholder="8–72 个字符密码" :disabled="submitting" @focus="focusField = 'password'" @blur="focusField = ''" />
                <button class="eyeButton" type="button" :aria-label="showPassword ? '隐藏密码' : '显示密码'" :aria-pressed="showPassword" @click="showPassword = !showPassword"><component :is="showPassword ? IconEyeOff : IconEye" :size="16" /></button>
              </div>

              <label class="fieldLabel" for="registerConfirm">确认密码</label>
              <div class="field" :class="{ focus: focusField === 'confirm', error: !!passwordError, shake: shakeTarget === 'password' }">
                <icon-lock :size="16" aria-hidden="true" />
                <input id="registerConfirm" v-model="signup.confirm" :type="showPassword ? 'text' : 'password'" name="confirm-password" autocomplete="new-password" placeholder="再次输入密码" :disabled="submitting" @focus="focusField = 'confirm'" @blur="focusField = ''" />
              </div>
              <transition name="hintReveal">
                <p v-if="passwordError" class="fieldHint" role="alert">{{ passwordError }}</p>
              </transition>

              <div class="formRow">
                <el-checkbox v-model="signup.rememberMe" :disabled="submitting">记住我</el-checkbox>
              </div>

              <button class="primaryButton" type="submit" :disabled="submitting">
                <span v-if="submitting" class="spin" aria-hidden="true" />
                <span>{{ submitting ? "注册中" : "注册并登录" }}</span>
                <icon-arrow-right v-if="!submitting" :size="15" aria-hidden="true" />
              </button>
              <transition name="hintReveal">
                <p v-if="submitError" class="formError" role="alert">{{ submitError }}</p>
              </transition>

              <div class="formDivider">已有账号？</div>
              <button class="ghostButton" type="button" :disabled="submitting" @click="switchMode('login')">返回登录</button>
              <p class="formHelp">遇到问题？联系工作室管理员，或查看部署文档。</p>
            </form>
          </transition>
        </template>
      </div>

      <div class="formFoot">
        <icon-lock :size="12" aria-hidden="true" />
        <span>模型 Key 与个人记忆按账号隔离</span>
      </div>
    </section>
  </main>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from "vue";
import axios from "axios";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { IconArrowRight, IconEye, IconEyeOff, IconLock, IconMoodSmile, IconUser } from "@tabler/icons-vue";
import logoBadgeUrl from "@toonflow/assets/logoBadge.svg";
import pointerGlow from "@/components/pointerGlow.vue";
import { bootstrapState, fetchBootstrap, isNewPasswordValid, login as loginAccount, register, type AuthUser } from "@/stores/auth";

type Mode = "login" | "register";
type FocusField = "" | "username" | "nickname" | "password" | "confirm";
type ShakeTarget = "" | "login" | "username" | "password";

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
const shakeTarget = ref<ShakeTarget>("");
const usernameInput = ref<HTMLInputElement>();
const loginForm = reactive({ username: "", password: "", rememberMe: false });
const signup = reactive({ username: "", nickname: "", password: "", confirm: "", rememberMe: false });

let shakeTimer: number | undefined;
let shakeFrame: number | undefined;

const canRegister = computed(() => !!bootstrap.value && (bootstrap.value.allowRegistration || !bootstrap.value.hasUsers));
const hasUsers = computed(() => bootstrap.value?.hasUsers === true);

function triggerShake(target: Exclude<ShakeTarget, "">) {
  window.clearTimeout(shakeTimer);
  if (shakeFrame !== undefined) window.cancelAnimationFrame(shakeFrame);
  shakeTarget.value = "";
  shakeFrame = window.requestAnimationFrame(() => {
    shakeTarget.value = target;
    shakeTimer = window.setTimeout(() => { shakeTarget.value = ""; }, 320);
  });
}

onBeforeUnmount(() => {
  window.clearTimeout(shakeTimer);
  if (shakeFrame !== undefined) window.cancelAnimationFrame(shakeFrame);
});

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
  shakeTarget.value = "";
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
  if (!username) { submitError.value = "请输入用户名"; triggerShake("username"); usernameInput.value?.focus(); return; }
  if (!loginForm.password) { submitError.value = "请输入密码"; triggerShake("password"); return; }
  submitting.value = true;
  try {
    enter(await loginAccount({ username, password: loginForm.password, rememberMe: loginForm.rememberMe }));
  } catch (error) {
    // 统一文案：不区分账号不存在与密码错误。
    submitError.value = errorText(error, "用户名或密码不正确");
    loginForm.password = "";
    triggerShake("login");
  } finally { submitting.value = false; }
}

async function submitRegister() {
  if (submitting.value) return;
  submitError.value = "";
  usernameError.value = "";
  passwordError.value = "";
  const username = signup.username.trim();
  const nickname = signup.nickname.trim();
  if (!/^[a-zA-Z0-9_-]{3,32}$/.test(username)) { usernameError.value = "用户名需为 3-32 位字母、数字、下划线或连字符"; triggerShake("username"); return; }
  if (nickname && nickname.length > 32) { usernameError.value = "昵称不能超过 32 个字符"; triggerShake("username"); return; }
  if (!isNewPasswordValid(signup.password)) { passwordError.value = "密码长度需为 8–72 个字符"; triggerShake("password"); return; }
  if (signup.password !== signup.confirm) { passwordError.value = "两次输入的密码不一致"; triggerShake("password"); return; }
  submitting.value = true;
  try {
    const user = await register({ username, nickname: nickname || undefined, password: signup.password, rememberMe: signup.rememberMe });
    if (!hasUsers.value) ElMessage.success("首个账号已注册，你已成为系统管理员");
    enter(user);
  } catch (error) {
    submitError.value = errorText(error, "注册失败，请重试");
    triggerShake("username");
  } finally { submitting.value = false; }
}
</script>

<style lang="scss" scoped>
// 对齐 docs/design/loginRedesignV2.html、docs/design/loginResponsiveV2.html 与 docs/design/loginPrototype.html；
// 颜色全部复用全局 --tf-* 令牌（默认深色，切换浅色同构），字号通过自定义属性锁定 px，不随应用内字号缩放偏移。
.loginPage {
  --loginBg: var(--tf-bg);
  --loginCanvas: var(--tf-canvas-bg);
  --loginPaneBg: var(--tf-panel);
  --loginPanel: var(--tf-panel);
  --loginInset: var(--tf-inset);
  --loginLine: var(--tf-line);
  --loginLineSoft: var(--tf-line-soft);
  --loginLineStrong: var(--tf-line-strong);
  --loginText: var(--tf-text);
  --loginText2: var(--tf-text-2);
  --loginText3: var(--tf-text-3);
  --loginAccent: var(--tf-accent);
  --loginAccentSoft: var(--tf-accent-soft);
  --loginCta: var(--tf-cta);
  --loginCtaText: var(--tf-cta-text);
  --loginDanger: var(--tf-danger);
  --loginDot: var(--tf-dot-color);
  --loginNodeBg: rgba(255, 255, 255, 0.92);
  --loginFlowBg: rgba(255, 255, 255, 0.66);

  --padX: clamp(28px, 3.2vw, 56px);
  --padY: clamp(24px, 4.6vh, 48px);
  --headline: clamp(28px, min(4.6vh, 2.6vw), 48px);
  --textBody: 13px;
  --textSub: 12.5px;
  --textLabel: 11.5px;
  --textHelp: 11px;
  --textMeta: 10.5px;
  --textBtn: 13.5px;
  --textWord: clamp(17px, 1.9vh, 19px);
  --textFormTitle: clamp(20px, 2.6vh, 24px);
  --formW: clamp(316px, 26vw, 352px);
  --fieldH: clamp(40px, 4.8vh, 44px);
  --gapY: clamp(14px, 1.9vh, 20px);
  --flowPad: clamp(12px, 1.6vh, 16px);
  --easeOut: cubic-bezier(0.22, 1, 0.36, 1);

  display: flex;
  width: 100%;
  min-height: 100dvh;
  background: var(--loginBg);
  color: var(--loginText);
  font-size: var(--textBody);
  line-height: 1.6;

  .brandPane {
    --colW: clamp(420px, 61.8%, 760px);

    position: relative;
    display: flex;
    flex: 0 0 61.8%;
    flex-direction: column;
    min-width: 0;
    padding: var(--padY) 0;
    gap: clamp(16px, 3vh, 32px);
    overflow: clip;
    background: var(--loginCanvas);

    &::before {
      content: "";
      position: absolute;
      inset: 0;
      pointer-events: none;
      background-image: radial-gradient(var(--loginDot) 1px, transparent 1px);
      background-size: 24px 24px;
      background-position: -1px -1px;
      mask-image: radial-gradient(125% 105% at 10% 6%, #000 0%, rgba(0, 0, 0, 0.55) 46%, transparent 86%);
    }

    .brandPointerGlow { z-index: 0; }

    .brandBar {
      position: relative;
      z-index: 1;
      display: flex;
      align-items: center;
      gap: 10px;
      flex: none;
      margin-left: var(--padX);
      animation: loginEnter 420ms var(--easeOut) 0ms both;

      .brandBadge {
        display: block;
        flex: none;
        width: clamp(30px, 3.4vh, 36px);
        height: auto;
      }

      .brandWord {
        color: var(--loginText);
        font-size: var(--textWord);
        font-weight: 600;
        letter-spacing: -0.016em;
        line-height: 1.3;
      }
    }

    .story {
      position: relative;
      z-index: 1;
      width: var(--colW);
      max-width: calc(100% - var(--padX) * 2);
      margin-block: auto;
      margin-left: max(var(--padX), calc((100% - var(--colW)) * 0.382));

      .eyebrow {
        margin: 0;
        color: var(--loginText3);
        font-size: var(--textMeta);
        letter-spacing: 0.18em;
        animation: loginEnter 420ms var(--easeOut) 50ms both;
      }

      .headline {
        margin: clamp(10px, 1.4vh, 14px) 0 clamp(12px, 1.6vh, 16px);
        color: var(--loginText);
        font-size: var(--headline);
        font-weight: 600;
        line-height: 1.2;
        letter-spacing: -0.025em;
        animation: loginEnter 480ms var(--easeOut) 100ms both;
      }

      .lede {
        max-width: 440px;
        margin: 0;
        color: var(--loginText2);
        font-size: var(--textBody);
        line-height: 1.85;
        animation: loginEnter 460ms var(--easeOut) 160ms both;
      }

      .flow {
        margin-top: clamp(18px, 3.4vh, 34px);
        padding: var(--flowPad);
        border: 1px solid var(--loginLineSoft);
        border-radius: 16px;
        background: var(--loginFlowBg);
        animation: loginEnter 500ms var(--easeOut) 220ms both;

        .chain {
          display: flex;
          align-items: stretch;

          .nodeCard {
            flex: 1 1 0;
            min-width: 0;
            padding: clamp(8px, 1.2vh, 11px) 12px clamp(9px, 1.3vh, 12px);
            border: 1px solid var(--loginLine);
            border-radius: 12px;
            background: var(--loginNodeBg);
            cursor: default;
            transition: transform 200ms var(--easeOut), border-color 200ms ease, box-shadow 200ms ease;
            animation: nodePulse 6s ease-in-out var(--pulseDelay) infinite;

            &.nodeText {
              --nodeColor: var(--tf-type-text);
              --pulseDelay: 0.8s;
            }

            &.nodeImage {
              --nodeColor: var(--tf-type-image);
              --pulseDelay: 2.1s;
            }

            &.nodeVideo {
              --nodeColor: var(--tf-type-video);
              --pulseDelay: 3.4s;
            }

            &.nodeAudio {
              --nodeColor: var(--tf-type-audio);
              --pulseDelay: 4.7s;
            }

            &:hover {
              transform: translateY(-2px);
              border-color: color-mix(in srgb, var(--nodeColor) 55%, var(--loginLine));
              box-shadow: 0 6px 16px color-mix(in srgb, var(--nodeColor) 10%, transparent);

              .nodeType .dot {
                transform: scale(1.3);
                box-shadow: 0 0 0 3px color-mix(in srgb, var(--nodeColor) 24%, transparent);
              }
            }

            .nodeType {
              display: flex;
              align-items: center;
              gap: 5px;
              color: var(--loginText3);
              font-size: var(--textMeta);

              .dot {
                flex: none;
                width: 5px;
                height: 5px;
                border-radius: 50%;
                transition: transform 200ms var(--easeOut), box-shadow 200ms ease;
                animation: dotPulse 6s ease-in-out var(--pulseDelay) infinite;
              }

              .dotText { background: var(--tf-type-text); }
              .dotImage { background: var(--tf-type-image); }
              .dotVideo { background: var(--tf-type-video); }
              .dotAudio { background: var(--tf-type-audio); }
            }

            .nodeName {
              display: block;
              margin-top: 6px;
              color: var(--loginText);
              font-size: var(--textSub);
              font-weight: 500;
            }
          }

          .nodeLink {
            position: relative;
            flex: 0 0 clamp(10px, 1.1vw, 18px);
            align-self: center;
            height: 1px;
            overflow: hidden;
            background: var(--loginLineStrong);

            &::after {
              content: "";
              position: absolute;
              inset: 0;
              background: linear-gradient(90deg, transparent, var(--loginAccent), transparent);
              transform: translateX(-110%);
              opacity: 0;
              animation: linkSignal 6s linear var(--pulseDelay) infinite;
            }

            &.linkFirst { --pulseDelay: 1.5s; }
            &.linkSecond { --pulseDelay: 2.8s; }
            &.linkThird { --pulseDelay: 4.1s; }
          }
        }

        .flowNote {
          display: flex;
          align-items: center;
          gap: 6px;
          margin-top: 12px;
          color: var(--loginText3);
          font-size: var(--textMeta);

          .sep { opacity: 0.5; }
        }
      }
    }

    .brandFoot {
      position: relative;
      z-index: 1;
      display: flex;
      justify-content: space-between;
      gap: 16px;
      flex-wrap: wrap;
      flex: none;
      margin-inline: var(--padX);
      color: var(--loginText3);
      font-size: var(--textMeta);
      font-variant-numeric: tabular-nums;
      animation: loginEnter 420ms var(--easeOut) 280ms both;
    }
  }

  .formPane {
    position: relative;
    display: flex;
    flex: 0 0 38.2%;
    flex-direction: column;
    align-items: center;
    min-width: 0;
    padding: var(--padY) var(--padX);
    gap: 20px;
    border-left: 1px solid var(--loginLineSoft);
    background: var(--loginPaneBg);

    .formCol {
      width: var(--formW);
      max-width: 100%;
      margin-block: auto;
      animation: loginEnter 460ms var(--easeOut) 120ms both;

      .formLoading {
        display: flex;
        align-items: center;
        gap: 8px;
        color: var(--loginText2);
        font-size: var(--textSub);

        .spin {
          border-color: color-mix(in srgb, var(--loginAccent) 25%, transparent);
          border-top-color: var(--loginAccent);
        }
      }

      .authForm {
        .formTitle {
          margin: 0;
          color: var(--loginText);
          font-size: var(--textFormTitle);
          font-weight: 600;
          letter-spacing: -0.017em;
          line-height: 1.3;
        }

        .formSub {
          margin: 8px 0 0;
          color: var(--loginText2);
          font-size: var(--textSub);
        }

        .fieldLabel {
          display: block;
          margin: var(--gapY) 0 6px;
          color: var(--loginText2);
          font-size: var(--textLabel);
        }

        .field {
          position: relative;
          display: flex;
          align-items: center;
          gap: 9px;
          height: var(--fieldH);
          padding: 0 12px;
          border: 1px solid var(--loginLine);
          border-radius: 8px;
          background: var(--loginInset);
          color: var(--loginText3);
          font-size: var(--textBody);
          transition: border-color 140ms ease, box-shadow 140ms ease, color 140ms ease;

          &.focus {
            border-color: var(--loginAccent);
            box-shadow: 0 0 0 3px var(--loginAccentSoft);
            color: var(--loginAccent);
          }

          &.error { border-color: var(--loginDanger); }
          &.shake { animation: fieldShake 280ms ease-out; }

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
            font-size: var(--textBody);

            &::placeholder { color: var(--loginText3); }
            &:disabled { opacity: 0.6; }

            &:-webkit-autofill,
            &:-webkit-autofill:hover,
            &:-webkit-autofill:focus {
              -webkit-text-fill-color: var(--loginText);
              caret-color: var(--loginText);
              box-shadow: 0 0 0 1000px var(--loginInset) inset;
              transition: background-color 99999s ease-in-out 0s;
            }
          }

          .eyeButton {
            display: flex;
            flex: none;
            padding: 0;
            border: 0;
            background: transparent;
            color: var(--loginText3);
            cursor: pointer;
            transition: color 140ms ease, transform 140ms ease;

            &:hover { color: var(--loginText); }
            &:active { transform: scale(0.92); }
            &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; border-radius: 4px; }
          }
        }

        .fieldHint {
          margin: 6px 0 0;
          color: var(--loginDanger);
          font-size: var(--textLabel);
        }

        .formRow {
          display: flex;
          align-items: center;
          justify-content: space-between;
          gap: 8px;
          margin-top: calc(var(--gapY) - 2px);

          :deep(.el-checkbox) {
            --el-checkbox-text-color: var(--loginText2);
            --el-checkbox-checked-text-color: var(--loginText2);
            --el-checkbox-bg-color: var(--loginInset);
            --el-checkbox-input-border: 1px solid var(--loginLineStrong);
            --el-checkbox-checked-bg-color: var(--loginAccent);
            --el-checkbox-checked-input-border-color: var(--loginAccent);
            height: 20px;
            font-size: var(--textSub);
            margin-right: 0;
          }

          .linkButton {
            padding: 0;
            border: 0;
            background: transparent;
            color: var(--loginAccent);
            font: inherit;
            font-size: var(--textSub);
            cursor: pointer;
            transition: opacity 140ms ease;

            &:hover { opacity: 0.82; }
            &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; border-radius: 4px; }
          }
        }

        .forgotTip {
          margin-top: 10px;
          padding: 8px 10px;
          border: 1px solid var(--loginLineSoft);
          border-radius: 8px;
          background: var(--loginPanel);
          color: var(--loginText2);
          font-size: var(--textLabel);
        }

        .primaryButton {
          display: flex;
          align-items: center;
          justify-content: center;
          gap: 8px;
          width: 100%;
          height: clamp(40px, 4.6vh, 44px);
          margin-top: var(--gapY);
          border: 1px solid color-mix(in srgb, var(--loginCta) 68%, #fff 32%);
          border-radius: var(--tf-r-control);
          background: linear-gradient(180deg, color-mix(in srgb, var(--loginCta) 88%, #fff 12%) 0%, var(--loginCta) 100%);
          color: var(--loginCtaText);
          font: inherit;
          font-size: var(--textBtn);
          font-weight: 500;
          cursor: pointer;
          box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.34), var(--tf-shadow-cta);
          transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy), box-shadow 220ms ease, filter 160ms ease;

          > svg { transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy); }

          &:hover:not(:disabled) {
            transform: translateY(-1px) scale(1.015);
            filter: brightness(1.06);
            box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.42), 0 12px 28px var(--tf-accent-glow);

            > svg { transform: translateX(3px); }
          }

          &:active:not(:disabled) { transform: scale(0.965); }
          &:disabled { opacity: 0.45; cursor: progress; box-shadow: none; }
          &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; }
        }

        .formError {
          margin: 10px 0 0;
          color: var(--loginDanger);
          font-size: var(--textLabel);
        }

        .formDivider {
          display: flex;
          align-items: center;
          gap: 10px;
          margin: calc(var(--gapY) + 2px) 0 14px;
          color: var(--loginText3);
          font-size: var(--textMeta);

          &::before,
          &::after {
            content: "";
            flex: 1;
            height: 1px;
            background: var(--loginLineSoft);
          }
        }

        .ghostButton {
          display: flex;
          align-items: center;
          justify-content: center;
          width: 100%;
          height: clamp(36px, 4.2vh, 40px);
          border: 1px solid var(--loginLine);
          border-radius: 9px;
          background: transparent;
          color: var(--loginText2);
          font: inherit;
          font-size: var(--textSub);
          cursor: pointer;
          transition: border-color 150ms ease, color 150ms ease, background-color 150ms ease, transform 140ms var(--easeOut);

          &:hover:not(:disabled) {
            border-color: var(--loginLineStrong);
            background: color-mix(in srgb, var(--loginText) 4%, transparent);
            color: var(--loginText);
          }

          &:active:not(:disabled) { transform: scale(0.988); }
          &:disabled { opacity: 0.5; cursor: progress; }
          &:focus-visible { outline: 2px solid var(--loginAccent); outline-offset: 2px; }
        }

        .formHelp {
          margin: clamp(14px, 2.2vh, 20px) 0 0;
          color: var(--loginText3);
          font-size: var(--textHelp);
          line-height: 1.7;
        }
      }
    }

    .formFoot {
      flex: none;
      display: flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      color: var(--loginText3);
      font-size: var(--textMeta);
      animation: loginEnter 420ms var(--easeOut) 240ms both;

      > svg { flex: none; }
    }
  }

  .spin {
    flex: none;
    width: 14px;
    height: 14px;
    border: 2px solid color-mix(in srgb, var(--loginCtaText) 24%, transparent);
    border-top-color: var(--loginCtaText);
    border-radius: 50%;
    animation: loginSpin 900ms linear infinite;
  }

  .paneFade-enter-active,
  .paneFade-leave-active { transition: opacity 160ms ease, transform 160ms ease; }
  .paneFade-enter-from,
  .paneFade-leave-to { opacity: 0; transform: translateY(6px); }

  .hintReveal-enter-active,
  .hintReveal-leave-active { transition: opacity 180ms var(--easeOut), transform 180ms var(--easeOut); }
  .hintReveal-enter-from,
  .hintReveal-leave-to { opacity: 0; transform: translateY(-4px); }
}

:global(html.dark .loginPage) {
  --loginPaneBg: var(--tf-bg);
  --loginNodeBg: rgba(20, 21, 26, 0.88);
  --loginFlowBg: rgba(16, 17, 23, 0.55);
}

@keyframes loginSpin {
  to { transform: rotate(360deg); }
}

@keyframes loginEnter {
  from {
    opacity: 0;
    transform: translateY(8px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes nodePulse {
  0%,
  20%,
  100% { border-color: var(--loginLine); }
  7% { border-color: color-mix(in srgb, var(--nodeColor) 48%, var(--loginLine)); }
}

@keyframes dotPulse {
  0%,
  20%,
  100% {
    transform: scale(1);
    box-shadow: 0 0 0 0 transparent;
  }
  7% {
    transform: scale(1.35);
    box-shadow: 0 0 0 3px color-mix(in srgb, var(--nodeColor) 26%, transparent);
  }
}

@keyframes linkSignal {
  0% {
    transform: translateX(-110%);
    opacity: 0;
  }
  2% { opacity: 0.9; }
  10% { opacity: 0.9; }
  13%,
  100% {
    transform: translateX(110%);
    opacity: 0;
  }
}

@keyframes fieldShake {
  0%,
  100% { transform: translateX(0); }
  20% { transform: translateX(-4px); }
  45% { transform: translateX(4px); }
  70% { transform: translateX(-2.5px); }
  88% { transform: translateX(1.5px); }
}

// 断点 1 · 窄桌面窗口（< 980px）：双栏堆叠，取消黄金分割，隐藏链路
@media (max-width: 979px) {
  .loginPage {
    --headline: clamp(26px, 5.6vw, 34px);
    flex-direction: column;

    .brandPane {
      flex: 0 0 auto;
      padding: var(--padY) var(--padX) clamp(20px, 3vh, 28px);

      .brandBar { margin-left: 0; }

      .story {
        width: 100%;
        max-width: none;
        margin: 0;

        .headline { margin-bottom: 10px; }
        .lede { max-width: none; }
        .flow { display: none; }
      }

      .brandFoot {
        margin-top: clamp(16px, 2.4vh, 22px);
        margin-inline: 0;

        span:last-child { display: none; }
      }
    }

    .formPane {
      flex: 1 1 auto;
      justify-content: flex-start;
      padding-top: clamp(24px, 4vh, 40px);
      padding-bottom: 48px;
      border-left: 0;
      border-top: 1px solid var(--loginLineSoft);

      .formCol {
        width: min(400px, 100%);
        margin: 0 auto;
      }

      .formFoot { margin-top: 20px; }
    }
  }
}

// 断点 2 · 短屏（高度 <= 660px）：先砍装饰，再砍留白，绝不砍字段
@media (max-height: 660px) {
  .loginPage {
    --padY: 22px;
    --gapY: 13px;

    .brandPane {
      gap: 14px;

      .story {
        .eyebrow { display: none; }

        .flow {
          margin-top: 16px;
          padding: 12px;

          .flowNote { display: none; }
        }
      }

      .brandFoot span:last-child { display: none; }
    }

    .formPane .formCol .authForm .formSub { margin-top: 6px; }
  }
}

// 极矮视口（高度 <= 539px）：解除一屏限制，整页自然滚动
@media (max-height: 539px) {
  .loginPage {
    min-height: 0;

    .brandPane {
      min-height: auto;
      padding-bottom: 20px;

      .story { margin: 0; }
    }

    .formPane {
      min-height: auto;
      padding-bottom: 20px;

      .formCol { margin-block: 0; }
    }
  }
}

// 断点 3 · 窄且不高（< 980px 且 < 720px）：左栏收成横向品牌带，把首屏让给表单
@media (max-width: 979px) and (max-height: 719px) {
  .loginPage {
    --headline: clamp(19px, 2.4vw, 24px);

    .brandPane {
      flex-direction: row;
      align-items: center;
      justify-content: space-between;
      gap: clamp(16px, 3vw, 32px);
      padding-top: 18px;
      padding-bottom: 18px;

      .brandBar { flex: none; }

      .story {
        flex: 1 1 auto;
        width: auto;
        min-width: 0;
        margin: 0;

        .eyebrow,
        .lede,
        .flow { display: none; }

        .headline {
          margin: 0;
          letter-spacing: -0.02em;
          text-align: right;
          line-height: 1.25;

          br { display: none; }
        }
      }

      .brandFoot { display: none; }
    }

    .formPane { padding-top: clamp(20px, 3.4vh, 32px); }
  }
}

@media (prefers-reduced-motion: reduce) {
  .loginPage {
    .brandPane {
      .brandBar,
      .story .eyebrow,
      .story .headline,
      .story .lede,
      .story .flow,
      .brandFoot { animation: none; }

      .story .flow .chain {
        .nodeCard {
          animation: none;
          transition: none;

          &:hover { transform: none; }
          .nodeType .dot { animation: none; transition: none; }
        }

        .nodeLink::after { animation: none; opacity: 0; }
      }
    }

    .formPane {
      .formCol,
      .formFoot { animation: none; }

      .formCol .authForm {
        .field.shake { animation: none; }
        .primaryButton,
        .primaryButton > svg,
        .ghostButton { transition: none; }
      }
    }

    .spin { animation: none; }

    .paneFade-enter-active,
    .paneFade-leave-active,
    .hintReveal-enter-active,
    .hintReveal-leave-active { transition: none; }
  }
}
</style>
