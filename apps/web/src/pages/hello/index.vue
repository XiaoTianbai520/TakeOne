<template>
  <main class="hello" :class="{ freeTier: hasModel && hello.completed }">
    <section class="setupPanel" aria-labelledby="setupTitle">
      <header class="setupHeader">
        <span class="brandMark" aria-hidden="true"><img :src="logoUrl" alt="TakeOne" /></span>
        <div class="headerText">
          <h1 id="setupTitle">首次文本模型配置</h1>
          <p v-if="currentUser">当前账号 <strong>{{ displayName(currentUser) }}</strong></p>
        </div>
        <el-button class="accountButton" text :icon="IconUserCircle" :disabled="saving" @click="logout">退出登录</el-button>
      </header>
      <el-alert v-if="!hasModel" class="setupTip" title="配置一个文本模型后即可进入项目台；所有模型 Key 只对你的账号可见。" type="info" :closable="false" showIcon />
      <languageModel />
      <div class="setupActions">
        <liquidButton variant="primary" magnetic :loading="saving" :disabled="!hasModel" @click="completeSetup">完成配置，进入项目台</liquidButton>
        <liquidButton v-if="hasModel && hello.completed" variant="glass" :disabled="saving" @click="quickEnter">进入项目台</liquidButton>
      </div>
      <el-alert v-if="setupError" :title="setupError" type="error" :closable="false" showIcon>
        <el-button :loading="saving" @click="completeSetup">重试</el-button>
      </el-alert>
    </section>
  </main>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { IconUserCircle } from "@tabler/icons-vue";
import logoUrl from "@toonflow/assets/logo.svg";
import languageModel from "@/components/settings/panels/languageModel/index.vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import { useHelloStore } from "@/stores/hello";
import { currentUser, displayName, logout as logoutAccount } from "@/stores/auth";

const hello = useHelloStore();
const router = useRouter();
const saving = ref(false);
const setupError = ref("");
const hasModel = computed(() => hello.hasConfiguredModel);

async function completeSetup() {
  if (saving.value || !hasModel.value) return;
  saving.value = true;
  setupError.value = "";
  try {
    // complete 内部会在保存后刷新 /api/auth/me，确保守卫拿到 helloCompleted=true 再跳转。
    await hello.complete();
    const pending = router.push("/home");
    // 守卫若仍把用户挡回 /hello，说明服务端状态未生效，直接提示而不是停在原地无反馈。
    await pending.catch(error => {
      setupError.value = error instanceof Error ? error.message : "进入项目台失败，请重试";
    });
    if (router.currentRoute.value.path !== "/home") setupError.value ||= "配置已保存，但账号引导状态尚未生效，请重试或刷新页面";
  } catch (error) {
    setupError.value = error instanceof Error ? error.message : "保存引导状态失败，请重试";
  } finally {
    saving.value = false;
  }
}

function quickEnter() {
  void router.push("/home");
}

async function logout() {
  if (saving.value) return;
  saving.value = true;
  try {
    await logoutAccount();
    await router.replace("/login");
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : "退出登录失败");
  } finally {
    saving.value = false;
  }
}
</script>

<style lang="scss" scoped>
.hello {
  min-height: 100dvh;
  padding: 48px 24px;
  box-sizing: border-box;
  background:
    radial-gradient(900px 460px at 50% -10%, var(--tf-ambient-1), transparent 72%),
    radial-gradient(640px 420px at 86% 24%, var(--tf-ambient-3), transparent 74%),
    var(--tf-bg);
  color: var(--tf-text);

  .setupPanel {
    max-width: 900px;
    margin: 0 auto;
    padding: 28px 32px;
    border: 1px solid var(--tf-line);
    border-radius: var(--tf-r-dialog);
    background: var(--tf-glass-card);
    backdrop-filter: var(--tf-blur-card);
    -webkit-backdrop-filter: var(--tf-blur-card);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);

    .setupHeader {
      display: flex;
      align-items: center;
      gap: 16px;
      margin-bottom: 24px;
      a { text-decoration: none; }

      .brandMark {
        display: grid;
        place-items: center;
        flex-shrink: 0;
        width: 36px;
        height: 36px;
        border-radius: 10px;
        background: linear-gradient(135deg, #2b3f6e, #16213c);
        img { width: 22px; height: 22px; }
      }
      .headerText {
        min-width: 0;
        flex: 1;
        h1 { margin: 0; font-size: 24px; font-weight: 600; }
        p { margin: 4px 0 0; color: var(--el-text-color-secondary); font-size: 12.5px; }
        strong { font-weight: 500; color: var(--el-text-color-primary); }
      }
      .accountButton { flex-shrink: 0; }
    }

    .setupTip { margin-bottom: 16px; }
    .setupActions { display: flex; gap: 12px; margin-top: 16px; }
  }
}
</style>
