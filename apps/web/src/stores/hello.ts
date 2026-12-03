import { computed } from "vue";
import { defineStore } from "pinia";
import { customProviders, saveSettings, settings } from "@/stores/settings";
import { currentUser, refreshCurrentUser } from "@/stores/auth";

export const useHelloStore = defineStore("hello", () => {
  const hasConfiguredModel = computed(() => customProviders.value.some(provider =>
    provider.enabled !== false && provider.apiUrl?.trim()
    && ["openai-completions", "openai-responses", "anthropic-messages"].includes(provider.protocol)
    && provider.models.some(model => model.id.trim()),
  ));
  const completed = computed(() => currentUser.value !== null
    && (currentUser.value.helloCompleted || settings.value.helloCompleted === true));

  async function load() {
    if (hasConfiguredModel.value && !completed.value) await complete();
    return completed.value;
  }

  // 引导完成后立即刷新账号快照：路由守卫读取的是 authStore，登录时的旧 helloCompleted 会把用户挡回 /hello。
  async function complete() {
    if (!hasConfiguredModel.value) throw new Error("请先配置一个有效的文本模型");
    await saveSettings(() => ({ helloCompleted: true }));
    await refreshCurrentUser();
  }

  return { completed, hasConfiguredModel, load, complete };
});
