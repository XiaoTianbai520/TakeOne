# 问题报告：工作区授权根不一致导致进入项目后 Agent 面板 403

> 记录时间：2026-12-01
> 触发场景：本地三端（`apps/web` 5173 / `apps/server` 3000 / `apps/agentRuntime` 3001）已启动，从 `/home` 打开一个工作目录位于 `C:\Users\c1338\Desktop\toonflow` 的项目。
> 本报告只描述现状与证据，不含已实施的改动。

---

## 1. 现象

进入 `/workspace` 后，页面顶部弹出红色提示：

```
Request failed with status code 403
```

画布能正常打开、文件树能正常读写，只有 Agent 相关面板不可用。

抓包得到的真实请求与响应：

```
GET http://localhost:5173/api/agent/list?directory=C%3A%5CUsers%5Cc1338%5CDesktop%5Ctoonflow
→ 403
{"code":403,"data":null,"message":"服务器部署只能使用服务器工作区"}
```

同一个工作目录下的其它接口均为成功：

```
GET /api/workspaces/files/list?directory=C%3A%5CUsers%5Cc1338%5CDesktop%5Ctoonflow          → 200
GET /api/workspaces/files/read?directory=...&path=%E7%94%BB%E5%B8%831.json                    → 200
GET /api/agent/list?directory=...<data>/workspaces/localMediaTest                             → 200 {"code":200,"data":[]}
```

即：**目录本身合法可用，只有转发到 agentRuntime 的接口被拒。**

## 2. 复现步骤

```bash
# 失败（工作目录在 data/workspaces 之外）
curl -s "http://127.0.0.1:3000/api/agent/list?directory=C%3A%5CUsers%5Cc1338%5CDesktop%5Ctoonflow"
# {"code":403,"data":null,"message":"服务器部署只能使用服务器工作区"}

# 成功（工作目录在 data/workspaces 之内）
curl -s "http://127.0.0.1:3000/api/agent/list?directory=<TOONFLOW_DATA_DIR>%2Fworkspaces%2FlocalMediaTest"
# {"code":200,"data":[],"message":"成功"}
```

无需构造特殊数据，任选一个位于 `data/workspaces` 之外的普通目录即可复现。

## 3. 根因（结论）

**同一个工作目录，两个后端用两套授权根判断，宽严不一致。**

| 侧 | 判断位置 | 规则 | 对桌面目录 |
| --- | --- | --- | --- |
| `apps/server` | `WorkspaceService.workspaceRoot(String directory)` | 允许任意绝对路径；只拒绝系统目录、`.ssh`/`.aws`/`.git`/`.toonflow`/`$RECYCLE.BIN` 等段、以及 `data/` 下除 `workspaces/` 之外的路径 | **放行** |
| `apps/agentRuntime` | `resolveWorkspace(_req, path)` | 必须位于 `<TOONFLOW_DATA_DIR>/workspaces` 之内（`realpath` 后 `relative` 校验） | **403** |

后果链：

1. 前端 `openProject()` 调 `GET /api/workspaces/check` → server 侧放行，并把项目写进 `workspace_project` 表（`directory` 存绝对路径）；
2. 前端据此认为项目可用，正常进入 `/workspace`；
3. 同一目录下调用 `/api/agent/list`（以及全部 `/api/agent/*`）→ 转发到 agentRuntime → 403；
4. 前端未把服务端 `message` 映射到 UI，只展示 axios 的 `error.message`，于是用户看到的是 `Request failed with status code 403`，无法判断原因。

## 4. 事实链（代码与基准）

### 4.1 契约与需求基准

- `docs/archive/takeOnePrdV1.0.md` §3.4（F1 引导与项目台，原 `docs/newToonflowPrd.md:99`，已归档）：同时提供「应用内的**服务端**目录浏览 `GET /api/workspaces/list`」与「**宿主原生**目录选择框 `POST /api/workspaces/selectDirectory`」。
- `docs/taskPlan.md:277`：`GET /api/workspaces/list` 只列 `data/workspaces` 下指定相对路径的子目录。
- `docs/taskPlan.md:278`：`POST /api/workspaces/selectDirectory` 在无头/容器环境返回 `{ native: false, directory: null }`。
- `docs/apiContract.md:48`：`403` 语义为「路径越界（逃逸工作区或受保护目录）、非本机请求访问本机专属管理接口、系统权限不足、禁止删除工作区根目录」。
- `docs/apiContract.md:375`：`GET /api/workspaces/list` 的用途是「列出**服务端托管工作区根目录（`data/workspaces`）**下指定相对路径的子目录列表」。

