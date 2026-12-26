# TakeOne React 工作台

在仓库根目录用 `bun install --frozen-lockfile` 安装依赖。正式 Web 工作区为 `apps/web`，唯一入口为 `src/main.tsx`，产物输出到 `build/web`。

| 命令 | 用途 |
| --- | --- |
| `bun run dev:web` | 单独启动 Vite，/api 转发到已运行的 Java 服务 3000 端口 |
| `bun run typecheck` | 检查 React 工程类型 |
| `bun run build` | 构建正式入口 |
| `bun run test:e2e` | 构建后运行 React BrowserIT |
| `bun run test:e2e:built "-De2e.grep=外观和键盘操作"` | 复用构建，按名称筛选 Playwright 用例 |

浏览器测试位于 `tests/e2e/` 和 `tests/e2e/react/`，复用 BrowserIT 的远程 PostgreSQL 隔离 Schema 和临时文件空间。测试账号可用 `account.ts` 的 `registerMember`（未完成引导）、`configuredMember`（已配置占位文本模型）或 `../e2eAdmin.ts` 的 `loginOrBootstrapAdmin`。同一次运行的用例共用服务，普通成员请使用独立用户名。

## 预设与真实请求

通过已发布模型目录校验画布选项。Breeze TTS 保留模型允许的音色描述、语言和格式。参考转写不超过 2000 个字符，由服务端在预览时绑定到唯一的参考音频。H3 首尾帧按工作流声明使用普通图片，主体图不能代替首尾帧。运行 `bun run test:e2e:built "-De2e.grep=ComfyUI"` 验证三组预设与动态绑定，队列与工作流恢复另用 `-De2e.grep=画布工作流`。预设测试使用本地测试供应商，不向真实模型发送请求。

## 模块接入

首页、工作台共用「设置 → 使用帮助」，构建时读取 `docs/userManual.md`。无后端界面验收用 `bun run build && bun run test:ui-smoke`，截图位于 `.tmp/ui-smoke/`。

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

## 画布管理与自动布局

左上角「画布管理」展开左面板。拖动右侧分隔线，或聚焦后按左右方向键调整宽度。输入节点名或编组名筛选，匹配编组时会列出成员。点击名称定位，选中单个节点可在底部查看直接连线的「引用」和「被引用」，点击关系跳到已有节点。原型分支 codex/64-74-prototype 对比了底部关系、内联关系和浮动关系，采用底部关系以保留编组层级。

左下角「自动布局」使用 Dagre 按实际尺寸横向排列节点，包含跨组连线。编组和成员仍保留原身份与层级，自动布局可以撤销。选中或拖动时只突出直接连线，在设置的「界面偏好」可关闭高亮。面板、选中和高亮状态均不写入画布。

双主题验收用 `bun run test:e2e:built "-De2e.grep=画布管理"`。在 tests/e2e/react/canvas.spec.ts 中检查 1280、1600、2560 像素下同时展开助手与管理面板的定位、主题对比、偏好持久化及布局重开。截图路径为 `.tmp/react/manager-{dark,light}-{宽度}.png`。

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

## 我保存的

- 从「我上传的」或「生成历史」的详情或底部勾选栏点击「保存到素材库」。选择或新建个人文件夹，每份可独立命名。批次内及同文件夹内重名均提示改名，不覆盖。个人详情可移动或重命名，预览、下载和「添加到画布」只使用个人身份及版本。
- React 的 `library/personal.tsx` 提供 `FolderPicker`（`value` 和 `onChange` 传文件夹 ID 或 `root`，筛选模式另有 `all`）及 `PersonalButton`。个人媒体使用 `GET /api/asset-library/saved` 的 `folderId`、`mediaType`、`page`、`size` 筛选，详情为 `GET /api/asset-library/saved/{id}`。独立查询不依赖当前项目列表。改名或移动沿用 `PATCH /api/asset-library/assets/{id}` 及 `expectedVersion`。
- `POST /api/asset-library/saved` 接收 `{folderId,idempotencyKey,sources:[{id,version,name}]}`。接受本人仍有权访问的成功上传和项目成员可读的已发布生成作品。按用户和请求体重放相同批次，任何一份失效则整批失败。副本独立持有文件及原文件属性，删除原上传或退出项目不影响本人访问。
- 每份作品增加一张个人卡片。详情在个人保存信息外展示与历史同形的 originalPrompt、modelLabel、parameters、mentions、references。退出来源项目后仍可从个人详情按作品授权预览和下载。展开直接参考，选择「放入主体」或「另存主体」可整体复用当时的主体。普通媒体用「放入参考」或「另存参考」。仅「另存」会新增个人卡片。临时原型 `codex/64-98-prototype` 对比了分组、表格和统一入口，选用组内操作。
- 直接参考选择传 `reference:{id,version,ordinal}`，id、version 取自作品，ordinal 从 0 开始。放入走 placements 预检，sources 传空数组。预检返回 members 和 references，确认后锁内重新核对成员、作品权限和版本。普通媒体另存用 `POST /api/asset-library/saved/from-reference`，主体用 `POST /api/asset-library/subjects/from-reference`，均传 reference、name、folderId。主体替换另传 replace，遵循下方同名处理规则。关键帧可单独下载，导入或另存主体时只取原视频。
- `PersonalMediaService.save` 在保存事务内按个人上传和项目历史分别复核身份及版本，每份作品独立持有成品和参考。移除作品时沿用 `asset_item` 删除与 V96 触发器。另存的主体走 `personal_subject` 及有序组成的级联释放。旧 /save 不接受跨项目共享。旧 /copy 仅经确认分享所选成品。

