import { createApp, h } from "vue";
import {
  ElButton, ElCheckbox, ElCheckboxGroup, ElInput, ElInputNumber, ElOption,
  ElRadio, ElRadioButton, ElRadioGroup, ElResult, ElSelect, ElSwitch,
} from "element-plus";
import { createPinia } from "pinia";
import { createPersistedState } from "pinia-plugin-persistedstate";
import appRoot from "./app.vue";
import "@/assets/main.scss";
import "element-plus/es/components/message-box/style/css";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/result/style/css";

import router from "@/router";
import { registerDownloads } from "@/lib/saveFile";
import { registerAnonymousData } from "@/lib/anonymousData";
import { accountStorage } from "@/lib/accountStorage";

const app = createApp(appRoot);

// form-create 内置渲染器通过 resolveComponent 解析 Element Plus 组件，必须全局注册后才能渲染为可交互控件。
for (const [name, component] of Object.entries({
  ElInput, ElInputNumber, ElSelect, ElOption, ElSwitch,
  ElRadio, ElRadioGroup, ElRadioButton, ElCheckbox, ElCheckboxGroup,
})) app.component(name, component);

// ACT: 登录会话与个人设置由路由守卫按账号加载，应用外壳先挂载，避免固化账号启动链路。
async function start() {
  app.use(createPinia().use(createPersistedState({ storage: accountStorage })));
  app.use(router);
  await router.isReady();
  app.mount("#app");
  // app.onUnmount 返回 void，必须在挂载时就注册清理函数，而不是把返回值当回调。
  app.onUnmount(registerAnonymousData());
  app.onUnmount(registerDownloads());
}

start().catch(async (error) => {
  console.error("页面初始化失败：", error);
  createApp({
    render: () => h(ElResult, {
      icon: "error",
      title: "启动失败",
      subTitle: error instanceof Error ? error.message : "无法加载应用，请重试。",
    }, {
      extra: () => [h(ElButton, { type: "primary", onClick: () => window.location.reload() }, () => "重试")],
    }),
  }).mount("#app");
});