### 4.2 server 侧

`apps/server/src/main/java/com/toonflow/server/service/workspace/WorkspaceService.java:420-440`

```java
private Path workspaceRoot(String directory) throws IOException {
    ...
    Path root = sandbox.root(requested);           // 只校验真实目录、非软链
    rejectSystemPath(root);
    if (root.getParent() == null || !Files.isReadable(root) || !Files.isExecutable(root)) throw forbidden();
    // 配置和密钥不能通过将 data 本身作为工作区读取；托管工作区是唯一例外。
    Path realData = Files.exists(dataDirectory) ? dataDirectory.toRealPath() : dataDirectory;
    if (root.startsWith(realData) && !root.startsWith(realData.resolve("workspaces"))) throw forbidden();
    return root;
}
```

同文件 `rejectSystemPath`（`:452-484`）拒绝 `.toonflow`、`.ssh`、`.aws`、`.codex`、`.git`、`$recycle.bin`、`system volume information`、Windows 保留设备名，以及 Windows 的 `SystemRoot`/`ProgramFiles`/`ProgramData` 和 Linux 的 `/etc`、`/var/lib` 等。

调用点（同一文件）：`check :66`、`listWorkspaces :104`、`selectDirectory :125`、`listFiles :157`、`read :172`、`write :231`、`mkdir :262`、`rename :271`、`copy :288`、`remove :369`、`importImage :408`——**全部共用这一个宽口径**。`check` 在此之后还会 `projectMapper.insert(...)` 或 `updateProject(...)`，把绝对路径落库到 `workspace_project.directory`（`entity/WorkspaceProject.java:13`）。

### 4.3 agentRuntime 侧

`apps/agentRuntime/src/utils/workspace/index.ts:6-22`

```ts
export async function resolveWorkspace(_req: Request, path: string) {
  if (!isAbsolute(path)) throw Object.assign(new Error("工作目录必须是绝对路径"), { status: 400 });
  const directory = await realpath(path).catch(...);       // 404：不存在
  if (!(await stat(directory)).isDirectory()) throw ...;   // 404：不是文件夹
  const root = await realpath(resolve(dirname(conf.path), "workspaces")).catch(...);
  if (root) {
    const offset = relative(root, directory);
    if (offset !== ".." && !offset.startsWith(`..${sep}`) && !isAbsolute(offset)) return directory;
  }
  throw Object.assign(new Error("服务器部署只能使用服务器工作区"), { status: 403 });
}
```

`dirname(conf.path)` 即 `TOONFLOW_DATA_DIR`，因此授权根固定为 `<data>/workspaces`，没有逃生口。

该返回值被当作 Agent 的 `cwd` 使用，涉及：会话文件 `.agent/sessions/*`（`apps/agentRuntime/src/agent/runtime/index.ts:84-85`）、附件与视觉缓存 `.agent/attachments/*`（`apps/agentRuntime/src/agent/runtime/imageAttachments.ts:83-88`）、媒体生成落盘（`apps/agentRuntime/src/media/generation.ts:172-198`）、技能安装 `.agents/skills`（`apps/agentRuntime/src/agent/skills/index.ts:36-41`）。即，这不只是路径字符串校验，而是「一个会写盘的运行时的工作根」。

### 4.4 前端

- 项目列表权威是 **localStorage**：`apps/web/src/stores/workspace.ts:48-51` 的 `persist: { key: "toonflow.projectList", pick: ["project", "projectList"] }`。
- `openProject()`（同文件 `:17-32`）只调 `GET /api/workspaces/check`，成功后直接写入 store；不校验该目录对 agentRuntime 是否可用。
- 原生目录选择入口：`apps/web/src/pages/home/workspacePicker.vue:67` 调 `POST /api/workspaces/selectDirectory`。
- 全局没有 axios 响应拦截器（`grep "interceptors.response" apps/web/src` 无结果），403 的 `message` 未被翻译成可读文案。