### 保存和整份导入主体

在完整主体上选择「保存到素材库」。选择或新建个人文件夹，名称可改为 1–20 字。本人所有文件夹和类型共用一个主体名称范围。重名时可改名另存，或核对已有主体的文件夹、类型和组成后确认替换。替换使用新选的文件夹和完整内容。另存与替换都不改动其他画布副本、上游节点或连线，也不增加生成历史。原型分支 `codex/64-92-prototype` 比较了三种提示位置，选用表单内说明，方便直接改名。

「我保存的」中按「主体」和类型筛选。点击卡片可检查主辅图、试听音色或播放独立视频，查看描述、文件夹和保存时间，也可移动或改名。「添加到画布」只创建一个自带完整参考的独立主体。在画布的空主体上点「导入主体」则用整份内容填入该草稿。两种方式都要核对目标及成员可见范围。若想逐份添加个人媒体，打开「主体设置」中的「我保存的」。

- `POST /api/asset-library/subjects` 传 `{projectId,path,expectedRevision,nodeId,name,folderId}`。以已保存的画布版本为准。重名返回 409 和 `data.code=SUBJECT_EXISTS`、`data.item`。确认替换才重发并携带 `replace:{id,version,confirm:true}`。服务端验证本人原件、名称及版本，在同一事务锁定画布和有效媒体，写入 `personal_subject` 和有序的 `personal_subject_part`。替换或级联删除时，组成的文件进入现有引用复核流程。
- 本人列表 `GET /api/asset-library/subjects` 支持 folderId、category、page、size。详情 `GET /api/asset-library/subjects/{id}` 返回与卡片相同的字段。按 parts 顺序用 `GET /api/asset-library/subjects/{id}/parts/{index}?version=…` 预览，支持单段 Range。移动或改名用 `PATCH /api/asset-library/subjects/{id}` 传 `{name,folderId,expectedVersion}`。
- 整份导入复用 placements 预检与提交。预检传 `sources:[]` 和 `savedSubject:{id,version,targetId?}`，填写草稿须传 targetId 和 expectedRevision。与逐份选择的 subjectEdit 互斥。服务端为整份导入的每项组成分配独立的画布媒体 ID，成员形如 `{file:{url,mimeType}}`，没有 sourceId，也没有上游边。只允许当前画布已有的 `canvas_media.embedded_subject` 持有，普通素材不允许去掉 sourceId。快照恢复可在业务授权和持有校验后用 `CanvasMedia.holdSubjectPart` 建立同类持有。
- 仍使用通用项目副本时，个人或跨项目复制先向 `POST /api/asset-library/assets/{id}/copy/prepare` 传 `{targetProjectId}`。副本更新先向 `POST /api/asset-library/assets/{id}/update-from-source/prepare` 提交空请求。仅在用户确认所选内容、目标项目和全体成员可见范围后，在对应的 /copy 或 /update-from-source 请求中附上 `token`、`confirm:true`。每份新分享都要确认，令牌有效期十分钟。私人上传只走画布放入流程。

## 生成历史与原始提示词

- `GET /api/asset-library/generation-history` 使用与上传记录相同的项目、媒体与分页参数。后端按当前成员资格过滤，记录独立于媒体任务保留。详情 `GET /api/asset-library/generation-history/{assetId}` 返回卡片字段及 `originalPrompt`、`modelLabel`、`parameters`。缺少可信原文时显示「未记录」，不提供复制。助手代为生成时 `creator` 为发起人，`assistant` 为真。
- 用户与助手的正式媒体任务均在 `MediaTaskService.createTaskRow` 写入 `generation_snapshot`。解析模型输入时必须在改写执行请求前冻结生成节点原文。私聊、工作流定义、供应商请求和临时文件链接不能写入历史。私有工作流用模型标识展示，隐藏私有工作流名称。
- #96 扩展直接参考时，提交事务中持有引用。在 `GeneratedAssetCaptureService.persistRows` 的成功事务内，按 `generationTaskId` 将引用交给每个新产物的 `id`，重复回调、失败和取消不新增历史。每份作品的 `generation_metadata` 保留原文、模型与白名单参数 `params`。参考内容应另建独立持有关系，与作品或个人副本一起释放，不能只在 JSON 里保存引用 ID。

## 添加到画布与副本

在「我上传的」勾选多份素材，或在详情点「添加到画布」。首页选择可写项目和已有画布，也可输入新画布名称。工作台固定当前画布。核对目标、全体项目成员可见范围和随附参考后确认，取消不会创建画布或节点。普通添加只放入所选媒体。上传文件去掉文件扩展名作为节点名称，冲突时从 1 起取最小可用后缀。移除副本不重排其他名称。已有重名可逐项改名，不会因保存其他改动而被自动改写。

