# 工作台助手

`AssistantDock` 处于项目级 `EditorContext` 下，与按画布重新挂载的 React Flow 分离。菜单、文件弹窗、切换画布、切换对话和收起助手都只改变视图。账号或项目切换时销毁当前运行时，清理普通对话流和轮询。标签页仅保存按用户与项目区分的会话标识，启动时再经本人的 `/api/agent/list` 校验。

- `runtime.ts` 中的 `assistant.start()` 负责首次打开时读取历史，`assistant.select()` 创建空会话，`assistant.select(file)` 打开已有会话。调用 `assistant.send({ prompt, providerId, modelId, thinkingLevel?, attachments?, mentions? })` 时没有当前会话会先创建。首页携带需求时应先消费一次入口参数并展开，只走发送路径，避免同时恢复旧会话。
- `conversation.tsx` 中的 `Composer` 负责输入，`Message` 展示回复、附件、引用与工具卡。`AssistantDock` 在发送时通过 `EditorContext` 固定编辑器与路径。`canvas.ts` 的 `run` 处理该次流及其子助手的 `canvasCall`，结果回传 `/api/agent/canvasResult`。
- `question.tsx` 按工具提供的结构化字段收集回答。确认、取消与跳过统一使用 `assistant.answer(callId, input)`。客户端按调用 ID 阻止重复提交，服务端校验当前账号、项目与待回答的问题。
- `stream.ts` 按会话、消息和块归并增量与最终全文。普通流在收到 `done` 前断开只轮询原会话详情，绝不重发提示词。取消后的部分回复带中断标记。服务端自主任务应使用自身的任务标识与停止接口，独立于普通流的生命周期。

在仓库根目录运行 `bun run build:react` 后，用 `bun run test:react:built "-De2e.grep=右侧助手"` 验证。测试仅使用受控本地 HTTP 模型与 BrowserIT 隔离的远程 PostgreSQL Schema。

## 普通模式生成

`generateImage`（可传 n）、`generateVideo`、`generateAudio` 与 `generateMediaBatch` 共用一次性确认。普通模式用 `prepareGeneration` 新建节点，`checkGeneration` 刷新当前版本，`GenerationAuthorizationGate` 读取项目文件复验节点，`MediaTaskService.submitAsync(..., SOURCE_AGENT)` 以服务端分配的独立键提交。前端收到 `generationSubmitted` 后仅保存恢复标记，通过 `/api/ai/media/tasks/by-key` 查本人在本项目的任务。切勿用页面回传的批准标志或模型工具参数代替发起人的确认。

`generateMediaBatch` 接收 1 到 20 个镜头的 shots，逐项以 mediaType、providerId、modelId、prompt 和对应参数描述。工具先逐项入队并允许并发执行，再逐个等待，结果含 nodeId、status 和 files。自主模式应复用服务端任务提交与终态读取，改用持久化授权和服务端画布操作。

图片镜头可额外传入 mentions，每处均为 {sourceId,start,end}，按 UTF-16 左闭右开标出原文里的 @名称。不要与手工传入的 images 混用。前端用 setPrompt 绑定并建立连线。Java 端 GenerationAuthorizationGate 在确认前调用 MediaTaskService.preview，提交时重新执行 CanvasInput.resolve 和供应商输入校验。未绑定的 @名称 仍为普通文字。

## 自主任务

对话输入区的自主模式只授权一次。发送前固定当前编辑器并保存，POST /api/agent/tasks 传 projectId、path、revision、idempotencyKey（UUID）、prompt、providerId、modelId、可选 thinkingLevel 和 sessionFile、limits。limits.image、limits.video、limits.audio 必须分别为非负整数或 "unlimited"。相同键重试不得更改请求内容。sessionFile 仅提供本人历史上下文。任务提示词、汇报、步骤与授权记录独立于普通聊天流。

GET /api/agent/tasks?projectId= 查询当前账号在项目中的自主任务，POST /api/agent/tasks/{id}/stop?projectId= 停止后续推理和生成。收起、断开、重开均不重发任务。已提交请求继续收取终态，未提交的不再派发。服务器和模型服务需保持运行。画布没有本地待保存修改时随进度重新读取。

服务端 agent/autonomy 的 AutonomousRunner 组装最小工具集和受授权约束的文本模型。对生成请求复用 MediaGenerationToolkit 的 validate 以及 MediaTaskService.submitAsync、awaitAgentTask。AutonomousStore.plan 持久化原始步骤，reserve 锁父任务行预留各类次数。排队和校验不计次，media/service/AutonomousDispatch.claim 在 HTTP 或 ComfyUI 发出生成请求前按同一父任务行锁检查身份、授权与步骤，写入 dispatched_at。步骤 request_key 由服务端分配，使用 autonomous: 前缀。恢复已有步骤须按原键和 media_task_id 查回结果，不得另分配键。AutonomousCanvas 只写本次授权的画布文件，读写时校验文件身份、版本及目标数据。

运行 bun run build:react 后以 bun run test:react:built "-De2e.grep=自主任务" 验证。测试启动本机 HTTP 替身，关闭整个浏览器上下文，再以新会话登录检查进度和停止后的真实请求数量。

自主镜头有画布提及时，AutonomousCanvas.prepare 写入原文、提及和输入边，AutonomousRunner.generateOne 在提交前调用 MediaTaskService.preview 和 requireReady()，再合并 fields。超限步骤保留草稿及原因，没有派发就不计次，后续独立步骤可继续。浏览器回归见 tests/e2e/react/modelInput.spec.ts。
