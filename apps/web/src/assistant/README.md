# 工作台助手

`AssistantDock` 处于项目级 `EditorContext` 下，与按画布重新挂载的 React Flow 分离。菜单、文件弹窗、切换画布、切换对话和收起助手都只改变视图。账号或项目切换时销毁当前运行时，清理普通对话流和轮询。标签页仅保存按用户与项目区分的会话标识，启动时再经本人的 `/api/agent/list` 校验。

- `runtime.ts` 中的 `assistant.start()` 负责首次打开时读取历史，`assistant.select()` 创建空会话，`assistant.select(file)` 打开已有会话。调用 `assistant.send({ prompt, providerId, modelId, thinkingLevel?, attachments?, mentions? })` 时没有当前会话会先创建。首页携带需求时应先消费一次入口参数并展开，只走发送路径，避免同时恢复旧会话。
- `conversation.tsx` 中的 `Composer` 负责输入，`Message` 展示回复、附件、引用与工具卡。`AssistantDock` 在发送时通过 `EditorContext` 固定编辑器与路径。`canvas.ts` 的 `run` 处理该次流及其子助手的 `canvasCall`，结果回传 `/api/agent/canvasResult`。
- `question.tsx` 按工具提供的结构化字段收集回答。确认、取消与跳过统一使用 `assistant.answer(callId, input)`。客户端按调用 ID 阻止重复提交，服务端校验当前账号、项目与待回答的问题。
- `stream.ts` 按会话、消息和块归并增量与最终全文。普通流在收到 `done` 前断开只轮询原会话详情，绝不重发提示词。取消后的部分回复带中断标记。服务端自主任务应使用自身的任务标识与停止接口，独立于普通流的生命周期。

在仓库根目录运行 `bun run build` 后，用 `bun run test:e2e:built "-De2e.grep=右侧助手"` 验证。测试仅使用受控本地 HTTP 模型与 BrowserIT 隔离的远程 PostgreSQL Schema。

## 剧本和独立文件交付

点成功工具下方的「打开剧本」可跨画布回到同一个文本节点。关闭后保留原视角。点「打开文件」进入项目文件编辑或预览。交付按钮跟踪原文件的最新版本，移动、删除、同名重建或撤权后都不会猜测新目标。原型分支 `codex/64-80-prototype` 对比工具下方、集中卡片和折叠区三种布局，采用工具下方按钮，窄面板中仍能直接打开。

- 普通模式复用发送时固定的 `canvasCall` 和项目文件客户端。画布查询用纯 TS `canvasQueries.ts` 和 `canvasSchemas.ts`，共享类型来自 `agentTypes.ts`。按 `addNode({type:"textNode", position, label})` 返回的 `node.id` 发现 `getNodeTools`，调用 `nodeTools({nodeId, name:"node:setText", args:{text}})` 首次写入，服务端在同一事务创建正文并绑定节点。已有正文须在 args 加入读取时的 fileId、revision。
- 编排镜头时，先查 `getCanvasNodes({nodeIds:[id], fields:["data"], dataKeys:["textPath"]})`，再用 `read({path})` 读取该路径，首行含 fileId 和 revision。画布、对话和项目文件使用相同的工作区授权与版本校验。独立文件 `write` 默认为独占创建，覆盖和 `edit` 都须提供原 fileId 和 revision。
- `delivery.tsx` 只处理成功工具的结构化交付。项目文件按具体身份读取，视频拼接通过 `canvasVideo` 定位原画布中的新视频节点。不要解析助手回复文字、日志或文件名来定位目标。
- 运行 `bun run test:e2e:built "-De2e.grep=助手交付剧本"`，同时核对实际模型工具目录、改名、移动、选中、适应视口、布局及撤销。用 `bun run test:integration "-Dtest=WorkspaceDocsToolsIntegrationTest"` 复验。

## 编排、审批与生成

工作台使用[四节点契约](../../../../docs/api/122-four-nodes.md)。用户明确要求「只编排」「仅编排」时，`assistant.send` 保留提示词原文并发送 `operation: "arrange"`。助手按 `prepareComposition({nodeIds:[]})` 取得已保存的文件身份与版本。服务端通过 `arrangeStoryboard` 条件写入普通媒体节点，提交成功后回调 `canvasCommitted`。保存、编排和修改参数都不提交生成。