指向节点标题时可改名、复制和删除。左下角「撤销」或 Ctrl/Cmd+Z 恢复近期操作。当前页最多保留 50 次可撤销操作，每次 29 分钟，刷新、切换画布或未登记撤销的节点与连线变更会结束这段撤销历史。平移和缩放保留历史。服务端从成功提交移除起保留 30 分钟以覆盖撤销和提交，整份画布文件删除则直接释放该文件的持有关系。

### 复用入口

- 素材入口直接使用 `library/placement.tsx` 的 `<PlacementButton sources={[{id, version}]} />`。上传完成后也可按需渲染 `<PlacementDialog sources={...} close={...} onAdded={...} />`，来源为 `uploadExternalMedia` 返回的业务 ID 和版本。对话框在 EditorContext 中固定工作台项目与路径，先 flush 取版本，成功后读取服务端新版本。没有编辑器时按首页处理。
- `POST /api/asset-library/placements/prepare` 发送 `{projectId,path,create,expectedRevision?,idempotencyKey,sources:[{id,version}]}`。顺序决定放入顺序，单批 1–100 份。预检返回 token、projectName、path、memberCount、sharing、names 和 references，确认有效期 10 分钟。用户核对后才调用 `POST /api/asset-library/placements`，发送 `{token,confirm:true}`，返回 projectId、path、revision、nodeIds。失败重试沿用原 token，新操作生成新键。首页未指定版本时在文件锁内追加到最新版本，工作台指定版本冲突时保留人工编辑。预检绑定既有文件身份。新建采用独占创建，和放入一起提交。
- `CanvasPlacementService` 按顺序解析业务来源，提交时锁定并复核来源、成员、版本和确认范围。主体和恢复快照共用服务端来源解析、预检 references 和 append，不把组成的存储键交给客户端。服务端 `CanvasMedia.names/allocate` 与前端 `canvas/assetActions.tsx` 的 `assetNames/nextAssetName` 共用命名规则。改名、删除可在 renameAsset、removeAsset 同步提及与连线，`editor.edit(change, true)` 将变更作为一次可撤销操作。
- 节点身份按画布文件 ID 与 node.id 识别。媒体值是 `data.outputs.image.value = {url: "assets/canvas-media/<uuid>", mimeType: "image/png"}`，音视频对应 video 和 audio。这个逻辑路径是只读的业务标识，按项目授权，通过现有 files.acquireUrl、files.read、后端 WorkspaceFileService.open/readBinary 读取，支持 Range。不能用路径、对象键或原件 ID 代替副本身份。
- `canvas_media` 按 (file_id, media_id) 持有不可变字节，多个节点可共享一份只读内容，删除最后一处引用才进入撤销期。普通保存递归检查节点内的 {url,mimeType}，只能引用本文件已合法持有的画布媒体。文件复制独立持有，重命名保留身份。服务端在写事务内先验证并锁定具体业务来源和目标画布，再用 CanvasMedia.hold 建立新持有关系。任务、个人副本及快照必须在各自的生命周期独立持有；读取现有画布媒体用于转存时在事务内按 file_id、media_id 和 undo_until IS NULL 锁定有效行，并验证成员权限与当前节点绑定。live_asset_object 与释放触发器覆盖画布和撤销期。
- 浏览器夹具 `tests/e2e/react/placement.ts` 提供 `uploadFixture(page, projectId, fileName?, bytes?, mimeType?)` 和 `placeFixtures(page, projectId, "场景.json", sources, true)`，后者返回有序 nodeIds。生成前置数据后再打开工作台。服务端真实 HTTP 与存储回归见 ProjectAssetScopeIntegrationTest 的 placement 用例。

## 图片主体

从左侧「添加主体节点」或画布创建菜单新建主体。空节点可随画布保存，点击「添加素材」编辑名称、类型和描述，选「保存草稿」可先只保留资料。在「当前画布」选择图片或直接将上游图片输出拖到主体输入。也可在设置中从「我上传的」「生成历史」按名称筛选，逐张选择要放入的图片。第一张为主图，可另加三张辅助图。选择「设为主图」会把原主图留在辅助图中。点「保存」一次应用全部更改，涉及素材放入时再核对可见范围。取消设置不创建节点或连线。生成作品、个人另存和整份主体导入分别使用各自入口。