## 5. 影响面

| 能力 | 状态 | 说明 |
| --- | --- | --- |
| 画布读写、文件树、上传/导入图片 | 正常 | 走 server 的 `WorkspaceService`，宽口径 |
| `/api/agent/list`（会话列表） | 403 | 红条来源 |
| `/api/agent/create`、`/message`、`/answer`、`/get`、`/mention*` | 403 | `/api/agent/*` 全部经 `resolveWorkspace` |
| 媒体生成落盘、技能安装到工作区 | 403 | 同上 |
| 项目列表、当前项目 | 各浏览器独立 | localStorage 持久化，多设备不同步；清缓存即丢 |
| 迁机（开发机 → 服务器） | 失效 | `workspace_project.directory` 存绝对路径，路径前缀随机器变化 |

## 6. 与当前基准的冲突

`AGENTS.md` 已明确（新增第 3 条）：**唯一交付形态是「浏览器访问的 Web 工作台 + server + agentRuntime」，不存在桌面客户端**，且禁止桌面专属能力（含 `desktopUpdateSource`、`reveal` 等）。

据此，`workspaceRoot` 放行「任意用户目录」已经失去存在理由：它原本服务的是「桌面宿主里用户自由选本地目录」这一形态。而 `POST /api/workspaces/selectDirectory`（`WorkspaceDirectoryPicker.java`，Windows 下检测 `SESSIONNAME=Services` 时返回 `{native:false}`）在无头部署下也只是恒返回 `false` 的空实现路径。

因此当前问题是**两处遗留口径未随基准收敛**，而非缺少某个功能。

## 7. 修复建议

### P0（一次性消除该错误，不改契约）

1. `apps/server/.../service/workspace/WorkspaceService.java:420-440`：在 `workspaceRoot` 中把「必须位于 `<data>/workspaces` 下」提升为硬条件，去掉「data 之外任意目录」的放行分支。
   - 收益：错误提前到「选目录/打开项目」时返回，两端口径一致，不再出现「能进项目但 Agent 不可用」。
   - 代价：现存指向 `data/workspaces` 之外的项目记录失效，需迁移目录内容后在 UI 重新登记。
2. `apps/web/src/stores/workspace.ts` 的 `openProject`：把服务端 `message` 展示出来，避免只显示 axios 的英文错误串。
3. 迁移数据：把现有项目目录内容搬进 `data/workspaces/<项目名>`，并在界面重新打开。

### P1（Web 形态下的正确性，需同步基准文档）

4. `apps/web/src/pages/home/workspacePicker.vue:67`：不做桌面版即无需原生选择器，UI 只保留应用内目录树（`GET /api/workspaces/list`）。
5. `POST /api/workspaces/selectDirectory` 是否保留在 65 个接口清单内，需按契约变更流程决定（保留但恒 `native:false` 也可接受，属兼容冗余）。

### P2（上服务器前必须解决，涉及表结构与契约）

6. `workspace_project.directory` 由绝对路径改为相对 `workspaces` 的路径（如 `toonflow`），由 server 拼根：
   - 迁机、换域名、多实例部署不再失效；
   - 需要 Flyway 迁移 + `docs/apiContract.md` + `docs/takeOnePrd.md`（时为 `docs/newToonflowPrd.md`，现已归档至 `docs/archive/takeOnePrdV1.0.md`）同步修订，属正式基准变更。
7. 项目列表从 localStorage 迁到服务端权威（`workspace_project` 表已存在，`check` 已在写它，但没有任何「列出项目」的接口返回它），前端只做缓存。

## 8. 验收清单

