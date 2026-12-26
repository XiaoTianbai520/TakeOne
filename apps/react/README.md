# TakeOne React 工作台联调

在仓库根目录用 `bun install --frozen-lockfile` 安装依赖。正式 Web 入口和 `build/web` 继续由 Vue 构建。独立应用构建到 `build/react`。

| 命令 | 用途 |
| --- | --- |
| `bun run --cwd apps/react dev` | 单独启动 Vite，/api 转发到已运行的 Java 服务 3000 端口 |
| `bun run typecheck:react` | 检查 React 工程类型 |
| `bun run build:react` | 构建独立入口 |
| `bun run test:react` | 构建后运行 React BrowserIT |
| `bun run test:react:built "-De2e.grep=外观和键盘操作"` | 复用构建，按名称筛选 Playwright 用例 |

浏览器测试位于 `tests/e2e/react`，复用 BrowserIT 的远程 PostgreSQL 隔离 Schema 和临时文件空间。测试账号可用 `account.ts` 的 `registerMember`（未完成引导）、`configuredMember`（已配置占位文本模型）或 `../e2eAdmin.ts` 的 `loginOrBootstrapAdmin`。同一次运行的用例共用服务，普通成员请使用独立用户名。

## 模块接入

- 登录后的页面通过 `useUser()` 读取当前账号，调用 `refreshSession()` 更新引导完成状态。HTTP 请求使用 `request<T>({ url, method, data })`，返回现行接口的 data。
- `settings/dialog.tsx` 导出 `SettingsButton`，支持 compact 图标按钮。各分类在 personal、admin、media、comfy 文件中导出 `SettingsSection[]`，服务端仍需逐项鉴权。
- 账号设置由 `settings/store.ts` 提供。用 `useSettings()` 读取，`saveSettings(current => ({ ui: { ...current.ui, theme: "dark" } }))` 合并顶层字段。服务端为整份覆盖，嵌套对象须基于回调内的最新值更新。队列只协调当前页面的保存。

## 项目入口

首页位于 `#/home`，项目列表位于 `#/home?view=projects`。使用 `projects.tsx` 的 `workspacePath(projectId)` 生成 React Router 目标，浏览器地址为 `#/workspace?projectId=42`。仅接受单个正整数项目 ID。

`ProjectRoute` 按项目 ID 重新挂载工作区。进入时调用一次 `/api/workspaces/check` 校验成员身份并记录最近打开时间，使用 `useProjects()` 读取当前账号的项目和角色。可见页面每 5 秒刷新列表，撤权时卸载对应项目。实际权限由服务端逐请求检查。

## 画布

进入空项目会以独占方式创建 `画布1.json`。左上角切换项目、切换画布和新建画布，当前标签页按账号与项目记住最近的画布路径。拖动空白区域平移，滚轮缩放，左下角调整视图。左侧工具直接创建节点，也可双击或右击空白区域打开菜单。拖动输出端口连接兼容的输入端口。

画布按文件版本自动保存。切换前等待保存完成。保存失败可重试，版本冲突保留当前页的改动，只有明确放弃修改才重新加载。离开前请确认右上角显示「已保存」。

- `canvas/workspace.tsx` 是项目级入口。助手等跨画布状态放在 `ReactFlowProvider` 外，保持项目不变时不会因切换画布而卸载。
- `canvas/editor.ts` 的 `useEditor()` 提供当前项目文件客户端、固定画布路径、`edit(current => next)` 和 `await flush()`。按不可变方式返回新文档，使用 `useCanvas(state => state.document)` 订阅。多步操作在开始时取当前实例，失败或冲突时 `flush()` 返回 false。
- `canvas/stage.tsx` 负责 React Flow 的视图映射、选择、移动、连线，画布管理和定位可在同一 Provider 内使用 `useReactFlow()`。组内坐标和 `parentNode` 保留在文档中。
- `canvas/node.tsx` 的 `NodeCard` 和 `Preview` 负责各类型节点的标题、端口、正文及媒体预览。正文编辑、生成操作按类型接入此处。工具栏与创建菜单在 `canvas/tools.tsx`，可在左侧工具组加入素材库及上传入口。

## 文本节点和 Markdown

文本节点标题栏的「编辑剧本」打开居中编辑器。全屏写作、预览、撤销和重做共用当前 Tiptap 编辑器，按 Markdown 源文保存。关闭前等待保存完成，返回打开入口。版本冲突保留本页草稿，可先复制需要的文字，确认放弃后再打开最新版本。原型分支 `codex/64-75-prototype` 对比了三种入口，选择标题栏按钮以保留正文预览和节点拖动区域。

- 从当前画布或助手调用 `useEditor().openScript(nodeId)`。跨画布先打开目标画布。按项目、画布路径和节点 ID 校验，只有尚无正文引用的文本节点才独占创建 `assets/<节点 ID>/content.md`。读取失败时不会新建替代文件。
- 独立 Markdown 文件直接挂载 `markdown/dialog.tsx` 的 `<MarkdownDialog files={files} path={path} title={title} onClose={close} />`，在 onClose 后卸载。对话框直接读写该项目文件，无需节点。文件替换等外部操作可用 `markdown/draft.ts` 的 `previewKey(files, path)` 让对应 TanStack Query 预览失效。

## 素材库与上传

首页和画布共用 `library/dialog.tsx` 的 `LibraryButton`。首页默认全项目，画布传入当前 `projectId`。在「我上传的」可选择来源项目，按类型筛选，单击缩略图查看详情并下载。关闭详情保留勾选和滚动位置。选择全项目上传时先选择归属项目。离开项目后不能再取回该项目的上传记录。

- 外部媒体入口（首页附件、工具栏、拖放、粘贴、聊天、节点）使用 `library/upload.ts` 的 `uploadExternalMedia(projectId, file, idempotencyKey?)`。一次操作固定项目和幂等键，失败重试复用同一键，成功返回 `AssetView`。仅外部文件调用。保留 `apps/web/src/components/assetLibrary/{uploadManager,assetFormat,types}.ts` 中复用的纯 TS 逻辑。
- `POST /api/asset-library/my-uploads` 以项目作用域发起私人上传，传 fileName、mimeType、sizeBytes、idempotencyKey，复用 uploads 的分片、续期、完成和中止。原 `POST /uploads` 保持既有项目共享/个人上传语义。项目共享记录继续按项目权限读取，其上传来源只在上传人本人的列表出现。
- `GET /api/asset-library/my-uploads` 可传 projectId、mediaType（image/video/audio）、page（从 0 开始）、size（1–100），返回 items、total、page、size。`GET /api/asset-library/my-uploads/{assetId}` 返回 `Upload` 展示字段。历史缺失原文件名时明确显示未记录。探测失败时不伪造时长、尺寸或采样率。
- 放入画布、个人保存与历史参考使用 `Upload.id` 和 `version`。后端按 ID 排序加锁并复核来源权限、版本、分享确认，创建独立持有引用的副本。私人上传记录的 `AssetRow.privateUpload()` 为真，通用复制入口不能直接公开原件。新建副本和生成物传 false。个人副本应独立保存原文件名和采样率等属性。
- 新增「我保存的」或「生成历史」时从 `library/dialog.tsx` 的“素材来源”切换内容。列表底部 `selected` 为勾选顺序，`library/detail.tsx` 中 `UploadInfo` 提供媒体预览和底部操作接入位置。