- `canvas/subject.ts` 的 `subjectOf` 读取主体草稿和完整主体，`completeSubject` 仅返回完整主体。节点是 `{type:"subjectNode", id, data:{label, subject:{category:"角色", description:"", images:[{sourceId, file:{url,mimeType}}]}}}`。名称使用统一的节点标题，去除首尾空白后 1–20 个 Unicode 码点。描述最多 1000 个码点。类型使用中文七个固定值，仅用于展示和筛选。没有图片和视频时为草稿，无输出。图片顺序决定主辅，图片引用不接受描述等扩展字段。
- 已有图片输入边为 `{source:sourceId,target:id,sourceHandle:"image",targetHandle:"in"}`。每个来源节点至多一条。选择现有上游时用 `referenceOf` 获取预览与固定引用，`connectSubject` 追加输入，`applySubject` 重建该节点输入边，`removeSubjectInput` 区分主图和辅助图。完整主体的输出端口为 `subject`。输出绑定和提及需按画布文件与主体节点 ID 识别，不能按名称、图片 ID 或文件相同合并。
- 从库中逐份加入参考时，`PlacementDialog` 使用可选 `subjectEdit: {targetId,label,subject}`。新选项以 `{placement:0}` 等从零连续编号的占位项表示，顺序对应预检的 `sources`。已有项仍是 `{sourceId,file}`。只允许既有画布并传 `expectedRevision`。确认后 `SubjectPlacement` 将新图片放在主体左侧，解析引用、组装和连线与画布写入同一事务。整份主体导入、历史恢复应单独建立自带组成的副本，不使用这一逐份放入接口。
- `CanvasSubjects.validateDetails` 校验基本字段，`CanvasSubjects.validate` 校验每一处输入和已选图片，`CanvasMedia.reconcile` 在文件写入事务核对并持有图片。引用只读路径以 `assets/canvas-media/` 开头，后面是业务媒体 ID。放入的原图沿用本画布的媒体 ID。上游任务按项目内已发布的生成产物 ID 固定选中结果，截帧从本项目 `assets/<uuid>/frame.png` 的初始版本建立持有，ID 为 `f-` 加去连字符的 UUID。个人保存、生成快照和助手应按当前成员权限、文件版本、节点 ID、引用顺序、媒体 ID 和 MIME 重新核验，将实际需要保留的全部组成独立持有。V89 将工作区历史版本加入清理保护，项目级清理同样核对引用。
- `tests/e2e/react/subject.spec.ts` 覆盖公开写入接口、真实拖线、选择与复制、深浅主题和截帧持有。原型分支 `codex/64-89-prototype` 比较并排、上下和折叠布局，采用并排以便同时查看资料与参考顺序。

## 主体音色与独立视频

- 主体设置先选图片或独立视频。图片可附加一段 2–5 秒音色，视频须为 2–15 秒且不接受其他素材。波形可以点击定位。在设置中移除主图后第一张辅助图递补，末图移除后暂留音色，补图才能保存，清除音色后方可改用视频。取消还原原状。原型分支 `codex/64-90-prototype` 采用图片下方的波形预览。
- `subject.images` 仍是数组，`voice` 和 `video` 是可选单项，格式同图片 `{sourceId,file:{url,mimeType}}`。独立视频的 images 为空。成员顺序为图片、音色或单独视频，前端用 `subjectReferences(subject)`，服务端用 `CanvasSubjects.references(subject)`。逐份放入的占位项按此顺序编号，连线端口为 image、audio、video。以 `completeSubject(node)` 判定是否可引用。
- 上游节点媒体值、生成任务结果及历史列表中的 `durationMs` 供筛选。服务端按上传或生成时 FFprobe 实测的毫秒数复核，未探测到时长时禁止用于限时参考。V90 在 `canvas_media.duration_ms` 保存副本时长，新增持有和复制时请随内容传递服务端记录，勿从画布 JSON 取值。主体音视频浏览器用例需 PATH 中有 FFmpeg、FFprobe。

## 媒体节点与详情

画布左侧「上传到画布」支持选择多份图片、视频或音频，也可直接拖入画布、在画布上粘贴外部文件。生成节点的上传按钮和编辑器的「上传参考媒体」会按节点输入类型筛选文件。上传成功即记入「我上传的」。核对项目成员范围后才创建共享副本，取消仍可在本人的上传列表中找到原件。再次使用通过素材库的添加操作，复制、截帧、已有素材放入均不调用外部上传。原型分支 `codex/64-82-prototype` 比较三种截帧工具位置，采用画面下方按钮以保留全部画面与右侧信息区。

- `canvas/mediaUpload.tsx` 的 `<MediaUpload />` 用于唯一的画布工具栏入口，节点与参考区传入 `node`，紧凑模式传 `compact`。批量失败只重试剩余项并沿用同一组幂等键。放入通过 `PlacementDialog` 完成，工作台的 `arrange(document, nodeIds)` 在返回版本一致时接线或定位，连线由 `canvas/attachMedia.ts` 的 `connectUploadedMedia(current, ids, targetId)` 处理，与放入共用一次撤销。
- 画布、主体音色与视频预览复用 `canvas/mediaPreview.tsx` 的 `<MediaPreview file={file} name={name} output="audio" />`，output 可为 image、video、audio，file 为已授权工作区逻辑路径及 MIME。候选按钮内传 `thumbnail`，避免嵌套其他按钮。传入 `nodeId` 时截帧会在原节点旁创建图片节点，写入独占的 `assets/<uuid>/frame.png`。
- 素材详情和独立项目文件可用 `media/player.tsx` 的 `<MediaPlayer src={url} name={name} output="video" expanded />`。调用方负责在关闭后释放持有的 URL。默认截帧下载 PNG。两个组件都可传入 `onFrame(image, position, signal)` 接管截帧，不会额外写入或下载。图片为 PNG Blob，position 为 first、current、last。临时关键帧可单独调用 `media/frame.ts` 的 `captureFrame(video, position, signal)`，确认和提交由调用方控制。

