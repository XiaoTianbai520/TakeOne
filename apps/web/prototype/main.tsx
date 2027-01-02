// 离线宿主只在内存内响应。正式页面没有任何预览选项。
import "@/style.css";
import { PrototypeNav, scene, start } from "./navigation";
import { countCanvases, focusKind, textRequest, previewPrompt } from "./canvas";
import { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { QueryClientProvider } from "@tanstack/react-query";
import { Button } from "@heroui/react";
import { createHashRouter, RouterProvider, useLocation } from "react-router-dom";
import { api, queryClient, setSession, useSession, type AuthUser } from "@/session";
import { AccountSettings } from "@/settings/appearance";
import { projectsUrl, type ListedProject as Project } from "@/projects";
import type { Settings } from "@/settings/store";
import { offlineLibrary } from "./library";
import { assistantRequest, previewReply, previewPlan } from "./assistant";
import Workspace from "@/canvas/workspace";
import { Login } from "@/login";
import { personalSections } from "@/settings/personal";
import { mediaSections } from "@/settings/media";
import { ModelWelcome } from "./modelWelcome";
import { MediaSettings, TextSettings } from "./modelSettings";
import { Catalog, type Provider } from "./modelCatalog";
import { Home } from "@/home";

// 仅在离线入口替换这两个面板，继续使用原有设置宿主、导航和焦点管理。
for (const [id, component] of [
  ["textModels", TextSettings],
  ["media", MediaSettings],
] as const) {
  const section = [...personalSections, ...mediaSections].find((s) => s.id === id);
  if (!section) throw Error("缺少原型设置入口 " + id);
  Object.assign(section, { component });
}
const params = new URLSearchParams(location.search);
let user: AuthUser = {
  id: 1,
  username: "demo",
  nickname: "林禾",
  helloCompleted: true,
  role: scene === "admin-skills" ? "admin" : "user",
  status: "active",
  createdAt: "2026-05-01",
  lastLoginAt: null,
};
const initialTheme = params.get("theme") === "light" ? "light" : "dark";
const sampleText =
  scene === "hello"
    ? []
    : [
        { id: "gemini-main", label: "Google Gemini", models: ["gemini-2.5-pro", "gemini-2.5-flash"] },
        { id: "deepseek-cn", label: "DeepSeek", models: ["deepseek-chat", "deepseek-reasoner"] },
      ].map((p) => ({
        ...p,
        enabled: true,
        protocol: "openai-completions",
        apiUrl: "https://example.invalid/v1",
        apiKey: "",
        models: p.models.map((id) => ({
          id,
          label: id
            .split("-")
            .map((word) => (word === "deepseek" ? "DeepSeek" : word[0].toUpperCase() + word.slice(1)))
            .join(" "),
        })),
      }));
let settings: Settings = {
  ui: { theme: initialTheme },
  providers: sampleText,
  mediaProviders: { video: { enabled: true, config: {} }, image: { enabled: false, config: {} } },
};
const media = [
  ["video", "MiniMax H3", "海岸 · H3"],
  ["image", "Lib Image", "插画 · 1080P"],
].map(([id, label, model]) => ({
  id,
  fileName: id + ".json",
  label,
  revision: "rev1",
  enabled: id === "video",
  models: [{ id, label: model, type: id, mode: ["text", "multiReference"] }],
  capabilities: { [id]: { modes: ["text", "multiReference"], reason: "" } },
  rules: [{ field: "apiKey", title: "API Key", type: "password" }],
  supportsBalance: id === "video",
}));
const docs: Record<string, string> = { memory: "喜欢以分镜表整理镜头，保留环境音与对白。", agents: "先确认故事背景，再安排拍摄计划。" };
const skills = [
  { name: "workflow", displayName: "视频制作工作流", version: "2.8.0", scope: "builtin", enabled: true, description: "从剧本和分镜开始，分阶段编排镜头、生成媒体并拼接成片。" },
  { name: "canvas", displayName: "画布操作", scope: "builtin", enabled: true, description: "在当前画布查找、整理和编辑创作节点。" },
];
let registration = { allowRegistration: false };
const titles = ["潮汐来信", "灯塔日记", "末班车广告片", "夏禾 · 角色设定", "海风经过的站台", "黄昏漫游"];

const roles = ["owner", "manager", "editor"] as const;
const recent = [0, 0, 1, 3, 6, 9].map((days, i) => {
  const date = new Date();
  date.setDate(date.getDate() - days);
  if (i === 1) date.setMinutes(date.getMinutes() - 10);
  return date.toISOString();
});
let projects: Project[] = Array.from({ length: titles.length }, (_, i) => ({
  id: i + 1,
  canvasCount: countCanvases(i + 1),
  role: roles[i % 3],
  memberCount: [3, 2, 5, 1, 4, 3][i],
  cover: { kind: "asset", id: "demo-" + [0, 3, 2, 1, 5, 4][i], version: 1, hasThumbnail: true },
  name: titles[i],
  ownerNickname: [user.nickname, "周屿", "陈叙", "林禾", "苏禾", "温宁"][i],
  ownerUsername: "demo" + (i % 3 || ""),
  lastOpenedAt: recent[i] ?? null,
}));
let uid = 100;
let loggedIn = true;
function memberNames(project: Project): string[] {
  const team = mock("get", projectsUrl + "/" + project.id + "/members", {}, {});
  return team.map((m: { nickname: string }) => m.nickname);
}
function mock(method: string, path: string, payload: any, args: any) {
  if (path.startsWith("/api/workspaces/text/")) return textRequest(path, payload);
  if (path.startsWith("/api/agent/")) return assistantRequest(path, method === "get" ? args : payload);
  if (path.startsWith("/api/ai/media/plans")) return previewPlan(path, method === "get" ? args : payload);
  if (path === "/api/ai/media/models")
    return [
      {
        providerId: "image",
        modelId: "i",
        id: "i",
        providerLabel: "示例",
        label: "插画模型",
        type: "image",
        mode: ["text"],
        imageSizes: ["1080P"],
        imageRatios: ["16:9", "1:1"],
      },
      {
        providerId: "audio",
        modelId: "a",
        id: "a",
        providerLabel: "示例",
        label: "配音模型",
        type: "audio",
        mode: ["text"],
        voices: [{ voice: "demo", title: "女声" }],
      },
      {
        providerId: "video",
        providerLabel: "示例",
        modelId: "m",
        id: "m",
        label: "视频模型 B",
        mode: ["multiReference", "text"],
        type: "video",
        supportedRatios: ["16:9", "9:16"],
        durationResolutionMap: [{ duration: [6, 10], resolution: ["720P", "1080P"] }],
      },
    ];
  if (path === "/api/ai/media/preview") {
    const prompt = previewPrompt(payload.projectId, payload.canvasInput);
    return {
      fields: { prompt, mode: prompt.includes("@") ? "multiReference" : "text" },
      images: [],
      audios: [],
      videos: [],
      frames: [],
      text: prompt,
      problem: "",
    };
  }
  if (path === "/api/auth/bootstrap") return { hasUsers: true, allowRegistration: true };
  if (path === "/api/auth/me") return loggedIn ? user : null;
  if (path === "/api/auth/logout") {
    loggedIn = false;
    return null;
  }
  if (path === "/api/settings/get") return settings;
  if (path === "/api/settings/save") {
    settings = payload.settings;
    return null;
  }
  if (path === "/api/auth/profile") {
    user = { ...user, nickname: payload.nickname };
    projects = projects.map(p => p.role === "owner" ? { ...p, ownerNickname: user.nickname } : p);
    void queryClient.invalidateQueries({ queryKey: ["projects", user.id] });
    return user;
  }
  if (path === "/api/settings/personalization/get") return { content: docs[args.document], revision: "1" };
  if (path === "/api/settings/personalization/save") return { content: (docs[payload.document] = payload.content), revision: "2" };
  if (path.startsWith("/api/skills/") && user.role === "admin") {
    if (path === "/api/skills/get") return skills.filter(item => item.scope === args.scope).map(item => ({ ...item }));
    const skill = skills.find(item => item.name === (args.name ?? payload.name));
    if (!skill) throw Error("离线原型仅展示内置技能");
    if (path === "/api/skills/setEnabled") {
      skill.enabled = payload.enabled;
      return { name: skill.name, scope: skill.scope, enabled: skill.enabled };
    }
    if (path === "/api/skills/list") return { mainPath: "SKILL.md", files: ["SKILL.md"] };
    if (path === "/api/skills/read") return { content: `---\nname: ${skill.name}\ndescription: ${skill.description}\n---\n\n# ${skill.displayName}\n\n离线示例，仅供预览。` };
  }
  if (path === "/api/providers/media/list")
    return scene === "empty"
      ? []
      : media.map((m) => ({ ...m, enabled: (settings.mediaProviders as Record<string, { enabled: boolean }>)[m.id].enabled }));
  if (path === "/api/providers/media/save") {
    const item = media.find((m) => m.fileName === payload.fileName);
    if (!item) throw Error("未找到样例");
    item.models = payload.models;
    return item;
  }
  if (path === "/api/ai/media/balance") return { balance: null };
  if (path === "/api/comfyui/instances") {
    if (method === "get") return [];
    throw Error("离线预览无法连接或保存 ComfyUI 实例。请在工作台中配置。");
  }
  if (path === "/api/admin/settings") return method === "get" ? registration : (registration = payload);
  if (path === "/api/admin/users") return { items: [{ ...user, ownedProjectCount: 2, joinedProjectCount: 4 }], total: 1 };
  if (path === "/api/ffmpeg/status")
    return {
      ready: true,
      platform: "win32",
      arch: "x64",
      target: "win-x64",
      supported: false,
      directory: "",
      version: "",
      sources: [],
      config: { mode: "system", source: "" },
      tools: { ffmpeg: { version: "离线演示" }, ffprobe: { version: "离线演示" } },
      download: { phase: "idle", received: 0 },
    };
  if (path === projectsUrl && method === "get") {
    return projects.map(p => ({ ...p, canvasCount: countCanvases(p.id) }));
  }
  if (path === projectsUrl && method === "post") {
    const project: Project = {
      id: ++uid,
      name: payload.name,
      role: "owner",
      canvasCount: 1,
      cover: null,
      ownerUsername: user.username,
      ownerNickname: user.nickname,
      memberCount: 1,
      lastOpenedAt: new Date().toISOString(),
    };
    projects = [project, ...projects];
    return project;
  }
  if (path.startsWith(projectsUrl + "/")) {
    const [, id, op] = path.slice(projectsUrl.length).split("/");
    const project = projects.find((p) => p.id === Number(id));
    if (project && op === "members" && method === "get") {
      const owner = {
        userId: project.role === "owner" ? user.id : 2,
        username: project.ownerUsername,
        nickname: project.ownerNickname,
        role: "owner",
      };
      const team = [owner];
      if (project.role !== "owner") team.push({ userId: user.id, username: user.username, nickname: user.nickname, role: project.role });
      for (let i = team.length; i < project.memberCount; i++) {
        team.push({ userId: i + 1, username: "member" + i, nickname: ["周屿", "苏禾", "温宁", "夏晨"][i - 1], role: "editor" });
      }
      return team;
    }
    if (project && !op && method === "patch" && project.role !== "editor") {
      const next = { ...project, name: payload.name };
      projects = projects.map((p) => (p === project ? next : p));
      return next;
    }
    if (project && !op && method === "delete" && project.role === "owner") {
      projects = projects.filter((p) => p !== project);
      return null;
    }
  }

  throw new Error("离线预览不会发起实际请求。");
}
api.defaults.adapter = async (config) => {
  const body = typeof config.data === "string" ? JSON.parse(config.data) : {};
  const data = config.url?.startsWith("/api/asset-library/")
    ? offlineLibrary(config.method!, config.url, body, config.params ?? {}, projects, memberNames)
    : await mock(config.method!, config.url!, body, config.params ?? {});
  if (data?.origin === "composed")
    Object.assign(data, {
      width: data.cuts ? (data.ratio>=1 ? Math.round(1080*data.ratio):1080) :1280,
      height: data.cuts ? (data.ratio>=1?1080:Math.round(1080/data.ratio)):720,
      fps: data.cuts ? 30:24,
      canvasPath: "第一集.json",
      canvasFileId: "demo",
      durationMs: data.durationMs??6000,
    });
  return { config, status: 200, statusText: "OK", headers: {}, data: { code: 200, data } };
};
// 场景之间不共享上次打开的画布或对话，避免从空白稿进入编辑场景时找不到节点。
const memory = new Map<string, string>();
Object.defineProperty(window, "sessionStorage", {
  value: {
    getItem: (key: string) => memory.get(key) ?? null,
    setItem: (key: string, value: string) => memory.set(key, value),
  },
});
// 动态表单和切换密码可见性时也不能接受真实凭据。
const guard = new MutationObserver((records) => {
  for (const record of records) {
    for (const node of record.addedNodes) {
      if (!(node instanceof HTMLElement)) continue;
      for (const input of node instanceof HTMLInputElement ? [node] : node.querySelectorAll("input")) {
        if (input.type === "password" || input.autocomplete.endsWith("-password")) {
          input.disabled = true;
          input.placeholder = "离线预览已禁用";
        }
      }
    }
  }
});
guard.observe(document.body, { childList: true, subtree: true });
const fetchLocal = window.fetch.bind(window);
window.fetch = Object.assign((input: RequestInfo | URL, init?: RequestInit) => {
  const url = input instanceof Request ? input.url : String(input);
  if (url === "/api/agent" && init?.method === "POST" && typeof init.body === "string")
    return Promise.resolve(previewReply(init.body, init.signal));
  if (/^(blob:|data:)/.test(url)) return fetchLocal(input, init);
  return Promise.reject(new Error("离线原型不发送网络请求"));
}, window.fetch);
setSession(user, false);
queryClient.setQueryDefaults(["projects"], { staleTime: Infinity, refetchOnWindowFocus: false });
function Demo() {
  const session = useSession();
  const route = useLocation();
  const prompt = useRef("");
  const [welcome, setWelcome] = useState(scene === "hello");
  const [text, setText] = useState<Provider[]>(sampleText);
  const [visual, setVisual] = useState<Provider[]>(() => (scene === "empty" ? [] : media.map((p) => ({ ...p, originals: p.models }))));
  function save(kind: "media" | "text", items: Provider[]) {
    if (kind === "media") {
      setVisual(items);
      return;
    }
    setText(items);
    settings = {
      ...settings,
      providers: items.map((p) => ({
        id: p.id,
        label: p.label,
        enabled: p.enabled,
        models: p.models,
        apiKey: "",
        protocol: p.protocol,
        apiUrl: p.apiUrl,
      })),
    };
    queryClient.setQueryData(["settings", user.id], settings);
  }
  const project = projects.find((p) => p.id === Number(new URLSearchParams(route.search).get("projectId"))) ?? projects[0];
  useEffect(() => {
    if (route.pathname !== "/workspace" || !project || !session.data) return;
    projects = [{ ...project, lastOpenedAt: new Date().toISOString() }, ...projects.filter(p => p.id !== project.id)];
    void queryClient.invalidateQueries({ queryKey: ["projects", user.id] });
  }, [route.pathname, project?.id, session.data?.id]);
  if (!session.data)
    return (
      <main className="grid h-dvh place-content-center gap-5">
        <p>已退出本次预览</p>
        <Button onPress={() => location.reload()}>重新体验</Button>
      </main>
    );
  return (
    <Catalog.Provider value={{ text, media: visual, save }}>
      <AccountSettings>
        {scene === "login" || scene === "register" ? (
          <Login />
        ) : welcome ? (
          <ModelWelcome
            enter={(item) => {
              save("text", [item]);
              setWelcome(false);
            }}
            logout={() => {
              loggedIn = false;
              queryClient.setQueryData(["session"], null);
            }}
          />
        ) : route.pathname === "/workspace" ? (
          <Workspace key={project.id} project={project} />
        ) : (
          <Home prompt={prompt} />
        )}
      </AccountSettings>
    </Catalog.Provider>
  );
}
if (!location.hash) history.replaceState(null, "", "#" + start);
const router = createHashRouter([{ path: "*", element: <Demo /> }]);
createRoot(document.getElementById("root")!).render(
  <QueryClientProvider client={queryClient}>
    <RouterProvider router={router} />
    <PrototypeNav />
  </QueryClientProvider>,
);

// 此处仅为预览入口，所有点击都调用组件自己的交互。
async function demoJump() {
  const wait = async <T,>(fn: () => T | null | undefined) => {
    for (let i = 0; i < 150; i++) {
      const el = fn();
      if (el) return el;
      await new Promise((r) => setTimeout(r, 35));
    }
    throw Error("未就绪 " + scene);
  };
  const click = async (label: string) => {
    (
      await wait(() => [...document.querySelectorAll("button")].find((b) => b.getAttribute("aria-label") === label || b.innerText === label))
    )?.click();
  };
  if (scene === "settings" || scene === "help" || scene === "admin-skills") {
    await click("设置");
    if (scene === "help") await click("使用帮助");
    if (scene === "admin-skills") await click("技能管理");
    return;
  }
  if (scene === "register") return click("创建账号");
  if (["login", "hello"].includes(scene)) return;
  await wait(() => document.querySelector(".react-flow__node"));
  await new Promise((r) => setTimeout(r, 240));
  if (scene === "search") await click("快速搜索");
  if (scene === "panels") {
    await click("画布管理");
    await click("打开助手");
    await new Promise((r) => setTimeout(r, 200));
    await click("适应画布");
  }
  if (scene === "splice") await click("拼接视频");
  if (scene === "text-toc") await click("编辑正文");
  if (scene === "video-inline" || scene === "generation-retry" || scene === "text-inline" || focusKind) {
    const el = await wait(() => document.querySelector(scene === "text-inline" ? '[data-id="t"] h3' : '[data-id="v"] h3'));
    for (const type of ["mousedown", "mouseup", "click"])
      el.dispatchEvent(new MouseEvent(type, { view: window, bubbles: true, cancelable: true, buttons: type === "mousedown" ? 1 : 0 }));
  }
  if (["library", "composed-detail"].includes(scene)) {
    await click("素材库");
    await click("生成历史");
    if (scene === "composed-detail") {
      (await wait(() => document.querySelector('[aria-label="来源：合成"]')?.closest("button"))).click();
    }
  }
}
if (location.hash === "#" + start && !["flow", "empty", "home", "projects", "home-library"].includes(scene)) void demoJump();
