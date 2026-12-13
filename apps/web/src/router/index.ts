import { createRouter, createWebHashHistory, type RouteLocationNormalized } from "vue-router";
import { ensureCurrentUser, fetchBootstrap } from "@/stores/auth";
import { loadSettings, resetSettings } from "@/stores/settings";
import { useWorkspaceStore } from "@/stores/workspace";
import { ElMessage } from "element-plus";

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
      path: "/assets",
      component: () => import("@/pages/assets/index.vue"),
    },
    {
      path: "/canvas",
      redirect: "/workspace",
    },
    {
      path: "/workspace",
      name: "workspace",
      redirect: () => {
        const id = useWorkspaceStore().project?.id;
        return id ? { name: "workspaceProject", params: { projectId: id } } : "/home";
      },
    },
    {
      path: "/workspace/:projectId(\\d+)",
      name: "workspaceProject",
      component: () => import("@/pages/workspace/logicalWorkspace.vue"),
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

// M1 工作台仍消费原项目缓存。深链接只接受成员列表中的项目，导航完成前不切换编辑上下文。
router.beforeResolve(async to => {
  if (to.name !== "workspaceProject") return;
  const id = Number(to.params.projectId);
  if (!Number.isSafeInteger(id) || id <= 0) return "/home";
  const workspace = useWorkspaceStore();
  try {
    await workspace.loadProjects();
    if (workspace.projectList.some(project => project.id === id)) return;
    ElMessage.warning("项目不存在或无权访问");
  } catch {
    ElMessage.error("无法读取项目列表，请重试");
  }
  return "/home";
});

router.afterEach((to, _from, failure) => {
  if (failure || to.name !== "workspaceProject") return;
  const workspace = useWorkspaceStore();
  const project = workspace.projectList.find(item => item.id === Number(to.params.projectId));
  if (workspace.project?.id !== project?.id) workspace.pendingAgentMessage = null;
  workspace.project = project ?? null;
});

export default router;