## 画布提及与参考图

在生成弹窗手动输入 @，继续输入名称筛选当前画布可用的副本。点击候选或按回车选中第一项。直接拖线、上传参考媒体也会在提示词末尾添加提及。正文中有底色的名称和下方的提及按钮均可打开详情。粘贴只插入文字。重复提及共用一条线，删除最后一次提及会断线。选中连线后点「断开连线」，或按 Delete / Backspace，清除该目标中的对应提及。撤销恢复完整操作。原型分支 codex/64-88-prototype 对比了上下和并排布局，采用下方候选列表以保留正文行宽和当前位置。

- 节点保存 data.prompt 原文和 data.mentions 数组，每项为 {sourceId,start,end}。位置为包含 @ 的 UTF-16 左闭右开区间，按原文顺序排列，不重叠。身份是本画布的源节点 ID。无绑定的同名文字永远是普通文字。
- canvas/mentions.ts 的 promptOf(node)、mapMentions(input, (item,text) => replacement) 读取与改写绑定区间，返回 null 表示删除该次提及。setPrompt(doc,targetId,{prompt,mentions}) 同步输入边。connectReference(doc,sourceId,targetId) 为拖线添加首次提及，disconnect(doc,edgeId) 处理普通和主体断线。rewriteReferences(doc,sourceId,name?,targetId?) 带 name 改名，省略 name 删除对应提及与输出边。上述操作组合在一次 editor.edit(change,true) 中。
- CanvasMentions.validate 在画布写入时校验绑定、区间和边，SubjectPlacement.target 在放入时调用 CanvasMentions.rename。

### 图片模型输入预览

「模型输入预览」默认折叠。展开后按实际发送顺序查看文字、图片编号、主体名称和用途。角色、服装等按首次提及展开，主图在前，随后是全部辅助图。多次提及同一副本沿用原编号，不同副本独立编号。图片生成不发送主体音色。原型分支 codex/64-93-prototype 比较了逐行、分组和横排，采用逐行方式以便核对编号和长名称。

- React 的 canvas/referenceInput.ts 提供 useReferenceInput(node, model, parameters)。已保存后调用 POST /api/ai/media/preview，传 projectId、mediaType、providerId、modelId、当前参数及 canvasInput:{path,revision,nodeId}。返回 text 为模板渲染后的提示词，images 为有序的 {sourceId,name,role,file}，problem 非空时不能提交。预览不创建任务或访问供应商。
- HTTP 图片模型在 modelVerseImage 或 apiMart 适配器中声明 mode，例如 [["imageReference:3"]] 表示至多三张。也可使用 singleImage、multiReference。重复提及仅算一组，超限列出每个来源的数量，全部参考保持原样。
- 提交采用预览 fields 中的 prompt、mode、images 和供应商模板 revision，另传当前参数。useGenerationTask 先保存恢复标记，再传新版本的 canvasInput。服务端 MediaTaskService.preview 和 createTaskRow 均执行 CanvasInput.resolve 及 DeclarativeMediaProviderEngine.preview。普通助手直接在授权前调用同一预览。服务端重新验证原文、模型能力、文件和顺序，模板变更后不执行过期请求。
- CanvasInput.data 是生成节点原始资料，sources 为按首次提及排序的完整来源节点，images 只含实际使用项。主体取每个成员的 file，不依赖上游 sourceId。生成快照和独立持有关系使用完整来源，包括未参与生图的音色。测试夹具 tests/e2e/react/modelInput.ts 提供 recordingProvider() 和 dressScene(page, account, baseUrl)，包含共用文件、被换下的上游图片、音色和重复提及。

## 主体上游更新与断连

- 完整主体可直接从右侧端口连到多个生成节点。重新生成或切换上游候选后，主体继续使用原先选中的产物。主体卡片按主图、辅助图、音色或独立视频提示「上游有新结果」。选「保留」会在当前账号的标签页记住这次选择，刷新后仍可点「更新」。更新只替换当前主体中这一项，可一次撤销。音色、视频的新时长不符合要求时不能更新。原型分支 `codex/64-91-prototype` 比较了卡片、浮层和画布底部提示，采用卡片内操作以明确副本归属。
- 单击连线后点「断开连线」或按 Delete。断开主图或唯一视频会清空主体所有输入、输出及下游绑定提及，保留基本资料和普通文字。重新接入需要重新连出。删除共用源时按各主体中的实际用途分别处理。只断辅助图、音色或单个输出不会影响其他镜头。撤销恢复原有节点、连线和提及位置。
- 主体组成使用 `completeSubject` 及其中的 `file`，忽略上游当前候选。仅对含 `sourceId` 的项检查更新。画布修改用 `editor.edit(current => updateSubjectReference(current, targetId, pinned, candidateUrl), true)`，传入用户看到的旧引用及 `referenceOf(source).ref.file.url`，自动复核最新绑定。断线和删除统一调用 `disconnect`、`removeAsset`，不改已提交任务或生成历史。
- V91 的 `canvas_subject_pin` 按画布、上游节点和媒体记录已换下的旧产物绑定。移除后保留 30 分钟，随持有记录释放。它只为恢复已有绑定提供校验依据，不单独授予任何读取权限。测试见 `tests/e2e/react/subjectLinks.spec.ts` 及 `subject.spec.ts` 的上游再生成用例。