```bash
# 1) workspaces 内的目录：三个后端一致放行
curl -s "http://127.0.0.1:3000/api/workspaces/check?directory=<data>%2Fworkspaces%2F<proj>"      # 200
curl -s "http://127.0.0.1:3000/api/agent/list?directory=<data>%2Fworkspaces%2F<proj>"            # 200

# 2) workspaces 外的目录：必须两个后端都拒绝（当前只有 agentRuntime 拒绝）
curl -s "http://127.0.0.1:3000/api/workspaces/check?directory=C%3A%5CUsers%5Cany%5Csomewhere"    # 期望 403
curl -s "http://127.0.0.1:3000/api/agent/list?directory=C%3A%5CUsers%5Cany%5Csomewhere"          # 期望 403

# 3) 把 data 自身或其子目录（除 workspaces）当工作区：必须 403
curl -s "http://127.0.0.1:3000/api/workspaces/check?directory=<data>%2Fproviders"                # 期望 403

# 4) 越界相对路径与软链接：必须 403（PathSandbox / resolveWorkspacePath 既有保护不应回退）
curl -s "http://127.0.0.1:3000/api/workspaces/files/read?directory=<data>%2Fworkspaces%2F<proj>&path=../../settings.json"
```

UI 侧：用位于 `data/workspaces` 内的目录打开项目 → 顶部无红条 → Agent 面板能列出/新建会话；用外部目录打开 → 在打开阶段就被拒绝并显示中文原因。

## 9. 待确认 / 风险

- **迁移范围**：现有哪些项目目录位于 `data/workspaces` 之外、是否还有用户数据需要搬运（本次只发现 `C:\Users\c1338\Desktop\toonflow`，内含 `画布1.json`）。
- **P0 与既有行为的关系**：收紧后 `GET /api/workspaces/check` 对历史桌面目录从 `200` 变 `403`，属于行为变更；按 `AGENTS.md` 应先在 `docs/apiContract.md` 对应接口的错误处理段落补一句说明。
- **P2 属基准变更**：`directory` 相对化会动 DDL 与契约，未完成正式基准变更前不应直接实施。
- **报告未覆盖**：前端将 403 直接展示为 axios 英文错误的通用兜底位置未定位（`grep -rn "error.message" apps/web/src` 可继续查），建议与 P0-2 合并处理。

## 10. 处置结果（2026-12-01 已实施）

- **P0-1 已修**：`WorkspaceService.workspaceRoot` 去掉「`data` 之外任意目录」放行分支，改为 `root.startsWith(workspacesRoot())` 否则 `403`；`/api/workspaces/*` 与 `agentRuntime` 边界一致，「能进项目但 Agent 403」不再出现。
- **P1-4 已修**：`workspacePicker.vue` 的 `chooseDirectory()` 不再调用 `POST /api/workspaces/selectDirectory`，只保留应用内服务端目录树（用于导入已有服务器目录）。
- **P1-5 已决**：`selectDirectory` 保留在契约内（兼容冗余，恒 `native:false` 亦可），前端不再使用；接口清单见 `DEC-10`。
- **P2-6 已实现且无需 DDL**：`workspace_project.directory` 新写入值改为相对 `data/workspaces` 的路径 key；`TEXT` 列不变，历史绝对路径行仍按绝对路径解析，因此不需要 Flyway 迁移，也不会因改列导致存量失效。
- **P2-7 已修**：新增 `GET /api/workspaces/projects`、`POST /api/workspaces/projects`、`PATCH/DELETE /api/workspaces/projects/{id}`，项目列表权威数据改为「表记录 + 托管目录」合并结果（扫描到未登记目录就地补登记，保证返回项必含 `id`），前端 localStorage 仅作缓存；`/home` 的创建入口从「选空目录」改为「新建项目」（服务端建目录）；删除项目统一为「删除服务端项目目录 + 删除数据库记录」（按托管根 → 项目目录加锁，经 `PathSandbox.resolve` 校验边界与非软链、递归删除不跟随软链，目录已不存在时幂等清理记录，前端二次确认并明确提示）。
- **仍未覆盖**：`docs/workspaceBoundaryIssueReport.md:190` 的历史目录迁移（`C:\Users\c1338\Desktop\toonflow`）需人工把内容搬进 `data/workspaces/<项目名>` 后重新导入；`WorkspaceGuard` 仍只校验目录存在性，越界目录由 `agentRuntime` 的 `resolveWorkspace` 兜底拒绝（两端口径已一致，属冗余保护）。