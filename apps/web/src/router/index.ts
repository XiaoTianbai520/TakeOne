import { createRouter, createWebHashHistory, type RouteLocationNormalized } from "vue-router";
import { ensureCurrentUser, fetchBootstrap } from "@/stores/auth";
import { loadSettings, resetSettings } from "@/stores/settings";

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    {
      path: "/",
      redirect: "/home",
    },
    {
      path: "/login",
      component: () => import("@/pages/login/index.vue"),
    },
    {
      path: "/hello",
      component: () => import("@/pages/hello/index.vue"),
    },
    {
      path: "/home",
      component: () => import("@/pages/home/index.vue"),
    },
    {
      path: "/canvas",
      redirect: "/workspace",
    },
    {
      path: "/workspace",
      component: () => import("@/pages/workspace/index.vue"),
    },
    {
      path: "/:pathMatch(.*)*",
      redirect: "/home",
    },
  ],
});

// 前端路由守卫链路（PRD 7.2.3）：/login 公开；其余页面先确认登录态，未完成个人模型引导的账号进入 /hello。
export async function authGuard(to: RouteLocationNormalized) {
  if (to.path === "/login") {
    try {
      await fetchBootstrap();
    } catch {
      // 登录页自行展示读取失败，不阻止进入。
    }
    const user = await ensureCurrentUser().catch(() => null);
    if (!user) return true;
    return { path: user.helloCompleted ? "/home" : "/hello", replace: true };
  }
  let user;
  try {
    user = await ensureCurrentUser();
  } catch {
    resetSettings();
    return { path: "/login", query: to.fullPath === "/home" ? {} : { redirect: to.fullPath }, replace: true };
  }
  await loadSettings().catch(() => undefined);
  if (!user.helloCompleted && to.path !== "/hello") return { path: "/hello", replace: true };
  if (user.helloCompleted && to.path === "/hello") return { path: "/home", replace: true };
  return true;
}

router.beforeEach(authGuard);

export default router;