## 项目文件

在画布右上角点「快速打开」或按 Ctrl/Cmd+P。输入文件路径或节点名称，上下键选择、回车打开。节点按画布与 ID 定位，独立 Markdown 和文本文件直接使用原文编辑器，图片、视频和音频在弹窗中预览并可下载。打开文件不会创建节点。打开期间助手继续运行。原型分支 `codex/64-76-prototype` 对比居中列表、侧栏和底部结果，采用居中列表来保留路径与正文的展示宽度。

- 「全文搜索」也可用 Ctrl/Cmd+Shift+F。搜索已保存的项目正文，跳过画布、媒体和私人会话。点击命中行可选中对应文字。搜索最多读取 1000 份候选文件、累计 20 MiB、每份 2 MiB，展示 500 处匹配。匹配不全的文件不能替换。勾选文件、预览差异、确认后才逐份写入。冲突时保留先保存的版本，停止后续替换不会撤销已完成的写入。
- 「文件管理」可以浏览、新建、复制、移动、改名和确认删除。目标从项目根目录填写。批量复制或移动填目标文件夹，单项操作填完整目标路径。当前画布、所在目录及节点资源不能直接移动或删除。
- 助手和交付入口从 `files/open.tsx` 取 `useProjectOpener()`。在当前项目调用 `openFile(path, {id, revision})`，id 为工作区文件身份，revision 为可选的十进制版本字符串。交付记录至少传 id，防止同名重建误开。需要跟踪原文件后续编辑时省略 revision。剧本用 `openNode(canvasPath, nodeId, true)`，省略 true 只定位。当前画布也可用 `useEditor().locate(nodeId)`。
- `GET /api/workspaces/files/read` 支持可选 expectedFileId、expectedRevision，二进制和 Range 分段使用同一绑定。文本快照返回 fileId、revision、sha256、encoding、text。覆盖写及删除均可同时传 expectedFileId 与 expectedRevision，同名重建也会返回 409 FILE_VERSION_CONFLICT。文件列表和 stat 提供的 id 对应快照的 fileId。用 `bun run test:e2e:built "-De2e.grep=项目文件"` 复验。

## 换模型与解决输入冲突

原模型不可用时，仍可打开编辑、查看原始参数和提及。选择其他模型前不会自动替换。新模型的参数选项与原值冲突时，在参数区修改，点「确认调整」后一次保存。同一轮内点「取消调整」、关闭或再次换模型都会放弃暂存的参数改动。参考过多时点击原文中的主体，查看或更换为当前画布的另一完整主体。确认更换会同步本镜头里该副本的全部提及、发声选择和连线，其他镜头保留原状。也可以定位回画布，编辑共享的主体副本。

- 原型分支 `codex/64-95-prototype` 对比了折叠预览、结果栏和参数区，采用参数区内联提示，便于对照原文与选项。回归见 `tests/e2e/react/modelSwitch.spec.ts`。
- #97 恢复时在生成节点 data 写入 `model: JSON.stringify([providerId, modelId])` 和 `modelLabel`，沿用 `prompt`、`mentions` 和扁平参数。将 mentions、speakers 和连线统一映射到新副本 ID。发声选择可从直接参考的已发送专属音色还原。遇到重名只改绑定区间。之后可调用 `replaceSubject(doc, targetId, sourceId, nextId)` 原子更换并重算区间。恢复时无需选用该账号的其他模型或发起任务。
- `canvas/modelParameters.tsx` 的 `modelParameters(type, model, data, patch)` 返回 values、problems 和 fields。画布图片仅接受模型明确列出的 imageSizes 和 imageRatios。没有选项时用户可选择默认值，确认后省略该参数。
- #105 自主模式在授权范围内查询当前用户的有效模型，候选模型与参数写入指定画布版本后，传 `canvasInput` 给 `MediaTaskService.preview`。捕获校验错误，并在提交前调用 `CanvasPreview.requireReady()`。冲突时保持输入不变，按授权尝试下一组完整输入或暂停该步骤。成功时使用本次 fields 及确认项，禁止按旧预览编号拼接或截断参考。

## 视频主体、临时关键帧与发声角色

在图片生成或视频生成的「模型输入预览」核对文字、图片、视频和音频。模型能接收视频时优先使用主体原片。仅支持图片参考的生图模型可由服务器选出代表帧。展开预览，检查画面并选择「确认使用关键帧」才能生成。「放弃提帧」不会调用生成或改变视频主体，可重新查看或换模型。换模型、修改提示词或参考后重新核对。普通助手显示画面并要求「确认使用关键帧并生成」。原型分支 `codex/64-94-prototype` 验证了确认失效与放弃路径。