用户检查、编辑后可以要求 `generateStoryboard` 生成现有节点。新镜头也可由 `generateMediaBatch` 准备。每个节点只产生一件作品。提示词中的每次显式引用按 UTF-16 左闭右开范围绑定当前画布节点，重复提及保留位置，每个参考只传一份。手写同名文字不建立绑定。预检从服务端当前模型目录和已保存画布读取真实输入，缺少上游或能力不匹配时保留原有配置并阻止提交。

需审批模式按主会话和调用 ID 一次确认整批。点击「确认生成」后，`checkGeneration` 核对文件身份及审批时的版本，一次保存所有节点的恢复键，再由服务端复核和派发。独立镜头可以并行。重试失败或取消的节点须重新核对并换键。自主模式仅跳过已授权范围的生成确认，[明确指令代放媒体](../../../../docs/api/113-approval.md#助手代放媒体)遵循同一分享规则。助手自行选取私人素材、分享私人附件及永久删除仍要确认。按主会话与 runId 停止后，已派发项仍可查。

本人按任务键查状态，其他成员通过 `shared-result` 按项目、文件和节点查询脱敏结果。完成时服务端条件写回并清除标记。`generationBatchSettled` 触发原编辑器重读，浏览器不拿旧画布版本回写作品。执行、失败、取消均保留旧作品。中途替换素材或删除节点时，迟到的结果只保留在生成历史。

## 自主选材

主助手与子助手均用 `searchLibraryAssets` 检索获准范围内的画布、生成历史、上传和个人作品。未授权的范围不能用候选 ID 绕过确认。新镜头可以尝试支持完整参考的同类模型，已经准备好的节点保留用户配置。预检或授权受阻时不派发，不消耗执行额度。追加次数只继续等待额度的项目。

## 视频拼接

`prepareComposition` 保存并核对原编辑器。服务端按画布文件身份、版本及视频节点 ID 锁定已授权的输入，成功后追加独立视频节点，保留原片。交付按作业结果中的 canvasFileId、canvasRevision 和 exportedNodeId 定位，遇到未保存输入或文件身份变化时先处理冲突。浏览器联调使用受控本地模型、自制分镜和独立 Schema。

## 首页创作与对话附件

首页快捷模板追加到正文。选择文本模型后，点「开始创作」或按 Ctrl / ⌘ + Enter 直接创建「未命名项目」和「未命名画布」，使用新对话。只传附件时保持空提示词。「空白项目」单独确认名称。已有项目从卡片或项目列表打开，普通打开、刷新或回到历史页面时助手收起。

- 首页输入框下方保留附件和文本模型入口。切换到素材库或全部项目会保留草稿。离开创作区或打开管理操作后，迟到的创建回包不会触发自动发送。
- `stageCreation` 只在当前账号的内存中暂存正文和附件，导航只带随机标识。工作台验证项目并打开画布后，`takeCreation` 按账号、项目和标识取走需求，仅在初始画布成功打开时执行一次 `assistant.send`。首次打开失败后手动打开画布只恢复草稿。刷新不会恢复未发送的草稿，也不会再次发送。
- 首页和普通对话可点回形针、拖放或粘贴外部媒体。发送时通过 `uploadExternalMedia` 写入本人「我上传的」，用素材 ID 走服务端鉴权读取。图片按现行对话能力内联，视频和音频提供素材引用。取消发送不删除已成功上传的媒体，同一草稿重试沿用原幂等键。私人 Markdown 通过 `/api/workspaces/text/attachments` 上传，已收到的回执留在同一份草稿内供重试。仅进入画布后可预览并确认分享独立副本。
- 画布正文选段通过文件身份、版本与选区引用。附件适用于普通对话，自主模式沿用授权画布选材。

### #108 演练

在隔离环境运行 `bun run build` 和 `bun run test:e2e:built "-De2e.grep=首页创作"`。四个场景使用本机受控文本模型，截图在 `.tmp/react/`。

1. 已有同名项目时，填入模板和正文，选择第二个模型，双击开始创作。只新增一个项目和一张画布，模型收到一次请求。刷新后收起，手动打开不重发。
2. 取消创建空白项目，切换素材库并返回。首页和对话各发送一次媒体和私人文档，取消分享时不生成项目副本。另一成员无法获取原件。
3. 浅色主题先附文档再附图片。延迟图片上传回包，取消时尚无对话或模型调用。重试后文档与图片均复用上传结果，模型只收到一次请求。
4. 初始画布写入失败，手动创建另一张画布后核对草稿和未发送提示。