开启视频「生成音轨」后，勾选需要发声的角色。只有支持专属音色的模型才可勾选。其余主体音色保留在主体内，不参与生成。单独提及的音频用于普通参考，不保证角色音色一致。只接收首帧或尾帧的模型不能自动使用主体图片。

- HTTP 模板在 body 使用 {{mediaContent}}，inputFormat 为 mediaContent。mode 示例为 [["imageReference:2","videoReference:1","audioReference:1","voiceReference:1"]]。各项分别限制参考图、视频、普通音频与专属音色。仅在已验证端点接受 audio_url 的 reference_voice 用途时声明 voiceReference，须同时声明 audio 为 true 或 "optional" 且在 body 绑定 {{generateAudio}}。普通音频使用 reference_audio。生图模型支持 videoReference，不能声明音频或音色。
- 视频节点的 data.speakers 为选中的发声主体节点 ID 数组。普通和自主助手在 generateVideo 或 generateMediaBatch 时传 mentions、generateAudio 和 speakers，保存后按节点绑定解析。服务端以已授权的画布版本为准。参考按图片、视频、音频分组，组内按首次提及排序，音色和普通音频共用音频序号。CanvasPreview.images、videos、audios 是实际输入，CanvasInput.sources 保留完整的原始主体。切换模型时保留原始绑定，预览有 problem 时不能提交。
- 关键帧由 SubjectFrames 使用已配置的 FFmpeg 生成。预览 frames 为有序的 {sourceId,name,sha256,jpeg}，jpeg 为临时 Base64。fields.images 中的 keyframe:<sha256> 是本次请求内的标记。手动提交须另传 confirmedFrames:[{sourceId,sha256}]，服务端重新解析并比对。自主模式在已授权任务中使用 preview.confirmations()，禁止将该授权带回普通模式。
- 临时输入和输出文件在提帧后释放。生成任务的私有 generation_snapshot.frames 只记主体 ID 与摘要，HTTP 执行期间从 CreatedTask.frames 读取本次确认的字节，不创建素材或工作区文件。#96 在 MediaTaskService.createTaskRow 的任务持有事务中可使用 preview.frames() 的 jpeg 写入对象存储，以 sourceId 对应原视频主体及 preview.images() 中的顺序和用途。不能将关键帧标记作为可读取的存储路径。
- 回归用例在 tests/e2e/react/subjectVideoInput.spec.ts，使用测试供应商核对实际请求、普通助手确认、拒绝、首帧冲突、专属音色和无声镜头。

## 生成快照和主体使用记录

在「生成历史」打开作品，原文下方按首次提及排序。点击名称展开完整参考，查看主辅图、音色、独立视频和确认过的关键帧，也可下载单项。编号按当次发送的媒体类型从 1 起算，未发送的组成单独标注。同名的普通文字不影响提及次数。在主体节点点「使用记录」可查看本画布这个副本参与的生成作品。原型分支 codex/64-96-prototype 比较了折叠分组、横排和表格，选用折叠分组。

- GET /api/asset-library/generation-history 可同时传 canvasFileId 和 subjectId，按当前权限过滤后分页。详情新增 mentions（原 UTF-16 区间和 sourceId，未记录时为空）和 references。后者每份含 sourceId、name、kind、category、description、parts。图片主体的组成依次为主图、辅助图、可选音色；视频主体先原视频，再列实际使用的关键帧。parts 中 inputIndex 为空即未发送，keyframe 为真时不作为还原后的主体组成，role 为用途。模型标识 providerId 和 modelId 保留在服务端 generation_metadata 中，展示用 modelLabel，复用参数读 params。恢复时不读取任务或按提及名称猜测绑定。
- library/references.tsx 的 References 接收 item（id、version、mentions、references），referenceUrl(item, ordinal, index) 对应 GET /api/asset-library/assets/{id}/references/{ordinal}/{index}?version=...。两个数组下标从 0 起，按作品授权，支持 Range。不要把该地址作为新画布的持有证明。
- GenerationReferences.list(user,id,version) 可读已授权历史或本人个人作品。写事务内用 lock(user,id,version) 重新授权并锁定作品和成员，Part 的 objectKey、sizeBytes、sha256 仅供服务端创建新持有。恢复主体用 CanvasMedia.holdSubjectPart，普通素材用 hold。保存整份个人作品时在同一事务复制 generation_metadata、保持相同不可变成品并调用 copyToPersonal(user,id,version,targetId)。V96 在软删、硬删、覆盖成品以及任务失败取消时释放引用，清理以 live_asset_object 为准。发布时每份成功产物独立持有，直接引用成品不递归复制它的参考。
- tests/e2e/react/references.spec.ts 复用 dressScene、recordingProvider(可选等待结果的 Promise)，覆盖并发重发、提交后改动、删除画布、撤权和上游成品删除。subjectVideoInput.spec.ts 比较实际确认及下载的 JPEG。GeneratedAssetCaptureIntegrationTest 验证在途、多产物、任务清理、失败取消和最后一份释放。

## 去画布编辑

在「生成历史」或「我保存的」打开作品。复制提示词只复制原文，添加到画布只放入独立成品。带可恢复快照的作品还可选择「去画布编辑」。首页先选目标项目和已有或新建画布，工作台默认当前画布。核对成员、参考和目标后确认，即可在画布中定位新草稿。没有配置原模型时仍能编辑。恢复不发起生成，也不占次数。原型分支 codex/64-97-prototype 比较了底栏、原文旁和折叠菜单，采用底栏并列按钮，方便区分两种操作。

- 作品详情用 canRestore 标记快照是否具备原文、模型身份和参数。POST /api/asset-library/placements/prepare 传 sources:[] 及 draft:{id,version}，与逐份放入、导入主体和选择单份参考互斥。确认复用 placements 的令牌、成员范围和幂等校验。结果 nodeIds 按首次提及顺序返回每个独立副本，最后一项是新生成节点。
- DraftPlacement 只从有权读取的作品恢复，直接参考由 ReferencePlacement 重新持有。按原 UTF-16 绑定更新名称和偏移，专属音色实际发送过才恢复对应发声选择。历史原文和普通文字保持不变。旧任务、来源画布、原项目和原模型配置均不参与个人作品恢复。
- 浏览器回归见 tests/e2e/react/draft.spec.ts、references.spec.ts。GeneratedAssetCaptureIntegrationTest 覆盖缺失快照、失效绑定整笔回滚、纯文字和任务数量。

## 删除与回收

从「我上传的」「生成历史」「我保存的」打开媒体或主体详情。选择删除后，核对项目、名称、受影响的人和仍会保留的内容。取消会作废本次确认。原型分支 `codex/64-99-prototype` 比较了居中提示、详情内联和侧栏，采用居中确认框，避免窄详情栏挤占预览。删除成功后只移除该记录及其勾选。

- 生成详情的 `canDelete` 仅供界面展示。预检和提交均检查当前项目成员及创作者、管理员或所有者身份，删除对所有成员生效。项目上传必须由仍在项目的上传者删除，个人副本和主体仅本人可删。
- 媒体使用 `/api/asset-library/assets/{id}`，主体使用 `/api/asset-library/subjects/{id}`。先向对应路径加 `/delete-confirmation` 发 POST，展示 `notice` 和阻塞原因。版本和详情不一致时重新打开详情。取消向 `/delete-confirmation/{token}/cancel` 发 POST。确认向原路径发 DELETE，参数为 `expectedVersion`、`confirmationToken` 和 `confirm=true`。令牌十分钟有效，绑定用户、目标类型、ID 与版本。重试同一次删除沿用同一令牌。
- 业务记录加锁后再复核授权和确认。删除时仅释放对应持有，提交后逐键和按项目或账号前缀清理均检查 `live_asset_object`。新增引用只能由锁定的有效业务来源转存，禁止从待回收键恢复引用。存储失败保留清理登记。
- 浏览器回归用 `bun run test:e2e:built "-De2e.grep=删除与回收"`，测试在 `tests/e2e/react/draft.spec.ts`，覆盖双账号、删除原件后播放、重开草稿与音频字节比对。服务端回归见 `AssetDeleteConfirmationIntegrationTest`、`AssetDeleteAssistantIntegrationTest`、`GeneratedAssetCaptureIntegrationTest` 和 `StorageLifecycleIntegrationTest`。

## 从画布提交 ComfyUI 工作流

在生成节点里选择已发布且已启用的工作流，按需填写工作流参数，展开「模型输入预览」检查提示词和每份参考。手动填写的参数跟随画布和作品共享，个人工作流在共享数据中仅显示模型 ID。工作流改版后重新打开编辑器核对新版，排队中的任务仍按提交时的版本执行。

- 画布编辑器底部显示本次任务版本、前方数量或当前进度，可点「取消任务」。断线重开后按本人、项目和幂等键查询任务，不会再发起生成。也可在「设置 → ComfyUI → 我的任务」查看本人近期的完成、取消或失败记录。远端取消未确认时仍显示实际进度和原因。原型分支 `codex/64-86-prototype` 验证了改版、重连与取消竞态。
- 预览和提交共用 `CanvasInput` 与 `ComfyUiCanvas`。预览的 `fields.revision` 为已发布工作流版本 ID。提交重新校验画布版本、参考槽位、完整动态绑定与工作流版本。重复请求优先匹配已保存的任务。普通提及不隐式替换首尾帧，专属音色不降级为普通音频。仅支持图片参考时，视频主体按相同规则提帧并确认。
- 工作流的显式自定义参数存为节点 `data.other`，请求同名。按工作流声明校验后将标量写入作品的 `parameters.other`，恢复时沿用这些值。未显式填写的默认值仍由工作流提供。普通助手和自主选模用同一画布预览核对引用。
- 浏览器回归用 `bun run test:e2e:built "-De2e.grep=comfy"`。服务端用 `ComfyUiTaskQueueIntegrationTest` 对照受控队列实际执行的图、参数和次数，并覆盖账号隔离及重启对账。
